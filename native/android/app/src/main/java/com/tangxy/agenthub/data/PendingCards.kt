package com.tangxy.agenthub.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure approval/clarify card parsing shared by an open ChatStore and the app-level gateway hub
 * (background sessions feeding PendingCenter).
 */
object PendingCards {

    fun parse(
        kindHint: String,
        p: JSONObject,
        frameId: String? = null,
        fallbackSession: String? = null,
        fallbackGeneration: Int? = null,
    ): PendingCard? {
        val promptId = str(p, "prompt_id")
        val requestId = str(p, "request_id")
        val frame = frameId ?: str(p, "frame_id")
        if (promptId == null && requestId == null && frame == null) return null
        val form = when {
            frameId != null -> "FRAME"
            promptId != null -> "A"
            else -> "B"
        }
        val key = promptId ?: frameId ?: requestId ?: return null
        val kind = kindHint
        val choices = strList(p.optJSONArray("choices"))
        var questions = parseQuestions(p)
        if (kind == "clarify" && questions.isEmpty() && choices.isNotEmpty()) {
            questions = listOf(ClarifyQuestion(qid = null, question = str(p, "question") ?: "", choices = choices))
        }
        return PendingCard(
            key = key,
            kind = kind,
            form = form,
            sessionId = str(p, "session_id", "gateway_session_id") ?: fallbackSession.orEmpty(),
            promptId = promptId,
            requestId = frameId ?: requestId,
            executionGeneration = intOrNull(p, "execution_generation") ?: fallbackGeneration,
            command = str(p, "command"),
            description = str(p, "description"),
            toolName = str(p, "tool_name"),
            approvalKind = str(p, "approval_kind", "kind"),
            choices = if (kind == "approval" && choices.isEmpty()) listOf("once", "session", "always", "deny") else choices,
            questions = questions,
        )
    }

    /** Ids that settle/remove pending cards from an approval.settled / cancelled / timeout payload. */
    fun settleIds(p: JSONObject): Set<String> {
        val out = LinkedHashSet<String>()
        str(p, "prompt_id", "request_id", "id")?.let { out.add(it) }
        val arr = p.optJSONArray("request_ids")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val v = arr.opt(i)
                if (v == null || v == JSONObject.NULL) continue
                val s = v.toString()
                if (s.isNotBlank()) out.add(s)
            }
        }
        return out
    }

    private fun parseQuestions(p: JSONObject): List<ClarifyQuestion> {
        val out = ArrayList<ClarifyQuestion>()
        val cardOptional = skipFlag(p)
        val arr = p.optJSONArray("questions")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val q = arr.optJSONObject(i) ?: continue
                out.add(
                    ClarifyQuestion(
                        qid = str(q, "qid", "id") ?: "q$i",
                        question = str(q, "question", "text") ?: "",
                        choices = strList(q.optJSONArray("choices")),
                        multiSelect = q.optBoolean("multi_select", false),
                        required = requiredOf(q, cardOptional),
                    )
                )
            }
        }
        if (out.isEmpty()) {
            val q = str(p, "question", "prompt", "message")
            if (q != null) {
                out.add(
                    ClarifyQuestion(
                        qid = null,
                        question = q,
                        choices = strList(p.optJSONArray("choices")),
                        multiSelect = p.optBoolean("multi_select", false),
                        required = requiredOf(p, false),
                    )
                )
            }
        }
        return out
    }

    /**
     * Real gateway clarify questions carry only qid/question/choices/multi_select (no required
     * flag) and the Web client lets the user skip any question, so the default is skippable.
     * Explicit `required: true` / `mandatory: true` opts in to validation; `required:false`,
     * `optional:true`, `allow_skip`, `skippable`, `can_skip` (question or card level) opt out.
     */
    private fun requiredOf(q: JSONObject, parentOptional: Boolean): Boolean {
        if (q.has("required") && !q.isNull("required")) return q.optBoolean("required", false)
        if (q.has("mandatory") && !q.isNull("mandatory")) return q.optBoolean("mandatory", false)
        if (skipFlag(q) || parentOptional) return false
        return false
    }

    private fun skipFlag(o: JSONObject): Boolean {
        for (k in listOf("optional", "allow_skip", "skippable", "can_skip", "skippable_optional")) {
            if (!o.has(k) || o.isNull(k)) continue
            when (val v = o.opt(k)) {
                is Boolean -> if (v) return true
                is Number -> if (v.toInt() != 0) return true
                is String -> if (v.equals("true", true) || v == "1") return true
            }
        }
        return false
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
