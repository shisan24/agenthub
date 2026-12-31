package com.tangxy.agenthub.data

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Hub 0.1.3 其他电脑（peer）只读会话：响应归一化 + 展示状态 + 中文错误文案。
 * 与 Web 参考 `src/lib/hubPeers.ts`（normalizeHubPeersResponse / normalizePeerMessagesResponse）同语义：
 * - 404 且无 errorCode = 旧 Hub 不支持（不是空列表，也不是普通错误）；
 * - 409 / peer_ambiguous = 重名需选择（带候选 peers）；
 * - 401/403 = 未登录/登录过期；
 * - 200 + ok:false / errorCode 不得当成功，按 errorCode/status/retryable 透传；
 * - peerId / effectiveProfile 允许 null（Hub 对未知对端不回显入参）；
 * - 列表顶层 `status:unconfigured` + `errorCode:peers_not_configured` 的 `ok:true, peers:[]`
 *   单独归为「未配置」，不显示成「没有会话」。
 */

data class PeerCandidate(val peerId: String, val name: String = "")

data class PeerSession(
    val id: String,
    val title: String = "",
    val preview: String = "",
    val lastActiveAt: Long = 0L,
    val messageCount: Int = 0,
    val pinned: Boolean = false,
    val source: String = "",
) {
    val displayTitle: String
        get() = title.ifBlank { "未命名会话" }

    /** 同 Web sPreview：preview → summary → 「共 N 条消息」→「还没有消息」。 */
    val displayPreview: String
        get() = preview.ifBlank { if (messageCount > 0) "共 $messageCount 条消息" else "还没有消息" }
}

data class PeerSessionMeta(val id: String, val title: String, val messageCount: Int)

data class PeerMessage(
    val id: String,
    val role: String,
    val content: String,
    val timestampMillis: Long = 0L,
) {
    val isUser: Boolean get() = role == "user"
    val roleLabel: String get() = if (isUser) "你" else "Hermes"
}

data class PeerGroup(
    val name: String = "",
    val url: String = "",
    val ok: Boolean = false,
    val error: String = "",
    val sessions: List<PeerSession> = emptyList(),
    val peerId: String? = null,
    val effectiveProfile: String? = null,
    val sourceLabel: String = "",
    val status: String = "ok",
    val errorCode: String = "",
    val retryable: Boolean = false,
    val peers: List<PeerCandidate> = emptyList(),
) {
    val displayName: String
        get() = sourceLabel.ifBlank { name }.ifBlank { url }.ifBlank { "其他电脑" }

    /** 取正文的路径段：优先稳定 peerId，旧 Hub 无 peerId 时回落名称（重名会 409，由上层提示候选）。 */
    val ref: String
        get() = peerId?.trim()?.takeIf { it.isNotEmpty() } ?: name.trim()

    /** 该对端不可达/出错时的中文原因。 */
    val errorText: String
        get() = PeerApi.peerFailureText(errorCode, status, error, retryable)
}

sealed class PeersResult {
    data class Ok(
        val peers: List<PeerGroup>,
        val status: String = "ok",
        val errorCode: String = "",
    ) : PeersResult()

    data class Unsupported(val error: String, val httpStatus: Int) : PeersResult()
    data class Unauthorized(val error: String, val errorCode: String, val httpStatus: Int) : PeersResult()
    data class Ambiguous(
        val error: String,
        val errorCode: String,
        val peers: List<PeerCandidate>,
        val httpStatus: Int,
    ) : PeersResult()

    data class Error(
        val error: String,
        val errorCode: String,
        val status: String,
        val retryable: Boolean,
        val httpStatus: Int,
        val candidates: List<PeerCandidate> = emptyList(),
    ) : PeersResult()
}

sealed class PeerMessagesResult {
    data class Ok(
        val messages: List<PeerMessage>,
        val session: PeerSessionMeta?,
        val peerId: String?,
        val effectiveProfile: String?,
        val sourceLabel: String,
        val status: String,
    ) : PeerMessagesResult()

