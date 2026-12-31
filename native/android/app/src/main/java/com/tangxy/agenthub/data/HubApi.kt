package com.tangxy.agenthub.data

import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class HubException(message: String, val httpCode: Int? = null, val code: String? = null) : Exception(message)

data class HttpResponse(val code: Int, val body: String, val retryAfter: String?, val contentType: String = "")

class HubApi(private val client: OkHttpClient) {

    /** Uploads can take longer than the default 20s REST timeout. */
    private val uploadClient: OkHttpClient = client.newBuilder()
        .writeTimeout(90, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    /** force=true re-checks the update source synchronously upstream; allow up to 35s. */
    private val updateClient: OkHttpClient = client.newBuilder()
        .readTimeout(35, TimeUnit.SECONDS)
        .build()

    /** Model picker builds normally return from disk cache; a cold catalog can take ~15s. */
    private val modelOptionsClient: OkHttpClient = client.newBuilder()
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    suspend fun health(base: String): HealthInfo {
        val origin = requireOrigin(base)
        val resp = fetch(Request.Builder().url("$origin/hub/health").get().build())
        if (resp.code !in 200..299) throw HubException(httpErrorMessage(resp.code, resp.body), resp.code)
        return HealthJson.parse(resp.body) ?: throw HubException("这个地址不是 AgentHub Hub")
    }

    /**
     * POST /auth/password-login (provider=basic, next=/) with X-Hub-Client: 1,
     * then GET /hub/me to confirm paired:true.
     */
    suspend fun login(base: String, username: String, password: String) {
        val origin = requireOrigin(base)
        val payload = JSONObject()
            .put("provider", "basic")
            .put("username", username)
            .put("password", password)
            .put("next", "/")
            .toString()
        val request = Request.Builder()
            .url("$origin/auth/password-login")
            .header("Accept", "application/json")
            .header("X-Hub-Client", "1")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val resp = fetch(request)
        if (resp.code !in 200..299) {
            throw HubException(httpErrorMessage(resp.code, resp.body, resp.retryAfter, forLogin = true), resp.code)
        }
        val ok = runCatching { JSONObject(resp.body).optBoolean("ok", false) }.getOrDefault(false)
        if (!ok) throw HubException("登录失败：服务器未确认登录成功")

        val me = try {
            me(origin)
        } catch (e: HubException) {
            if (e.httpCode == 401) {
                throw HubException("登录成功，但设备尚未配对，请重试或检查电脑端 Hub", e.httpCode)
            }
            throw e
        }
        if (!me.paired) {
            throw HubException("登录成功，但设备尚未配对，请重试或检查电脑端 Hub")
        }
    }

    suspend fun me(base: String): MeInfo {
        val origin = requireOrigin(base)
        val resp = fetch(Request.Builder().url("$origin/hub/me").get().build())
        if (resp.code !in 200..299) throw HubException(httpErrorMessage(resp.code, resp.body), resp.code)
        return parseMe(resp.body) ?: throw HubException("电脑返回的数据无法解析")
    }

    /**
     * POST /hub/pair {code,name} with X-Hub-Client: 1 (the shared CookieJar persists the
     * hermes_hub_device cookie), then GET /hub/me to confirm paired:true. Pairing only grants
     * device authorization; the upstream Hermes session still needs an account/password login
     * unless an upstream cookie already exists for this origin.
     */
    suspend fun pair(base: String, code: String, name: String): PairInfo {
        val origin = requireOrigin(base)
        val cleanCode = normalizePairCode(code) ?: throw HubException("请输入 6 位数字配对码")
        val deviceName = sanitizePairDeviceName(name)
        val payload = JSONObject().put("code", cleanCode).put("name", deviceName).toString()
        val request = Request.Builder()
            .url("$origin/hub/pair")
            .header("Accept", "application/json")
            .header("X-Hub-Client", "1")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val resp = fetch(request)
        if (resp.code !in 200..299) {
            throw HubException(
                pairErrorMessage(resp.code, resp.body, resp.retryAfter),
                resp.code,
                errorCodeOf(resp.body),
            )
        }
        val info = parsePair(resp.body) ?: throw HubException("配对失败：电脑返回的数据无法解析")
        val confirmed = me(origin)
        if (!confirmed.paired) throw HubException("配对成功，但电脑未确认设备授权，请重试")
        return info
    }

    /** GET /hub/devices → rows; non-admin clients only receive their own device. */
    suspend fun devices(base: String): List<DeviceInfo> {
        val origin = requireOrigin(base)
        val resp = fetch(Request.Builder().url("$origin/hub/devices").get().build())
        if (resp.code !in 200..299) {
            throw HubException(deviceErrorMessage(resp.code, resp.body), resp.code, errorCodeOf(resp.body))
        }
        return parseDevices(resp.body)
    }

    /**
     * DELETE /hub/devices/{id} (X-Hub-Client header is added by the shared interceptor).
     * Server returns {"ok":bool}; 403/404/401 map to Chinese messages via [deviceErrorMessage].
     */
    suspend fun revokeDevice(base: String, deviceId: String): Boolean {
        val origin = requireOrigin(base)
        val id = deviceId.trim()
        if (id.isEmpty()) throw HubException("设备 ID 为空，无法撤销")
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("hub/devices")
            ?.addPathSegment(id)
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetch(Request.Builder().url(url).delete().build())
        if (resp.code !in 200..299) {
            throw HubException(deviceErrorMessage(resp.code, resp.body), resp.code, errorCodeOf(resp.body))
        }
        val ok = runCatching { JSONObject(resp.body).optBoolean("ok", false) }.getOrDefault(false)
        if (!ok) throw HubException("电脑未撤销该设备，可能已不存在", resp.code)
        return true
    }

    /**
     * GET /api/sessions?limit=100&order=recent&exclude_sources=cron&q=...&profile=...
     * A blank [query] omits the q parameter.
     */
    suspend fun sessions(base: String, profile: String, query: String = ""): List<SessionItem> {
        val origin = requireOrigin(base)
        val q = query.trim()
        val builder = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/sessions")
            ?.addQueryParameter("limit", "100")
            ?.addQueryParameter("order", "recent")
            ?.addQueryParameter("exclude_sources", "cron")
        if (q.isNotEmpty()) builder?.addQueryParameter("q", q)
        val url = builder
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetch(Request.Builder().url(url).get().build())
        if (resp.code !in 200..299) throw HubException(httpErrorMessage(resp.code, resp.body), resp.code)
        return parseSessions(resp.body)
    }

    /**
     * GET /api/sessions/{id}/messages?limit=&order=latest[&before_cursor=]&profile=
     * Real gateway (verified Hub 0.1.3): `order=latest` returns the newest page(s) ascending,
     * `pagination.has_more` + `pagination.next_cursor` drive older pages via `before_cursor`.
     * Without `order` the endpoint returns the OLDEST rows, so latest is always sent.
     * Returns the raw page; ChatStore.applyRestHistory parses messages + pagination.
     */
    suspend fun sessionMessages(
        base: String,
        profile: String,
        sessionId: String,
        limit: Int = 100,
        beforeCursor: String? = null,
    ): JSONObject {
        val origin = requireOrigin(base)
        val builder = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/sessions")
            ?.addPathSegment(sessionId)
            ?.addPathSegment("messages")
            ?.addQueryParameter("limit", limit.coerceIn(1, 500).toString())
            ?.addQueryParameter("order", "latest")
        if (!beforeCursor.isNullOrBlank()) builder?.addQueryParameter("before_cursor", beforeCursor)
        val url = builder
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetch(Request.Builder().url(url).get().build())
        if (resp.code !in 200..299) throw HubException(httpErrorMessage(resp.code, resp.body), resp.code)
        return runCatching { JSONObject(resp.body) }.getOrNull() ?: JSONObject()
    }

    /**
     * GET /api/sessions/search?q=&limit=20&profile= → 会话全文搜索（消息内容匹配）。
     * 非 2xx 抛 HubException（httpCode 可判 401）；响应解析见 [SessionSearch.parse]。
     */
    suspend fun searchSessions(
        base: String,
        profile: String,
        query: String,
        limit: Int = SessionSearch.LIMIT,
    ): List<SessionSearchHit> {
        val url = searchSessionsUrl(base, profile, query, limit)
        val resp = fetch(Request.Builder().url(url).get().build())
        if (resp.code !in 200..299) throw HubException(httpErrorMessage(resp.code, resp.body), resp.code)
        return SessionSearch.parse(resp.body)
    }

    /**
     * GET /hub/peers/sessions?q=&limit=[&profile=]（Hub 0.1.3+ 其他电脑只读聚合）。
     * limit 未指定时无搜索 4 条 / 有搜索 20 条（[PeerApi.limitFor]）；profile 与现有请求一样附带，
     * Hub 实际按对端配置的 effectiveProfile 查询。返回归一化结果（不抛错：404 旧 Hub / 401 / 409 / ok:false 分型）。
     */
    suspend fun peerSessions(
        base: String,
        profile: String,
        query: String = "",
        limit: Int? = null,
    ): PeersResult {
        val origin = requireOrigin(base)
        val q = query.trim()
        val lim = (limit ?: PeerApi.limitFor(q)).coerceIn(1, 50)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("hub/peers/sessions")
            ?.addQueryParameter("q", q)
            ?.addQueryParameter("limit", lim.toString())
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        return try {
            val resp = fetch(Request.Builder().url(url).get().build())
            PeerApi.parsePeers(resp.code, runCatching { JSONObject(resp.body) }.getOrNull())
        } catch (e: HubException) {
            // fetch 把 IOException 包成无 httpCode 的 HubException → 传输层不可达（可重试）。
            if (e.httpCode == null) PeerApi.peersNetworkError()
            else PeersResult.Error(
                error = e.message ?: "读取其他电脑会话失败",
                errorCode = e.code.orEmpty(),
                status = "error",
                retryable = false,
                httpStatus = e.httpCode,
            )
        }
    }

    /**
     * GET /hub/peers/sessions/{peerId}/messages?sid=[&profile=] → 只读正文。
     * peerRef 优先传稳定 peerId（[PeerGroup.ref]）；旧 Hub 只认唯一名称，重名返回 409 peer_ambiguous。
     */
    suspend fun peerMessages(
        base: String,
        profile: String,
        peerRef: String,
        sid: String,
    ): PeerMessagesResult {
        val ref = peerRef.trim()
        val sessionId = sid.trim()
        if (ref.isEmpty()) {
            return PeerMessagesResult.Error("缺少对端电脑标识", "", "error", false, 0)
        }
        if (sessionId.isEmpty()) {
            return PeerMessagesResult.Error("缺少会话 ID", "", "error", false, 0)
        }
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("hub/peers/sessions")
            ?.addPathSegment(ref)
            ?.addPathSegment("messages")
            ?.addQueryParameter("sid", sessionId)
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        return try {
            val resp = fetch(Request.Builder().url(url).get().build())
            PeerApi.parseMessages(resp.code, runCatching { JSONObject(resp.body) }.getOrNull())
        } catch (e: HubException) {
            if (e.httpCode == null) PeerApi.messagesNetworkError()
            else PeerMessagesResult.Error(
                error = e.message ?: "读取会话正文失败",
                errorCode = e.code.orEmpty(),
                status = "error",
                retryable = false,
                httpStatus = e.httpCode,
            )
        }
    }

    /** GET /api/sessions/{id}/mutation-snapshot → runtime_revision / runtime_generation fence. */
    suspend fun mutationSnapshot(base: String, profile: String, sessionId: String): MutationSnapshot {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/sessions")
            ?.addPathSegment(sessionId)
            ?.addPathSegment("mutation-snapshot")
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetch(Request.Builder().url(url).get().build())
        if (resp.code !in 200..299) throw HubException(httpErrorMessage(resp.code, resp.body), resp.code)
        return parseMutationSnapshot(resp.body)
    }

    /**
     * PATCH /api/sessions/{id}: [patch] carries title and/or pinned.
     * Adds request_id, profile and the fence fields when the snapshot provided them.
     */
    suspend fun patchSession(
        base: String,
        profile: String,
        sessionId: String,
        patch: JSONObject,
        snapshot: MutationSnapshot,
        requestId: String,
    ): JSONObject {
        val origin = requireOrigin(base)
        val safeProfile = HostRepository.sanitizeProfile(profile)
        val body = JSONObject(patch.toString())
        body.put("request_id", requestId)
        snapshot.revision?.let { body.put("expected_revision", it) }
        snapshot.generation?.let { body.put("expected_generation", it) }
        body.put("profile", safeProfile)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/sessions")
            ?.addPathSegment(sessionId)
            ?.addQueryParameter("profile", safeProfile)
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val request = Request.Builder()
            .url(url)
            .patch(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val resp = fetch(request)
        if (resp.code == 409) throw conflictError(resp)
        if (resp.code !in 200..299) throw HubException(httpErrorMessage(resp.code, resp.body), resp.code)
        return runCatching { JSONObject(resp.body) }.getOrNull() ?: JSONObject()
    }

    /**
     * DELETE /api/sessions/{id}?request_id=&expected_revision=&expected_generation=&keep_pinned=false&profile=
     * A 404 is treated as idempotent success; a 409 is surfaced with httpCode=409.
     */
    suspend fun deleteSession(
        base: String,
        profile: String,
        sessionId: String,
        snapshot: MutationSnapshot,
        requestId: String,
        keepPinned: Boolean = false,
    ): JSONObject {
        val origin = requireOrigin(base)
        val builder = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/sessions")
            ?.addPathSegment(sessionId)
            ?.addQueryParameter("request_id", requestId)
        snapshot.revision?.let { builder?.addQueryParameter("expected_revision", it.toString()) }
        snapshot.generation?.let { builder?.addQueryParameter("expected_generation", it.toString()) }
        builder?.addQueryParameter("keep_pinned", if (keepPinned) "true" else "false")
        val url = builder
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetch(Request.Builder().url(url).delete().build())
        if (resp.code == 404) return JSONObject().put("ok", true).put("already_absent", true)
        if (resp.code == 409) throw conflictError(resp)
        if (resp.code !in 200..299) throw HubException(httpErrorMessage(resp.code, resp.body), resp.code)
        return runCatching { JSONObject(resp.body) }.getOrNull() ?: JSONObject().put("ok", true)
    }

    /** GET /api/model/info?profile= → {model, provider, effective_context_length, capabilities, …}. */
    suspend fun modelInfo(base: String, profile: String): ModelInfo {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/model/info")
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetch(Request.Builder().url(url).get().build())
        if (resp.code !in 200..299) throw restError(resp)
        return ModelInfoJson.parse(resp.body) ?: throw HubException("模型信息格式不正确")
    }

    /**
     * GET /api/model/options?profile= → picker payload `{providers:[{slug,name,models:[...]}]}`.
     * The gateway may spend up to ~15s building the picker catalog, so allow a longer read.
     */
    suspend fun modelOptions(base: String, profile: String): JSONObject {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/model/options")
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetchWith(modelOptionsClient, Request.Builder().url(url).get().build())
        if (resp.code !in 200..299) throw restError(resp)
        return runCatching { JSONObject(resp.body) }.getOrNull()
            ?: throw HubException("模型列表格式不正确")
    }

    /** GET /api/sessions/stats?profile= → object ({total,messages,…}) or array of stat rows. */
    suspend fun sessionStats(base: String, profile: String): SessionStats {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/sessions/stats")
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetch(Request.Builder().url(url).get().build())
        if (resp.code !in 200..299) throw restError(resp)
        return SessionStatsJson.parse(resp.body) ?: throw HubException("统计数据格式不正确")
    }

    /** GET /api/sessions/empty/count?profile= → {count:N}. */
    suspend fun emptySessionCount(base: String, profile: String): Int {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/sessions/empty/count")
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetch(Request.Builder().url(url).get().build())
        if (resp.code !in 200..299) throw restError(resp)
        return EmptySessionsJson.parseCount(resp.body) ?: throw HubException("空会话数量格式异常")
    }

    /**
     * Best-effort empty-cleanup fence. The gateway only guarantees per-session snapshots; if a
     * collection snapshot is exposed and reports exists=true with both counters, use it —
     * otherwise return null so the caller omits expected_revision/expected_generation.
     */
    suspend fun emptyMutationSnapshot(base: String, profile: String): MutationSnapshot? {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/sessions/empty/mutation-snapshot")
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: return null
        val resp = try {
            fetch(Request.Builder().url(url).get().build())
        } catch (e: HubException) {
            return null
        }
        if (resp.code !in 200..299) return null
        val o = runCatching { JSONObject(resp.body) }.getOrNull() ?: return null
        if (!o.optBoolean("exists", false)) return null
        val snap = parseMutationSnapshot(resp.body)
        return if (snap.revision != null && snap.generation != null) snap else null
    }

    /**
     * DELETE /api/sessions/empty?profile=&keep_pinned=false&request_id=&expected_revision=&expected_generation=
     * 409 with session_pinned → HubException(httpCode=409, code="session_pinned").
     */
    suspend fun clearEmptySessions(
        base: String,
        profile: String,
        requestId: String,
        snapshot: MutationSnapshot? = null,
    ): JSONObject {
        val url = emptyClearUrl(base, profile, requestId, snapshot)
        val resp = fetch(Request.Builder().url(url).delete().build())
        if (resp.code == 409) throw emptyClearConflict(resp)
        if (resp.code !in 200..299) throw restError(resp)
        return runCatching { JSONObject(resp.body) }.getOrNull() ?: JSONObject().put("ok", true)
    }

    /** GET /api/hermes/update/check?force=true — read-only; non-object/non-2xx is an error. */
    suspend fun checkUpdate(base: String, force: Boolean = true): UpdateCheckInfo {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/hermes/update/check")
            ?.addQueryParameter("force", if (force) "true" else "false")
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetchWith(updateClient, Request.Builder().url(url).get().build())
        if (resp.code !in 200..299) throw restError(resp)
        return UpdateCheckJson.parse(resp.body) ?: throw HubException("更新检查返回格式不正确")
    }

    /** GET /api/profiles → {profiles:[{name,display_name,is_default,gateway_running}]}. */
    suspend fun profiles(base: String): List<ProfileInfo> {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/profiles")
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetch(Request.Builder().url(url).get().build())
        if (resp.code !in 200..299) throw restError(resp)
        return Profiles.parse(resp.body)
    }

    /** GET /api/cron/jobs?profile= → job array (or {jobs:[...]}). */
    suspend fun cronJobs(base: String, profile: String): List<CronJob> {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/cron/jobs")
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetch(Request.Builder().url(url).get().build())
        if (resp.code !in 200..299) throw restError(resp)
        return CronJson.parseJobs(resp.body)
    }

    /** GET /api/cron/jobs/{id}/runs?limit=&profile= → run array (or {runs:[...]}). */
    suspend fun cronRuns(base: String, profile: String, jobId: String, limit: Int = 20): List<CronRun> {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/cron/jobs")
            ?.addPathSegment(jobId)
            ?.addPathSegment("runs")
            ?.addQueryParameter("limit", limit.coerceIn(1, 100).toString())
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetch(Request.Builder().url(url).get().build())
        if (resp.code !in 200..299) throw restError(resp)
        return CronJson.parseRuns(resp.body)
    }

    /** Back-compat alias for [cronRuns]. */
    suspend fun cronJobRuns(base: String, profile: String, jobId: String, limit: Int = 20): List<CronRun> =
        cronRuns(base, profile, jobId, limit)

    /** POST /api/cron/jobs?profile= with {name, schedule, prompt} (name optional). */
    suspend fun cronCreate(
        base: String,
        profile: String,
        name: String,
        schedule: String,
        prompt: String,
    ): JSONObject {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/cron/jobs")
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val request = Request.Builder()
            .url(url)
            .post(CronWrite.createBody(name, schedule, prompt).toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val resp = fetch(request)
        if (resp.code !in 200..299) throw restError(resp)
        return runCatching { JSONObject(resp.body) }.getOrNull() ?: JSONObject()
    }

    /** Back-compat alias for [cronCreate]. */
    suspend fun createCronJob(base: String, profile: String, name: String, schedule: String, prompt: String): JSONObject =
        cronCreate(base, profile, name, schedule, prompt)

    /** PUT /api/cron/jobs/{id}?profile= with {updates:{...}} (changed fields only). */
    suspend fun cronUpdate(base: String, profile: String, jobId: String, changes: JSONObject): JSONObject {
        if (changes.length() == 0) throw HubException("没有改动")
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/cron/jobs")
            ?.addPathSegment(jobId)
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val request = Request.Builder()
            .url(url)
            .put(CronWrite.updateBody(changes).toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val resp = fetch(request)
        if (resp.code !in 200..299) throw restError(resp)
        return runCatching { JSONObject(resp.body) }.getOrNull() ?: JSONObject()
    }

    /** POST /api/cron/jobs/{id}/{pause|resume|trigger|cancel}?profile=. */
    suspend fun cronAction(base: String, profile: String, jobId: String, kind: String): JSONObject {
        if (kind !in CRON_ACTIONS) throw HubException("不支持的定时任务操作")
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/cron/jobs")
            ?.addPathSegment(jobId)
            ?.addPathSegment(kind)
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val request = Request.Builder()
            .url(url)
            .post("{}".toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val resp = fetch(request)
        if (resp.code !in 200..299) throw restError(resp)
        return runCatching { JSONObject(resp.body) }.getOrNull() ?: JSONObject()
    }

    /** DELETE /api/cron/jobs/{id}?profile=. */
    suspend fun cronDelete(base: String, profile: String, jobId: String): JSONObject {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/cron/jobs")
            ?.addPathSegment(jobId)
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetch(Request.Builder().url(url).delete().build())
        if (resp.code !in 200..299) throw restError(resp)
        return runCatching { JSONObject(resp.body) }.getOrNull() ?: JSONObject().put("ok", true)
    }

    /** Back-compat alias for [cronDelete]. */
    suspend fun deleteCronJob(base: String, profile: String, jobId: String): JSONObject =
        cronDelete(base, profile, jobId)

    /** GET /api/skills?profile= → bare array of skills. */
    suspend fun skills(base: String, profile: String): List<SkillInfo> {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/skills")
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetch(Request.Builder().url(url).get().build())
        if (resp.code !in 200..299) throw restError(resp)
        return Skills.parseList(resp.body)
    }

    /** GET /api/skills/content?name=&profile= → SKILL.md text (read-only). */
    suspend fun skillContent(base: String, profile: String, name: String): String {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/skills/content")
            ?.addQueryParameter("name", name)
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetch(Request.Builder().url(url).get().build())
        if (resp.code !in 200..299) throw restError(resp)
        return Skills.parseContent(resp.body)
    }

    /** PUT /api/skills/toggle?profile= with {name, enabled}. */
    suspend fun toggleSkill(base: String, profile: String, name: String, enabled: Boolean): Boolean {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/skills/toggle")
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val body = JSONObject().put("name", name).put("enabled", enabled)
        val request = Request.Builder()
            .url(url)
            .put(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val resp = fetch(request)
        if (resp.code !in 200..299) throw restError(resp)
        val o = runCatching { JSONObject(resp.body) }.getOrNull()
        if (o != null && o.has("ok") && !o.optBoolean("ok", true)) {
            throw HubException(parseDetail(resp.body) ?: "技能开关更新失败")
        }
        return true
    }

    // ---------------------------------------------------------------- files / chat upload / git review

    /** GET /api/files?path=&profile= (path omitted = writable root). */
    suspend fun files(base: String, profile: String, path: String? = null): FileListing {
        val origin = requireOrigin(base)
        val builder = origin.toHttpUrlOrNull()?.newBuilder()?.addPathSegments("api/files")
        if (!path.isNullOrBlank()) builder?.addQueryParameter("path", path)
        val url = builder
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetch(Request.Builder().url(url).get().build())
        if (resp.code !in 200..299) throw restError(resp)
        return FilesJson.parseListing(resp.body) ?: throw HubException("文件列表格式不正确")
    }

    /** GET /api/files/read?path=&profile= → {name,path,size,mime_type,data_url}. */
    suspend fun readFile(
        base: String,
        profile: String,
        path: String,
        maxBytes: Long = PreviewPolicy.MAX_READ_RESPONSE_BYTES,
    ): FileReadResult {
        val result = fetchRead(base, profile, path, maxBytes)
        val name = result.name.ifBlank { result.path.substringAfterLast('/').substringAfterLast('\\') }
        val kind = PreviewPolicy.decide(name, result.mimeType, 0L)
        if (PreviewPolicy.limitFor(kind) > 0L) {
            PreviewPolicy.checkRead(kind, result.size, result.dataUrl, decodedSize = null)?.let {
                throw HubException(it)
            }
        }
        return result
    }

    /**
     * Whole-file read without the 512KB text gate — M17 old-Hub fallback for >500KB text.
     * Callers must enforce their own size cap (FileChunk.LEGACY_FALLBACK_MAX = 2MB); the response
     * body itself is still bounded by [PreviewPolicy.MAX_READ_RESPONSE_BYTES].
     */
    suspend fun readFileUncapped(
        base: String,
        profile: String,
        path: String,
        maxBytes: Long = PreviewPolicy.MAX_READ_RESPONSE_BYTES,
    ): FileReadResult = fetchRead(base, profile, path, maxBytes)

    private suspend fun fetchRead(base: String, profile: String, path: String, maxBytes: Long): FileReadResult {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/files/read")
            ?.addQueryParameter("path", path)
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = try {
            executeLimited(Request.Builder().url(url).get().build(), maxBytes)
        } catch (e: HubException) {
            throw e
        } catch (e: java.io.IOException) {
            throw HubException(networkErrorMessage(e))
        }
        if (resp.code !in 200..299) throw restError(resp)
        return FilesJson.parseRead(resp.body) ?: throw HubException("文件内容格式不正确")
    }

    /**
     * GET /hub/files/read-chunk?path=&offset=&limit=&profile= → {ok,offset,data_b64,next_offset,eof,
     * total_size,content_type}. Never throws for HTTP/protocol outcomes: 404/non-JSON/old Hub →
     * [ChunkFetch.Unsupported], JSON error → [ChunkFetch.Error], success → [ChunkFetch.Ok].
     * Network failures also come back as [ChunkFetch.Error] (status=null) so the caller can retry.
     */
    suspend fun readChunk(
        base: String,
        profile: String,
        path: String,
        offset: Long = 0L,
        limit: Int = FileChunk.CHUNK_SIZE,
    ): ChunkFetch {
        val url = chunkUrl(base, profile, path, offset, limit)
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .get()
            .build()
        val resp = try {
            executeLimited(request, FileChunk.MAX_CHUNK_RESPONSE_BYTES)
        } catch (e: HubException) {
            return ChunkFetch.Error(null, e.message ?: "读取失败")
        } catch (e: IOException) {
            return ChunkFetch.Error(null, networkErrorMessage(e))
        }
        return FileChunk.parse(resp.code, resp.contentType, resp.body, offset)
    }

    /** GET /api/git/review/list?path=&profile= → {files:[{path,added,removed,status,staged}],base}. */
    suspend fun gitReviewList(base: String, profile: String, path: String): GitReviewListing {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/git/review/list")
            ?.addQueryParameter("path", path)
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetch(Request.Builder().url(url).get().build())
        if (resp.code !in 200..299) throw restError(resp)
        return GitReviewJson.parseList(resp.body) ?: throw HubException("Git 列表格式不正确")
    }

    /** GET /api/git/review/diff?path=&file=&scope=unstaged&profile= → {diff}. */
    suspend fun gitReviewDiff(
        base: String,
        profile: String,
        path: String,
        file: String,
        scope: String = "unstaged",
    ): String {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/git/review/diff")
            ?.addQueryParameter("path", path)
            ?.addQueryParameter("file", file)
            ?.addQueryParameter("scope", scope)
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetch(Request.Builder().url(url).get().build())
        if (resp.code !in 200..299) throw restError(resp)
        return GitReviewJson.parseDiff(resp.body)
    }

    /**
     * POST /api/git/review/{stage|unstage} body `{path, file}` → `{ok:true}`.
     * Non-2xx or `ok !== true` throws a Chinese HubException; no stack trace surfaces.
     */
    suspend fun gitStage(base: String, profile: String, path: String, file: String) {
        gitReviewWrite(base, profile, GitWrite.STAGE, GitWrite.fileBody(path, file), file)
    }

    suspend fun gitUnstage(base: String, profile: String, path: String, file: String) {
        gitReviewWrite(base, profile, GitWrite.UNSTAGE, GitWrite.fileBody(path, file), file)
    }

    /** POST /api/git/review/commit body `{path, message, push}` → `{ok:true}`. */
    suspend fun gitCommit(base: String, profile: String, path: String, message: String, push: Boolean) {
        gitReviewWrite(base, profile, GitWrite.COMMIT, GitWrite.commitBody(path, message, push))
    }

    /** POST /api/git/review/push body `{path}` → `{ok:true}`. */
    suspend fun gitPush(base: String, profile: String, path: String) {
        gitReviewWrite(base, profile, GitWrite.PUSH, GitWrite.pathBody(path))
    }

    private suspend fun gitReviewWrite(base: String, profile: String, action: String, body: JSONObject, target: String? = null) {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/git/review")
            ?.addPathSegment(action)
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val resp = fetch(jsonPost(url, body.toString()))
        if (resp.code !in 200..299) {
            throw HubException(
                GitWrite.failureMessage(action, resp.code, resp.body, target),
                resp.code,
                GitWrite.errorCodeOf(resp.body),
            )
        }
        if (!GitWrite.isOk(resp.body)) {
            throw HubException(GitWrite.failureMessage(action, resp.code, resp.body, target), resp.code)
        }
    }

    /**
     * Attachment upload strategy (protocol-v2 §3.5):
     * - >8MB → try same-origin Hub chunked upload first; fall back to /api/chat/file-upload if chunk endpoints are missing.
     * - otherwise POST /api/chat/file-upload?profile=; 413 falls back to /hub/uploads.
     */
    suspend fun uploadChatAttachment(
        base: String,
        profile: String,
        name: String,
        mime: String?,
        bytes: ByteArray,
    ): UploadResult {
        if (UploadLimits.exceedsLimit(bytes.size.toLong())) {
            throw HubException("文件超过 16MB 上限，暂不支持上传", 413)
        }
        val safeName = UploadNaming.sanitize(name)
        val resolvedMime = UploadMime.resolve(name, mime)
        if (UploadLimits.shouldChunk(bytes.size.toLong())) {
            try {
                return hubUploadChunked(base, profile, safeName, resolvedMime, bytes)
            } catch (e: HubException) {
                if (e.httpCode != 404 && e.httpCode != 405 && e.httpCode != 501) throw e
            }
        }
        try {
            return uploadChatFile(base, profile, safeName, resolvedMime, bytes)
        } catch (e: HubException) {
            if (e.httpCode == 413) return hubUploadChunked(base, profile, safeName, resolvedMime, bytes)
            throw e
        }
    }

    private suspend fun uploadChatFile(
        base: String,
        profile: String,
        safeName: String,
        mime: String,
        bytes: ByteArray,
    ): UploadResult {
        val origin = requireOrigin(base)
        val url = origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/chat/file-upload")
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", safeName, bytes.toRequestBody(mime.toMediaTypeOrNull()))
            .build()
        val resp = fetchWith(uploadClient, Request.Builder().url(url).post(body).build())
        if (resp.code == 413) {
            val detail = parseDetail(resp.body)
            throw HubException(detail?.let { "文件太大（413）：$it" } ?: "文件太大（413）", 413)
        }
        if (resp.code !in 200..299) throw restError(resp)
        val o = runCatching { JSONObject(resp.body) }.getOrNull()
            ?: throw HubException("上传返回格式不正确")
        val path = o.optString("path", "")
        if (path.isBlank()) throw HubException("上传成功但没有返回文件路径")
        return UploadResult(path = path, stagedUpload = stagedString(o.opt("staged_upload")))
    }

    private suspend fun hubUploadChunked(
        base: String,
        profile: String,
        safeName: String,
        mime: String,
        bytes: ByteArray,
    ): UploadResult {
        val origin = requireOrigin(base)
        val createBody = JSONObject()
            .put("name", safeName)
            .put("size", bytes.size)
            .put("mime", mime)
        val createResp = fetchWith(
            uploadClient,
            Request.Builder()
                .url("$origin/hub/uploads")
                .post(createBody.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
        )
        if (createResp.code == 401) throw HubException("登录已失效，请重新登录", 401)
        if (createResp.code !in 200..299) {
            if (createResp.code == 404 || createResp.code == 405 || createResp.code == 501) {
                throw HubException(restError(createResp).message ?: "分块上传不可用", createResp.code)
            }
            throw restError(createResp)
        }
        val created = runCatching { JSONObject(createResp.body) }.getOrNull()
            ?: throw HubException("分块上传创建失败")
        val uploadId = created.optString("upload_id", "")
        if (uploadId.isBlank()) throw HubException("分块上传创建失败")
        val serverChunk = created.optLong("chunk_size", 0L).toInt()
        val serverMax = created.optLong("max_chunk", 0L).toInt()
        var chunkSize = if (serverChunk >= 64 * 1024) serverChunk else UploadLimits.CHUNK_FALLBACK_BYTES
        if (serverMax > 0) chunkSize = minOf(chunkSize, serverMax)
        chunkSize = chunkSize.coerceIn(64 * 1024, UploadLimits.CHUNK_HARD_MAX)

        var succeeded = false
        try {
            var offset = created.optLong("received", 0L).coerceIn(0L, bytes.size.toLong()).toInt()
            val total = bytes.size
            while (offset < total) {
                val end = minOf(offset + chunkSize, total)
                var progressed = false
                var lastError = ""
                var attempt = 0
                while (!progressed && attempt < 3) {
                    attempt++
                    val chunk = bytes.copyOfRange(offset, end)
                    val chunkResp = try {
                        fetchWith(
                            uploadClient,
                            Request.Builder()
                                .url("$origin/hub/uploads/${enc(uploadId)}/chunk?offset=$offset")
                                .put(chunk.toRequestBody("application/octet-stream".toMediaTypeOrNull()))
                                .build()
                        )
                    } catch (e: HubException) {
                        lastError = e.message ?: "网络错误"
                        if (attempt < 3) delay(500L * attempt)
                        continue
                    }
                    if (chunkResp.code == 401) throw HubException("登录已失效，请重新登录", 401)
                    val o = runCatching { JSONObject(chunkResp.body) }.getOrNull()
                    if (chunkResp.code in 200..299) {
                        val received = o?.optLong("received", -1L) ?: -1L
                        if (received > offset) {
                            offset = received.coerceAtMost(total.toLong()).toInt()
                            progressed = true
                        } else if (received < 0L) {
                            offset = end
                            progressed = true
                        } else {
                            lastError = "服务器未确认分块进度"
                        }
                        continue
                    }
                    if (chunkResp.code == 409) {
                        val statusResp = fetchWith(
                            uploadClient,
                            Request.Builder().url("$origin/hub/uploads/${enc(uploadId)}").get().build()
                        )
                        if (statusResp.code == 401) throw HubException("登录已失效，请重新登录", 401)
                        val sb = runCatching { JSONObject(statusResp.body) }.getOrNull()
                        val rec = sb?.optLong("received", -1L) ?: -1L
                        if (rec in 0..total) {
                            if (rec.toInt() != offset) {
                                offset = rec.toInt()
                                progressed = true
                            } else if (sb?.optBoolean("complete", false) == true && offset >= total) {
                                progressed = true
                            } else {
                                lastError = "分块位置不一致（409）"
                            }
                        } else {
                            lastError = "分块冲突（409）"
                        }
                        continue
                    }
                    lastError = restError(chunkResp).message ?: "分块上传失败"
                    if (chunkResp.code == 408 || chunkResp.code == 429 || chunkResp.code >= 500) {
                        if (attempt < 3) delay(500L * attempt)
                        continue
                    }
                    throw HubException("分块上传失败（$lastError）", chunkResp.code)
                }
                if (!progressed) throw HubException("分块上传失败：${lastError.ifBlank { "服务器未接受分块" }}")
            }

            // Hub complete requires a target path; derive <root>/hermes-uploads/<ts>-<name> like the web client.
            val rootListing = files(base, profile)
            val root = rootListing.path.trim()
            if (root.isBlank()) throw HubException("拿不到服务器可写目录")
            val sep = if (root.contains('\\')) "\\" else "/"
            val target = root.trimEnd('\\', '/') + sep + "hermes-uploads" + sep +
                System.currentTimeMillis() + "-" + safeName
            val completeBody = JSONObject()
                .put("path", target)
                .put("profile", HostRepository.sanitizeProfile(profile))
                .put("overwrite", true)
            val completeResp = fetchWith(
                uploadClient,
                Request.Builder()
                    .url("$origin/hub/uploads/${enc(uploadId)}/complete")
                    .post(completeBody.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            )
            if (completeResp.code == 401) throw HubException("登录已失效，请重新登录", 401)
            if (completeResp.code !in 200..299) throw restError(completeResp)
            val done = runCatching { JSONObject(completeResp.body) }.getOrNull()
            succeeded = true
            val finalPath = done?.optString("path", "")?.takeIf { it.isNotBlank() } ?: target
            return UploadResult(path = finalPath, stagedUpload = stagedString(done?.opt("staged_upload")))
        } finally {
            if (!succeeded) {
                runCatching {
                    fetchWith(
                        uploadClient,
                        Request.Builder().url("$origin/hub/uploads/${enc(uploadId)}").delete().build()
                    )
                }
            }
        }
    }

    private fun stagedString(value: Any?): String? = when (value) {
        null, JSONObject.NULL -> null
        is String -> value.takeIf { it.isNotBlank() }
        is JSONObject -> value.toString()
        else -> value.toString().takeIf { it.isNotBlank() }
    }

    private fun enc(value: String): String = java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun restError(resp: HttpResponse): HubException {
        val detail = parseDetail(resp.body)?.take(240)
        val base = httpErrorMessage(resp.code, resp.body, resp.retryAfter)
        val msg = if (resp.code != 401 && !detail.isNullOrBlank() && !base.contains(detail)) {
            "$base（$detail）"
        } else {
            base
        }
        return HubException(msg, resp.code)
    }

    /** Voice STT/TTS waits on model load / provider round-trip; allow up to 2 minutes. */
    private val audioClient: OkHttpClient = client.newBuilder()
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    /**
     * POST /api/audio/transcribe?profile= {data_url:"data:<mime>;base64,...", mime_type} → transcript.
     * Empty transcript ("") is a normal silence result, not an error. Client-side cap 8MB.
     */
    suspend fun transcribeAudio(base: String, profile: String, mime: String, bytes: ByteArray): String {
        if (bytes.isEmpty()) throw HubException("录音为空，请重试")
        if (AudioLimits.isTooLarge(bytes.size.toLong())) {
            throw HubException("录音超过 8MB 上限，请缩短录音后再试", 413)
        }
        val resolvedMime = AudioDataUrl.normalizeMime(mime)
        val url = audioUrl(base, "api/audio/transcribe", profile)
        val payload = JSONObject()
            .put("data_url", AudioDataUrl.build(resolvedMime, bytes))
            .put("mime_type", resolvedMime)
            .toString()
        val resp = fetchWith(audioClient, jsonPost(url, payload))
        if (resp.code !in 200..299) {
            throw HubException(AudioApi.transcribeErrorMessage(resp.code, resp.body, resp.retryAfter), resp.code)
        }
        return AudioApi.parseTranscript(resp.body) ?: throw HubException("转写返回格式不正确")
    }

    /**
     * POST /api/audio/speak?profile= {text} → the `data_url` audio to play.
     * Caller passes already-cleaned text (see [SpeechText]); length is capped defensively at 4000.
     */
    suspend fun speakText(base: String, profile: String, text: String): String {
        val clean = text.trim()
        if (clean.isEmpty()) throw HubException("没有可朗读的文字")
        val url = audioUrl(base, "api/audio/speak", profile)
        val payload = JSONObject().put("text", clean.take(SpeechText.MAX_CHARS)).toString()
        val resp = fetchWith(audioClient, jsonPost(url, payload))
        if (resp.code !in 200..299) {
            throw HubException(AudioApi.speakErrorMessage(resp.code, resp.body, resp.retryAfter), resp.code)
        }
        return AudioApi.parseDataUrl(resp.body) ?: throw HubException("朗读返回里没有音频")
    }

    private fun audioUrl(base: String, path: String, profile: String): okhttp3.HttpUrl {
        val origin = requireOrigin(base)
        return origin.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments(path)
            ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
            ?.build() ?: throw HubException("电脑地址格式不正确")
    }

    private fun jsonPost(url: okhttp3.HttpUrl, payload: String): Request = Request.Builder()
        .url(url)
        .header("Accept", "application/json")
        .header("X-Hub-Client", "1")
        .post(payload.toRequestBody(JSON_MEDIA_TYPE))
        .build()

    /** POST /api/auth/ws-ticket → one-time ticket for /api/ws (TTL 30s, single use). */
    suspend fun wsTicket(base: String): String {
        val origin = requireOrigin(base)
        val request = Request.Builder()
            .url("$origin/api/auth/ws-ticket")
            .header("Accept", "application/json")
            .header("X-Hub-Client", "1")
            .post(ByteArray(0).toRequestBody(null))
            .build()
        val resp = fetch(request)
        if (resp.code !in 200..299) {
            val msg = when (resp.code) {
                401 -> "登录已失效，请重新登录"
                403 -> "连接被拒绝（403），请检查来源或 Hub 策略"
                else -> httpErrorMessage(resp.code, resp.body)
            }
            throw HubException(msg, resp.code)
        }
        val ticket = runCatching { JSONObject(resp.body).optString("ticket", "") }.getOrDefault("")
        if (ticket.isBlank()) throw HubException("服务器没有返回连接票据")
        return ticket
    }

    /** OkHttp WebSocket sharing the cookie jar / interceptors; read timeout disabled for the socket. */
    fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
        client.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build().newWebSocket(request, listener)

    private fun conflictError(resp: HttpResponse): HubException {
        val detail = parseDetail(resp.body)
        val base = "会话状态已变化（409），请刷新后重试"
        return HubException(if (detail.isNullOrBlank()) base else "$base：$detail", resp.code)
    }

    private fun emptyClearConflict(resp: HttpResponse): HubException {
        val detail = parseDetail(resp.body)
        val pinned = EmptySessionsJson.isPinnedConflict(resp.body)
        val base = if (pinned) "有置顶的空会话，未清理（session_pinned），请取消置顶后重试" else "会话状态已变化（409），请刷新后重试"
        val msg = if (detail.isNullOrBlank() || base.contains(detail)) base else "$base：$detail"
        return HubException(msg, resp.code, if (pinned) "session_pinned" else null)
    }

    private suspend fun fetch(request: Request): HttpResponse {
        return try {
            execute(request)
        } catch (e: HubException) {
            throw e
        } catch (e: IOException) {
            throw HubException(networkErrorMessage(e))
        }
    }

    /** Like [execute] but refuses responses larger than [maxBytes] instead of buffering them. */
    private suspend fun executeLimited(request: Request, maxBytes: Long): HttpResponse = suspendCancellableCoroutine { cont ->
        val call = client.newCall(request)
        cont.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use { r ->
                        val declared = r.body?.contentLength() ?: -1L
                        if (declared > maxBytes) throw HubException("文件过大，不支持预览")
                        val text = r.body?.let { BoundedBody.read(it.source(), maxBytes) } ?: ""
                        HttpResponse(r.code, text, r.header("Retry-After"), r.header("Content-Type").orEmpty())
                    }
                } catch (e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                    return
                } catch (e: Exception) {
                    if (cont.isActive) cont.resumeWithException(e)
                    return
                }
                if (cont.isActive) cont.resume(result)
            }
        })
    }

    private suspend fun fetchWith(http: OkHttpClient, request: Request): HttpResponse {
        return try {
            execute(http, request)
        } catch (e: HubException) {
            throw e
        } catch (e: IOException) {
            throw HubException(networkErrorMessage(e))
        }
    }

    private suspend fun execute(request: Request): HttpResponse = execute(client, request)

    private suspend fun execute(http: OkHttpClient, request: Request): HttpResponse = suspendCancellableCoroutine { cont ->
        val call = http.newCall(request)
        cont.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use { r ->
                        HttpResponse(r.code, r.body?.string().orEmpty(), r.header("Retry-After"), r.header("Content-Type").orEmpty())
                    }
                } catch (e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                    return
                } catch (e: Exception) {
                    if (cont.isActive) cont.resumeWithException(e)
                    return
                }
                if (cont.isActive) cont.resume(result)
            }
        })
    }

