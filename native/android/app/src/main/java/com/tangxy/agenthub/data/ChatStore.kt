package com.tangxy.agenthub.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class ToolRun(
    val id: String,
    val name: String,
    val status: String = "running", // running | done | error
    val detail: String? = null,
    val durationS: Double? = null,
)

data class ClarifyQuestion(
    val qid: String?,
    val question: String,
    val choices: List<String> = emptyList(),
    val multiSelect: Boolean = false,
    val required: Boolean = true,
)

data class PendingCard(
    val key: String,
    val kind: String,   // approval | clarify
    val form: String,   // A (prompt_id) | FRAME (server-request id) | B (legacy request_id via approval.respond)
    val sessionId: String,
    val promptId: String? = null,
    val requestId: String? = null,
    val executionGeneration: Int? = null,
    val command: String? = null,
    val description: String? = null,
    val toolName: String? = null,
    val approvalKind: String? = null,
    val choices: List<String> = emptyList(),
    val questions: List<ClarifyQuestion> = emptyList(),
    val sending: Boolean = false,
    val sendError: String? = null,
)

data class ChatMessage(
    val id: String,
    val role: String, // user | assistant
    val text: String = "",
    val reasoning: String = "",
    val tools: List<ToolRun> = emptyList(),
    val streaming: Boolean = false,
    val status: String? = null,
    val rowId: Long? = null,
    val submissionId: String? = null,
    val error: String? = null,
    val paused: Boolean = false,
    val attachments: List<String> = emptyList(),
    val atMs: Long = 0L,
)

data class ChatState(
    val sessionId: String? = null,
    val storedSessionId: String? = null,
    val title: String? = null,
    val model: String? = null,
    val modelProvider: String? = null,
    val reasoningEffort: String? = null,
    val messages: List<ChatMessage> = emptyList(),
    val pending: List<PendingCard> = emptyList(),
    val running: Boolean = false,
    val busy: Boolean = false,
    val executionGeneration: Int = 0,
    val revision: Int = 0,
    val error: String? = null,
    val gap: Boolean = false,
    val loaded: Boolean = false,
    val lastUsage: JSONObject? = null,
    val notice: String? = null,
    val messageCount: Int? = null,
    val messagesOmitted: Boolean = false,
    val historyHasMore: Boolean = false,
    val historyCursor: String? = null,
    val historyLoading: Boolean = false,
    val historyLoadedFromRest: Boolean = false,
    val historyError: String? = null,
)

data class Submission(val submissionId: String, val params: JSONObject)

sealed interface Reply {
    data class Rpc(val method: String, val params: JSONObject) : Reply
    data class ServerResult(val frameId: String, val result: JSONObject) : Reply
}

/**
 * Pure-Kotlin chat reducer for protocol-v2 §4.4/4.5/4.6. No Android or network dependencies:
 * the screen feeds events/snapshots in and sends the produced params/replies through GatewayWs.
 */