    data class Unsupported(val error: String, val httpStatus: Int) : PeerMessagesResult()
    data class Unauthorized(val error: String, val errorCode: String, val httpStatus: Int) : PeerMessagesResult()
    data class Ambiguous(
        val error: String,
        val errorCode: String,
        val peers: List<PeerCandidate>,
        val httpStatus: Int,
    ) : PeerMessagesResult()

    data class Error(
        val error: String,
        val errorCode: String,
        val status: String,
        val retryable: Boolean,
        val httpStatus: Int,
        val candidates: List<PeerCandidate> = emptyList(),
    ) : PeerMessagesResult()
}

/** 列表区的展示状态：加载 / 正常分组 / 空 / 未配置 / 旧 Hub 不支持 / 未登录 / 重名 / 出错，互不混淆。 */
sealed class PeersUi {
    data object Loading : PeersUi()
    data object Unconfigured : PeersUi()
    data object Empty : PeersUi()
    data class Groups(val groups: List<PeerGroup>) : PeersUi()
    data class Unsupported(val message: String) : PeersUi()
    data class Unauthorized(val message: String) : PeersUi()
    data class Ambiguous(val message: String, val peers: List<PeerCandidate>) : PeersUi()
    data class Failed(val message: String, val errorCode: String, val retryable: Boolean) : PeersUi()
}

object PeerApi {
    const val LIMIT_IDLE = 4
    const val LIMIT_SEARCH = 20

    /** 无搜索每对端最多 4 条；有搜索 20 条（同 Web `/hub/peers/sessions?limit=`）。 */
    fun limitFor(query: String): Int = if (query.trim().isNotEmpty()) LIMIT_SEARCH else LIMIT_IDLE

    // ------------------------------------------------------------------ text helpers

    private fun text(o: JSONObject?, key: String, max: Int = 240): String {
        if (o == null || !o.has(key) || o.isNull(key)) return ""
        val v = o.opt(key)
        return if (v is String) v.trim().take(max) else ""
    }

    private fun nullableId(o: JSONObject?, key: String): String? =
        text(o, key, 240).trim().takeIf { it.isNotEmpty() }

    private fun boolOrNull(o: JSONObject?, key: String): Boolean? {
        if (o == null || !o.has(key) || o.isNull(key)) return null
        val v = o.opt(key)
        return when (v) {
            is Boolean -> v
            is String -> when (v.trim().lowercase()) {
                "true" -> true
                "false" -> false
                else -> null
            }
            else -> null
        }
    }

    /** 旧对端没有 retryable：不可达可重试，其它未知不重试（同 Web normalizeRetryable）。 */
    fun normalizeRetryable(v: Boolean?, status: String): Boolean = v ?: (status == "unreachable")

    /** 同 Web normalizeStatus：空 → ok 时为 "ok"，否则 "error"。 */
    fun normalizeStatus(v: String?, ok: Boolean): String {
        val s = v?.trim()?.take(40).orEmpty()
        return s.ifEmpty { if (ok) "ok" else "error" }
    }

    // ------------------------------------------------------------------ candidates

