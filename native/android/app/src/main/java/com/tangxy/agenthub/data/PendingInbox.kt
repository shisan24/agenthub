package com.tangxy.agenthub.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/** One cross-session pending request (approval/clarify) shown in the Todo inbox. */
data class PendingInboxItem(
    val id: String,
    val sessionId: String,
    val sessionTitle: String = "",
    /** approval | clarify | other */
    val method: String = "other",
    /** Raw method string from the gateway (e.g. approval, clarify.request). */
    val kind: String = "",
    val summary: String = "",
    val createdAt: Long = 0L,
    /** Bounded JSON of the original request payload (kept for opening / diagnostics). */
    val paramsJson: String = "",
)

data class InboxActiveSession(val sid: String, val title: String, val status: String)

data class InboxSummary(val method: String, val summary: String)

/** Display row for the Todo tab: cross-session inbox + locally known pending cards, deduped by id. */
data class TodoEntry(
    val id: String,
    val sessionId: String,
    val sessionTitle: String,
    val hostId: String,
    val profile: String,
    val method: String,
    val kind: String,
    val summary: String,
    val createdAt: Long,
    val fromInbox: Boolean,
)

/**
 * Pure logic for the cross-session pending inbox (Web reference: store.ts:1639-1756, 4195-4310).
 *
 * Polling contract: `session.active_list` → pollable sessions (status empty or `waiting`) →
 * `session.events.since {session_id, last_seen: 2147483647}` → `open_requests[]`. No Android
 * dependencies so every rule is JVM-testable.
 */
object PendingInbox {
    const val LAST_SEEN: Long = 2147483647L
    const val POLL_INTERVAL_MS: Long = 30_000L
    const val POLL_TIMEOUT_MS: Long = 8_000L
    const val MAX_CONCURRENCY: Int = 4
    const val MAX_ITEMS: Int = 100

    const val MSG_UNAVAILABLE: String = "跨会话请求查询不可用（网关可能较旧）"
    const val MSG_BAD_ACTIVE_LIST: String = "活跃会话列表响应异常"
    const val MSG_ACTIVE_LIST_FAILED_PREFIX: String = "获取活跃会话失败："

    private const val MAX_STRING = 300
    private const val MAX_ARRAY = 20
    private const val MAX_KEYS = 40
    private const val MAX_DEPTH = 4
    private const val MAX_RAW_CHARS = 4096

    private val WS = Regex("\\s+")

    // ------------------------------------------------------------ parsing

