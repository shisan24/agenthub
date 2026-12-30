package com.tangxy.agenthub.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Pure-Kotlin logic for M11 session operations (protocol-v2 §4.3 / §4.4 `session.mutate`):
 * payload builders, fence values, result projections, error mapping, model/reasoning option
 * formatting and plain-text transcript export. No Android or network dependencies.
 */
enum class MutateOp(val wire: String, val label: String, val timeoutMs: Long) {
    COMPRESS("compress", "压缩上下文", 180_000L),
    BRANCH("branch", "分叉为新会话", 30_000L),
    REWIND("rewind", "回退", 30_000L),
    MODEL("model", "切换模型", 20_000L),
    REASONING("reasoning", "设置思考强度", 20_000L),
}

/** Fence pair sent as expected_revision / expected_generation for session.mutate. */
data class MutationFence(val revision: Int, val generation: Int)

/** One selectable model from GET /api/model/options ({providers:[{slug,name,models:[...]}]}). */
data class ModelChoice(val provider: String, val providerName: String, val model: String) {
    val key: String get() = "$provider|$model"
    val label: String get() = if (providerName.isNotBlank()) "$providerName · $model" else model
}

/** Reasoning level shown in the picker; [wire] is what the gateway accepts for `{effort}`. */
data class ReasoningChoice(val label: String, val wire: String)

object SessionOps {

    /** Web picker levels; "off" maps to the gateway's "none" (gateway rejects "off"). */
    val REASONING_CHOICES: List<ReasoningChoice> = listOf(
        ReasoningChoice("off（关）", "none"),
        ReasoningChoice("low", "low"),
        ReasoningChoice("medium", "medium"),
        ReasoningChoice("high", "high"),
    )

    fun newRequestId(): String = "r_" + UUID.randomUUID().toString().replace("-", "").take(20)

    /**
     * Web parity: `snap?.runtime_revision ?? curRevision ?? 0` (same for generation).
     * REST snapshot values win; a failed/absent snapshot falls back to the local resume counters.
     */
    fun fence(
        snapshot: MutationSnapshot?,
        fallbackRevision: Int? = null,
        fallbackGeneration: Int? = null,
    ): MutationFence = MutationFence(
        revision = snapshot?.revision ?: fallbackRevision ?: 0,
        generation = snapshot?.generation ?: fallbackGeneration ?: 0,
    )

    fun buildParams(
        sessionId: String,
        requestId: String,
        fence: MutationFence,
        operation: MutateOp,
        payload: JSONObject,
    ): JSONObject = JSONObject()
        .put("session_id", sessionId)
        .put("request_id", requestId)
        .put("expected_revision", fence.revision)
        .put("expected_generation", fence.generation)
        .put("operation", operation.wire)
        .put("payload", payload)

    /** Web: `focus ? { focus } : {}`. */
    fun compressPayload(focus: String? = null): JSONObject {
        val f = focus?.trim().orEmpty()
        return if (f.isEmpty()) JSONObject() else JSONObject().put("focus", f)
    }

    /** branch takes an empty payload; the server picks the branch point (Web parity). */
    fun branchPayload(): JSONObject = JSONObject()

    /** rewind targets a server row_id as a JSON integer (gateway requires int > 0). */
    fun rewindPayload(targetMessageId: Long): JSONObject {
        require(targetMessageId > 0L) { "target_message_id must be positive" }
        return JSONObject().put("target_message_id", targetMessageId)
    }

    /** Web: `{ model, ...(provider ? { provider } : {}) }`. */
    fun modelPayload(model: String, provider: String? = null): JSONObject {
        val m = model.trim()
        require(m.isNotEmpty()) { "model must not be blank" }
        val out = JSONObject().put("model", m)
        val p = provider?.trim().orEmpty()
        if (p.isNotEmpty()) out.put("provider", p)
        return out
    }

