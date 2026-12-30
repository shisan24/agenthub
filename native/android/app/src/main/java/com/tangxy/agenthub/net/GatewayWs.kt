package com.tangxy.agenthub.net

import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.data.HubException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

sealed interface GatewayState {
    data object Idle : GatewayState
    data object Connecting : GatewayState
    data object Ready : GatewayState
    data class Offline(val message: String) : GatewayState
    data class Unauthorized(val reason: String = "unauthorized") : GatewayState
}

sealed interface GatewayInbound {
    data class Event(val type: String, val sessionId: String?, val payload: JSONObject) : GatewayInbound
    data class ServerRequest(val id: String, val method: String, val params: JSONObject) : GatewayInbound
}

class GatewayRpcException(message: String, val code: Int? = null, val reason: String? = null) : Exception(message)

/**
 * OkHttp WebSocket gateway client (protocol-v2 §4.1/4.2/4.7).
 * Handshake: ticket → ws(s)://host/api/ws?ticket&profile (Origin header) → client.capabilities → gateway.ready.
 * Heartbeat: gateway.ping every 15s, 60s silence → reconnect. Backoff: min(30s, 1s * 2^retry).
 * Only allow-listed RPC methods (protocol §4.3) may be sent.
 */
class GatewayWs(
    private val api: HubApi,
    private val base: String,
    private val profile: String,
    private val readyTimeoutMs: Long = 10_000L,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<GatewayState>(GatewayState.Idle)
    val state: StateFlow<GatewayState> = _state

    private val _inbound = MutableSharedFlow<GatewayInbound>(extraBufferCapacity = 2048)
    val inbound: SharedFlow<GatewayInbound> = _inbound

    private val capabilities = GatewayCapabilities()

    val canonicalClarifyBatch: Boolean get() = capabilities.canonicalClarifyBatch
    val attachmentsAllowed: Boolean get() = capabilities.attachmentsAllowed
    val serverRequests: Set<String> get() = capabilities.serverRequests

    private val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val seq = AtomicInteger(0)
    private val generation = AtomicInteger(0)
    private val stopped = AtomicBoolean(true)

    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    private var lastMessageAt: Long = 0L

    private var loopJob: Job? = null
    private var heartbeatJob: Job? = null

    fun start() {
        if (loopJob?.isActive == true) return
        stopped.set(false)
        loopJob = scope.launch { runLoop() }
    }

    fun close() {
        stopped.set(true)
        loopJob?.cancel()
        heartbeatJob?.cancel()
        heartbeatJob = null
        val s = socket
        socket = null
        runCatching { s?.close(1000, "bye") }
        capabilities.clear()
        failPending("连接已关闭")
        _state.value = GatewayState.Idle
    }

    private suspend fun runLoop() {
        var attempt = 0
        while (scope.isActive && !stopped.get()) {
            val outcome = openOnce()
            heartbeatJob?.cancel()
            heartbeatJob = null
            if (stopped.get()) break
            when (outcome) {
                is Outcome.Unauthorized -> {
                    _state.value = GatewayState.Unauthorized(probeAuthFailure())
                    break
                }
                is Outcome.Fatal -> {
                    _state.value = GatewayState.Offline(outcome.message)
                    break
                }
                is Outcome.Closed -> {
                    _state.value = GatewayState.Offline(outcome.message)
                    if (outcome.wasReady) attempt = 0
                    val backoff = minOf(30_000L, 1_000L * (1L shl minOf(attempt, 5)))
                    attempt++
                    delay(backoff)
                }
            }
        }
    }

    private sealed interface Outcome {
        data class Closed(val message: String, val wasReady: Boolean) : Outcome
        data object Unauthorized : Outcome
        data class Fatal(val message: String) : Outcome
    }

    private suspend fun openOnce(): Outcome {
        val ticket = try {
            api.wsTicket(base)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HubException) {
            return if (e.httpCode == 401) Outcome.Unauthorized else Outcome.Closed(e.message ?: "取票失败", false)
        } catch (e: Exception) {
            return Outcome.Closed(e.message ?: "取票失败", false)
        }
        if (stopped.get()) return Outcome.Closed("已关闭", false)
        _state.value = GatewayState.Connecting
        val origin = HubApi.requireOrigin(base)
        val httpUrl = (origin + "/api/ws").toHttpUrlOrNull()
            ?.newBuilder()
            ?.addQueryParameter("ticket", ticket)
            ?.addQueryParameter("profile", profile.ifBlank { "default" })
            ?.build()
            ?: return Outcome.Fatal("电脑地址格式不正确")
        val wsUrl = (if (origin.startsWith("https://")) "wss://" else "ws://") +
            httpUrl.toString().substringAfter("://")
        val gen = generation.incrementAndGet()
        val done = AtomicBoolean(false)
        val ready = AtomicBoolean(false)

        return suspendCancellableCoroutine { cont ->
            var readyTimeoutJob: Job? = null
            fun finish(outcome: Outcome) {
                if (!done.compareAndSet(false, true)) return
                readyTimeoutJob?.cancel()
                readyTimeoutJob = null
                failPending("连接已断开")
                if (cont.isActive) cont.resume(outcome)
            }

            val listener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (gen != generation.get()) return
                    lastMessageAt = System.currentTimeMillis()
                    val id = "m" + seq.incrementAndGet()
                    capabilities.begin(id)
                    val caps = JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", id)
                        .put("method", "client.capabilities")
                        .put("params", JSONObject()
                            .put("server_requests", true)
                            .put("client", JSONObject()
                                .put("name", "AgentHub Android")
                                .put("version", "4.0.0")
                                .put("kind", "native")))
                    webSocket.send(caps.toString())
                    readyTimeoutJob?.cancel()
                    readyTimeoutJob = scope.launch {
                        delay(readyTimeoutMs)
                        if (gen != generation.get() || done.get() || ready.get()) return@launch
                        finish(Outcome.Closed("等待网关就绪超时（${readyTimeoutMs}ms）", false))
                        runCatching { webSocket.close(4000, "gateway.ready timeout") }
                        runCatching { webSocket.cancel() }
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (gen != generation.get()) return
                    lastMessageAt = System.currentTimeMillis()
                    handleText(text, gen, ready)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    if (gen != generation.get()) return
                    finish(classify(code, reason, ready.get()))
                    runCatching { webSocket.close(1000, null) }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (gen != generation.get()) return
                    finish(classify(code, reason, ready.get()))
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (gen != generation.get()) return
                    finish(Outcome.Closed(t.message?.takeIf { it.isNotBlank() } ?: "连接失败", ready.get()))
                }
            }
            val request = Request.Builder()
                .url(wsUrl)
                .header("Origin", origin)
                .build()
            val ws = try {
                api.newWebSocket(request, listener)
            } catch (e: Exception) {
                finish(Outcome.Fatal("无法建立连接：${e.message ?: "未知错误"}"))
                return@suspendCancellableCoroutine
            }
            socket = ws
            cont.invokeOnCancellation {
                readyTimeoutJob?.cancel()
                runCatching { ws.cancel() }
            }
        }
    }

    private fun classify(code: Int, reason: String, wasReady: Boolean): Outcome = when {
        code == 4401 || code == 4403 -> Outcome.Unauthorized
        code == 1008 -> {
            val r = reason.lowercase()
            if (r.contains("unpaired") || r.contains("revoked")) Outcome.Unauthorized
            else Outcome.Fatal("连接被拒绝（1008）：$reason")
        }
        else -> Outcome.Closed(reason.ifBlank { "连接断开（$code）" }, wasReady)
    }

    private fun handleText(text: String, gen: Int, ready: AtomicBoolean) {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return
        val method = o.optString("method", "")
        if (method.isEmpty()) {
            dispatchResponse(o, capabilities, pending)
            return
        }
        if (method == "event") {
            val params = o.optJSONObject("params") ?: return
            val type = params.optString("type", "")
            if (type.isEmpty()) return
            if (type == "gateway.ready") onReady(gen, ready)
            val sid = params.optString("session_id", "").takeIf { it.isNotBlank() && it != "null" }
            _inbound.tryEmit(GatewayInbound.Event(type, sid, params.optJSONObject("payload") ?: JSONObject()))
            return
        }
        val id = o.optString("id", "")
        if (id.isEmpty()) return
        _inbound.tryEmit(GatewayInbound.ServerRequest(id, method, o.optJSONObject("params") ?: JSONObject()))
    }

    private fun onReady(gen: Int, ready: AtomicBoolean) {
        if (gen != generation.get()) return
        ready.set(true)
        lastMessageAt = System.currentTimeMillis()
        _state.value = GatewayState.Ready
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && gen == generation.get() && !stopped.get()) {
                delay(PING_INTERVAL_MS)
                if (gen != generation.get()) break
                if (System.currentTimeMillis() - lastMessageAt > PONG_TIMEOUT_MS) {
                    runCatching { socket?.cancel() }
                    break
                }
                runCatching { rpc("gateway.ping", JSONObject(), 10_000L) }
            }
        }
    }

    private suspend fun probeAuthFailure(): String {
        return try {
            authFailureReason(api.me(base).paired, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HubException) {
            authFailureReason(null, e.httpCode)
        } catch (e: Exception) {
            authFailureReason(null, null)
        }
    }

    private fun failPending(message: String) {
        val ids = pending.keys.toList()
        for (id in ids) {
            val waiter = pending.remove(id) ?: continue
            waiter.completeExceptionally(GatewayRpcException(message))
        }
    }

    /** JSON-RPC call. Only methods on the v2 allow list may be sent. */
    suspend fun rpc(method: String, params: JSONObject = JSONObject(), timeoutMs: Long = 120_000L): JSONObject {
        if (method !in ALLOWED_METHODS) throw GatewayRpcException("rpc_not_allowed", -32601)
        val ws = socket ?: throw GatewayRpcException("连接尚未就绪")
        val id = if (method == "gateway.ping") "hb${System.currentTimeMillis()}_${seq.incrementAndGet()}"
                 else "m${seq.incrementAndGet()}"
        val waiter = CompletableDeferred<JSONObject>()
        pending[id] = waiter
        val frame = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", method)
            .put("params", params)
        val sent = runCatching { ws.send(frame.toString()) }.getOrDefault(false)
        if (!sent) {
            pending.remove(id)
            throw GatewayRpcException("连接已断开")
        }
        return try {
            withTimeout(timeoutMs) { waiter.await() }
        } catch (e: TimeoutCancellationException) {
            throw GatewayRpcException("请求超时")
        } finally {
            pending.remove(id)
        }
    }

    /** Reply to a server→client request frame with the same frame id. */
    fun reply(frameId: String, result: JSONObject): Boolean {
        val ws = socket ?: return false
        val frame = JSONObject().put("jsonrpc", "2.0").put("id", frameId).put("result", result)
        return runCatching { ws.send(frame.toString()) }.getOrDefault(false)
    }

    fun replyError(frameId: String, message: String, code: Int = -32000): Boolean {
        val ws = socket ?: return false
        val frame = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", frameId)
            .put("error", JSONObject().put("code", code).put("message", message))
        return runCatching { ws.send(frame.toString()) }.getOrDefault(false)
    }

    companion object {
        private const val PING_INTERVAL_MS = 15_000L
        private const val PONG_TIMEOUT_MS = 60_000L

        /** probeAuthFailure() mapping: 401 / login expired, paired=false / device unpaired. */
        internal fun authFailureReason(paired: Boolean?, httpCode: Int?): String = when {
            httpCode == 401 -> "login_expired"
            paired == false -> "device_unpaired"
            else -> "unauthorized"
        }

        /** protocol-v2 §4.3 Hub RPC allow list (enforce-safe). */
        val ALLOWED_METHODS: Set<String> = setOf(
            "gateway.ping",
            "client.capabilities",
            "session.create",
            "session.resume",
            "session.interrupt",
            "session.mutate",
            "prompt.submit",
            "command.dispatch",
            "commands.catalog",
            "approval.received",
            "approval.respond",
            "clarify.respond",
            "file.attach",
            "session.events.since",
            "session.active_list",
        )
    }
}