    companion object {
        const val USER_AGENT = "AgentHub-Android/4.0.0 (Android)"
        val CRON_ACTIONS: Set<String> = CronActions.KINDS

        /** GET /api/sessions/search URL（q 走 OkHttp 编码；limit 默认固定 20，夹在 1..50）。 */
        internal fun searchSessionsUrl(
            base: String,
            profile: String,
            query: String,
            limit: Int = SessionSearch.LIMIT,
        ): String {
            val origin = requireOrigin(base)
            return origin.toHttpUrlOrNull()?.newBuilder()
                ?.addPathSegments("api/sessions/search")
                ?.addQueryParameter("q", query.trim())
                ?.addQueryParameter("limit", limit.coerceIn(1, 50).toString())
                ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
                ?.build()?.toString() ?: throw HubException("电脑地址格式不正确")
        }

        /** Builds the /hub/files/read-chunk URL (path/offset/limit/profile query params, URL-encoded). */
        internal fun chunkUrl(base: String, profile: String, path: String, offset: Long, limit: Int): String {
            val origin = requireOrigin(base)
            return origin.toHttpUrlOrNull()?.newBuilder()
                ?.addPathSegments("hub/files/read-chunk")
                ?.addQueryParameter("path", path)
                ?.addQueryParameter("offset", offset.toString())
                ?.addQueryParameter("limit", limit.toString())
                ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
                ?.build()?.toString() ?: throw HubException("电脑地址格式不正确")
        }
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val SCHEME_RE = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")

        /**
         * All REST calls carry X-Hub-Client: 1 (protocol CSRF mechanism for non-browser
         * clients), Accept: application/json, and a UA containing "Android" for device naming.
         */
        fun buildClient(cookieJar: CookieJar): OkHttpClient =
            OkHttpClient.Builder()
                .cookieJar(cookieJar)
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    val original = chain.request()
                    val builder = original.newBuilder().header("User-Agent", USER_AGENT)
                    if (original.header("X-Hub-Client") == null) builder.header("X-Hub-Client", "1")
                    if (original.header("Accept") == null) builder.header("Accept", "application/json")
                    chain.proceed(builder.build())
                }
                .build()

