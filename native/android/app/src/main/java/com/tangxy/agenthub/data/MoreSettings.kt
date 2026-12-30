package com.tangxy.agenthub.data

import org.json.JSONArray
import org.json.JSONObject

// ------------------------------------------------------------------ shared scalar helpers

internal object Wave7Json {
    fun str(value: Any?): String = when (value) {
        null, JSONObject.NULL -> ""
        is String -> value.trim()
        is Number, is Boolean -> value.toString()
        else -> ""
    }

    fun long(value: Any?): Long? = when (value) {
        is Number -> value.toLong()
        is String -> value.trim().toLongOrNull() ?: value.trim().toDoubleOrNull()?.toLong()
        else -> null
    }

    fun int(value: Any?): Int? = long(value)?.let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else null }

    fun bool(value: Any?): Boolean? = when (value) {
        is Boolean -> value
        is Number -> value.toInt() != 0
        is String -> when (value.trim().lowercase()) {
            "true", "1", "yes", "on" -> true
            "false", "0", "no", "off" -> false
            else -> null
        }
        else -> null
    }
}

// ------------------------------------------------------------------ GET /api/model/info

/** Parsed subset of GET /api/model/info?profile= (protocol-v2 §3.4); missing fields stay empty/null. */
data class ModelInfo(
    val model: String = "",
    val provider: String = "",
    val effectiveContextLength: Long? = null,
    val configContextLength: Long? = null,
    val autoContextLength: Long? = null,
    val maxOutputTokens: Long? = null,
    val modelFamily: String = "",
    val capabilities: List<String> = emptyList(),
)

object ModelInfoJson {
    fun parse(body: String): ModelInfo? {
        val o = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val caps = o.optJSONObject("capabilities")
        val labels = ArrayList<String>()
        fun cap(obj: JSONObject?, key: String, alias: String, label: String) {
            val source = obj ?: return
            val v = if (source.has(key)) source.opt(key) else if (source.has(alias)) source.opt(alias) else null
            if (Wave7Json.bool(v) == true) labels.add(label)
        }
        cap(caps, "supports_tools", "tools", "工具")
        cap(caps, "supports_vision", "vision", "看图")
        cap(caps, "supports_reasoning", "reasoning", "推理")
        // Some gateways put capability flags at the root instead of under capabilities.
        cap(o, "supports_tools", "tools", "工具")
        cap(o, "supports_vision", "vision", "看图")
        cap(o, "supports_reasoning", "reasoning", "推理")
        val distinctCaps = labels.distinct()
        val maxOut = Wave7Json.long(caps?.opt("max_output_tokens")) ?: Wave7Json.long(o.opt("max_output_tokens"))
        val family = Wave7Json.str(caps?.opt("model_family")).ifBlank { Wave7Json.str(o.opt("model_family")) }
        return ModelInfo(
            model = Wave7Json.str(o.opt("model")),
            provider = Wave7Json.str(o.opt("provider")),
            effectiveContextLength = Wave7Json.long(o.opt("effective_context_length"))?.takeIf { it > 0L },
            configContextLength = Wave7Json.long(o.opt("config_context_length")),
            autoContextLength = Wave7Json.long(o.opt("auto_context_length")),
            maxOutputTokens = maxOut,
            modelFamily = family,
            capabilities = distinctCaps,
        )
    }
}

// ------------------------------------------------------------------ GET /api/sessions/stats

data class StatsEntry(val key: String, val label: String, val value: String)

/**
 * Parsed GET /api/sessions/stats. The gateway answers an object
 * ({total, active_store, archived, messages, by_source}); older/alternate shapes may be an
 * array of {name/label/key, count/value} rows — both are accepted.
 */
data class SessionStats(
    val total: Long? = null,
    val messages: Long? = null,
    val active: Long? = null,
    val archived: Long? = null,
    val bySource: List<StatsEntry> = emptyList(),
    val extras: List<StatsEntry> = emptyList(),
) {
    val hasAny: Boolean
        get() = total != null || messages != null || active != null || archived != null ||
            bySource.isNotEmpty() || extras.isNotEmpty()
}

object SessionStatsJson {
    private val consumed = setOf(
        "total", "session_total", "sessions_total", "session_count", "sessions", "total_sessions",
        "messages", "message_count", "total_messages", "message_total",
        "active_store", "active", "active_sessions",
        "archived", "archived_count",
        "by_source", "sources",
    )

    private val sourceLabels = mapOf(
        "cron" to "定时任务",
        "tool" to "工具",
        "a2a" to "A2A",
        "desktop" to "桌面端",
        "local" to "本机",
        "oneshot" to "一次性",
        "cli" to "命令行",
        "weixin" to "微信",
        "tui" to "终端",
    )

