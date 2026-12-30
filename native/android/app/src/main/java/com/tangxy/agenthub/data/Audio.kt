package com.tangxy.agenthub.data

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * M10 voice input (STT) and assistant read-aloud (TTS) pure logic.
 *
 * Everything here is plain Kotlin (no Android framework types) so it is covered by JVM unit tests.
 * Wire contract (verified against the gateway's `web_routers/audio.py` and the web client
 * `store.ts:3174` / `next/ChatScreen.tsx:668`):
 *
 *  - `POST /api/audio/transcribe?profile=<p>` body `{"data_url":"data:<mime>;base64,...","mime_type":"audio/mp4"}`
 *    → 200 `{"ok":true,"transcript":"…","provider":"local"}`; errors use `detail` (400/413) or
 *    gateway JSON `{error, detail}` (401/403/…).
 *  - `POST /api/audio/speak?profile=<p>` body `{"text":"…"}`
 *    → 200 `{"ok":true,"data_url":"data:audio/mpeg;base64,…","mime_type":"audio/mpeg","provider":…}`.
 */
object AudioLimits {
    /** Client-side cap for one recording (the server accepts up to 25MB; 60s AAC is well under). */
    const val MAX_RECORD_BYTES: Long = 8L * 1024L * 1024L
    const val MAX_RECORD_SECONDS: Int = 60

    fun isTooLarge(size: Long): Boolean = size > MAX_RECORD_BYTES
}

/** Recording timer helpers (monotonic elapsed millis since start). */
object AudioRec {
    const val MAX_MS: Long = AudioLimits.MAX_RECORD_SECONDS * 1000L

    /** "0:07" / "1:00" — elapsed recording time. */
    fun formatElapsed(elapsedMs: Long): String {
        val total = (elapsedMs.coerceAtLeast(0L) / 1000L).toInt()
        return String.format(Locale.US, "%d:%02d", total / 60, total % 60)
    }

    /** True when recording reached the 60s cap and must stop automatically. */
    fun autoStop(elapsedMs: Long): Boolean = elapsedMs >= MAX_MS

    fun remainingMs(elapsedMs: Long): Long = (MAX_MS - elapsedMs).coerceAtLeast(0L)

    /** "录音中 0:07 / 最长 60 秒" status line. */
    fun recordingLabel(elapsedMs: Long): String =
        "录音中 ${formatElapsed(elapsedMs)} / 最长 ${AudioLimits.MAX_RECORD_SECONDS} 秒"
}

/** Minimal standard Base64 (RFC 4648, with padding; '-'/'_' tolerated on decode). */
object AudioCodec {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun encode(bytes: ByteArray): String {
        val sb = StringBuilder((bytes.size + 2) / 3 * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else -1
            val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else -1
            sb.append(ALPHABET[b0 shr 2])
            sb.append(ALPHABET[((b0 and 0x03) shl 4) or (if (b1 >= 0) b1 shr 4 else 0)])
            sb.append(if (b1 >= 0) ALPHABET[((b1 and 0x0F) shl 2) or (if (b2 >= 0) b2 shr 6 else 0)] else '=')
            sb.append(if (b2 >= 0) ALPHABET[b2 and 0x3F] else '=')
            i += 3
        }
        return sb.toString()
    }

    /** Returns null for malformed input (bad charset, stray '=', impossible length). */
    fun decode(text: String): ByteArray? {
        val s = text.filterNot { it.isWhitespace() }
        if (s.isEmpty()) return ByteArray(0)
        if (s.length % 4 == 1) return null
        val n = s.length
        val vals = IntArray(n)
        for (idx in 0 until n) {
            val ch = s[idx]
            if (ch == '=') {
                if (idx < n - 2) return null
                vals[idx] = -1
                continue
            }
            val v = valueOf(ch)
            if (v < 0) return null
            vals[idx] = v
        }
        val out = ByteArrayOutputStream(n / 4 * 3 + 3)
        var i = 0
        while (i < n) {
            val c0 = vals[i]
            val c1 = if (i + 1 < n) vals[i + 1] else -1
            val c2 = if (i + 2 < n) vals[i + 2] else -1
            val c3 = if (i + 3 < n) vals[i + 3] else -1
            if (c0 < 0 || c1 < 0) return null
            if (c2 < 0 && c3 >= 0) return null
            out.write((c0 shl 2) or (c1 shr 4))
            if (c2 >= 0) {
                out.write(((c1 and 0x0F) shl 4) or (c2 shr 2))
                if (c3 >= 0) out.write(((c2 and 0x03) shl 6) or c3)
            }
            i += 4
        }
        return out.toByteArray()
    }

