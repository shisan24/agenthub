package com.tangxy.agenthub.data

import okio.ByteString.Companion.decodeBase64
import org.json.JSONArray
import org.json.JSONObject

data class FileEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long? = null,
    val mimeType: String? = null,
)

data class FileListing(
    val path: String,
    val parent: String? = null,
    val entries: List<FileEntry> = emptyList(),
)

data class FileReadResult(
    val name: String,
    val path: String,
    val size: Long?,
    val mimeType: String,
    val dataUrl: String,
)

data class FileCrumb(val label: String, val path: String)

enum class FilePreviewKind { TEXT, IMAGE, BINARY, TOO_LARGE }

/** Pure parsing for GET /api/files and /api/files/read (protocol-v2 §3.5). */
object FilesJson {

    fun parseListing(body: String): FileListing? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val path = root.optString("path", "")
        val parent = if (!root.has("parent") || root.isNull("parent")) null else root.optString("parent", "").takeIf { it.isNotBlank() }
        val out = ArrayList<FileEntry>()
        val arr = root.optJSONArray("entries")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name", "").ifBlank { o.optString("path", "").substringAfterLast('/').substringAfterLast('\\') }
                val p = o.optString("path", "")
                if (p.isBlank() && name.isBlank()) continue
                val size = when (val v = o.opt("size")) {
                    is Number -> v.toLong()
                    is String -> v.trim().toLongOrNull()
                    else -> null
                }
                val mime = if (!o.has("mime_type") || o.isNull("mime_type")) null else o.optString("mime_type", "").takeIf { it.isNotBlank() }
                out.add(
                    FileEntry(
                        name = name.ifBlank { p },
                        path = p.ifBlank { name },
                        isDirectory = o.optBoolean("is_directory", false),
                        size = size,
                        mimeType = mime,
                    )
                )
            }
        }
        return FileListing(path = path, parent = parent, entries = sorted(out))
    }

    fun parseRead(body: String): FileReadResult? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val dataUrl = root.optString("data_url", "")
        if (dataUrl.isBlank()) return null
        return FileReadResult(
            name = root.optString("name", ""),
            path = root.optString("path", ""),
            size = when (val v = root.opt("size")) {
                is Number -> v.toLong()
                is String -> v.trim().toLongOrNull()
                else -> null
            },
            mimeType = root.optString("mime_type", "application/octet-stream"),
            dataUrl = dataUrl,
        )
    }

    /** Directories first, then case-insensitive name (matches the web FilesScreen ordering). */
    fun sorted(entries: List<FileEntry>): List<FileEntry> =
        entries.sortedWith(
            compareByDescending<FileEntry> { it.isDirectory }
                .thenBy { it.name.lowercase() }
        )
}

/** data URL decoding without touching disk or Android framework APIs. */
object DataUrl {
    fun decode(dataUrl: String): ByteArray? {
        val comma = dataUrl.indexOf(',')
        if (comma < 0) return null
        val head = dataUrl.substring(0, comma)
        val body = dataUrl.substring(comma + 1).trim()
        return if (head.contains(";base64", ignoreCase = true)) {
            runCatching { body.decodeBase64()?.toByteArray() }.getOrNull()
        } else {
            runCatching { java.net.URLDecoder.decode(body, "UTF-8").toByteArray(Charsets.UTF_8) }.getOrNull()
        }
    }

    fun decodeText(dataUrl: String): String? = decode(dataUrl)?.toString(Charsets.UTF_8)
}

/** Size/MIME gates for file preview: text <=512KB, raster image <=2MB, everything else unsupported. */
object PreviewPolicy {
    const val TEXT_LIMIT = 512L * 1024L
    const val IMAGE_LIMIT = 2L * 1024L * 1024L

    private val TEXT_EXT = setOf(
        "txt", "md", "markdown", "json", "jsonl", "js", "mjs", "cjs", "ts", "tsx", "jsx",
        "css", "scss", "less", "html", "htm", "xml", "svg", "py", "rb", "go", "rs", "java",
        "kt", "kts", "swift", "c", "h", "cc", "cpp", "hpp", "cs", "php", "sh", "bash", "zsh",
        "ps1", "bat", "cmd", "sql", "yml", "yaml", "toml", "ini", "cfg", "conf", "env", "log",
        "csv", "tsv", "vue", "svelte", "astro", "lua", "r", "pl", "dockerfile", "gitignore",
        "editorconfig", "gradle", "properties", "pro", "rules",
    )
    private val IMAGE_EXT = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")

    fun extension(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val dot = base.lastIndexOf('.')
        return if (dot > 0 && dot < base.length - 1) base.substring(dot + 1).lowercase() else ""
    }