        /**
         * Canonical origin: adds http:// when scheme missing, lowercases scheme/host, drops
         * path/query/fragment and default port. Returns null for invalid input.
         * e.g. "192.168.1.10:9119" -> "http://192.168.1.10:9119"
         */
        fun normalizeBase(raw: String): String? {
            var s = raw.trim()
            if (s.isEmpty() || s.any { it.isWhitespace() }) return null
            if (!SCHEME_RE.containsMatchIn(s)) s = "http://$s"
            val url = s.toHttpUrlOrNull() ?: return null
            val scheme = url.scheme.lowercase()
            if (scheme != "http" && scheme != "https") return null
            val rawHost = url.host.lowercase()
            val host = when {
                rawHost.startsWith("[") -> rawHost
                rawHost.contains(":") -> "[$rawHost]"
                else -> rawHost
            }
            val defaultPort = if (scheme == "http") 80 else 443
            return if (url.port == defaultPort) "$scheme://$host" else "$scheme://$host:${url.port}"
        }

        fun requireOrigin(base: String): String =
            normalizeBase(base) ?: throw HubException("电脑地址格式不正确")

        fun httpErrorMessage(
            code: Int,
            body: String?,
            retryAfter: String? = null,
            forLogin: Boolean = false,
        ): String {
            val detail = parseDetail(body)
            return when (code) {
                401 -> if (forLogin) "用户名或密码不对" else "登录已失效，请重新登录"
                403 -> "请求被拒绝（403），请确认客户端版本" + (detail?.let { "：$it" } ?: "")
                404 -> if (forLogin) "这台电脑不支持密码登录" else "接口不存在（404）"
                429 -> {
                    val seconds = retryAfter?.trim()?.toIntOrNull()
                    if (seconds != null && seconds > 0) "尝试太频繁，请 $seconds 秒后重试"
                    else detail?.takeIf { it.isNotBlank() } ?: "尝试太频繁，请稍后再试"
                }
                502 -> "电脑上的 Hermes 服务没有运行，请先启动"
                503 -> "电脑上的 Hermes 服务暂时不可用，请稍后重试"
                else -> "请求失败（HTTP $code）"
            }
        }

