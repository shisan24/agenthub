package com.tangxy.agenthub.data

/** One skill row from GET /api/skills (bare array; category may be null). */
data class SkillInfo(
    val name: String,
    val description: String = "",
    val category: String = "",
    val enabled: Boolean = true,
    val locked: Boolean = false,
    val usage: Int = 0,
)

object Skills {
    const val MAX_CONTENT_CHARS = 20_000

    fun parseList(body: String): List<SkillInfo> {
        val arr = Wave5Json.arrayOf(body, "skills") ?: return emptyList()
        val out = ArrayList<SkillInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = Wave5Json.str(o, "name")
            if (name.isEmpty()) continue
            out.add(
                SkillInfo(
                    name = name,
                    description = Wave5Json.str(o, "description"),
                    category = Wave5Json.str(o, "category"),
                    enabled = if (o.has("enabled")) o.optBoolean("enabled", true) else true,
                    locked = o.optBoolean("locked", false),
                    usage = o.optInt("usage", 0),
                )
            )
        }
        return out
    }

    /** Local search across name/description/category (parity SKILL-1). */
    fun search(list: List<SkillInfo>, query: String): List<SkillInfo> {
        val q = query.trim()
        if (q.isEmpty()) return sort(list)
        return sort(
            list.filter {
                it.name.contains(q, ignoreCase = true) ||
                    it.description.contains(q, ignoreCase = true) ||
                    it.category.contains(q, ignoreCase = true)
            }
        )
    }

    /** Enabled first, then usage descending, then name ascending. */
    fun sort(list: List<SkillInfo>): List<SkillInfo> =
        list.sortedWith(
            compareByDescending<SkillInfo> { it.enabled }
                .thenByDescending { it.usage }
                .thenBy { it.name.lowercase() }
        )

    /** GET /api/skills/content?name= returns {name, content}; tolerate raw text too. */
    fun parseContent(body: String): String {
        val trimmed = body.trim()
        if (!trimmed.startsWith("{")) return body
        val o = runCatching { org.json.JSONObject(trimmed) }.getOrNull() ?: return body
        if (!o.has("content")) return ""
        if (o.isNull("content")) return ""
        return o.optString("content", "")
    }

    /** First [max] chars for display; second value tells whether it was truncated. */
    fun truncate(content: String, max: Int = MAX_CONTENT_CHARS): Pair<String, Boolean> =
        if (content.length > max) content.substring(0, max) to true else content to false
}
