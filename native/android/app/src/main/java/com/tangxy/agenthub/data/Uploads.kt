package com.tangxy.agenthub.data

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer

/** Attachment metadata kept with a pending chip and with an outbox item. */
data class OutboxAttachment(
    val name: String,
    val path: String,
    val mime: String = UploadLimits.DEFAULT_MIME,
    val stagedUpload: String? = null,
    /** Reference text returned by WS file.attach (falls back to path when unavailable). */
    val ref: String = "",
)

data class UploadResult(
    val path: String,
    val stagedUpload: String? = null,
)

object UploadLimits {
    const val DEFAULT_MIME = "application/octet-stream"
    /** /api/chat/file-upload hard limit (protocol-v2 §3.5). */
    const val MAX_ATTACHMENT_BYTES = 16L * 1024L * 1024L
    /** Same-origin Hub uses /hub/uploads above this threshold (web store.ts). */
    const val CHUNK_THRESHOLD_BYTES = 8L * 1024L * 1024L
    const val CHUNK_FALLBACK_BYTES = 2 * 1024 * 1024
    const val CHUNK_HARD_MAX = 8 * 1024 * 1024

    fun exceedsLimit(size: Long): Boolean = size > MAX_ATTACHMENT_BYTES
    fun shouldChunk(size: Long): Boolean = size > CHUNK_THRESHOLD_BYTES
    fun validSize(size: Long): Boolean = size >= 0L && !exceedsLimit(size)
}

/** Resolve the MIME passed to upload endpoints: reported value first, extension fallback. */
object UploadMime {
    private val BY_EXT = mapOf(
        "txt" to "text/plain", "log" to "text/plain", "md" to "text/markdown",
        "markdown" to "text/markdown", "csv" to "text/csv", "json" to "application/json",
        "xml" to "application/xml", "html" to "text/html", "htm" to "text/html",
        "css" to "text/css", "js" to "text/javascript", "ts" to "text/plain",
        "yml" to "text/yaml", "yaml" to "text/yaml",
        "pdf" to "application/pdf", "zip" to "application/zip",
        "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg",
        "gif" to "image/gif", "webp" to "image/webp", "bmp" to "image/bmp",
        "svg" to "image/svg+xml",
        "mp3" to "audio/mpeg", "wav" to "audio/wav", "m4a" to "audio/mp4", "ogg" to "audio/ogg",
        "mp4" to "video/mp4", "mov" to "video/quicktime", "webm" to "video/webm",
        "apk" to "application/vnd.android.package-archive",
        "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" to "application/vnd.ms-powerpoint",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    )

    fun resolve(fileName: String, reportedMime: String?): String {
        val reported = reportedMime.orEmpty().trim().lowercase().substringBefore(';').trim()
        val usable = reported.isNotEmpty() && reported != "*/*" && reported != UploadLimits.DEFAULT_MIME
        if (usable) return reported
        val ext = fileName.substringAfterLast('/').substringAfterLast('\\').let { base ->
            val dot = base.lastIndexOf('.')
            if (dot > 0 && dot < base.length - 1) base.substring(dot + 1).lowercase() else ""
        }
        return BY_EXT[ext] ?: UploadLimits.DEFAULT_MIME
    }
}

/** Hub validate_name-compatible filename cleanup (web store.ts uploadFileName). */
object UploadNaming {
    private val ILLEGAL = Regex("[\\\\/:*?\"<>|\\u0000-\\u001F\\u007F\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]")

    fun sanitize(raw: String): String {
        var s = runCatching { Normalizer.normalize(raw, Normalizer.Form.NFC) }.getOrDefault(raw)
        s = ILLEGAL.replace(s, "_").trim()
        if (s.isEmpty() || s == "." || s == "..") s = "attachment"
        while (s.endsWith(".")) s = s.dropLast(1)
        if (s.length > 160) {
            val dot = s.lastIndexOf('.')
            val ext = if (dot > 0 && s.length - dot <= 20) s.substring(dot) else ""
            s = s.substring(0, 160 - ext.length) + ext
        }
        return s.ifEmpty { "attachment" }
    }
}

/**
 * prompt.submit's attachments field only accepts image/audio/video staging paths on the real
 * gateway (text files are refused with invalid_params). Like the web client, fall back once to
 * sending the file.attach ref_text lines in the text body, without the attachments field.
 */
object AttachmentSubmit {
    private val UNSUPPORTED = Regex("invalid[_ ]?params|unexpected|unknown|unsupported|not[_ ]?support|attachment", RegexOption.IGNORE_CASE)

    fun isUnsupportedMessage(message: String?): Boolean = UNSUPPORTED.containsMatchIn(message.orEmpty())

    fun fallbackParams(base: JSONObject, text: String, attachments: List<OutboxAttachment>): JSONObject {
        val out = JSONObject(base.toString())
        out.remove("attachments")
        val refs = attachments.map { it.ref.ifBlank { it.path } }.filter { it.isNotBlank() }
        out.put("text", if (refs.isEmpty()) text else refs.joinToString("\n") + "\n\n" + text)
        return out
    }
}

/** Encoding helpers for prompt.submit attachments and OutboxItem persistence. */
object AttachmentCodec {

    fun promptJson(list: List<OutboxAttachment>): JSONArray {
        val arr = JSONArray()
        for (a in list) {
            if (a.path.isBlank()) continue
            arr.put(
                JSONObject()
                    .put("path", a.path)
                    .put("mime", a.mime.ifBlank { UploadLimits.DEFAULT_MIME })
            )
        }
        return arr
    }

    fun storedJson(list: List<OutboxAttachment>): JSONArray {
        val arr = JSONArray()
        for (a in list) {
            arr.put(
                JSONObject()
                    .put("name", a.name)
                    .put("path", a.path)
                    .put("mime", a.mime.ifBlank { UploadLimits.DEFAULT_MIME })
                    .apply {
                        a.stagedUpload?.let { put("staged_upload", it) }
                        if (a.ref.isNotBlank()) put("ref", a.ref)
                    }
            )
        }
        return arr
    }

    fun parseStored(arr: JSONArray?): List<OutboxAttachment> {
        if (arr == null) return emptyList()
        val out = ArrayList<OutboxAttachment>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val path = o.optString("path", "").trim()
            val name = o.optString("name", "").trim().ifBlank { path.substringAfterLast('/').substringAfterLast('\\') }
            if (path.isBlank() && name.isBlank()) continue
            val staged = when (val v = o.opt("staged_upload")) {
                null, JSONObject.NULL -> null
                is String -> v.takeIf { it.isNotBlank() }
                else -> v.toString()
            }
            out.add(
                OutboxAttachment(
                    name = name.ifBlank { "附件" },
                    path = path,
                    mime = o.optString("mime", UploadLimits.DEFAULT_MIME).ifBlank { UploadLimits.DEFAULT_MIME },
                    stagedUpload = staged,
                    ref = o.optString("ref", "").trim(),
                )
            )
        }
        return out
    }

    /** Extract attachment display names from a resume snapshot message row. */
    fun namesOf(o: JSONObject?): List<String> {
        if (o == null) return emptyList()
        val arr = o.optJSONArray("attachments")
            ?: o.optJSONObject("metadata")?.optJSONArray("attachments")
            ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val v = arr.opt(i) ?: continue
            when (v) {
                is JSONObject -> {
                    val n = v.optString("name", "").ifBlank {
                        v.optString("path", "").substringAfterLast('/').substringAfterLast('\\')
                    }
                    if (n.isNotBlank()) out.add(n)
                }
                is String -> if (v.isNotBlank()) out.add(v)
            }
        }
        return out
    }
}