        fun parseDetail(body: String?): String? {
            if (body.isNullOrBlank()) return null
            val o = runCatching { JSONObject(body) }.getOrNull() ?: return null
            val detail = o.opt("detail")
            val error = o.optString("error", "")
            return when {
                detail is String && detail.isNotBlank() -> detail
                detail != null && detail != JSONObject.NULL && detail.toString().isNotBlank() -> detail.toString()
                error.isNotBlank() -> error
                else -> null
            }
        }

        /** Machine-readable `error` field, e.g. bad_pair_code / bad_origin / rate_limited. */
        fun errorCodeOf(body: String?): String? {
            if (body.isNullOrBlank()) return null
            val o = runCatching { JSONObject(body) }.getOrNull() ?: return null
            val error = o.optString("error", "").trim()
            return error.ifEmpty { null }
        }

        const val DEFAULT_PAIR_DEVICE_NAME = "安卓设备"
        private val PAIR_CODE_RE = Regex("^\\d{6}$")

        /** Returns the trimmed 6-digit code, or null when the input is not exactly 6 ASCII digits. */
        fun normalizePairCode(raw: String): String? {
            val t = raw.trim()
            return if (PAIR_CODE_RE.matches(t)) t else null
        }

        /** Device name sent to /hub/pair: trimmed, defaults to 安卓设备, capped at 32 chars (Hub limit). */
        fun sanitizePairDeviceName(raw: String): String =
            raw.trim().ifBlank { DEFAULT_PAIR_DEVICE_NAME }.take(32)

