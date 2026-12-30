package com.tangxy.agenthub.data

import org.json.JSONObject

data class GitFileChange(
    val path: String,
    val added: Int = 0,
    val removed: Int = 0,
    val status: String = "",
    val staged: Boolean = false,
)

data class GitReviewListing(
    val files: List<GitFileChange> = emptyList(),
    val base: String? = null,
)

/** GET /api/git/review/list and /diff parsing (protocol-v2 §3.9). */
object GitReviewJson {

    fun parseList(body: String): GitReviewListing? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val arr = root.optJSONArray("files") ?: return GitReviewListing(emptyList(), baseOf(root))
        val out = ArrayList<GitFileChange>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val path = sequenceOf("path", "file", "name")
                .map { o.optString(it, "") }
                .firstOrNull { it.isNotBlank() } ?: continue
            out.add(
                GitFileChange(
                    path = path,
                    added = intOf(o, "added", "additions"),
                    removed = intOf(o, "removed", "deletions"),
                    status = o.optString("status", "").ifBlank { o.optString("state", "") },
                    staged = o.optBoolean("staged", false),
                )
            )
        }
        return GitReviewListing(files = out, base = baseOf(root))
    }

    fun parseDiff(body: String): String {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return body
        val diff = root.optString("diff", "")
        return if (root.has("diff") && !root.isNull("diff")) diff else ""
    }

    private fun intOf(o: JSONObject, vararg keys: String): Int {
        for (k in keys) {
            if (!o.has(k) || o.isNull(k)) continue
            when (val v = o.opt(k)) {
                is Number -> return v.toInt()
                is String -> v.trim().toIntOrNull()?.let { return it }
            }
        }
        return 0
    }

    private fun baseOf(root: JSONObject): String? =
        if (!root.has("base") || root.isNull("base")) null else root.optString("base", "").takeIf { it.isNotBlank() }
}
