package com.tangxy.agenthub.net

import com.tangxy.agenthub.data.AppPresence
import com.tangxy.agenthub.data.CookieStore
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.data.PendingCards
import com.tangxy.agenthub.data.PendingCenter
import com.tangxy.agenthub.notify.NotificationCenter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Application-level gateway WebSocket owner.
 *
 * Owns one [GatewayWs] for the current (host, url, profile) for the whole process lifetime; it is
 * not tied to ChatScreen composition. Inbound events feed notifications and the global pending
 * center for sessions that are not currently open, while an open ChatScreen reuses the same
 * connection (subscribe-only, never closes it). Switching host/profile rebuilds the connection.
 */
class GatewayHub(
    private val api: HubApi,
    private val cookieStore: CookieStore,
    private val notifications: NotificationCenter,
    private val pendingCenter: PendingCenter,
    private val presence: AppPresence,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private class Connection(val host: HostEntry, val ws: GatewayWs, val job: Job)

    private var current: Connection? = null

    private fun matches(conn: Connection, host: HostEntry): Boolean =
        conn.host.id == host.id && conn.host.url == host.url && conn.host.profile == host.profile

    /** Called when login state / current host / profile may have changed. */
    @Synchronized
    fun sync(host: HostEntry?, loggedIn: Boolean) {
        if (host == null || !loggedIn) {
            disconnectLocked()
            return
        }
        val cur = current
        if (cur != null && matches(cur, host)) {
            cur.ws.start()
            return
        }
        disconnectLocked()
        connectLocked(host)
    }

    /** Returns the shared connection for [host], (re)building it when host/profile changed. */
    @Synchronized
    fun ensure(host: HostEntry): GatewayWs {
        val cur = current
        if (cur != null && matches(cur, host)) {
            cur.ws.start()
            return cur.ws
        }
        disconnectLocked()
        return connectLocked(host).ws
    }

    @Synchronized
    fun disconnect() {
        disconnectLocked()
    }

    @Synchronized
    fun currentHost(): HostEntry? = current?.host

    private fun disconnectLocked() {
        val cur = current ?: return
        current = null
        cur.job.cancel()
        cur.ws.close()
    }

    private fun connectLocked(host: HostEntry): Connection {
        val ws = GatewayWs(api, host.url, host.profile)
        val job = scope.launch {
            ws.inbound.collect { frame -> handle(host, frame) }
        }
        val conn = Connection(host, ws, job)
        current = conn
        ws.start()
        return conn
    }

    private fun activeSessionId(host: HostEntry): String =
        if (presence.activeHostId == host.id && presence.activeProfile == host.profile) {
            presence.activeSessionId.orEmpty()
        } else ""

    private fun isActive(host: HostEntry, sessionId: String): Boolean =
        presence.activeHostId == host.id &&
            presence.activeProfile == host.profile &&
            presence.activeSessionId == sessionId

    private fun handle(host: HostEntry, frame: GatewayInbound) {
        val active = activeSessionId(host)
        when (frame) {
            is GatewayInbound.Event -> {
                notifications.onGatewayEvent(
                    host = host,
                    activeSessionId = active,
                    title = null,
                    type = frame.type,
                    payload = frame.payload,
                    eventSessionId = frame.sessionId,
                )
                handlePendingEvent(host, frame)
            }
            is GatewayInbound.ServerRequest -> {
                notifications.onServerRequest(
                    host = host,
                    activeSessionId = active,
                    frameId = frame.id,
                    method = frame.method,
                    params = frame.params,
                    title = null,
                )
                handlePendingRequest(host, frame)
            }
        }
    }

    private fun handlePendingEvent(host: HostEntry, frame: GatewayInbound.Event) {
        val p = frame.payload
        val payloadSid = firstNonBlank(p.optString("session_id"), p.optString("gateway_session_id"))
        when (frame.type) {
            "approval.request", "clarify.request" -> {
                val kind = if (frame.type == "clarify.request") "clarify" else "approval"
                val card = PendingCards.parse(kind, p, frameId = null, fallbackSession = frame.sessionId) ?: return
                val sid = firstNonBlank(card.sessionId, frame.sessionId, payloadSid)
                if (sid.isBlank() || isActive(host, sid)) return
                pendingCenter.addCard(host.id, host.profile, sid, "会话", card.copy(sessionId = sid))
            }
            "approval.settled", "clarify.settled", "approval.cancelled", "approval.resolved",
            "approval.timeout", "request.cancel" -> {
                val sid = firstNonBlank(payloadSid, frame.sessionId)
                if (sid.isBlank() || isActive(host, sid)) return
                pendingCenter.settle(host.id, host.profile, sid, PendingCards.settleIds(p))
            }
            else -> Unit
        }
    }

    private fun handlePendingRequest(host: HostEntry, frame: GatewayInbound.ServerRequest) {
        if (frame.method != "approval" && frame.method != "clarify") return
        val p = frame.params
        val sid = firstNonBlank(p.optString("session_id"), p.optString("gateway_session_id"))
        val card = PendingCards.parse(
            frame.method,
            p,
            frameId = frame.id,
            fallbackSession = sid.takeIf { it.isNotBlank() },
        ) ?: return
        val cardSid = firstNonBlank(card.sessionId, sid)
        if (cardSid.isBlank() || isActive(host, cardSid)) return
        pendingCenter.addCard(host.id, host.profile, cardSid, "会话", card.copy(sessionId = cardSid))
    }

    private fun firstNonBlank(vararg values: String?): String {
        for (v in values) {
            val t = v?.trim()
            if (!t.isNullOrEmpty()) return t
        }
        return ""
    }
}