        /** Chinese errors for POST /hub/pair (403 bad_pair_code / bad_origin / rate_limited, 429, network). */
        fun pairErrorMessage(code: Int, body: String?, retryAfter: String? = null): String {
            val error = errorCodeOf(body)
            val detail = parseDetail(body)
            return when (code) {
                401 -> "设备尚未配对或授权已失效，请重新配对"
                403 -> when (error) {
                    "bad_pair_code" -> "配对码错误或已过期，请在电脑上重新生成"
                    "bad_origin" -> "请求被电脑拒绝（来源校验失败），请确认客户端版本后重试"
                    "rate_limited" -> "配对尝试太频繁，请稍后再试"
                    else -> "请求被拒绝（403），请确认客户端版本" + (detail?.let { "：$it" } ?: "")
                }
                404 -> "这台电脑不支持配对码连接（404）"
                429 -> {
                    val seconds = retryAfter?.trim()?.toIntOrNull()
                    if (seconds != null && seconds > 0) "尝试太频繁，请 $seconds 秒后重试"
                    else detail?.takeIf { it.isNotBlank() } ?: "配对尝试太频繁，请稍后再试"
                }
                502 -> "电脑上的 Hermes 服务没有运行，请先启动"
                503 -> "电脑上的 Hermes 服务暂时不可用，请稍后重试"
                else -> "配对失败（HTTP $code）" + (detail?.let { "：$it" } ?: "")
            }
        }