    fun isText(name: String, mime: String?): Boolean {
        val m = mime.orEmpty().trim().lowercase()
        if (m.startsWith("image/svg")) return true
        if (m.startsWith("text/") || m == "application/json" || m == "application/xml" ||
            m == "application/javascript" || m == "application/x-javascript" ||
            m == "application/x-yaml" || m == "application/yaml"
        ) return true
        return extension(name) in TEXT_EXT
    }

    fun isImage(name: String, mime: String?): Boolean {
        val m = mime.orEmpty().trim().lowercase()
        if (m.startsWith("image/") && !m.startsWith("image/svg")) return true
        return m.isEmpty() && extension(name) in IMAGE_EXT || extension(name) in IMAGE_EXT
    }

    fun decide(name: String, mime: String?, size: Long?): FilePreviewKind {
        val text = isText(name, mime)
        val image = !text && isImage(name, mime)
        // Unknown size is treated as too large: never download an unbounded file for preview.
        if (image) return if (size == null || size > IMAGE_LIMIT) FilePreviewKind.TOO_LARGE else FilePreviewKind.IMAGE
        if (text) return if (size == null || size > TEXT_LIMIT) FilePreviewKind.TOO_LARGE else FilePreviewKind.TEXT
        return FilePreviewKind.BINARY
    }

    fun limitFor(kind: FilePreviewKind): Long = when (kind) {
        FilePreviewKind.TEXT -> TEXT_LIMIT
        FilePreviewKind.IMAGE -> IMAGE_LIMIT
        else -> 0L
    }

    /** Hard cap on the whole /api/files/read response body (base64 data_url + JSON overhead). */
    const val MAX_READ_RESPONSE_BYTES: Long = 4L * 1024L * 1024L

    /**
     * Validates a file preview response against the kind's decoded-size limit.
     * Returns an error message when it must be rejected, or null when it fits.
     */
    fun checkRead(
        kind: FilePreviewKind,
        declaredSize: Long?,
        dataUrl: String,
        decodedSize: Long?,
    ): String? {
        val limit = limitFor(kind)
        if (limit <= 0L) return "不支持预览"
        if (declaredSize != null && declaredSize > limit) return "文件过大，不支持预览"
        // base64 is 4/3 of raw bytes; URL-encoded text can be ~3x. Leave header overhead.
        val maxChars = limit * 3L + 512L
        if (dataUrl.length > maxChars) return "文件过大，不支持预览"
        if (decodedSize != null && decodedSize > limit) return "文件过大，不支持预览"
        return null
    }

    fun formatSize(bytes: Long?): String {
        val n = bytes ?: return ""
        if (n < 1024) return "$n B"
        if (n < 1024 * 1024) return String.format(java.util.Locale.US, if (n < 10240) "%.1f KB" else "%.0f KB", n / 1024.0)
        return String.format(java.util.Locale.US, "%.1f MB", n / 1024.0 / 1024.0)
    }
}

/** Reads a response body with a hard byte cap so a huge /api/files/read cannot exhaust memory. */
object BoundedBody {
    fun read(source: okio.Source, maxBytes: Long): String {
        val out = okio.Buffer()
        val chunk = okio.Buffer()
        var total = 0L
        while (true) {
            val n = source.read(chunk, 8L * 1024L)
            if (n < 0L) break
            total += n
            if (total > maxBytes) throw HubException("文件过大，不支持预览")
            out.write(chunk, n)
        }
        return out.readString(Charsets.UTF_8)
    }
}

/** Clickable breadcrumb segments derived from a Windows or POSIX path. */
object FileBreadcrumbs {
    private val DRIVE = Regex("^[A-Za-z]:")

    fun build(path: String): List<FileCrumb> {
        val p = path.trim()
        if (p.isEmpty()) return emptyList()
        val hasBackslash = p.contains('\\')
        val sep = if (hasBackslash) "\\" else "/"
        val drive = if (hasBackslash && DRIVE.containsMatchIn(p)) p.take(2) else null
        val rest = if (drive != null) p.substring(2) else p
        val parts = rest.split('\\', '/').filter { it.isNotEmpty() }
        val out = ArrayList<FileCrumb>()
        var cur: String
        when {
            drive != null -> {
                out.add(FileCrumb(drive, drive))
                cur = drive
            }
            p.startsWith("/") -> {
                out.add(FileCrumb("/", "/"))
                cur = "/"
            }
            else -> cur = ""
        }
        for (part in parts) {
            cur = when {
                cur.isEmpty() -> part
                cur == "/" -> "/$part"
                else -> cur + sep + part
            }
            out.add(FileCrumb(part, cur))
        }
        return out
    }
}