    /** Parses `{sessions:[{id|session_key,title,status}]}`; null when the shape is invalid. */
    fun parseActiveList(res: JSONObject?): List<InboxActiveSession>? {
        if (res == null || !res.has("sessions") || res.isNull("sessions")) return null
        val arr = res.optJSONArray("sessions") ?: return null
        val out = ArrayList<InboxActiveSession>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val sid = str(o, "id", "session_key") ?: continue
            out.add(
                InboxActiveSession(
                    sid = sid,
                    title = str(o, "title") ?: "",
                    status = str(o, "status") ?: "",
                )
            )
        }
        return out
    }

    /** Only status empty or `waiting` sessions are polled; duplicate ids keep the first row. */
    fun pollableSessions(sessions: List<InboxActiveSession>): List<InboxActiveSession> {
        val seen = HashSet<String>()
        val out = ArrayList<InboxActiveSession>()
        for (s in sessions) {
            if (s.sid.isBlank() || !seen.add(s.sid)) continue
            val st = s.status.trim()
            if (st.isEmpty() || st == "waiting") out.add(s)
        }
        return out
    }

    fun titlesOf(sessions: List<InboxActiveSession>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (s in sessions) {
            if (s.sid.isBlank() || s.title.isBlank()) continue
            if (!out.containsKey(s.sid)) out[s.sid] = s.title
        }
        return out
    }

    /**
     * Returns the `open_requests` entries that carry an id, or null when the response has no
     * usable `open_requests` array (old gateway / invalid shape → caller counts it as failure).
     */
    fun parseOpenRequests(res: JSONObject?): List<JSONObject>? {
        if (res == null || !res.has("open_requests") || res.isNull("open_requests")) return null
        val arr = res.optJSONArray("open_requests") ?: return null
        val out = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val rawId = o.opt("id")
            if (rawId == null || rawId == JSONObject.NULL) continue
            out.add(o)
        }
        return out
    }

    // ------------------------------------------------------------ summarising

    fun methodOf(methodRaw: String): String {
        val m = methodRaw.trim().lowercase()
        return when {
            m == "clarify" || m.startsWith("clarify.") -> "clarify"
            m == "approval" || m.startsWith("approval.") || m == "approval.pending" -> "approval"
            else -> "other"
        }
    }

    fun clip(s: String, n: Int): String = s.replace(WS, " ").trim().take(n)

    /** Mirrors Web summarizePendingRequest: approval → description/$command, clarify → up to 2 questions. */
    fun summarize(methodRaw: String, params: JSONObject?): InboxSummary {
        val p = params ?: JSONObject()
        val method = methodOf(methodRaw)
        if (method == "clarify") {
            val texts = ArrayList<String>()
            val qs = p.optJSONArray("questions")
            if (qs != null) {
                for (i in 0 until qs.length()) {
                    val v = qs.opt(i)
                    val t = when (v) {
                        null, JSONObject.NULL -> ""
                        is String -> v
                        is JSONObject -> str(v, "question", "text", "prompt") ?: ""
                        else -> v.toString()
                    }
                    if (t.trim().isNotEmpty()) texts.add(t)
                }
            }
            val head = clip(texts.take(2).joinToString(" / "), 140)
            val more = if (texts.size > 2) " 等 ${texts.size} 个问题" else ""
            val single = clip(str(p, "question", "prompt", "description") ?: "", 140)
            val base = head.ifBlank { single }.ifBlank { "需要你回答一个问题" }
            return InboxSummary(method, base + more)
        }
        if (method == "approval") {
            val desc = clip(str(p, "description", "reason", "title") ?: "", 120)
            val cmd = clip(str(p, "command", "cmd") ?: "", 120)
            val toolName = str(p, "tool_name") ?: ""
            val tool = if (desc.isEmpty() && cmd.isEmpty() && toolName.isNotBlank()) {
                "工具：${clip(toolName, 60)}"
            } else ""
            val parts = ArrayList<String>()
            if (desc.isNotEmpty()) parts.add(desc)
            if (cmd.isNotEmpty()) parts.add("$ $cmd")
            if (tool.isNotEmpty()) parts.add(tool)
            val summary = parts.joinToString(" · ").ifBlank { "请求批准一个操作" }
            return InboxSummary(method, summary)
        }
        val desc = clip(
            str(p, "description", "command", "question", "prompt", "title", "tool_name") ?: "",
            140,
        )
        val fallback = "${methodRaw.ifBlank { "请求" }} · 需要你处理"
        return InboxSummary(method, desc.ifBlank { fallback })
    }

    // ------------------------------------------------------------ item construction

    fun itemFromOpenRequest(sid: String, title: String, r: JSONObject): PendingInboxItem? {
        val rawId = r.opt("id")
        if (rawId == null || rawId == JSONObject.NULL) return null
        val id = rawId.toString().trim()
        if (id.isEmpty()) return null
        val methodRaw = r.optString("method", "").trim()
        val p = r.optJSONObject("params") ?: JSONObject()
        val s = summarize(methodRaw, p)
        val realSid = firstNonBlank(
            r.optString("session_id", ""),
            p.optString("session_id", ""),
            sid,
        )
        val created = longOf(r, "created_at") ?: longOf(p, "created_at") ?: 0L
        return PendingInboxItem(
            id = id,
            sessionId = realSid.ifBlank { sid },
            sessionTitle = title.trim(),
            method = s.method,
            kind = methodRaw.ifBlank { s.method },
            summary = s.summary,
            createdAt = created,
            paramsJson = compactRaw(r),
        )
    }

    /** Maps a locally known PendingCard (open ChatStore / PendingCenter) to a dedupe-compatible item. */
    fun itemFromCard(sessionId: String, sessionTitle: String, card: PendingCard): PendingInboxItem? {
        val id = card.requestId?.trim()?.takeIf { it.isNotEmpty() }
            ?: card.promptId?.trim()?.takeIf { it.isNotEmpty() }
            ?: card.key.trim().takeIf { it.isNotEmpty() }
            ?: return null
        val methodRaw = card.kind.ifBlank { "approval" }
        val p = JSONObject()
        card.description?.takeIf { it.isNotBlank() }?.let { p.put("description", it) }
        card.command?.takeIf { it.isNotBlank() }?.let { p.put("command", it) }
        card.toolName?.takeIf { it.isNotBlank() }?.let { p.put("tool_name", it) }
        if (card.questions.isNotEmpty()) {
            val qa = JSONArray()
            for (q in card.questions) {
                val qo = JSONObject().put("question", q.question)
                q.qid?.let { qo.put("qid", it) }
                if (q.choices.isNotEmpty()) qo.put("choices", JSONArray(q.choices))
                qo.put("multi_select", q.multiSelect)
                qa.put(qo)
            }
            p.put("questions", qa)
        }
        val s = summarize(methodRaw, p)
        val fb = if (s.method == "clarify") {
            clip(card.questions.firstOrNull()?.question ?: "", 140)
        } else {
            val parts = ArrayList<String>()
            card.description?.takeIf { it.isNotBlank() }?.let { parts.add(clip(it, 140)) }
            card.command?.takeIf { it.isNotBlank() }?.let { parts.add("$ ${clip(it, 140)}") }
            clip(parts.joinToString(" · "), 140)
        }
        val isDefault = s.summary == "请求批准一个操作" || s.summary == "需要你回答一个问题"
        val summary = if (fb.isNotBlank() && isDefault) fb else s.summary
        val raw = JSONObject()
            .put("id", id)
            .put("method", methodRaw)
            .put("session_id", sessionId)
        if (p.length() > 0) raw.put("params", p)
        return PendingInboxItem(
            id = id,
            sessionId = sessionId,
            sessionTitle = sessionTitle.trim(),
            method = s.method,
            kind = methodRaw,
            summary = summary,
            createdAt = 0L,
            paramsJson = compactRaw(raw),
        )
    }

    // ------------------------------------------------------------ merge

    /**
     * Dedupe by id (polled first). For sessions whose `events.since` fetch succeeded, local
     * `srq-*` cards absent from the server snapshot are treated as settled and dropped; local
     * non-srq cards and cards of failed/unpolled sessions are kept.
     */
    fun merge(
        polled: List<PendingInboxItem>,
        local: List<PendingInboxItem>,
        fetchedSessionIds: Set<String>,
        titles: Map<String, String> = emptyMap(),
    ): List<PendingInboxItem> {
        val byId = LinkedHashMap<String, PendingInboxItem>()
        fun putWithTitle(item: PendingInboxItem) {
            if (item.id.isBlank()) return
            val t = item.sessionTitle.ifBlank { titles[item.sessionId].orEmpty() }
            byId[item.id] = if (t != item.sessionTitle) item.copy(sessionTitle = t) else item
        }
        for (p in polled) if (p.id.isNotBlank() && !byId.containsKey(p.id)) putWithTitle(p)
        for (l in local) {
            if (l.id.isBlank() || byId.containsKey(l.id)) continue
            if (l.sessionId in fetchedSessionIds && l.id.startsWith("srq-", ignoreCase = true)) continue
            putWithTitle(l)
        }
        return byId.values.sortedWith(compareByDescending { it.createdAt })
    }

    /** Merged Todo rows for the UI + badge: inbox first, then local cards not already present (by id). */
    fun todoEntries(
        inbox: List<PendingInboxItem>,
        inboxHostId: String,
        inboxProfile: String,
        local: List<PendingTask>,
    ): List<TodoEntry> {
        val byId = LinkedHashMap<String, TodoEntry>()
        for (it in inbox) {
            if (it.id.isBlank() || byId.containsKey(it.id)) continue
            byId[it.id] = TodoEntry(
                id = it.id,
                sessionId = it.sessionId,
                sessionTitle = it.sessionTitle,
                hostId = inboxHostId,
                profile = inboxProfile,
                method = it.method,
                kind = it.kind,
                summary = it.summary,
                createdAt = it.createdAt,
                fromInbox = true,
            )
        }
        for (t in local) {
            val item = itemFromCard(t.sessionId, t.sessionTitle, t.card) ?: continue
            if (item.id.isBlank() || byId.containsKey(item.id)) continue
            byId[item.id] = TodoEntry(
                id = item.id,
                sessionId = t.sessionId,
                sessionTitle = t.sessionTitle.ifBlank { item.sessionTitle },
                hostId = t.hostId,
                profile = t.profile,
                method = item.method,
                kind = item.kind,
                summary = item.summary,
                createdAt = item.createdAt,
                fromInbox = false,
            )
        }
        return byId.values.sortedWith(compareByDescending { it.createdAt })
    }

    // ------------------------------------------------------------ payload bounding

    /** Deep-copies [raw] with bounded strings/arrays/keys so persisted items never carry long bodies. */
    fun compactRaw(raw: JSONObject?): String {
        if (raw == null) return ""
        val bounded = boundObject(raw, 0) ?: JSONObject()
        var text = bounded.toString()
        if (text.length > MAX_RAW_CHARS) {
            val minimal = JSONObject()
            for (k in listOf(
                "id", "method", "session_id", "created_at", "prompt_id", "request_id",
                "srq_id", "srq_method", "kind",
            )) {
                if (!raw.has(k) || raw.isNull(k)) continue
                val v = raw.opt(k)
                minimal.put(k, if (v is String) v.take(120) else v)
            }
            text = minimal.toString()
            if (text.length > MAX_RAW_CHARS) text = text.take(MAX_RAW_CHARS)
        }
        return text
    }

    private fun boundObject(o: JSONObject, depth: Int): JSONObject? {
        val out = JSONObject()
        var count = 0
        val keys = o.keys()
        while (keys.hasNext() && count < MAX_KEYS) {
            val k = keys.next()
            if (!o.has(k) || o.isNull(k)) continue
            val b = boundValue(o.opt(k), depth) ?: continue
            out.put(k.take(80), b)
            count++
        }
        return out
    }

    private fun boundValue(v: Any?, depth: Int): Any? {
        if (v == null || v == JSONObject.NULL) return null
        return when (v) {
            is String -> v.take(MAX_STRING)
            is Number, is Boolean -> v
            is JSONObject -> if (depth >= MAX_DEPTH) null else boundObject(v, depth + 1)
            is JSONArray -> {
                if (depth >= MAX_DEPTH) return null
                val arr = JSONArray()
                val n = minOf(v.length(), MAX_ARRAY)
                for (i in 0 until n) {
                    val b = boundValue(v.opt(i), depth + 1) ?: continue
                    arr.put(b)
                }
                arr
            }
            else -> v.toString().take(MAX_STRING)
        }
    }

    // ------------------------------------------------------------ helpers

    private fun firstNonBlank(vararg values: String?): String {
        for (v in values) {
            val t = v?.trim()
            if (!t.isNullOrEmpty()) return t
        }
        return ""
    }

    private fun str(o: JSONObject?, vararg keys: String): String? {
        if (o == null) return null
        for (k in keys) {
            if (!o.has(k) || o.isNull(k)) continue
            val v = o.opt(k)
            val s = when (v) {
                null, JSONObject.NULL -> null
                is String -> v
                else -> v.toString()
            }
            if (!s.isNullOrBlank() && s != "null") return s.trim()
        }
        return null
    }

    private fun longOf(o: JSONObject?, vararg keys: String): Long? {
        if (o == null) return null
        for (k in keys) {
            if (!o.has(k) || o.isNull(k)) continue
            val v = o.opt(k)
            val n = when (v) {
                is Number -> v.toLong()
                is String -> v.trim().toDoubleOrNull()?.toLong()
                else -> null
            }
            if (n != null && n > 0L) return n
        }
        return null
    }
}