    fun normalizePeerCandidateList(arr: JSONArray?): List<PeerCandidate> {
        if (arr == null) return emptyList()
        val out = ArrayList<PeerCandidate>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val peerId = nullableId(o, "peerId") ?: continue
            out.add(PeerCandidate(peerId = peerId, name = text(o, "name", 120)))
        }
        return out
    }

    // ------------------------------------------------------------------ time

    private val ISO_PATTERNS = arrayOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
        "yyyy-MM-dd'T'HH:mm:ss.SSS",
        "yyyy-MM-dd'T'HH:mm:ss",
        "yyyy-MM-dd HH:mm:ss",
    )

    /** 时间字段：epoch 秒/毫秒（数字或数字串）或 ISO 字符串；无法解析 → 0。 */
    fun parsePeerTime(v: Any?): Long {
        if (v == null || v == JSONObject.NULL) return 0L
        if (v is Number) return HubApi.parseEpochMillis(v)
        if (v !is String) return 0L
        val s = v.trim()
        if (s.isEmpty()) return 0L
        s.toDoubleOrNull()?.let { return HubApi.parseEpochMillis(it) }
        for (pattern in ISO_PATTERNS) {
            val ms = runCatching {
                val fmt = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                    isLenient = false
                }
                fmt.parse(s)?.time ?: 0L
            }.getOrDefault(0L)
            if (ms > 0L) return ms
        }
        return 0L
    }

    // ------------------------------------------------------------------ rows

    private fun parsePeerSession(o: JSONObject): PeerSession? {
        val id = text(o, "id", 120).ifBlank { text(o, "session_id", 120) }
        if (id.isBlank()) return null
        val time = listOf("last_active", "last_activity_at", "updated_at", "started_at", "created_at")
            .map { parsePeerTime(o.opt(it)) }
            .firstOrNull { it > 0L } ?: 0L
        return PeerSession(
            id = id,
            title = text(o, "title", 160).ifBlank { text(o, "display_name", 160) },
            preview = text(o, "preview", 240).ifBlank { text(o, "summary", 240) },
            lastActiveAt = time,
            messageCount = if (o.has("message_count")) o.optInt("message_count", 0) else 0,
            pinned = o.optBoolean("pinned", false),
            source = text(o, "source", 60),
        )
    }

    private fun normalizePeerGroup(o: JSONObject?): PeerGroup {
        val src = o ?: JSONObject()
        val errorCode = text(src, "errorCode", 80)
        val error = text(src, "error", 240)
        val sessionsArr = src.optJSONArray("sessions")
        val okFlag = boolOrNull(src, "ok")
        // Web: ok === true || (ok === undefined && !errorCode && !error && Array.isArray(sessions))
        val ok = when (okFlag) {
            true -> true
            false -> false
            null -> errorCode.isEmpty() && error.isEmpty() && sessionsArr != null
        }
        val sessions = ArrayList<PeerSession>()
        if (sessionsArr != null) {
            for (i in 0 until sessionsArr.length()) {
                val s = sessionsArr.optJSONObject(i) ?: continue
                parsePeerSession(s)?.let { sessions.add(it) }
            }
        }
        val name = text(src, "name", 120)
        val status = normalizeStatus(text(src, "status", 40).ifEmpty { null }, ok)
        return PeerGroup(
            name = name,
            url = text(src, "url", 512),
            ok = ok,
            error = error,
            sessions = sessions,
            peerId = nullableId(src, "peerId"),
            effectiveProfile = nullableId(src, "effectiveProfile"),
            sourceLabel = text(src, "sourceLabel", 120).ifEmpty { name },
            status = status,
            errorCode = errorCode,
            retryable = normalizeRetryable(boolOrNull(src, "retryable"), status),
            peers = normalizePeerCandidateList(src.optJSONArray("peers")),
        )
    }

    private fun parsePeerMessages(arr: JSONArray): List<PeerMessage> {
        val out = ArrayList<PeerMessage>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val role = text(o, "role", 20).lowercase()
            if (role != "user" && role != "assistant") continue
            val content = if (o.isNull("content")) "" else o.optString("content", "")
            val rawId = o.opt("id")
            val id = when (rawId) {
                null, JSONObject.NULL -> ""
                is Number -> rawId.toLong().toString()
                is String -> rawId.trim()
                else -> ""
            }
            out.add(
                PeerMessage(
                    id = id,
                    role = role,
                    content = content,
                    timestampMillis = parsePeerTime(o.opt("timestamp")),
                )
            )
        }
        return out
    }

    private fun parseSessionMeta(o: JSONObject?): PeerSessionMeta? {
        if (o == null) return null
        return PeerSessionMeta(
            id = text(o, "id", 120),
            title = text(o, "title", 160),
            messageCount = o.optInt("message_count", 0),
        )
    }

    // ------------------------------------------------------------------ responses

    private fun errTextOf(body: JSONObject?): String =
        text(body, "error", 240).ifBlank { text(body, "detail", 240) }

    private fun ambiguousError(body: JSONObject?): String =
        errTextOf(body).ifBlank { "有多台同名电脑，请选择要查看的电脑" }

    private fun isAmbiguous(httpStatus: Int, body: JSONObject?, errCode: String): Boolean =
        httpStatus == 409 || errCode == "peer_ambiguous" ||
            (body?.optJSONArray("peers") != null && boolOrNull(body, "ok") == false)

    /** 列表：GET /hub/peers/sessions 的 (httpStatus, body) → 归一化结果。 */
    fun parsePeers(httpStatus: Int, body: JSONObject?): PeersResult {
        if (httpStatus == 401 || httpStatus == 403) {
            return PeersResult.Unauthorized(
                error = errTextOf(body).ifBlank { "登录已过期，请重新登录" },
                errorCode = text(body, "errorCode", 80),
                httpStatus = httpStatus,
            )
        }
        val errCode = text(body, "errorCode", 80)
        val errText = errTextOf(body)
        if (isAmbiguous(httpStatus, body, errCode)) {
            return PeersResult.Ambiguous(
                error = ambiguousError(body),
                errorCode = "peer_ambiguous",
                peers = normalizePeerCandidateList(body?.optJSONArray("peers")),
                httpStatus = httpStatus,
            )
        }
        if (httpStatus == 404 && errCode.isEmpty()) {
            return PeersResult.Unsupported(
                error = "当前电脑的 Hub 版本较旧，不支持查看其他电脑会话",
                httpStatus = httpStatus,
            )
        }
        if (httpStatus < 200 || httpStatus >= 300) {
            val status = normalizeStatus(text(body, "status", 40).ifEmpty { null }, false)
            return PeersResult.Error(
                error = errText.ifBlank { "读取其他电脑会话失败（$httpStatus）" },
                errorCode = errCode,
                status = if (status == "ok") "error" else status,
                retryable = normalizeRetryable(boolOrNull(body, "retryable"), status),
                httpStatus = httpStatus,
            )
        }
        if (body == null) {
            return PeersResult.Error("返回格式异常", "", "error", false, httpStatus)
        }
        val peersArr = body.optJSONArray("peers")
        // 顶层失败（ok:false / errorCode 且没有 peers）不得当成空列表掩盖。
        if (boolOrNull(body, "ok") == false || (errCode.isNotEmpty() && peersArr == null)) {
            val status = normalizeStatus(text(body, "status", 40).ifEmpty { null }, false)
            return PeersResult.Error(
                error = errText.ifBlank { "读取其他电脑会话失败" },
                errorCode = errCode,
                status = if (status == "ok") "error" else status,
                retryable = normalizeRetryable(boolOrNull(body, "retryable"), status),
                httpStatus = httpStatus,
                candidates = normalizePeerCandidateList(peersArr),
            )
        }
        if (peersArr == null) {
            return PeersResult.Error("返回格式异常", "", "error", false, httpStatus)
        }
        val groups = ArrayList<PeerGroup>(peersArr.length())
        for (i in 0 until peersArr.length()) {
            val o = peersArr.optJSONObject(i) ?: continue
            groups.add(normalizePeerGroup(o))
        }
        return PeersResult.Ok(
            peers = groups,
            status = normalizeStatus(text(body, "status", 40).ifEmpty { null }, true),
            errorCode = errCode,
        )
    }

    /** 正文：GET /hub/peers/sessions/{peerId}/messages?sid= 的 (httpStatus, body) → 归一化结果。 */
    fun parseMessages(httpStatus: Int, body: JSONObject?): PeerMessagesResult {
        if (httpStatus == 401 || httpStatus == 403) {
            return PeerMessagesResult.Unauthorized(
                error = errTextOf(body).ifBlank { "登录已过期，请重新登录" },
                errorCode = text(body, "errorCode", 80),
                httpStatus = httpStatus,
            )
        }
        val errCode = text(body, "errorCode", 80)
        val errText = errTextOf(body)
        if (isAmbiguous(httpStatus, body, errCode)) {
            return PeerMessagesResult.Ambiguous(
                error = ambiguousError(body),
                errorCode = "peer_ambiguous",
                peers = normalizePeerCandidateList(body?.optJSONArray("peers")),
                httpStatus = httpStatus,
            )
        }
        if (httpStatus == 404 && errCode.isEmpty()) {
            return PeerMessagesResult.Unsupported(
                error = "当前电脑的 Hub 版本较旧，不支持读取其他电脑的会话正文，请升级 Hub",
                httpStatus = httpStatus,
            )
        }
        if (httpStatus < 200 || httpStatus >= 300) {
            val status = normalizeStatus(text(body, "status", 40).ifEmpty { null }, false)
            return PeerMessagesResult.Error(
                error = errText.ifBlank { "读取会话正文失败（$httpStatus）" },
                errorCode = errCode,
                status = if (status == "ok") "error" else status,
                retryable = normalizeRetryable(boolOrNull(body, "retryable"), status),
                httpStatus = httpStatus,
            )
        }
        if (body == null || boolOrNull(body, "ok") != true) {
            val status = normalizeStatus(text(body, "status", 40).ifEmpty { null }, false)
            return PeerMessagesResult.Error(
                error = errText.ifBlank { "读取会话正文失败" },
                errorCode = errCode,
                status = if (status == "ok") "error" else status,
                retryable = normalizeRetryable(boolOrNull(body, "retryable"), status),
                httpStatus = httpStatus,
                candidates = normalizePeerCandidateList(body?.optJSONArray("peers")),
            )
        }
        val messagesArr = body.optJSONArray("messages")
        if (messagesArr == null) {
            return PeerMessagesResult.Error(
                error = "返回格式异常",
                errorCode = errCode,
                status = normalizeStatus(text(body, "status", 40).ifEmpty { null }, true),
                retryable = false,
                httpStatus = httpStatus,
            )
        }
        return PeerMessagesResult.Ok(
            messages = parsePeerMessages(messagesArr),
            session = parseSessionMeta(body.optJSONObject("session")),
            peerId = nullableId(body, "peerId"),
            effectiveProfile = nullableId(body, "effectiveProfile"),
            sourceLabel = text(body, "sourceLabel", 120),
            status = normalizeStatus(text(body, "status", 40).ifEmpty { null }, true),
        )
    }

    // ------------------------------------------------------------------ network failures (transport)

    fun peersNetworkError(): PeersResult.Error = PeersResult.Error(
        error = "连不上电脑，未能读取其他电脑会话",
        errorCode = "",
        status = "unreachable",
        retryable = true,
        httpStatus = 0,
    )

    fun messagesNetworkError(): PeerMessagesResult.Error = PeerMessagesResult.Error(
        error = "连不上电脑，未能读取会话正文",
        errorCode = "",
        status = "unreachable",
        retryable = true,
        httpStatus = 0,
    )

    // ------------------------------------------------------------------ UI derivation

    fun peersUi(result: PeersResult?): PeersUi = when (result) {
        null -> PeersUi.Loading
        is PeersResult.Ok -> when {
            result.errorCode == "peers_not_configured" || result.status == "unconfigured" -> PeersUi.Unconfigured
            result.peers.isEmpty() -> PeersUi.Empty
            else -> PeersUi.Groups(result.peers)
        }
        is PeersResult.Unsupported -> PeersUi.Unsupported(result.error)
        is PeersResult.Unauthorized -> PeersUi.Unauthorized(result.error)
        is PeersResult.Ambiguous -> PeersUi.Ambiguous(result.error, result.peers)
        is PeersResult.Error -> PeersUi.Failed(
            message = peerFailureText(result.errorCode, result.status, result.error, result.retryable)
                .ifBlank { "读取其他电脑会话失败" },
            errorCode = result.errorCode,
            retryable = result.retryable,
        )
    }

    /** 每组可见会话：去掉本机已有的同 id 会话，再按查询状态截断（4 / 20）。 */
    fun visibleSessions(group: PeerGroup, query: String, localIds: Set<String> = emptySet()): List<PeerSession> =
        group.sessions.filter { it.id.isNotEmpty() && !localIds.contains(it.id) }.take(limitFor(query))

    /** 对端分组状态徽标文案。 */
    fun peerStatusLabel(status: String): String = when (status.trim().lowercase()) {
        "ok" -> "正常"
        "unreachable" -> "不可达"
        "auth_failed" -> "鉴权失败"
        "unsupported" -> "不支持"
        "unconfigured" -> "未配置"
        "error" -> "出错"
        else -> if (status.isBlank()) "出错" else status
    }

    /** 对端失败原因的中文文案（按 Hub errorCode → status → 原始 error 依次回落）。 */
    fun peerFailureText(errorCode: String, status: String, rawError: String, retryable: Boolean): String {
        val code = errorCode.trim()
        val mapped = when (code) {
            "peers_not_configured" -> "这台电脑的 Hub 还没有配置其他电脑（peers）"
            "peer_token_unconfigured" -> "本机 Hub 未配置共享令牌（peer token），请在电脑上补齐配置"
            "peer_config_invalid" -> "对端地址配置不合规（需 https 或内网地址）"
            "peer_not_configured" -> "Hub 未配置这台对端电脑"
            "peer_timeout" -> "对端电脑响应超时，可重试"
            "peer_unreachable" -> "连不上对端电脑，确认对端电脑与 Hub 在线后可重试"
            "peer_auth_failed" -> "对端 Hub 拒绝了共享令牌（401/403），请检查两端 peer token 是否一致"
            "peer_unsupported" -> "对端 Hub 版本较旧，不支持只读查看（请升级对端 Hub）"
            "peer_rate_limited" -> "对端限流，稍后重试"
            "peer_db_unavailable" -> "对端电脑读不到会话数据库（state.db 不可用）"
            "peer_session_not_found" -> "对端找不到这个会话（可能已被删除）"
            "peer_bad_request" -> "对端认为请求参数不正确"
            "peer_ambiguous" -> "有多台同名电脑，请选择要查看的电脑"
            else -> ""
        }
        if (mapped.isNotEmpty()) return mapped
        val st = status.trim().lowercase()
        val fallback = rawError.trim()
        // 已经是面向用户的中文文案（如传输层「连不上电脑…」）直接使用，不再包一层状态前缀。
        if (fallback.isNotEmpty() && fallback.any { it.code in 0x4E00..0x9FFF }) return fallback
        return when (st) {
            "unreachable" -> "对端不可达" + (if (fallback.isNotEmpty()) "：$fallback" else "") + if (retryable) "，可重试" else ""
            "auth_failed" -> "对端鉴权失败（共享令牌不一致）" + (if (fallback.isNotEmpty()) "：$fallback" else "")
            "unsupported" -> "对端不支持只读查看（Hub 版本较旧）"
            "unconfigured" -> "对端未配置" + (if (fallback.isNotEmpty()) "：$fallback" else "")
            else -> fallback.ifBlank { "读取其他电脑会话失败" }
        }
    }

    /** 正文读取失败的展示文案（Ambiguous 附带候选电脑）。 */
    fun messagesErrorText(result: PeerMessagesResult?): String = when (result) {
        is PeerMessagesResult.Unsupported -> result.error
        is PeerMessagesResult.Unauthorized -> result.error
        is PeerMessagesResult.Ambiguous -> {
            val names = result.peers.map { it.name.ifBlank { it.peerId } }
            if (names.isEmpty()) result.error else result.error + "（候选：" + names.joinToString("、") + "）"
        }
        is PeerMessagesResult.Error ->
            peerFailureText(result.errorCode, result.status, result.error, result.retryable)
                .ifBlank { "读取会话正文失败" }
        else -> ""
    }
}