    private fun valueOf(ch: Char): Int = when (ch) {
        in 'A'..'Z' -> ch - 'A'
        in 'a'..'z' -> ch - 'a' + 26
        in '0'..'9' -> ch - '0' + 52
        '+', '-' -> 62
        '/', '_' -> 63
        else -> -1
    }
}

data class AudioPayload(val mime: String, val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean =
        other is AudioPayload && mime == other.mime && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = 31 * mime.hashCode() + bytes.contentHashCode()
}

object AudioDataUrl {
    /** MediaRecorder MPEG_4 container (AAC) — the server maps `audio/mp4` → `.mp4`. */
    const val MIME_MP4 = "audio/mp4"

    fun normalizeMime(raw: String?): String {
        val m = raw.orEmpty().substringBefore(';').trim().lowercase()
        return if (m.startsWith("audio/")) m else MIME_MP4
    }

    /** `data:<mime>;base64,<payload>` */
    fun build(mime: String, bytes: ByteArray): String =
        "data:${normalizeMime(mime)};base64,${AudioCodec.encode(bytes)}"

    /** Decodes a `data:<mime>;base64,...` URL (TTS reply, or a recorded clip in tests). Null if malformed/empty. */
    fun decode(dataUrl: String?): AudioPayload? {
        val s = dataUrl?.trim().orEmpty()
        if (!s.startsWith("data:")) return null
        val comma = s.indexOf(',')
        if (comma < 0) return null
        val header = s.substring(5, comma)
        if (!header.endsWith(";base64")) return null
        val mime = header.removeSuffix(";base64").substringBefore(';').trim().lowercase()
        if (!mime.startsWith("audio/")) return null
        val bytes = AudioCodec.decode(s.substring(comma + 1)) ?: return null
        if (bytes.isEmpty()) return null
        return AudioPayload(mime, bytes)
    }
}

/** Appending a transcript to the (editable, never auto-sent) input box. */
object Transcript {
    fun append(existing: String, transcript: String): String {
        val add = transcript.trim()
        if (add.isEmpty()) return existing
        if (existing.isEmpty()) return existing + add
        return if (existing.last().isWhitespace()) existing + add else existing + " " + add
    }
}

/** Text prepared for read-aloud: code blocks dropped, light markdown unwrapped, capped at 4000 chars. */
object SpeechText {
    const val MAX_CHARS: Int = 4000

    private val FENCE = Regex("(?s)```.*?```")
    private val IMAGE = Regex("!\\[[^\\]]*\\]\\([^)]*\\)")
    private val LINK = Regex("\\[([^\\]]+)\\]\\([^)]*\\)")
    private val INLINE_CODE = Regex("`([^`\\n]*)`")
    private val HEADING = Regex("(?m)^#{1,6}\\s+")
    private val BOLD = Regex("(\\*\\*|__)(.+?)\\1")
    private val MULTI_BLANK = Regex("\\n{3,}")

    fun clean(raw: String): String? {
        var s = raw.replace("\r\n", "\n").replace('\r', '\n')
        s = FENCE.replace(s, " ")
        s = IMAGE.replace(s, " ")
        s = LINK.replace(s) { it.groupValues[1] }
        s = INLINE_CODE.replace(s) { it.groupValues[1] }
        s = HEADING.replace(s, "")
        s = BOLD.replace(s) { it.groupValues[2] }
        s = s.lines().joinToString("\n") { it.trimEnd() }
        s = MULTI_BLANK.replace(s, "\n\n").trim()
        if (s.isEmpty()) return null
        if (s.length <= MAX_CHARS) return s
        var cut = MAX_CHARS
        if (cut > 0 && Character.isHighSurrogate(s[cut - 1])) cut -= 1
        return s.substring(0, cut).trimEnd().ifEmpty { null }
    }
}

