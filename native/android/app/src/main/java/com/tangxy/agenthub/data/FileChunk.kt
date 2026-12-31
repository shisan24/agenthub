package com.tangxy.agenthub.data

import okio.ByteString.Companion.decodeBase64
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharsetDecoder
import java.nio.charset.CoderResult
import java.nio.charset.CodingErrorAction

/** Preview mode picked for a file entry. M17: text > 500KB is chunk-previewed via /hub/files/read-chunk. */
enum class PreviewMode { TEXT_LEGACY, TEXT_CHUNK, IMAGE, BINARY, TOO_LARGE }

/** One chunk returned by GET /hub/files/read-chunk?path=&offset=&limit=&profile=. */
data class ChunkData(
    val bytes: ByteArray,
    val offset: Long,
    val nextOffset: Long,
    val eof: Boolean,
    val totalSize: Long?,
    val contentType: String?,
)

/** Result of a single chunk request: decoded chunk, "old Hub" unsupported, or a retryable error. */
sealed class ChunkFetch {
    data class Ok(val data: ChunkData) : ChunkFetch()
    object Unsupported : ChunkFetch()
    data class Error(val status: Int?, val detail: String) : ChunkFetch()
}

/** Progress of the chunked preview loop (pure, drives the UI's truncation/cap hints). */
data class ChunkProgress(
    val loaded: Long = 0L,
    val nextOffset: Long = 0L,
    val totalSize: Long? = null,
    val eof: Boolean = false,
    val capped: Boolean = false,
)

/**
 * Pure logic for M17 large-text chunk preview + save naming. Mirrors the web FilesScreen
 * (TEXT_PREVIEW_LIMIT 500KB / CHUNK_SIZE 128KB / CHUNK_MAX 1MB / LEGACY_FALLBACK_MAX 2MB).
 */
object FileChunk {
    const val TEXT_THRESHOLD = 500L * 1024L
    const val CHUNK_SIZE = 131072
    const val CHUNK_MAX = 1024 * 1024
    const val LEGACY_FALLBACK_MAX = 2L * 1024L * 1024L

    /** Hard cap for one chunk response body: 128KB base64 (~175KB) + JSON overhead. */
    const val MAX_CHUNK_RESPONSE_BYTES = 512L * 1024L

    /**
     * The Compose Text node re-lays out its whole string when the text changes, so only this many
     * chars are rendered; copy/save still use the full loaded preview (up to CHUNK_MAX).
     */
    const val DISPLAY_MAX_CHARS = 60_000

    fun displaySlice(text: String): String =
        if (text.length <= DISPLAY_MAX_CHARS) text else text.substring(0, DISPLAY_MAX_CHARS)

    fun displaySliced(text: String): Boolean = text.length > DISPLAY_MAX_CHARS

    /** Hint appended when the rendered text is shorter than what was loaded. */
    fun displaySlicedHint(): String = "界面仅显示前 ${DISPLAY_MAX_CHARS / 1000} 千字，复制/保存为已加载的全部内容"

    /**
     * Which preview path a file takes. Text with a known size > 500KB goes chunked (any size);
     * unknown-size text stays TOO_LARGE (never download an unbounded file); the rest matches
     * [PreviewPolicy.decide].
     */
    fun previewMode(name: String, mime: String?, size: Long?): PreviewMode {
        if (PreviewPolicy.isText(name, mime)) {
            if (size == null) return PreviewMode.TOO_LARGE
            return if (size > TEXT_THRESHOLD) PreviewMode.TEXT_CHUNK else PreviewMode.TEXT_LEGACY
        }
        if (PreviewPolicy.isImage(name, mime)) {
            return if (size == null || size > PreviewPolicy.IMAGE_LIMIT) PreviewMode.TOO_LARGE else PreviewMode.IMAGE
        }
        return PreviewMode.BINARY
    }

    /** Old Hub (no chunk endpoint) can still whole-file read text up to 2MB. */
    fun legacyFallbackAllowed(size: Long?): Boolean = size != null && size in 0..LEGACY_FALLBACK_MAX