class ChatStore(
    initialSessionId: String? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {

    var state: ChatState = ChatState(sessionId = initialSessionId)
        private set

    var onChange: ((ChatState) -> Unit)? = null
    var onResync: (() -> Unit)? = null
    var clarifyBatchAllowed: Boolean = false
    var attachmentsAllowed: Boolean = true
    var serverRequests: Set<String> = emptySet()
        private set

    private val tombstones = HashSet<String>()
    private val deltaLens = HashMap<String, Int>()
    private val segMsg = HashMap<String, String>()
    private var currentTurnId: String? = null
    private var currentMsgId: String? = null
    private var seq = 0
    private var gapSignaled = false
    private var lastAutoResyncTurn: String? = null
    private var lastAutoResyncAtMs: Long = 0L

    private fun set(next: ChatState) {
        state = next
        onChange?.invoke(next)
    }

    fun setError(message: String?) {
        set(state.copy(error = message))
    }

    // ---------------------------------------------------------------- resume

    fun applyResume(snapshot: JSONObject) {
        val sid = str(snapshot, "session_id") ?: state.sessionId ?: ""
        val stored = str(snapshot, "stored_session_id") ?: sid
        val info = snapshot.optJSONObject("info")
        val title = str(info, "title") ?: str(snapshot, "title")
        val priorMessages = state.messages
        val priorTurnId = currentTurnId
        val priorMsgId = currentMsgId
        val priorStreaming = state.running || priorMessages.any { it.streaming }
        val priorStreamingMsg = priorMessages.firstOrNull { it.id == priorMsgId }
            ?: priorMessages.lastOrNull { it.streaming && it.role == "assistant" }
        val keepStreaming = if (snapshot.has("running")) snapshot.optBoolean("running", false) else priorStreaming
        val messages = ArrayList<ChatMessage>()
        val arr = snapshot.optJSONArray("messages")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val role = if (o.optString("role", "") == "user") "user" else "assistant"
                val rowId = longOrNull(o, "row_id", "rowId")
                val subId = str(o, "submission_id", "submissionId", "client_id")
                    ?: str(o.optJSONObject("metadata"), "submission_id")
                val id = "r" + (rowId?.toString() ?: "i$i")
                messages.add(
                    ChatMessage(
                        id = id,
                        role = role,
                        text = contentOf(o),
                        reasoning = str(o, "reasoning") ?: "",
                        streaming = false,
                        status = "complete",
                        rowId = rowId,
                        submissionId = subId,
                        attachments = AttachmentCodec.namesOf(o),
                        atMs = epochMs(o, "timestamp", "created_at", "at"),
                    )
                )
            }
        }
        if (keepStreaming) {
            // Snapshot may omit the in-flight assistant row; keep the local partial text.
            if (messages.none { it.role == "assistant" } && priorStreamingMsg != null && priorStreamingMsg.text.isNotEmpty()) {
                messages.add(priorStreamingMsg.copy(streaming = true, status = "streaming"))
            }
            val oldById = priorMessages.associateBy { it.id }
            val newAssistants = messages.filter { it.role == "assistant" }
            val turnPrefix = "${priorTurnId ?: ""}|"
            val priorKey = segMsg.entries.firstOrNull { it.value == priorMsgId }?.key
                ?: segMsg.keys.filter { it.startsWith(turnPrefix) }.maxByOrNull { keySegment(it) }
            val rebound = HashMap<String, String>()
            for ((key, oldId) in segMsg) {
                val old = oldById[oldId]
                val matched = old?.rowId?.let { rid -> newAssistants.firstOrNull { it.rowId == rid } }
                    ?: if (oldId == priorMsgId || old?.streaming == true) newAssistants.lastOrNull()
                    else newAssistants.lastOrNull { it.text == old?.text } ?: newAssistants.lastOrNull()
                if (matched != null) rebound[key] = matched.id
            }
            segMsg.clear()
            segMsg.putAll(rebound)
            for (key in deltaLens.keys.toList()) if (key !in segMsg) deltaLens.remove(key)
            currentTurnId = priorTurnId
            val activeKey = priorKey?.takeIf { it in segMsg }
                ?: segMsg.keys.filter { it.startsWith(turnPrefix) }.maxByOrNull { keySegment(it) }
                ?: "$turnPrefix" + "0"
            currentMsgId = segMsg[activeKey] ?: newAssistants.lastOrNull()?.id
            // Backfill the active segment cursor from the snapshot (or local) text length so the
            // next delta (offset == already applied UTF-16 units) continues instead of gap-resyncing.
            val textLen = messages.lastOrNull { it.role == "assistant" }?.text?.length
                ?: priorStreamingMsg?.text?.length
                ?: 0
            deltaLens[activeKey] = maxOf(deltaLens[activeKey] ?: 0, textLen)
        } else {
            deltaLens.clear()
            segMsg.clear()
            currentTurnId = null
            currentMsgId = null
        }
        // Keep local in-flight / failed / unknown / queued user bubbles that the snapshot does
        // not know about yet, so retry stays visible and operable after a resync.
        val snapshotSubs = messages.mapNotNull { it.submissionId }.toSet()
        val snapshotRows = messages.mapNotNull { it.rowId }.toSet()
        for (pm in priorMessages) {
            val ephemeral = pm.status in EPHEMERAL_STATUSES || (pm.streaming && pm.role == "user")
            if (!ephemeral) continue
            if (pm.submissionId != null && pm.submissionId in snapshotSubs) continue
            if (pm.rowId != null && pm.rowId in snapshotRows) continue
            if (messages.any { it.id == pm.id }) continue
            messages.add(pm)
        }
        gapSignaled = false

        val cards = ArrayList<PendingCard>()
        snapshot.optJSONArray("prompts")?.let { a ->
            for (i in 0 until a.length()) {
                val p = a.optJSONObject(i) ?: continue
                parseCard(str(p, "kind") ?: "approval", p, frameId = null, sid).let { if (it != null && it.key !in tombstones) cards.add(it) }
            }
        }
        snapshot.optJSONArray("open_requests")?.let { a ->
            for (i in 0 until a.length()) {
                val p = a.optJSONObject(i) ?: continue
                val method = str(p, "method") ?: continue
                if (method != "approval" && method != "clarify") continue
                val id = str(p, "id", "request_id") ?: continue
                val params = p.optJSONObject("params") ?: p
                parseCard(method, params, frameId = id, sid).let { if (it != null && it.key !in tombstones) cards.add(it) }
            }
        }
        snapshot.optJSONObject("pending_approval")?.let { p ->
            parseCard("approval", p, frameId = null, sid).let { if (it != null && it.key !in tombstones) cards.add(it) }
        }

        set(
            state.copy(
                sessionId = sid.ifBlank { state.sessionId },
                storedSessionId = stored.ifBlank { sid },
                title = title ?: state.title,
                model = str(info, "model") ?: state.model,
                modelProvider = str(info, "provider") ?: state.modelProvider,
                reasoningEffort = str(info, "reasoning_effort") ?: state.reasoningEffort,
                messages = messages,
                pending = cards,
                running = snapshot.optBoolean("running", keepStreaming),
                busy = false,
                executionGeneration = intOrNull(snapshot, "execution_generation") ?: state.executionGeneration,
                revision = intOrNull(snapshot, "revision") ?: state.revision,
                error = null,
                gap = false,
                loaded = true,
                messageCount = intOrNull(snapshot, "message_count") ?: state.messageCount,
                messagesOmitted = snapshot.optBoolean("messages_omitted", false),
                historyHasMore = false,
                historyCursor = null,
                historyLoading = false,
                historyLoadedFromRest = false,
                historyError = null,
            )
        )
    }

    private fun keySegment(key: String): Int = key.substringAfterLast('|').toIntOrNull() ?: 0

    // ---------------------------------------------------------------- REST history fallback

    fun historyStarted() {
        set(state.copy(historyLoading = true, historyError = null))
    }

    fun historyFailed(message: String) {
        set(state.copy(historyLoading = false, historyError = message.ifBlank { "加载历史消息失败" }))
    }

    /**
     * Merges a GET /api/sessions/{id}/messages page into the transcript.
     * - `prepend=false`: initial fill after session.resume (REST rows replace snapshot duplicates).
     * - `prepend=true`: older page from `before_cursor` (current/newer rows keep their place).
     * Dedup is by row_id, then submission_id/id/timestamp; streaming and failed/unknown/queued
     * local bubbles are never dropped and never interrupt the active stream state.
     */
    fun applyRestHistory(page: JSONObject, prepend: Boolean = false) {
        val incoming = parseRestMessages(page)
        val merged = if (prepend) mergePrepend(state.messages, incoming) else mergeInitial(state.messages, incoming)
        val pag = page.optJSONObject("pagination")
        val hasMore = pag?.optBoolean("has_more", false) ?: false
        val cursor = str(pag, "next_cursor")
        set(
            state.copy(
                messages = merged,
                historyLoading = false,
                historyError = null,
                historyLoadedFromRest = merged.any { it.rowId != null },
                historyHasMore = hasMore && !cursor.isNullOrBlank(),
                historyCursor = cursor,
                loaded = true,
                messageCount = maxOf(state.messageCount ?: 0, merged.count { it.rowId != null }),
            )
        )
    }

    private fun mergeInitial(current: List<ChatMessage>, incoming: List<ChatMessage>): List<ChatMessage> {
        if (incoming.isEmpty()) return current
        if (current.isEmpty()) return sortForDisplay(incoming)
        val out = ArrayList<ChatMessage>()
        val seenRows = HashSet<Long>()
        val seenSubs = HashSet<String>()
        val seenIds = HashSet<String>()
        val seenKeys = HashSet<String>()
        fun add(m: ChatMessage): Boolean {
            val rid = m.rowId
            if (rid != null && !seenRows.add(rid)) return false
            val sid = m.submissionId
            if (!sid.isNullOrBlank() && !seenSubs.add(sid)) return false
            if (!seenIds.add(m.id)) return false
            val key = fallbackKey(m)
            if (key != null && !seenKeys.add(key)) return false
            out.add(m)
            return true
        }
        for (m in incoming) add(m)
        for (m in current) add(m)
        return sortForDisplay(out)
    }

    private fun mergePrepend(current: List<ChatMessage>, incoming: List<ChatMessage>): List<ChatMessage> {
        if (incoming.isEmpty()) return current
        val seenRows = current.mapNotNull { it.rowId }.toHashSet()
        val seenSubs = current.mapNotNull { it.submissionId?.takeIf { s -> s.isNotBlank() } }.toHashSet()
        val seenIds = current.map { it.id }.toHashSet()
        val seenKeys = current.mapNotNull { fallbackKey(it) }.toHashSet()
        val older = ArrayList<ChatMessage>()
        for (m in incoming) {
            val rid = m.rowId
            if (rid != null && rid in seenRows) continue
            val sid = m.submissionId
            if (!sid.isNullOrBlank() && sid in seenSubs) continue
            if (m.id in seenIds) continue
            val key = fallbackKey(m)
            if (key != null && key in seenKeys) continue
            if (rid != null) seenRows.add(rid)
            if (!sid.isNullOrBlank()) seenSubs.add(sid)
            seenIds.add(m.id)
            if (key != null) seenKeys.add(key)
            older.add(m)
        }
        if (older.isEmpty()) return current
        return sortForDisplay(older + current)
    }

    private fun sortForDisplay(list: List<ChatMessage>): List<ChatMessage> {
        val (rows, rest) = list.partition {
            it.rowId != null && !it.streaming && it.status !in EPHEMERAL_STATUSES
        }
        val (ephemeral, plain) = rest.partition { it.streaming || it.status in EPHEMERAL_STATUSES }
        val ordered = when {
            rows.isNotEmpty() -> rows.sortedBy { it.rowId!! } +
                plain.sortedBy { it.atMs.takeIf { t -> t > 0 } ?: Long.MAX_VALUE }
            plain.any { it.atMs > 0 } -> plain.sortedBy { it.atMs.takeIf { t -> t > 0 } ?: Long.MAX_VALUE }
            else -> plain
        }
        return ordered + ephemeral
    }

    private fun fallbackKey(m: ChatMessage): String? =
        if (m.atMs > 0) "${m.role}|${m.text}|${m.atMs}" else null

    private fun parseRestMessages(page: JSONObject): List<ChatMessage> {
        val arr = page.optJSONArray("messages") ?: page.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<ChatMessage>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val role = str(o, "role", "kind") ?: continue
            if (role != "user" && role != "assistant") continue
            val text = contentOf(o)
            val reasoning = str(o, "reasoning", "reasoning_content") ?: ""
            if (text.isBlank() && reasoning.isBlank()) continue
            val rowId = longOrNull(o, "row_id", "rowId", "id")
            val subId = str(o, "submission_id", "submissionId", "client_id")
                ?: str(o.optJSONObject("metadata"), "submission_id")
            val at = epochMs(o, "timestamp", "created_at", "at")
            val id = rowId?.let { "r$it" } ?: "h${i}_${role}_${at}_${text.length}"
            out.add(
                ChatMessage(
                    id = id,
                    role = role,
                    text = text,
                    reasoning = reasoning,
                    streaming = false,
                    status = "complete",
                    rowId = rowId,
                    submissionId = subId,
                    attachments = AttachmentCodec.namesOf(o),
                    atMs = at,
                )
            )
        }
        return out
    }

    private fun epochMs(o: JSONObject, vararg keys: String): Long {
        for (k in keys) {
            if (!o.has(k) || o.isNull(k)) continue
            val n = when (val v = o.opt(k)) {
                is Number -> v.toDouble()
                is String -> v.trim().toDoubleOrNull()
                else -> null
            } ?: continue
            if (n.isNaN() || n <= 0.0) continue
            return if (n > 10_000_000_000.0) n.toLong() else (n * 1000.0).toLong()
        }
        return 0L
    }

    private fun requestAutoResync(turnId: String): Boolean {
        val now = clockMs()
        if (turnId == lastAutoResyncTurn && now - lastAutoResyncAtMs < AUTO_RESYNC_MIN_INTERVAL_MS) return false
        lastAutoResyncTurn = turnId
        lastAutoResyncAtMs = now
        onResync?.invoke()
        return true
    }

    // ---------------------------------------------------------------- events

    fun applyEvent(type: String, payload: JSONObject, eventSessionId: String? = null) {
        if (type == "skin.changed") return
        if (type == "gateway.ready") return
        val sid = state.sessionId
        val stored = state.storedSessionId
        if (eventSessionId != null && sid != null && eventSessionId != sid && (stored == null || eventSessionId != stored)) return
        when (type) {
            "message.start" -> onMessageStart(payload)
            "message.delta" -> onMessageDelta(payload)
            "message.interim" -> onMessageInterim(payload)
            "message.complete" -> onMessageComplete(payload)
            "reasoning.delta", "thinking.delta" -> onReasoningDelta(payload)
            "tool.start" -> onToolStart(payload)
            "tool.progress" -> onToolProgress(payload)
            "tool.complete" -> onToolComplete(payload)
            "tool.failed" -> onToolFailed(payload)
            "error", "turn.error" -> onErrorEvent(payload)
            "session.title" -> onSessionTitle(payload)
            "session.usage" -> set(state.copy(lastUsage = payload.optJSONObject("usage") ?: payload))
            "notice" -> str(payload, "message")?.let { set(state.copy(notice = it)) }
            "session.reclaimed" -> requestAutoResync(currentTurnId ?: "")
            "approval.request" -> parseCard("approval", payload, frameId = null)?.let { addCard(it) }
            "clarify.request" -> parseCard("clarify", payload, frameId = null)?.let { addCard(it) }
            "approval.pending" -> onApprovalPending(payload)
            "approval.settled", "clarify.settled" -> {
                val ids = ArrayList<String>()
                str(payload, "prompt_id", "request_id")?.let { ids.add(it) }
                ids.addAll(strList(payload.optJSONArray("request_ids")))
                settle(ids)
            }
            "approval.cancelled", "approval.resolved", "approval.timeout" -> {
                val ids = ArrayList<String>()
                str(payload, "request_id", "prompt_id", "id")?.let { ids.add(it) }
                ids.addAll(strList(payload.optJSONArray("request_ids")))
                settle(ids)
            }
            "request.cancel" -> str(payload, "id")?.let { settle(listOf(it)) }
            else -> Unit // unknown events are silently ignored
        }
    }

    private fun onMessageStart(payload: JSONObject) {
        val turnId = str(payload, "turn_id")
        if (turnId != null) {
            currentTurnId = turnId
            val cleared = state.messages.map { if (it.streaming) it.copy(streaming = false) else it }
            if (cleared != state.messages) set(state.copy(messages = cleared))
        }
        currentMsgId = null
        gapSignaled = false
        val id = createAssistant(turnId)
        str(payload, "text", "display_text")?.let { initial -> updateMessage(id) { it.copy(text = initial) } }
    }

    private fun onMessageDelta(payload: JSONObject) {
        if (!payload.has("text") || payload.isNull("text")) return // segment boundary, not content
        val chunk = payload.optString("text", "")
        val turnId = str(payload, "turn_id") ?: currentTurnId ?: ""
        val segment = intOrNull(payload, "segment") ?: 0
        val key = "$turnId|$segment"
        val applied = deltaLens[key] ?: 0
        val offset = intOrNull(payload, "offset")
        if (offset != null && offset < applied) return // duplicate / retransmit
        if (offset != null && offset > applied) {
            set(state.copy(gap = true))
            if (!gapSignaled) gapSignaled = requestAutoResync(turnId)
            return
        }
        if (turnId.isNotBlank() && currentTurnId == null) currentTurnId = turnId
        val msgId = segMsg[key] ?: run {
            val reuse = if (segment == 0 && currentMsgId != null && segMsg.values.none { it == currentMsgId }) currentMsgId else null
            val created = reuse ?: createAssistant(turnId.ifBlank { null })
            segMsg[key] = created
            created
        }
        if (chunk.isEmpty()) {
            deltaLens[key] = applied
            updateMessage(msgId) { it.copy(streaming = true) }
        } else {
            updateMessage(msgId) { it.copy(text = it.text + chunk, streaming = true) }
            deltaLens[key] = applied + chunk.length
        }
    }

    private fun onMessageInterim(payload: JSONObject) {
        val text = str(payload, "text") ?: return
        val already = payload.optBoolean("already_streamed", false)
        val turnId = str(payload, "turn_id") ?: currentTurnId ?: ""
        val segment = intOrNull(payload, "segment") ?: 0
        val key = "$turnId|$segment"
        val msgId = ensureAssistant()
        segMsg[key] = msgId
        if (already) {
            updateMessage(msgId) { it.copy(text = text, streaming = true) }
            deltaLens[key] = text.length
        } else {
            updateMessage(msgId) { it.copy(text = it.text + text, streaming = true) }
            deltaLens[key] = (deltaLens[key] ?: 0) + text.length
        }
    }

    private fun onMessageComplete(payload: JSONObject) {
        val msgId = ensureAssistant()
        val text = if (payload.has("text") && !payload.isNull("text")) payload.optString("text", "") else null
        val status = str(payload, "status") ?: "complete"
        val paused = payload.optBoolean("paused", false)
        val err = str(payload, "error", "failure_reason")
        val persisted = payload.optJSONObject("persisted_turn")
        val finalRow = longOrNull(persisted, "final_assistant_row_id")
        val userRow = longOrNull(persisted, "user_row_id")
        updateMessage(msgId) { m ->
            m.copy(
                text = text ?: m.text,
                streaming = paused,
                status = if (paused) "paused" else status,
                error = if (status == "error") err ?: m.error ?: "回复失败" else err ?: m.error,
                paused = paused,
                rowId = finalRow ?: m.rowId,
            )
        }
        var msgs = state.messages
        if (userRow != null) {
            val idx = msgs.indexOfLast { it.role == "user" && it.rowId == null }
            if (idx >= 0) msgs = msgs.mapIndexed { i, m -> if (i == idx) m.copy(rowId = userRow) else m }
        }
        if (!paused) msgs = msgs.map { if (it.streaming && it.id != msgId) it.copy(streaming = false) else it }
        val usage = payload.optJSONObject("usage")
        set(
            state.copy(
                messages = msgs,
                running = paused,
                busy = paused,
                lastUsage = usage ?: state.lastUsage,
            )
        )
        if (!paused) {
            currentTurnId = null
            currentMsgId = null
        }
    }

    private fun onReasoningDelta(payload: JSONObject) {
        val chunk = str(payload, "text") ?: return
        val msgId = ensureAssistant()
        updateMessage(msgId) { it.copy(reasoning = it.reasoning + chunk, streaming = true) }
    }

    private fun onToolStart(payload: JSONObject) {
        val id = str(payload, "tool_id") ?: "tool_${++seq}"
        val name = str(payload, "name") ?: "工具"
        val argsText = str(payload, "args_text", "preview") ?: payload.optJSONObject("args")?.toString()
        val msgId = ensureAssistant()
        updateMessage(msgId) { m ->
            val run = ToolRun(id = id, name = name, status = "running", detail = argsText?.take(120))
            val idx = m.tools.indexOfFirst { it.id == id }
            val tools = if (idx >= 0) m.tools.toMutableList().also { it[idx] = run } else m.tools + run
            m.copy(tools = tools)
        }
    }

    private fun onToolProgress(payload: JSONObject) {
        val id = str(payload, "tool_id") ?: return
        val detail = str(payload, "text", "message", "progress") ?: str(payload, "name")
        updateTool(id) { it.copy(status = "running", detail = detail ?: it.detail) }
    }

    private fun onToolComplete(payload: JSONObject) {
        val id = str(payload, "tool_id") ?: return
        val isErr = payload.optBoolean("is_error", false) ||
            payload.optBoolean("error", false) ||
            str(payload, "error") != null
        val detail = str(payload, "summary", "result_text", "result")?.take(160)
        val duration = payload.optDouble("duration_s", -1.0).takeIf { it >= 0.0 }
        updateTool(id) {
            it.copy(
                name = str(payload, "name") ?: it.name,
                status = if (isErr) "error" else "done",
                detail = detail ?: it.detail,
                durationS = duration ?: it.durationS,
            )
        }
    }

    private fun onToolFailed(payload: JSONObject) {
        val id = str(payload, "tool_id") ?: return
        val detail = str(payload, "error", "message") ?: "工具执行失败"
        updateTool(id) { it.copy(status = "error", detail = detail.take(160)) }
    }

    private fun onErrorEvent(payload: JSONObject) {
        val msg = str(payload, "message", "error") ?: "发生错误"
        set(
            state.copy(
                error = msg,
                running = false,
                busy = false,
                messages = state.messages.map { if (it.streaming) it.copy(streaming = false) else it },
            )
        )
        currentTurnId = null
        currentMsgId = null
    }

    private fun onSessionTitle(payload: JSONObject) {
        val title = str(payload, "title") ?: return
        val sid = str(payload, "session_id")
        if (sid == null || state.sessionId == null || sid == state.sessionId || sid == state.storedSessionId) {
            set(state.copy(title = title))
        }
    }

    private fun onApprovalPending(payload: JSONObject) {
        val arr = payload.optJSONArray("approvals") ?: payload.optJSONArray("pending") ?: return
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            parseCard(str(o, "kind") ?: "approval", o, frameId = null)?.let { addCard(it) }
        }
    }

    // ---------------------------------------------------------------- server requests (form B frame)

    /** Returns true when a frame was accepted as an approval/clarify card. */
    fun applyServerRequest(frameId: String, method: String, params: JSONObject): Boolean {
        if (method != "approval" && method != "clarify") return false
        val card = parseCard(method, params, frameId = frameId) ?: return false
        addCard(card)
        return true
    }

    // ---------------------------------------------------------------- cards / replies

    private fun parseCard(kindHint: String, p: JSONObject, frameId: String?, fallbackSession: String? = null): PendingCard? =
        PendingCards.parse(kindHint, p, frameId, fallbackSession ?: state.sessionId, state.executionGeneration)

    private fun addCard(card: PendingCard) {
        if (card.key in tombstones) return
        if (state.pending.any { it.key == card.key }) return
        val sid = state.sessionId
        if (card.sessionId.isNotBlank() && sid != null && card.sessionId != sid && card.sessionId != state.storedSessionId) {
            // keep cards only for the open session
            return
        }
        set(state.copy(pending = state.pending + card))
    }

    private fun settle(ids: List<String>) {
        if (ids.isEmpty()) return
        tombstones.addAll(ids)
        val remaining = state.pending.filterNot {
            it.key in ids || (it.promptId != null && it.promptId in ids) || (it.requestId != null && it.requestId in ids)
        }
        if (remaining.size != state.pending.size) set(state.copy(pending = remaining))
    }

    private fun markSending(key: String) {
        set(state.copy(pending = state.pending.map { if (it.key == key) it.copy(sending = true, sendError = null) else it }))
    }

    /** Marks the card sending and returns the RPC params / server-request reply to send. Null when unknown or in flight. */
    fun approvalReply(key: String, choice: String): List<Reply>? {
        val card = state.pending.firstOrNull { it.key == key } ?: return null
        if (card.sending) return null
        markSending(key)
        val sid = card.sessionId.ifBlank { state.sessionId ?: "" }
        return when (card.form) {
            "A" -> listOf(
                Reply.Rpc(
                    "approval.respond",
                    JSONObject()
                        .put("session_id", sid)
                        .put("execution_generation", card.executionGeneration ?: state.executionGeneration)
                        .put("prompt_id", card.promptId)
                        .put("choice", choice)
                )
            )
            "FRAME" -> listOf(Reply.ServerResult(card.requestId ?: card.key, JSONObject().put("choice", choice)))
            else -> listOf(
                Reply.Rpc(
                    "approval.respond",
                    JSONObject()
                        .put("session_id", sid)
                        .put("request_id", card.requestId ?: card.key)
                        .put("choice", choice)
                        .put("all", false)
                )
            )
        }
    }

    /** answers keyed by question qid, or "" for single-question form A cards. */
    fun clarifyReply(key: String, answers: Map<String, String>): List<Reply>? {
        val selections = HashMap<String, List<String>>()
        for ((k, v) in answers) selections[k] = if (v.isBlank()) emptyList() else listOf(v)
        return clarifyReplySelections(key, selections)
    }

    /**
     * Clarify with multi-select support: values are the selected choices (or one free-text answer).
     * Required questions (protocol default; opt out with required=false / optional / allow_skip)
     * must be non-empty — an empty required answer returns null and leaves the card untouched.
     * Optional questions may be left empty (submitted as "" for clarify.respond, null for frame /
     * legacy results). Form A joins multi values with ", " (clarify.respond takes one string);
     * frame / legacy results send a JSON array when the question is multi_select.
     */
    fun clarifyReplySelections(key: String, answers: Map<String, List<String>>): List<Reply>? {
        val card = state.pending.firstOrNull { it.key == key } ?: return null
        if (card.sending) return null
        val sid = card.sessionId.ifBlank { state.sessionId ?: "" }
        val qs = card.questions.ifEmpty { listOf(ClarifyQuestion(null, "", card.choices)) }
        fun valuesOf(q: ClarifyQuestion): List<String> {
            val raw = answers[q.qid ?: ""] ?: emptyList()
            return raw.map { it.trim() }.filter { it.isNotEmpty() }
        }
        // Validate before marking the card as sending so the user can fix missing required answers.
        for (q in qs) {
            if (q.required && valuesOf(q).isEmpty()) return null
        }
        markSending(key)
        fun fmt(values: List<String>): String = values.joinToString(", ")
        fun answerValue(q: ClarifyQuestion): Any {
            val vals = valuesOf(q)
            return when {
                vals.isEmpty() -> JSONObject.NULL
                q.multiSelect -> JSONArray(vals)
                else -> fmt(vals)
            }
        }
        val answerMap = JSONObject()
        for (q in qs) answerMap.put(q.qid ?: "q0", answerValue(q))
        return when (card.form) {
            "A" -> qs.map { q ->
                val p = JSONObject()
                    .put("session_id", sid)
                    .put("execution_generation", card.executionGeneration ?: state.executionGeneration)
                    .put("prompt_id", card.promptId)
                    .put("answer", fmt(valuesOf(q)))
                if (q.qid != null) p.put("qid", q.qid)
                Reply.Rpc("clarify.respond", p)
            }
            "FRAME" -> listOf(
                Reply.ServerResult(
                    card.requestId ?: card.key,
                    JSONObject().put("answers", answerMap).put("outcome", "submitted")
                )
            )
            else -> listOf(
                Reply.Rpc(
                    "clarify.respond",
                    JSONObject().put("session_id", sid).put("request_id", card.requestId ?: card.key).put("answers", answerMap)
                )
            )
        }
    }

    fun replySucceeded(key: String) {
        val remaining = state.pending.filterNot { it.key == key }
        if (remaining.size != state.pending.size) set(state.copy(pending = remaining))
    }

    fun replyFailed(key: String, message: String) {
        set(
            state.copy(
                pending = state.pending.map {
                    if (it.key == key) it.copy(sending = false, sendError = message.ifBlank { "提交失败" }) else it
                }
            )
        )
    }

    // ---------------------------------------------------------------- submit / interrupt

    fun updateCapabilities(
        canonicalClarifyBatch: Boolean,
        serverRequests: Set<String>,
        attachmentsAllowed: Boolean = true,
    ) {
        clarifyBatchAllowed = canonicalClarifyBatch
        this.serverRequests = serverRequests
        this.attachmentsAllowed = attachmentsAllowed
    }

    fun submit(
        text: String,
        submissionId: String? = null,
        clarifyBatch: Boolean = clarifyBatchAllowed,
        attachments: List<OutboxAttachment> = emptyList(),
    ): Submission? {
        val sid = state.sessionId ?: return null
        val trimmed = text.trim()
        val atts = attachments.filter { it.path.isNotBlank() }
        if (trimmed.isEmpty() && atts.isEmpty()) return null
        val subId = submissionId?.trim()?.takeIf { it.isNotEmpty() }
            ?: ("k" + UUID.randomUUID().toString().replace("-", "").take(12))
        val msg = ChatMessage(
            id = "u_$subId",
            role = "user",
            text = trimmed,
            status = "sending",
            submissionId = subId,
            attachments = atts.map { it.name },
        )
        val params = JSONObject()
            .put("session_id", sid)
            .put("text", trimmed)
            .put("submission_id", subId)
        if (clarifyBatch && clarifyBatchAllowed) params.put("clarify_batch", true)
        if (attachmentsAllowed) {
            val encoded = AttachmentCodec.promptJson(atts)
            if (encoded.length() > 0) params.put("attachments", encoded)
        }
        // Re-submitting an existing submission_id (retry) must reuse its bubble — including a
        // row restored from session.resume — instead of appending a duplicate.
        val existing = state.messages.any { it.role == "user" && it.submissionId == subId }
        val msgs = if (existing) {
            state.messages.map { m ->
                if (m.role == "user" && m.submissionId == subId) {
                    m.copy(status = "sending", error = null)
                } else m
            }
        } else {
            state.messages + msg
        }
        set(state.copy(messages = msgs, busy = true, error = null))
        return Submission(subId, params)
    }

    fun applySubmitResult(submissionId: String, result: JSONObject) {
        val userRow = longOrNull(result, "user_row_id")
        val gen = intOrNull(result, "execution_generation")
        val status = str(result, "status")
        val cancelled = status == "cancelled"
        val nextStatus = when (status) {
            "cancelled" -> "cancelled"
            "queued" -> "queued"
            else -> "sent"
        }
        set(
            state.copy(
                messages = state.messages.map { m ->
                    if (m.role == "user" && m.submissionId == submissionId) {
                        m.copy(rowId = userRow ?: m.rowId, status = nextStatus, error = null)
                    } else m
                },
                executionGeneration = gen ?: state.executionGeneration,
                busy = if (cancelled) false else state.busy,
                running = if (status == "streaming") true else state.running,
                error = if (cancelled) "发送已取消" else state.error,
            )
        )
    }

    /** [kind] is "failed" for an explicit gateway rejection, "unknown" for an unclear receipt. */
    fun submitFailed(submissionId: String, message: String, kind: String = "failed") {
        val st = if (kind == "unknown") "unknown" else "failed"
        set(
            state.copy(
                messages = state.messages.map { m ->
                    if (m.role == "user" && m.submissionId == submissionId) {
                        m.copy(status = st, error = message)
                    } else m
                },
                busy = false,
                error = message.ifBlank { "发送失败" },
            )
        )
    }

    /** Local assistant bubble that is not sent to the gateway (M12 slash output/notice). */
    fun addLocalAssistant(text: String) {
        if (text.isBlank()) return
        seq++
        val msg = ChatMessage(
            id = "a_local_$seq",
            role = "assistant",
            text = text,
            status = "complete",
            atMs = clockMs(),
        )
        set(state.copy(messages = state.messages + msg))
    }

    fun interruptParams(): JSONObject? {
        val sid = state.sessionId ?: return null
        return JSONObject()
            .put("session_id", sid)
            .put("execution_generation", state.executionGeneration)
    }

    // ---------------------------------------------------------------- helpers

    private fun createAssistant(turnId: String?): String {
        seq++
        val id = "a_${turnId ?: "t"}_$seq"
        set(state.copy(messages = state.messages + ChatMessage(id = id, role = "assistant", streaming = true)))
        currentMsgId = id
        return id
    }

    private fun ensureAssistant(): String =
        currentMsgId?.takeIf { id -> state.messages.any { it.id == id } } ?: createAssistant(currentTurnId)

    private fun updateMessage(id: String, f: (ChatMessage) -> ChatMessage) {
        set(state.copy(messages = state.messages.map { if (it.id == id) f(it) else it }))
    }

    private fun updateTool(toolId: String, f: (ToolRun) -> ToolRun) {
        val msgId = currentMsgId ?: return
        updateMessage(msgId) { m ->
            m.copy(tools = m.tools.map { if (it.id == toolId) f(it) else it })
        }
    }

    private fun contentOf(o: JSONObject): String {
        val c = o.opt("content")
        if (c == null || c == JSONObject.NULL) return str(o, "text") ?: ""
        if (c is String) return c
        if (c is JSONArray) {
            val sb = StringBuilder()
            for (i in 0 until c.length()) {
                val part = c.optJSONObject(i) ?: continue
                if (part.has("text") || part.optString("type") == "text") sb.append(str(part, "text") ?: "")
            }
            return sb.toString()
        }
        return c.toString()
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
            if (!s.isNullOrBlank() && s != "null") return s
        }
        return null
    }

    private fun intOrNull(o: JSONObject?, vararg keys: String): Int? {
        if (o == null) return null
        for (k in keys) {
            if (!o.has(k) || o.isNull(k)) continue
            when (val v = o.opt(k)) {
                is Number -> return v.toInt()
                is String -> v.trim().toIntOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun longOrNull(o: JSONObject?, vararg keys: String): Long? {
        if (o == null) return null
        for (k in keys) {
            if (!o.has(k) || o.isNull(k)) continue
            when (val v = o.opt(k)) {
                is Number -> return v.toLong()
                is String -> v.trim().toLongOrNull()?.let { return it }
            }
        }
        return null
    }

    companion object {
        private const val AUTO_RESYNC_MIN_INTERVAL_MS = 10_000L
        private val EPHEMERAL_STATUSES: Set<String> = setOf("sending", "failed", "unknown", "queued")

        /**
         * True when session.resume did not carry the full transcript: messages omitted, fewer
         * rows than `message_count`, or empty when the session has messages. Callers should
         * follow up with GET /api/sessions/{id}/messages.
         */
        fun needsRestHistory(snapshot: JSONObject): Boolean {
            if (snapshot.optBoolean("messages_omitted", false)) return true
            val n = snapshot.optJSONArray("messages")?.length() ?: 0
            val count = intOf(snapshot, "message_count") ?: intOf(snapshot.optJSONObject("info"), "message_count")
            if (count != null && count > n) return true
            return n == 0 && (count == null || count > 0)
        }

        private fun intOf(o: JSONObject?, vararg keys: String): Int? {
            if (o == null) return null
            for (k in keys) {
                if (!o.has(k) || o.isNull(k)) continue
                when (val v = o.opt(k)) {
                    is Number -> return v.toInt()
                    is String -> v.trim().toIntOrNull()?.let { return it }
                }
            }
            return null
        }
    }

    private fun strList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.opt(i)
            if (v == null || v == JSONObject.NULL) continue
            val s = v.toString()
            if (s.isNotBlank()) out.add(s)
        }
        return out
    }
}