/**
 * Polling throttle: enforces the 30s interval for background ticks while allowing forced refreshes
 * (reconnect / foreground / manual) and never overlapping two polls.
 */
class InboxPollThrottle(
    private val minIntervalMs: Long = PendingInbox.POLL_INTERVAL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var inFlight = false
    private var lastStartAt = Long.MIN_VALUE

    @Synchronized
    fun tryStart(force: Boolean = false): Boolean {
        if (inFlight) return false
        val now = clock()
        if (!force && lastStartAt != Long.MIN_VALUE && now - lastStartAt < minIntervalMs) return false
        inFlight = true
        lastStartAt = now
        return true
    }

    @Synchronized
    fun finish() {
        inFlight = false
    }

    @Synchronized
    fun reset() {
        inFlight = false
        lastStartAt = Long.MIN_VALUE
    }

    @Synchronized
    fun isInFlight(): Boolean = inFlight
}

/**
 * Persists the last inbox list (and the notified-id set) per host+profile in the app's JSON
 * key/value prefs. Values are bounded: ≤100 items, no long payloads; every write is guarded so a
 * failing store never crashes the app.
 */
class PendingInboxStore(
    private val store: StringStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class Snapshot(val items: List<PendingInboxItem>, val savedAt: Long)

    fun load(hostId: String, profile: String): Snapshot? {
        if (hostId.isBlank()) return null
        val raw = runCatching { store.get(key(hostId, profile)) }.getOrNull() ?: return null
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val arr = obj.optJSONArray("items") ?: return null
        val items = ArrayList<PendingInboxItem>()
        val n = minOf(arr.length(), PendingInbox.MAX_ITEMS)
        for (i in 0 until n) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "").trim()
            if (id.isEmpty()) continue
            items.add(
                PendingInboxItem(
                    id = id,
                    sessionId = o.optString("session_id", ""),
                    sessionTitle = o.optString("session_title", "").take(80),
                    method = o.optString("method", "other").ifBlank { "other" },
                    kind = o.optString("kind", ""),
                    summary = o.optString("summary", "").take(160),
                    createdAt = o.optLong("created_at", 0L),
                    paramsJson = o.optString("params", "").take(4096),
                )
            )
        }
        return Snapshot(items, obj.optLong("saved_at", 0L))
    }

    /** Writes at most [PendingInbox.MAX_ITEMS] items; returns false on any failure (never throws). */
    fun save(
        hostId: String,
        profile: String,
        items: List<PendingInboxItem>,
        savedAt: Long = clock(),
    ): Boolean {
        if (hostId.isBlank()) return false
        val arr = JSONArray()
        for (it in items.take(PendingInbox.MAX_ITEMS)) {
            if (it.id.isBlank()) continue
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("session_id", it.sessionId)
                    .put("session_title", it.sessionTitle.take(80))
                    .put("method", it.method)
                    .put("kind", it.kind)
                    .put("summary", it.summary.take(160))
                    .put("created_at", it.createdAt)
                    .put("params", it.paramsJson.take(4096))
            )
        }
        val payload = JSONObject().put("saved_at", savedAt).put("items", arr).toString()
        val ok = runCatching { store.put(key(hostId, profile), payload) }.getOrDefault(false)
        if (ok) rememberIndex(hostId, profile, true)
        return ok
    }

    fun clear(hostId: String, profile: String): Boolean {
        val ok = runCatching { store.remove(key(hostId, profile)) }.getOrDefault(false)
        rememberIndex(hostId, profile, false)
        return ok
    }

    /** Removes every cached profile for [hostId]; returns how many keys were removed. */
    fun clearHost(hostId: String): Int {
        if (hostId.isBlank()) return 0
        val prefix = enc(hostId) + "|"
        var removed = 0
        val kept = JSONArray()
        for (entry in indexEntries()) {
            if (entry.startsWith(prefix)) {
                val ok = runCatching { store.remove(KEY_PREFIX + entry) }.getOrDefault(false)
                if (ok) removed++
            } else {
                kept.put(entry)
            }
        }
        runCatching { store.put(INDEX_KEY, kept.toString()) }
        return removed
    }

    private fun rememberIndex(hostId: String, profile: String, present: Boolean) {
        runCatching {
            val entry = enc(hostId) + "|" + enc(HostRepository.sanitizeProfile(profile))
            val entries = indexEntries().toMutableSet()
            val changed = if (present) entries.add(entry) else entries.remove(entry)
            if (!changed && store.get(INDEX_KEY) != null) return
            val arr = JSONArray()
            for (e in entries) arr.put(e)
            store.put(INDEX_KEY, arr.toString())
        }
    }

    private fun indexEntries(): List<String> {
        val raw = runCatching { store.get(INDEX_KEY) }.getOrNull() ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optString(i, "")
            if (v.isNotBlank()) out.add(v)
        }
        return out
    }

    private fun key(hostId: String, profile: String): String =
        KEY_PREFIX + enc(hostId) + "|" + enc(HostRepository.sanitizeProfile(profile))

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        const val KEY_PREFIX = "hermes.pending_inbox.v1|"
        const val INDEX_KEY = "hermes.pending_inbox.index.v1"
    }
}