/** Capabilities returned by the gateway's client.capabilities response. */
internal class GatewayCapabilities {
    @Volatile
    var canonicalClarifyBatch: Boolean = false
        private set

    /** Defaults to allowed when the gateway does not advertise an attachment flag. */
    @Volatile
    var attachmentsAllowed: Boolean = true
        private set

    @Volatile
    var serverRequests: Set<String> = emptySet()
        private set

    @Volatile
    private var capabilityId: String? = null

    fun begin(id: String) {
        capabilityId = id
        canonicalClarifyBatch = false
        attachmentsAllowed = true
        serverRequests = emptySet()
    }

    fun clear() {
        capabilityId = null
        canonicalClarifyBatch = false
        attachmentsAllowed = true
        serverRequests = emptySet()
    }

    /** Returns true when [id] matches the in-flight client.capabilities request. */
    fun acceptResponse(id: String, result: JSONObject): Boolean {
        if (id != capabilityId) return false
        canonicalClarifyBatch = result.optBoolean("canonical_clarify_batch", false) ||
            result.optBoolean("clarify_batch", false)
        val attFlag = result.opt("attachments")
        attachmentsAllowed = when (attFlag) {
            is Boolean -> attFlag
            is JSONObject -> attFlag.optBoolean("enabled", true) && attFlag.optBoolean("supported", true)
            else -> result.optBoolean("prompt_attachments", result.optBoolean("attachment", true))
        }
        val arr = result.optJSONArray("server_requests")
        val set = LinkedHashSet<String>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val v = arr.opt(i)
                if (v == null || v == JSONObject.NULL) continue
                val s = v.toString()
                if (s.isNotBlank()) set.add(s)
            }
        }
        serverRequests = set
        return true
    }
}

/**
 * Consume a JSON-RPC response frame. Capabilities replies are recorded even when no pending
 * RPC waiter exists (client.capabilities is fire-and-forget), then any waiter is completed.
 */
internal fun dispatchResponse(
    o: JSONObject,
    capabilities: GatewayCapabilities,
    pending: MutableMap<String, CompletableDeferred<JSONObject>>,
): CompletableDeferred<JSONObject>? {
    val id = o.optString("id", "")
    if (id.isEmpty()) return null
    val error = o.optJSONObject("error")
    val result = if (error == null) o.optJSONObject("result") ?: JSONObject() else null
    if (result != null) capabilities.acceptResponse(id, result)
    val waiter = pending.remove(id) ?: return null
    if (error != null) {
        val msg = error.optString("message", "").ifBlank { "请求失败" }
        val code = error.optInt("code", 0).takeIf { it != 0 }
        val reason = error.optJSONObject("data")?.optString("reason", "")?.takeIf { it.isNotBlank() }
        waiter.completeExceptionally(GatewayRpcException(msg, code, reason))
    } else {
        waiter.complete(result ?: JSONObject())
    }
    return waiter
}