    fun parse(body: String): SessionStats? {
        val text = body.trim()
        if (text.isEmpty()) return null
        if (text.startsWith("[")) {
            val arr = runCatching { JSONArray(text) }.getOrNull() ?: return null
            return parseArray(arr)
        }
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        root.optJSONArray("stats")?.let { return parseArray(it) }
        root.optJSONArray("data")?.let { return parseArray(it) }
        val inner = root.optJSONObject("stats") ?: root.optJSONObject("data") ?: root
        return parseObject(inner)
    }

    private fun parseObject(o: JSONObject): SessionStats {
        fun firstLong(vararg keys: String): Long? {
            for (k in keys) {
                if (!o.has(k) || o.isNull(k)) continue
                Wave7Json.long(o.opt(k))?.let { return it }
            }
            return null
        }
        val total = firstLong("total", "session_total", "sessions_total", "session_count", "sessions", "total_sessions")
        val messages = firstLong("messages", "message_count", "total_messages", "message_total")
        val active = firstLong("active_store", "active", "active_sessions")
        val archived = firstLong("archived", "archived_count")

        val sources = ArrayList<StatsEntry>()
        val sourceObj = o.optJSONObject("by_source") ?: o.optJSONObject("sources")
        if (sourceObj != null) {
            val keys = sourceObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (sourceObj.isNull(k)) continue
                val v = Wave7Json.str(sourceObj.opt(k)).ifBlank { Wave7Json.long(sourceObj.opt(k))?.toString() ?: "" }
                if (v.isNotBlank()) sources.add(StatsEntry(k, sourceLabels[k] ?: k, v))
            }
        }

        val extras = ArrayList<StatsEntry>()
        val keys = o.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k in consumed) continue
            val v = o.opt(k)
            val scalar = v is Number || v is String || v is Boolean
            if (!scalar) continue
            val text = Wave7Json.str(v)
            if (text.isNotBlank()) extras.add(StatsEntry(k, k, text))
        }
        return SessionStats(
            total = total,
            messages = messages,
            active = active,
            archived = archived,
            bySource = sources,
            extras = extras.take(20),
        )
    }

    private fun parseArray(arr: JSONArray): SessionStats {
        var total: Long? = null
        var messages: Long? = null
        var active: Long? = null
        var archived: Long? = null
        val entries = ArrayList<StatsEntry>()
        for (i in 0 until arr.length()) {
            val item = arr.opt(i)
            if (item is JSONObject) {
                val key = listOf("key", "name", "label", "source", "stat", "id", "title")
                    .map { Wave7Json.str(item.opt(it)) }
                    .firstOrNull { it.isNotBlank() }
                    ?: ""
                val rawValue = listOf("value", "count", "total", "number", "num", "messages")
                    .mapNotNull { k -> if (item.has(k) && !item.isNull(k)) item.opt(k) else null }
                    .firstOrNull()
                val valueText = Wave7Json.str(rawValue).ifBlank { Wave7Json.long(rawValue)?.toString() ?: "" }
                val numeric = Wave7Json.long(rawValue)
                val label = listOf("label", "title", "name")
                    .map { Wave7Json.str(item.opt(it)) }
                    .firstOrNull { it.isNotBlank() }
                    ?: sourceLabels[key] ?: key.ifBlank { "项目 ${i + 1}" }
                val lookup = (key + " " + label).lowercase()
                when {
                    lookup.contains("message") || lookup.contains("消息") -> {
                        if (messages == null && numeric != null) messages = numeric
                        else entries.add(StatsEntry(key.ifBlank { "item_$i" }, label, valueText))
                    }
                    lookup.contains("active") || lookup.contains("活跃") -> {
                        if (active == null && numeric != null) active = numeric
                        else entries.add(StatsEntry(key.ifBlank { "item_$i" }, label, valueText))
                    }
                    lookup.contains("archiv") || lookup.contains("归档") -> {
                        if (archived == null && numeric != null) archived = numeric
                        else entries.add(StatsEntry(key.ifBlank { "item_$i" }, label, valueText))
                    }
                    key == "total" || key == "sessions" || key == "session_total" ||
                        label.contains("总会话") || label.contains("会话总数") || label == "total" -> {
                        if (total == null && numeric != null) total = numeric
                        else entries.add(StatsEntry(key.ifBlank { "item_$i" }, label, valueText))
                    }
                    else -> entries.add(StatsEntry(key.ifBlank { "item_$i" }, label, valueText))
                }
            } else {
                val text = Wave7Json.str(item)
                if (text.isNotBlank()) entries.add(StatsEntry("item_$i", "项目 ${i + 1}", text))
            }
        }
        return SessionStats(
            total = total,
            messages = messages,
            active = active,
            archived = archived,
            bySource = emptyList(),
            extras = entries.take(20),
        )
    }
}