/** Persists ids of inbox items already notified (bounded, per host+profile). */
class InboxNotifiedStore(private val store: StringStore) {
    fun load(hostId: String, profile: String): Set<String> {
        if (hostId.isBlank()) return emptySet()
        val raw = runCatching { store.get(key(hostId, profile)) }.getOrNull() ?: return emptySet()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptySet()
        val out = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val v = arr.optString(i, "")
            if (v.isNotBlank()) out.add(v)
        }
        return out
    }

    fun add(hostId: String, profile: String, ids: Collection<String>): Boolean {
        if (hostId.isBlank() || ids.isEmpty()) return true
        return runCatching {
            val cur = LinkedHashSet(load(hostId, profile))
            cur.addAll(ids.filter { it.isNotBlank() })
            while (cur.size > MAX_NOTIFIED) cur.remove(cur.first())
            val arr = JSONArray()
            for (s in cur) arr.put(s)
            val ok = store.put(key(hostId, profile), arr.toString())
            if (ok) rememberIndex(hostId, profile, true)
            ok
        }.getOrDefault(false)
    }

    fun clear(hostId: String, profile: String): Boolean {
        val ok = runCatching { store.remove(key(hostId, profile)) }.getOrDefault(false)
        rememberIndex(hostId, profile, false)
        return ok
    }

    fun clearHost(hostId: String): Int {
        if (hostId.isBlank()) return 0
        val prefix = enc(hostId) + "|"
        var removed = 0
        val kept = JSONArray()
        for (entry in indexEntries()) {
            if (entry.startsWith(prefix)) {
                val ok = runCatching { store.remove(KEY_PREFIX + entry) }.getOrDefault(false)
                if (ok) removed++
            } else {
                kept.put(entry)
            }
        }
        runCatching { store.put(INDEX_KEY, kept.toString()) }
        return removed
    }

    private fun rememberIndex(hostId: String, profile: String, present: Boolean) {
        runCatching {
            val entry = enc(hostId) + "|" + enc(HostRepository.sanitizeProfile(profile))
            val entries = indexEntries().toMutableSet()
            val changed = if (present) entries.add(entry) else entries.remove(entry)
            if (!changed && store.get(INDEX_KEY) != null) return
            val arr = JSONArray()
            for (e in entries) arr.put(e)
            store.put(INDEX_KEY, arr.toString())
        }
    }

    private fun indexEntries(): List<String> {
        val raw = runCatching { store.get(INDEX_KEY) }.getOrNull() ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optString(i, "")
            if (v.isNotBlank()) out.add(v)
        }
        return out
    }

    private fun key(hostId: String, profile: String): String =
        KEY_PREFIX + enc(hostId) + "|" + enc(HostRepository.sanitizeProfile(profile))

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        const val MAX_NOTIFIED = 500
        const val KEY_PREFIX = "hermes.pending_inbox_notified.v1|"
        const val INDEX_KEY = "hermes.pending_inbox_notified.index.v1"
    }
}