    /**
     * Parses a /hub/files/read-chunk response. 404 → Unsupported; 2xx non-JSON (old Hub serving an
     * HTML page) → Unsupported; JSON ok:false with detail/error → Error; ok:false without detail or
     * missing data_b64 → Unsupported; bad base64 → Error. [ChunkFetch.Error.detail] is the raw
     * server detail (may be empty); render it through [statusText].
     */
    fun parse(status: Int, contentType: String?, body: String, requestOffset: Long = 0L): ChunkFetch {
        if (status == 404) return ChunkFetch.Unsupported
        val okStatus = status in 200..299
        val ct = contentType.orEmpty().lowercase()
        val trimmed = body.trimStart()
        val root = if (ct.contains("json") || trimmed.startsWith("{")) {
            runCatching { JSONObject(body) }.getOrNull()
        } else null
        if (root == null) {
            if (okStatus) return ChunkFetch.Unsupported
            return ChunkFetch.Error(status, "")
        }
        if (!okStatus) return ChunkFetch.Error(status, detailOf(root))
        val hasOk = root.has("ok")
        if (hasOk && !root.optBoolean("ok", true)) {
            val d = detailOf(root)
            return if (d.isNotBlank()) ChunkFetch.Error(status, d) else ChunkFetch.Unsupported
        }
        if (!root.has("data_b64")) return ChunkFetch.Unsupported
        val raw = root.optString("data_b64", "")
        val clean = raw.filterNot { it.isWhitespace() }
        val bytes: ByteArray = if (clean.isEmpty()) {
            ByteArray(0)
        } else {
            runCatching { clean.decodeBase64()?.toByteArray() }.getOrNull()
                ?: return ChunkFetch.Error(null, "分块内容解码失败")
        }
        val respOffset = longOf(root, "offset")?.takeIf { it >= 0L } ?: requestOffset
        val next = longOf(root, "next_offset")?.takeIf { it >= respOffset } ?: (respOffset + bytes.size)
        val total = longOf(root, "total_size")?.takeIf { it >= 0L }
        val ctype = if (root.isNull("content_type")) null else root.optString("content_type", "").takeIf { it.isNotBlank() }
        return ChunkFetch.Ok(
            ChunkData(
                bytes = bytes,
                offset = respOffset,
                nextOffset = next,
                eof = root.optBoolean("eof", false),
                totalSize = total,
                contentType = ctype,
            )
        )
    }

    private fun longOf(o: JSONObject, key: String): Long? = when (val v = o.opt(key)) {
        is Number -> v.toLong()
        is String -> v.trim().toLongOrNull()
        else -> null
    }

    private fun detailOf(o: JSONObject): String {
        val d = if (o.isNull("detail")) "" else o.optString("detail", "")
        val e = if (o.isNull("error")) "" else o.optString("error", "")
        return (d.ifBlank { e }).trim().take(120)
    }

    /** Web chunkErrorText: 401/403 → re-login hint; otherwise "读取失败 N：detail". */
    fun statusText(status: Int?, detail: String?): String {
        if (status == 401 || status == 403) return "登录已过期，请重新登录后重试"
        val head = if (status != null) "读取失败 $status" else "读取失败"
        val d = detail.orEmpty().trim()
        return (if (d.isNotBlank()) "$head：$d" else head).take(140)
    }

    /** UI hint text shown above/below the preview. */
    fun truncationNotice(progress: ChunkProgress, fileSize: Long?): String? {
        if (progress.capped) {
            val total = progress.totalSize ?: fileSize
            val totalText = total?.let { "（文件共 ${PreviewPolicy.formatSize(it)}）" } ?: ""
            return "仅预览前 1MB，已截断$totalText"
        }
        if (progress.eof) {
            val total = progress.totalSize ?: fileSize
            return "已加载全部 ${PreviewPolicy.formatSize(progress.loaded)}" + (total?.let { "（共 ${PreviewPolicy.formatSize(it)}）" } ?: "")
        }
        return "已加载 ${PreviewPolicy.formatSize(progress.loaded)}" + ((progress.totalSize ?: fileSize)?.let { " / ${PreviewPolicy.formatSize(it)}" } ?: "")
    }
}

/** Progress transitions for the chunk loop. */
object ChunkLoop {
    /** Applies a received chunk; reaching 1MB without eof marks the preview capped (truncated). */
    fun after(prev: ChunkProgress, chunk: ChunkData): ChunkProgress {
        val next = chunk.nextOffset
        val total = chunk.totalSize ?: prev.totalSize
        val capped = !chunk.eof && next >= FileChunk.CHUNK_MAX
        return ChunkProgress(loaded = next, nextOffset = next, totalSize = total, eof = chunk.eof, capped = capped)
    }

    /** More chunks can be fetched while not at EOF, not capped and the cursor actually moved. */
    fun canContinue(p: ChunkProgress): Boolean = !p.eof && !p.capped && p.nextOffset > 0L

    /** A non-eof chunk that did not advance the cursor would loop forever; treat as an error. */
    fun isStuck(prev: ChunkProgress, chunk: ChunkData): Boolean = !chunk.eof && chunk.nextOffset <= prev.nextOffset
}

/**
 * Incremental UTF-8 decoder across chunk boundaries. java.nio's CharsetDecoder leaves an incomplete
 * trailing multi-byte sequence in its input buffer (it does NOT buffer it itself), so this class
 * carries those leftover bytes into the next chunk. Malformed bytes become U+FFFD, like the web's
 * TextDecoder("utf-8", {fatal:false}).
 */
class Utf8ChunkDecoder {
    private val decoder: CharsetDecoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var pending: ByteArray = ByteArray(0)