        /** Chinese errors for GET /hub/devices and DELETE /hub/devices/{id}. */
        fun deviceErrorMessage(code: Int, body: String?): String {
            val error = errorCodeOf(body)
            val detail = parseDetail(body)
            return when (code) {
                401 -> "设备尚未配对或授权已失效，请重新登录"
                403 -> when (error) {
                    "bad_origin" -> "请求被电脑拒绝（来源校验失败），请确认客户端版本后重试"
                    else -> detail?.takeIf { it.isNotBlank() }?.let { "无法撤销该设备：$it" }
                        ?: "只能解除本机配对，其他设备请在电脑上管理"
                }
                404 -> "设备不存在或已被撤销（404）"
                429 -> detail?.takeIf { it.isNotBlank() } ?: "操作太频繁，请稍后再试"
                502 -> "电脑上的 Hermes 服务没有运行，请先启动"
                503 -> "电脑上的 Hermes 服务暂时不可用，请稍后重试"
                else -> "请求失败（HTTP $code）" + (detail?.let { "：$it" } ?: "")
            }
        }

        /** GET /hub/me → {paired, device:{id,name,expires}|null}; expires is epoch millis. */
        fun parseMe(body: String): MeInfo? {
            val o = runCatching { JSONObject(body) }.getOrNull() ?: return null
            val device = o.optJSONObject("device")
            return MeInfo(
                paired = o.optBoolean("paired", false),
                deviceName = device?.optString("name")?.takeIf { it.isNotBlank() },
                deviceId = device?.optString("id")?.takeIf { it.isNotBlank() },
                expiresAt = parseEpochMillis(device?.opt("expires")),
            )
        }