/** UI state of the cross-session inbox (per current host+profile). */
data class InboxUiState(
    val hostId: String = "",
    val profile: String = "",
    val items: List<PendingInboxItem> = emptyList(),
    val loading: Boolean = false,
    val error: String = "",
    val lastAt: Long = 0L,
    val loaded: Boolean = false,
)

/** Holds inbox state for Compose, loads the persisted cache first and keeps it in sync with writes. */
class PendingInboxCenter(private val store: PendingInboxStore) {
    private val _state = MutableStateFlow(InboxUiState())
    val state: StateFlow<InboxUiState> = _state
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision

    private fun bump() {
        _revision.value = _revision.value + 1
    }

    private fun sameScope(cur: InboxUiState, hostId: String, profile: String): Boolean =
        cur.hostId == hostId && cur.profile == profile

    /** Loads the persisted list once for a host+profile; keeps live data when already loaded. */
    @Synchronized
    fun loadCache(hostId: String, profile: String) {
        if (hostId.isBlank()) return
        val cur = _state.value
        if (cur.loaded && sameScope(cur, hostId, profile)) return
        val snap = runCatching { store.load(hostId, profile) }.getOrNull()
        _state.value = InboxUiState(
            hostId = hostId,
            profile = profile,
            items = snap?.items ?: emptyList(),
            loading = false,
            error = "",
            lastAt = snap?.savedAt ?: 0L,
            loaded = true,
        )
        bump()
    }