// ------------------------------------------------------------------ GET /api/sessions/empty*

object EmptySessionsJson {
    fun parseCount(body: String): Int? {
        val text = body.trim()
        if (text.isEmpty()) return null
        text.toIntOrNull()?.let { return it }
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        for (k in listOf("count", "empty_count", "empty_sessions", "total", "n")) {
            if (!o.has(k) || o.isNull(k)) continue
            val n = Wave7Json.int(o.opt(k))
            if (n != null) return n
            // Some deployments wrap the number in {count:{value:N}}.
            val nested = o.optJSONObject(k)
            if (nested != null) Wave7Json.int(nested.opt("value"))?.let { return it }
        }
        return null
    }

    fun parseDeleted(body: String): Int? {
        val text = body.trim()
        if (text.isEmpty()) return null
        text.toIntOrNull()?.let { return it }
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        for (k in listOf("deleted", "deleted_count", "count", "removed")) {
            if (!o.has(k) || o.isNull(k)) continue
            Wave7Json.int(o.opt(k))?.let { return it }
        }
        return null
    }

    /** True when a 409 body carries the server's `session_pinned` refusal. */
    fun isPinnedConflict(body: String?): Boolean {
        val b = body.orEmpty()
        if (b.isBlank()) return false
        val lower = b.lowercase()
        return lower.contains("session_pinned") || lower.contains("pinned") || b.contains("置顶")
    }
}

// ------------------------------------------------------------------ GET /api/hermes/update/check

data class UpdateCheckInfo(
    val currentVersion: String? = null,
    val latestVersion: String? = null,
    val updateAvailable: Boolean? = null,
    val behind: Int? = null,
    val canApply: Boolean? = null,
    val installMethod: String? = null,
    val channel: String? = null,
    val updateCommand: String? = null,
    val message: String? = null,
    val commitCount: Int? = null,
    val extraFields: List<Pair<String, String>> = emptyList(),
)

object UpdateCheckJson {
    private val consumed = setOf(
        "current_version", "current", "installed_version", "version",
        "latest_version", "latest", "source_version", "available_version", "remote_version", "target_version",
        "update_available", "has_update", "behind",
        "can_apply", "install_method", "channel", "update_command", "message", "commits",
    )

    /** Returns null when the body is not a JSON object (protocol treat non-object as error). */
    fun parse(body: String): UpdateCheckInfo? {
        val text = body.trim()
        if (text.isEmpty() || text.startsWith("[")) return null
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val current = firstStr(o, "current_version", "current", "installed_version", "version")?.takeIf { it.isNotBlank() }
        val latest = firstStr(
            o, "latest_version", "latest", "source_version", "available_version", "remote_version", "target_version",
        )?.takeIf { it.isNotBlank() }
        val behind = Wave7Json.int(o.opt("behind"))
        val explicit = Wave7Json.bool(if (o.has("update_available")) o.opt("update_available") else o.opt("has_update"))
        val available: Boolean? = when {
            explicit != null -> explicit
            behind != null && behind > 0 -> true
            behind != null && behind == 0 -> false
            else -> null
        }
        val commits = o.optJSONArray("commits")
        val extras = ArrayList<Pair<String, String>>()
        val keys = o.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k in consumed) continue
            val v = o.opt(k)
            val scalar = v is Number || v is String || v is Boolean
            if (!scalar) continue
            val s = Wave7Json.str(v)
            if (s.isNotBlank()) extras.add(k to s)
        }
        return UpdateCheckInfo(
            currentVersion = current,
            latestVersion = latest,
            updateAvailable = available,
            behind = behind,
            canApply = Wave7Json.bool(o.opt("can_apply")),
            installMethod = firstStr(o, "install_method"),
            channel = firstStr(o, "channel"),
            updateCommand = firstStr(o, "update_command"),
            message = firstStr(o, "message"),
            commitCount = commits?.length(),
            extraFields = extras.take(20),
        )
    }

    private fun firstStr(o: JSONObject, vararg keys: String): String? {
        for (k in keys) {
            if (!o.has(k) || o.isNull(k)) continue
            val s = Wave7Json.str(o.opt(k))
            if (s.isNotBlank()) return s
        }
        return null
    }
}

// ------------------------------------------------------------------ message copy

object MessageCopy {
    /** Only the message body text: reasoning and tool output are deliberately excluded. */
    fun body(message: ChatMessage): String = message.text
}