    /**
     * Web sends `{ effort: effort || null }`; blank/default emits an explicit JSON null so the
     * gateway's `{effort}` key set still matches. "off" is normalized to "none".
     */
    fun reasoningPayload(effort: String?): JSONObject {
        val wire = reasoningWire(effort)
        return if (wire == null) JSONObject().put("effort", JSONObject.NULL)
        else JSONObject().put("effort", wire)
    }

    fun reasoningWire(effort: String?): String? {
        val e = effort?.trim()?.lowercase().orEmpty()
        return when (e) {
            "" -> null
            "off", "none", "false", "disabled" -> "none"
            else -> e
        }
    }

    fun reasoningLabel(effort: String?): String {
        val e = effort?.trim()?.lowercase().orEmpty()
        return when (e) {
            "" -> "默认"
            "none", "off", "false", "disabled" -> "off（关）"
            else -> e
        }
    }

    // ------------------------------------------------------------ result projections

    private fun str(o: JSONObject?, key: String): String? {
        if (o == null || !o.has(key) || o.isNull(key)) return null
        val v = o.opt(key)
        val s = when (v) {
            null, JSONObject.NULL -> null
            is String -> v
            else -> v.toString()
        }
        return s?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
    }

    private fun int(o: JSONObject?, key: String): Int? {
        if (o == null || !o.has(key) || o.isNull(key)) return null
        val v = o.opt(key)
        return when (v) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull()
            else -> null
        }
    }

    /**
     * Web branch chain: `res.branched_session_id || res.result.branched_session_id || res.session_id`,
     * rejecting a missing id or the current session itself ("分叉失败：没有返回新会话").
     */
    fun branchChildId(result: JSONObject?, currentSessionId: String?): String? {
        if (result == null) return null
        val nested = result.optJSONObject("result")
        val child = str(result, "branched_session_id")
            ?: str(nested, "branched_session_id")
            ?: str(result, "session_id")
            ?: return null
        if (child == currentSessionId) return null
        return child
    }

    /** Web compress toast: pending → background note, else summary headline/token_line (≤80). */
    fun compressNotice(result: JSONObject?): String {
        if (result == null) return "已请求压缩上下文"
        val nested = result.optJSONObject("result")
        val status = str(result, "status") ?: str(nested, "status")
        if (status == "pending") return "压缩还在后台跑，完成后刷新会话"
        val summary = result.optJSONObject("summary") ?: nested?.optJSONObject("summary")
        val head = str(summary, "headline") ?: str(summary, "token_line")
        return if (!head.isNullOrBlank()) head.take(80) else "已请求压缩上下文"
    }

    fun rewindCount(result: JSONObject?): Int =
        int(result, "rewound_count") ?: int(result?.optJSONObject("result"), "rewound_count") ?: 0

    // ------------------------------------------------------------ error mapping

    /**
     * Maps RPC/REST failures to a user-facing Chinese message.
     * [httpCode] is the REST status (409 etc.); [code] is the JSON-RPC error code;
     * [reason] is error.data.reason when the gateway sends one.
     */
    fun errorMessage(
        op: MutateOp,
        message: String?,
        code: Int? = null,
        httpCode: Int? = null,
        reason: String? = null,
    ): String {
        val raw = message?.trim().orEmpty()
        val lower = raw.lowercase()
        val why = reason?.trim()?.lowercase().orEmpty()
        val conflict = httpCode == 409 || code == 409 ||
            why == "revision_conflict" || why == "stale_generation" ||
            lower.contains("revision_conflict") || lower.contains("stale_generation")
        if (conflict) {
            return "${op.label}失败：会话状态已变化（409），请重试"
        }
        val notAllowed = why == "rpc_not_allowed" || code == -32601 ||
            lower.contains("rpc_not_allowed") || lower.contains("not allowed")
        if (notAllowed) {
            return "${op.label}失败：电脑端未允许此操作（rpc_not_allowed）"
        }
        val timeout = lower.contains("请求超时") || lower.contains("timeout") || lower.contains("timed out")
        if (timeout) {
            val seconds = op.timeoutMs / 1000L
            return if (op == MutateOp.COMPRESS) {
                "压缩上下文超时（${seconds} 秒），可能仍在后台进行，请稍后刷新会话查看结果"
            } else {
                "${op.label}超时（${seconds} 秒），请稍后重试"
            }
        }
        if (why == "session_busy" || lower.contains("session_busy") || lower.contains("会话忙")) {
            return "${op.label}失败：会话正在生成或忙，请稍后重试"
        }
        if (why == "not_found" || httpCode == 404 || lower == "not_found") {
            return "${op.label}失败：会话不存在或已被删除"
        }
        if (why == "invalid_params" || lower.contains("invalid_params")) {
            return "${op.label}失败：请求参数不被电脑端接受（invalid_params）"
        }
        if (httpCode == 403) return "${op.label}失败：电脑端未允许此操作（403）"
        if (httpCode == 401) return "${op.label}失败：登录已失效，请重新登录"
        if (raw.contains("连接已断开") || raw.contains("连接尚未就绪")) {
            return "${op.label}失败：连接已断开，请稍后重试"
        }
        if (raw.isNotEmpty()) {
            val clipped = if (raw.length > 80) raw.take(80) + "…" else raw
            return "${op.label}失败：$clipped"
        }
        return "${op.label}失败，请稍后重试"
    }
}