    @Synchronized
    fun setLoading(hostId: String, profile: String, loading: Boolean) {
        val cur = _state.value
        if (cur.loaded && !sameScope(cur, hostId, profile)) return
        if (cur.loading == loading) return
        _state.value = cur.copy(loading = loading)
    }

    /** Successful poll result: replace items, persist (best-effort) and clear the error. */
    @Synchronized
    fun publish(
        hostId: String,
        profile: String,
        items: List<PendingInboxItem>,
        error: String,
        lastAt: Long,
    ) {
        val cur = _state.value
        if (cur.loaded && !sameScope(cur, hostId, profile)) return
        runCatching { store.save(hostId, profile, items, lastAt) }
        _state.value = InboxUiState(
            hostId = hostId,
            profile = profile,
            items = items.take(PendingInbox.MAX_ITEMS),
            loading = false,
            error = error,
            lastAt = lastAt,
            loaded = true,
        )
        bump()
    }

    /** Failure result: keep the previous items, mark the error, never wipe the list. */
    @Synchronized
    fun fail(hostId: String, profile: String, error: String) {
        val cur = _state.value
        if (cur.loaded && !sameScope(cur, hostId, profile)) return
        _state.value = cur.copy(
            hostId = cur.hostId.ifBlank { hostId },
            profile = cur.profile.ifBlank { profile },
            loading = false,
            error = error,
            loaded = true,
        )
        bump()
    }

    @Synchronized
    fun clear(hostId: String, profile: String): Boolean {
        val ok = runCatching { store.clear(hostId, profile) }.getOrDefault(false)
        val cur = _state.value
        if (sameScope(cur, hostId, profile)) {
            _state.value = InboxUiState(hostId, profile, emptyList(), false, "", 0L, true)
            bump()
        }
        return ok
    }

    @Synchronized
    fun clearHost(hostId: String): Int {
        val n = runCatching { store.clearHost(hostId) }.getOrDefault(0)
        val cur = _state.value
        if (cur.hostId == hostId) {
            _state.value = InboxUiState()
            bump()
        }
        return n
    }
}