    fun decode(bytes: ByteArray, endOfInput: Boolean): String {
        val sb = StringBuilder()
        val combined = if (pending.isEmpty()) bytes else pending + bytes
        val input = ByteBuffer.wrap(combined)
        val out = CharBuffer.allocate(8192)
        while (true) {
            val res: CoderResult = decoder.decode(input, out, endOfInput)
            out.flip()
            sb.append(out)
            out.clear()
            if (res.isOverflow) continue
            break
        }
        pending = if (!endOfInput && input.remaining() > 0) {
            ByteArray(input.remaining()).also { input.get(it) }
        } else {
            ByteArray(0)
        }
        if (endOfInput) {
            while (true) {
                val res = decoder.flush(out)
                out.flip()
                sb.append(out)
                out.clear()
                if (res.isOverflow) continue
                break
            }
        }
        return sb.toString()
    }
}

/** Accumulates chunks into preview text + progress (used by FilesScreen and tests). */
class ChunkAccumulator {
    private val decoder = Utf8ChunkDecoder()
    private val sb = StringBuilder()

    var progress: ChunkProgress = ChunkProgress()
        private set

    /** Returns the progress after the chunk, or null when the chunk was stuck (no advance, no eof). */
    fun append(chunk: ChunkData): ChunkProgress? {
        val prev = progress
        if (ChunkLoop.isStuck(prev, chunk)) return null
        sb.append(decoder.decode(chunk.bytes, chunk.eof))
        progress = ChunkLoop.after(prev, chunk)
        return progress
    }

    fun text(): String = sb.toString()

    val truncated: Boolean
        get() = progress.capped
}

/**
 * Save-side naming rules (MediaStore Downloads / Pictures): strip characters MediaStore/Windows
 * reject, never overwrite (append " (n)" before the extension), and build the relative paths.
 */
object SaveNames {
    const val DOWNLOAD_SUBDIR = "AgentHub"
    const val PICTURE_SUBDIR = "AgentHub"
    private const val MAX_NAME_LEN = 120
    private const val ILLEGAL = "<>:\"/\\|?*"

    /** Sanitises a remote file name for MediaStore; keeps Unicode, drops path/illegal/control chars. */
    fun sanitize(raw: String, fallback: String = "download.txt"): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
        val sb = StringBuilder(base.length)
        var lastSpace = false
        for (ch in base) {
            val bad = ch.code < 0x20 || ch.code == 0x7F || ch in ILLEGAL
            val c = if (bad) '_' else ch
            if (c == ' ' || c == '\t') {
                if (!lastSpace && sb.isNotEmpty()) sb.append(' ')
                lastSpace = true
            } else {
                sb.append(c)
                lastSpace = false
            }
        }
        var name = sb.toString().trim().trimEnd('.', ' ')
        name = name.trimStart('.')
        if (name.isBlank() || name.all { it == '_' }) return fallback
        return capLength(name)
    }

    /** "a.txt", 2 → "a (2).txt"; index <= 0 returns the name unchanged. */
    fun withIndex(name: String, index: Int): String {
        if (index <= 0) return name
        val dot = name.lastIndexOf('.')
        return if (dot > 0 && dot < name.length - 1) {
            val stem = name.substring(0, dot)
            val ext = name.substring(dot)
            "${capStem(stem, index)} (${index})$ext"
        } else {
            "${capStem(name, index)} (${index})"
        }
    }

    private fun capStem(stem: String, index: Int): String {
        val suffix = " (${index})"
        val max = MAX_NAME_LEN - suffix.length - 12
        return if (stem.length > max) stem.take(max) else stem
    }

    private fun capLength(name: String): String {
        if (name.length <= MAX_NAME_LEN) return name
        val dot = name.lastIndexOf('.')
        return if (dot > 0 && name.length - dot <= 12) {
            val ext = name.substring(dot)
            name.substring(0, MAX_NAME_LEN - ext.length) + ext
        } else {
            name.take(MAX_NAME_LEN)
        }
    }

    /** MediaStore RELATIVE_PATH for saved text files. */
    fun downloadsRelative(sub: String = DOWNLOAD_SUBDIR): String = "Download/$sub"

    /** MediaStore RELATIVE_PATH for saved images (task: Pictures/AgentHub). */
    fun picturesRelative(sub: String = PICTURE_SUBDIR): String = "Pictures/$sub"

    /** MIME for a saved file, from its extension, falling back to the preview's mime. */
    fun mimeFor(name: String, fallback: String? = null): String {
        val ext = PreviewPolicy.extension(name)
        val known = when (ext) {
            "txt", "log", "csv", "tsv" -> "text/plain"
            "md", "markdown" -> "text/markdown"
            "json", "jsonl" -> "application/json"
            "html", "htm" -> "text/html"
            "xml" -> "application/xml"
            "yaml", "yml" -> "application/x-yaml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "svg" -> "image/svg+xml"
            "pdf" -> "application/pdf"
            else -> ""
        }
        return known.ifBlank { fallback?.takeIf { it.isNotBlank() } ?: "application/octet-stream" }
    }
}