/** Response parsing + Chinese error text for the `/api/audio` endpoints. */
object AudioApi {
    private val NOT_AVAILABLE = Regex(
        "(?i)(not configured|no (stt|tts|transcription|speech) provider|no provider|no transcription|not available|not enabled|unavailable|not supported|未配置|未启用)"
    )

    /** Transcript from a 200 body; `""` means silence (server maps empty-transcript to ok). Null = malformed. */
    fun parseTranscript(body: String?): String? {
        val o = runCatching { JSONObject(body.orEmpty()) }.getOrNull() ?: return null
        if (!o.optBoolean("ok", true)) return null
        if (!o.has("transcript")) return null
        val t = o.opt("transcript")
        if (t == null || t == JSONObject.NULL) return ""
        if (t !is String) return null
        return t.trim()
    }

    /** `data_url` from a 200 speak body; null when missing/not a base64 audio data URL. */
    fun parseDataUrl(body: String?): String? {
        val o = runCatching { JSONObject(body.orEmpty()) }.getOrNull() ?: return null
        if (!o.optBoolean("ok", true)) return null
        val url = o.optString("data_url", "").trim()
        return if (AudioDataUrl.decode(url) != null) url else null
    }

    fun transcribeErrorMessage(code: Int, body: String?, retryAfter: String? = null): String =
        message(code, body, retryAfter, speak = false)

    fun speakErrorMessage(code: Int, body: String?, retryAfter: String? = null): String =
        message(code, body, retryAfter, speak = true)

    private fun message(code: Int, body: String?, retryAfter: String?, speak: Boolean): String {
        val kind = if (speak) "朗读" else "转写"
        val detail = HubApi.parseDetail(body)?.trim().orEmpty()
        val short = detail.take(80)
        return when {
            code == 401 -> "登录已失效，请重新登录"
            code == 403 -> "请求被拒绝（403）" + if (short.isEmpty()) "" else "：$short"
            code == 404 -> "这台电脑的 Hermes 不支持语音$kind（404），请升级后再试"
            code == 408 -> "语音$kind 超时，请检查网络后重试"
            code == 409 -> "上一次语音请求还没处理完，请稍后再试"
            code == 429 -> HubApi.httpErrorMessage(code, body, retryAfter)
            code == 413 -> if (speak) "要朗读的文字太长，请缩短后再试" else "录音太大，无法转写，请缩短录音后再试"
            code == 502 -> "电脑上的 Hermes 服务没有运行，请先启动"
            code == 503 -> "电脑上的 Hermes 服务暂时不可用，请稍后重试"
            code == 500 -> "电脑上的语音服务出错（500），请稍后重试"
            code in 400..499 -> detailMessage(code, detail, short, speak)
            else -> "语音$kind 失败（HTTP $code）"
        }
    }

    private fun detailMessage(code: Int, detail: String, short: String, speak: Boolean): String {
        val d = detail.lowercase()
        if (detail.isNotEmpty() && NOT_AVAILABLE.containsMatchIn(detail)) {
            return if (speak) {
                "电脑上没有配置语音朗读（TTS），请先在电脑端 Hermes 中配置后再试"
            } else {
                "电脑上没有配置语音转写（STT），请先在电脑端 Hermes 中配置后再试"
            }
        }
        if (speak) {
            if (d.contains("text is required")) return "没有可朗读的文字"
            return if (short.isEmpty()) "朗读失败（$code）" else "朗读失败：$short"
        }
        return when {
            d.contains("invalid audio payload") || d.contains("valid base64") ||
                d.contains("must be base64") -> "录音数据无效，请重试"
            d.contains("must be an audio recording") -> "录音格式不受支持，请重试"
            d.contains("recording is empty") -> "录音内容为空，请重试"
            d.contains("recording is too large") -> "录音太大，无法转写，请缩短录音后再试"
            short.isEmpty() -> "转写失败（$code）"
            else -> "转写失败：$short"
        }
    }
}