        /** POST /hub/pair success body → PairInfo; null when ok != true or the device id is missing. */
        fun parsePair(body: String): PairInfo? {
            val o = runCatching { JSONObject(body) }.getOrNull() ?: return null
            if (!o.optBoolean("ok", false)) return null
            val device = o.optJSONObject("device") ?: return null
            val id = device.optString("id", "").trim()
            if (id.isEmpty()) return null
            return PairInfo(deviceId = id, deviceName = device.optString("name", "").trim())
        }

        /** GET /hub/devices → rows; malformed rows are skipped, timestamps normalized to millis. */
        fun parseDevices(body: String): List<DeviceInfo> {
            val o = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
            val arr = o.optJSONArray("devices") ?: return emptyList()
            val out = ArrayList<DeviceInfo>(arr.length())
            for (i in 0 until arr.length()) {
                val d = arr.optJSONObject(i) ?: continue
                val id = d.optString("id", "").trim()
                if (id.isEmpty()) continue
                out.add(
                    DeviceInfo(
                        id = id,
                        name = d.optString("name", "").trim().ifBlank { "未命名设备" },
                        created = parseEpochMillis(d.opt("created")),
                        lastSeen = parseEpochMillis(d.opt("last_seen")),
                        expires = parseEpochMillis(d.opt("expires")),
                        self = d.optBoolean("self", false),
                    )
                )
            }
            return out
        }

