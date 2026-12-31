package com.tangxy.agenthub.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * M18 会话全文搜索（消息内容匹配）：GET /api/sessions/search?q=&limit=20&profile=
 * 纯逻辑：响应归一化（results 对象或顶层数组）、字段容错、同 session_id 去重（留首条）、
 * 空白折叠、与本地标题结果去重（同 id 不再显示第二行）。对齐 Web `src/next/SessionsScreen.tsx:286-330 / 765-808`。
 */
data class SessionSearchHit(
    val sessionId: String,
    val title: String = "",
    val snippet: String = "",
) {
    /** 与 Web 一致：无 title 时用 session_id 前 18 位兜底。 */
    val displayTitle: String
        get() = title.ifBlank { sessionId.take(18) }
}

object SessionSearch {
    const val LIMIT = 20

    private val WS = Regex("\\s+")

    /** 折叠空白：换行/制表/连续空格 → 单个空格并去掉首尾（Web `String(snippet).replace(/\s+/g, " ")`）。 */
    fun collapse(raw: String): String = raw.replace(WS, " ").trim()

    /**
     * 解析响应体：
     * - 对象 `{results:[...]}` 或直接数组 `[...]`；其它形状/坏 JSON → 空列表。
     * - id：`session_id` 优先，其次 `id`；两者皆空的行跳过。
     * - title：`title`（空白折叠）；snippet：`snippet` → `text` → `preview` → `content` 首个非空（空白折叠）。
     * - 同 session_id 只保留首条（保持服务端顺序）。
     */
    fun parse(body: String): List<SessionSearchHit> {
        val arr = extractArray(body) ?: return emptyList()
        val out = ArrayList<SessionSearchHit>(arr.length())
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = str(o, "session_id").trim().ifBlank { str(o, "id").trim() }
            if (id.isEmpty() || !seen.add(id)) continue
            val title = collapse(str(o, "title"))
            val rawSnippet = str(o, "snippet").ifBlank { str(o, "text") }
                .ifBlank { str(o, "preview") }
                .ifBlank { str(o, "content") }
            out.add(SessionSearchHit(id, title, collapse(rawSnippet)))
        }
        return out
    }

    /** 过滤掉本地标题/预览结果里已经出现的会话，避免同一会话显示两行（远端顺序不变）。 */
    fun visible(hits: List<SessionSearchHit>, localIds: Set<String>): List<SessionSearchHit> =
        if (localIds.isEmpty()) hits else hits.filter { it.sessionId !in localIds }

    private fun extractArray(body: String): JSONArray? {
        val t = body.trim()
        if (t.isEmpty()) return null
        if (t.startsWith("[")) return runCatching { JSONArray(t) }.getOrNull()
        val root = runCatching { JSONObject(t) }.getOrNull() ?: return null
        return root.optJSONArray("results")
    }

    /** 字符串字段容错：缺失/null/对象/数组 → ""；数字/布尔按文本读取。 */
    private fun str(o: JSONObject, key: String): String {
        if (!o.has(key) || o.isNull(key)) return ""
        val v = o.opt(key) ?: return ""
        return when (v) {
            is String -> v
            is JSONObject, is JSONArray -> ""
            else -> v.toString()
        }
    }
}
