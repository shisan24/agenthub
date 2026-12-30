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

/**
 * Pure logic for the Git write routes (protocol-v2 §3.9 / Web `src/next/GitScreen.tsx:248-347`):
 * POST /api/git/review/{stage|unstage} `{path,file}`, /commit `{path,message,push}`, /push `{path}`.
 * Success is strictly `ok === true`; failures parse `detail` (string or `{message}`) / `error`.
 */
object GitWrite {
    const val STAGE = "stage"
    const val UNSTAGE = "unstage"
    const val COMMIT = "commit"
    const val PUSH = "push"
    const val MAX_ERROR_CHARS = 260

    /** A staged row offers「取消暂存」, an unstaged row offers「暂存」. */
    fun actionFor(staged: Boolean): String = if (staged) UNSTAGE else STAGE

    fun verbFor(action: String): String = when (action) {
        STAGE -> "暂存"
        UNSTAGE -> "取消暂存"
        COMMIT -> "提交"
        PUSH -> "推送"
        else -> "操作"
    }

    fun fileBody(path: String, file: String): JSONObject = JSONObject()
        .put("path", path.trim())
        .put("file", file)

    fun commitBody(path: String, message: String, push: Boolean): JSONObject = JSONObject()
        .put("path", path.trim())
        .put("message", message.trim())
        .put("push", push)

    fun pathBody(path: String): JSONObject = JSONObject().put("path", path.trim())

    /** Returns the first blocking validation message, or null when the commit can proceed. */
    fun commitValidation(message: String, files: List<GitFileChange>): String? = when {
        message.isBlank() -> "请先填写提交说明"
        files.isEmpty() -> "没有可提交的改动"
        else -> null
    }

    /** Strict success predicate: JSON object with boolean `ok: true` (string "true" is not success). */
    fun isOk(body: String?): Boolean {
        if (body.isNullOrBlank()) return false
        val o = runCatching { JSONObject(body) }.getOrNull() ?: return false
        return o.opt("ok") == true
    }

    /** Failure detail from FastAPI `{detail}` (string or `{message}`) or Hub `{error}`. */
    fun errorDetail(body: String?): String? {
        if (body.isNullOrBlank()) return null
        val o = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val detail = o.opt("detail")
        val text = when {
            detail is String -> detail
            detail is JSONObject -> detail.optString("message", "").ifBlank { detail.toString() }
            detail != null && detail != JSONObject.NULL -> detail.toString()
            else -> o.optString("error", "")
        }.trim()
        return text.ifEmpty { null }
    }

    /** Machine-readable `error` field from Hub envelopes (e.g. route_not_allowed / bad_origin). */
    fun errorCodeOf(body: String?): String? {
        if (body.isNullOrBlank()) return null
        val o = runCatching { JSONObject(body) }.getOrNull() ?: return null
        return o.optString("error", "").trim().ifEmpty { null }
    }

    /** Chinese reason for a non-2xx response; `httpCode == null` means the request never reached Hub. */
    fun failureReason(httpCode: Int?, body: String?): String {
        val detail = errorDetail(body)
        return when (httpCode) {
            null -> "连不上电脑"
            401 -> "登录已失效，请重新登录"
            403 -> when (errorCodeOf(body)) {
                "route_not_allowed" -> "电脑端 Hub 未允许该操作（route_not_allowed）"
                "bad_origin" -> "请求被电脑拒绝（来源校验失败），请确认客户端版本"
                else -> detail ?: "没有权限访问该仓库（403）"
            }
            404 -> if (detail.isNullOrBlank() || detail == "Not Found") "接口不存在（404），电脑端 Hub 可能版本较旧" else detail
            429 -> detail ?: "操作太频繁，请稍后再试"
            502 -> "电脑上的 Hermes 服务没有运行，请先启动"
            503 -> "电脑上的 Hermes 服务暂时不可用，请稍后重试"
            else -> detail ?: "请求失败（HTTP $httpCode）"
        }
    }

    /** Full Chinese failure line, e.g. `暂存「a.txt」失败：登录已失效，请重新登录` (capped 260). */
    fun failureMessage(action: String, httpCode: Int?, body: String?, target: String? = null): String {
        val reason = if (httpCode != null && httpCode in 200..299) {
            "后端未返回 ok"
        } else {
            failureReason(httpCode, body)
        }
        val head = if (target.isNullOrBlank()) "${verbFor(action)}失败" else "${verbFor(action)}「$target」失败"
        return "$head：$reason".take(MAX_ERROR_CHARS)
    }

    /** Optimistic staged toggle after a successful stage/unstage response (before the list reload lands). */
    fun applyStaged(listing: GitReviewListing, path: String, staged: Boolean): GitReviewListing =
        listing.copy(files = listing.files.map { if (it.path == path) it.copy(staged = staged) else it })
}