/** Parses GET /api/model/options into a flat picker list (provider + model). */
object ModelOptions {
    const val MAX_CHOICES = 200

    fun parse(json: JSONObject?): List<ModelChoice> {
        val providers = json?.optJSONArray("providers") ?: return emptyList()
        val out = ArrayList<ModelChoice>()
        val seen = HashSet<String>()
        for (i in 0 until providers.length()) {
            val p = providers.optJSONObject(i) ?: continue
            val slug = firstNonBlank(p, "slug", "provider", "id", "name") ?: ""
            val name = firstNonBlank(p, "name", "display_name", "slug") ?: slug
            val models: JSONArray = p.optJSONArray("models") ?: continue
            for (j in 0 until models.length()) {
                val m = when (val v = models.opt(j)) {
                    null, JSONObject.NULL -> continue
                    is String -> v.trim()
                    is JSONObject -> firstNonBlank(v, "id", "model", "name", "value") ?: ""
                    else -> v.toString().trim()
                }
                if (m.isEmpty()) continue
                val key = "$slug|$m"
                if (!seen.add(key)) continue
                out.add(ModelChoice(slug, name, m))
                if (out.size >= MAX_CHOICES) return out
            }
        }
        return out
    }

    private fun firstNonBlank(o: JSONObject, vararg keys: String): String? {
        for (k in keys) {
            if (!o.has(k) || o.isNull(k)) continue
            val v = o.opt(k)
            val s = when (v) {
                null, JSONObject.NULL -> null
                is String -> v
                else -> v.toString()
            }
            val t = s?.trim().orEmpty()
            if (t.isNotEmpty() && t != "null") return t
        }
        return null
    }
}

/** Stable plain-text transcript export (M11 导出文本). */
object SessionExport {
    fun toText(title: String?, messages: List<ChatMessage>): String {
        val t = title?.trim().orEmpty().ifEmpty { "会话" }
        val sb = StringBuilder()
        sb.append("会话：").append(t).append('\n')
        if (messages.isEmpty()) {
            sb.append('\n').append("（没有消息）")
            return sb.toString()
        }
        for (m in messages) {
            sb.append('\n')
            sb.append(if (m.role == "user") "[用户]" else "[助手]").append('\n')
            if (m.attachments.isNotEmpty()) {
                sb.append("[附件] ").append(m.attachments.joinToString("、")).append('\n')
            }
            val body = m.text.trimEnd()
            if (body.isNotEmpty()) sb.append(body).append('\n')
        }
        return sb.toString().trimEnd() + "\n"
    }
}