        fun networkErrorMessage(e: IOException): String = when (e) {
            is SocketTimeoutException -> "连接超时，请检查电脑地址和网络"
            is UnknownHostException -> "找不到这台电脑，请检查地址是否正确"
            is ConnectException -> "无法连接电脑，请确认电脑上的 AgentHub Hub 正在运行"
            else -> "网络错误，无法连接电脑，请检查地址和网络"
        }

        fun parseMutationSnapshot(body: String): MutationSnapshot {
            val o = runCatching { JSONObject(body) }.getOrNull() ?: return MutationSnapshot()
            fun intOf(vararg keys: String): Int? {
                for (k in keys) {
                    if (!o.has(k) || o.isNull(k)) continue
                    val v = o.opt(k)
                    when (v) {
                        is Number -> return v.toInt()
                        is String -> v.trim().toIntOrNull()?.let { return it }
                    }
                }
                return null
            }
            return MutationSnapshot(
                revision = intOf("runtime_revision", "revision"),
                generation = intOf("runtime_generation", "generation"),
            )
        }

        fun newRequestId(): String =
            "r_" + java.util.UUID.randomUUID().toString().replace("-", "").take(10)

        /** Builds the DELETE /api/sessions/empty URL; fence params are only added when known. */
        internal fun emptyClearUrl(
            base: String,
            profile: String,
            requestId: String,
            snapshot: MutationSnapshot?,
        ): String {
            val origin = requireOrigin(base)
            val builder = origin.toHttpUrlOrNull()?.newBuilder()
                ?.addPathSegments("api/sessions/empty")
                ?.addQueryParameter("profile", HostRepository.sanitizeProfile(profile))
                ?.addQueryParameter("keep_pinned", "false")
                ?.addQueryParameter("request_id", requestId)
            snapshot?.revision?.let { builder?.addQueryParameter("expected_revision", it.toString()) }
            snapshot?.generation?.let { builder?.addQueryParameter("expected_generation", it.toString()) }
            return builder?.build()?.toString() ?: throw HubException("电脑地址格式不正确")
        }

        fun parseSessions(body: String): List<SessionItem> {
            val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
            val arr: JSONArray = root.optJSONArray("sessions") ?: return emptyList()
            val out = ArrayList<SessionItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "").ifBlank { o.optString("session_id", "") }
                if (id.isBlank()) continue
                val rawTitle = if (o.isNull("title")) "" else o.optString("title", "")
                val title = rawTitle.trim().ifBlank { "未命名会话" }
                val rawPreview = if (o.isNull("preview")) "" else o.optString("preview", "")
                val rawCwd = if (o.isNull("cwd")) "" else o.optString("cwd", "")
                val lastActive = parseEpochMillis(o.opt("last_active_at")).takeIf { it > 0L }
                    ?: parseEpochMillis(o.opt("started_at"))
                out.add(
                    SessionItem(
                        id = id,
                        title = title,
                        lastActiveAt = lastActive,
                        messageCount = o.optInt("message_count", 0),
                        running = o.optBoolean("running", false),
                        pinned = o.optBoolean("pinned", false),
                        preview = rawPreview.trim(),
                        cwd = rawCwd.trim(),
                        archived = o.optBoolean("archived", false),
                        profile = if (o.isNull("profile")) "" else o.optString("profile", ""),
                    )
                )
            }
            return out
        }

        fun parseEpochMillis(value: Any?): Long {
            val number = when (value) {
                is Number -> value.toDouble()
                is String -> value.trim().toDoubleOrNull()
                else -> null
            } ?: return 0L
            if (number.isNaN() || number <= 0.0) return 0L
            return if (number > 10_000_000_000.0) number.toLong() else (number * 1000.0).toLong()
        }
    }
}
