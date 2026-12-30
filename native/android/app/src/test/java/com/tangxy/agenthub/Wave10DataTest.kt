package com.tangxy.agenthub

import com.tangxy.agenthub.data.AudioApi
import com.tangxy.agenthub.data.AudioCodec
import com.tangxy.agenthub.data.AudioDataUrl
import com.tangxy.agenthub.data.AudioLimits
import com.tangxy.agenthub.data.AudioRec
import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.data.HubException
import com.tangxy.agenthub.data.SpeechText
import com.tangxy.agenthub.data.Transcript
import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.ServerSocket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class Wave10DataTest {

    private val noCookies = object : okhttp3.CookieJar {
        override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<Cookie>) = Unit
        override fun loadForRequest(url: okhttp3.HttpUrl): List<Cookie> = emptyList()
    }

    // ------------------------------------------------------------ data URL / base64

    @Test
    fun dataUrl_buildsStandardBase64RoundTrip() {
        val bytes = byteArrayOf(0, 1, 2, 3, 0x7F, 0x80.toByte(), 0xFF.toByte(), 0x18, 0x66, 0x74, 0x79, 0x70)
        val url = AudioDataUrl.build("audio/mp4", bytes)
        assertTrue(url.startsWith("data:audio/mp4;base64,"))
        assertTrue(url.endsWith(Base64.getEncoder().encodeToString(bytes)))
        val decoded = AudioDataUrl.decode(url)
        assertNotNull(decoded)
        assertEquals("audio/mp4", decoded!!.mime)
        assertTrue(decoded.bytes.contentEquals(bytes))
        assertEquals(url, AudioDataUrl.build(" Audio/MP4 ", bytes))
    }

    @Test
    fun base64_roundTripsEveryLengthAndMatchesJdk() {
        val src = ByteArray(40) { (it * 37 + 11).toByte() }
        for (len in 0..src.size) {
            val part = src.copyOf(len)
            val enc = AudioCodec.encode(part)
            assertEquals(Base64.getEncoder().encodeToString(part), enc)
            assertTrue(AudioCodec.decode(enc)!!.contentEquals(part))
        }
    }

    @Test
    fun base64_decodeToleratesWhitespaceUrlSafeAndMissingPadding() {
        val bytes = "voice".toByteArray()
        val enc = AudioCodec.encode(bytes)
        assertTrue(AudioCodec.decode("$enc\n")!!.contentEquals(bytes))
        assertTrue(AudioCodec.decode(enc.trimEnd('='))!!.contentEquals(bytes))
        // url-safe '-' / '_' accepted as '+' / '/'
        assertEquals("+/8=", AudioCodec.encode(byteArrayOf(0xFB.toByte(), 0xFF.toByte())))
        assertTrue(AudioCodec.decode("-_8")!!.contentEquals(AudioCodec.decode("+/8")!!))
    }

    @Test
    fun dataUrl_rejectsMalformedInput() {
        assertNull(AudioDataUrl.decode(null))
        assertNull(AudioDataUrl.decode(""))
        assertNull(AudioDataUrl.decode("http://x/a.mp3"))
        assertNull(AudioDataUrl.decode("data:audio/mp4,AAAA")) // not ;base64
        assertNull(AudioDataUrl.decode("data:audio/mp4;base64,")) // empty payload
        assertNull(AudioDataUrl.decode("data:audio/mp4;base64,!!!!"))
        assertNull(AudioDataUrl.decode("data:text/plain;base64,AAAA")) // not audio
        assertNull(AudioDataUrl.decode("data:audio/mp4;base64,AAAAA")) // 4n+1 length impossible
        assertNull(AudioDataUrl.decode("data:audio/mp4;base64,AB=C")) // '=' mid payload
    }

    @Test
    fun dataUrl_normalizesMimeAndKeepsCodecParams() {
        assertEquals("audio/mp4", AudioDataUrl.normalizeMime(null))
        assertEquals("audio/mp4", AudioDataUrl.normalizeMime(""))
        assertEquals("audio/mp4", AudioDataUrl.normalizeMime("video/mp4"))
        assertEquals("audio/mpeg", AudioDataUrl.normalizeMime("audio/mpeg"))
        assertEquals("audio/mp4", AudioDataUrl.normalizeMime(" Audio/MP4;codecs=mp4a.40.2 "))
        // data URL header may carry parameters before ;base64
        val payload = AudioDataUrl.decode("data:audio/mp4;codecs=mp4a.40.2;base64,AAAA")
        assertEquals("audio/mp4", payload?.mime)
    }

    // ------------------------------------------------------------ limits & timer

    @Test
    fun limits_8MBcap() {
        assertFalse(AudioLimits.isTooLarge(0))
        assertFalse(AudioLimits.isTooLarge(AudioLimits.MAX_RECORD_BYTES))
        assertTrue(AudioLimits.isTooLarge(AudioLimits.MAX_RECORD_BYTES + 1))
    }

    @Test
    fun duration_formatsMinutesSecondsAndAutoStopsAt60s() {
        assertEquals("0:00", AudioRec.formatElapsed(0))
        assertEquals("0:00", AudioRec.formatElapsed(-500))
        assertEquals("0:07", AudioRec.formatElapsed(7_400))
        assertEquals("0:59", AudioRec.formatElapsed(59_999))
        assertEquals("1:00", AudioRec.formatElapsed(60_000))
        assertEquals("1:01", AudioRec.formatElapsed(61_200))
        assertFalse(AudioRec.autoStop(59_999))
        assertTrue(AudioRec.autoStop(60_000))
        assertEquals(0L, AudioRec.remainingMs(65_000))
        assertEquals(53_000L, AudioRec.remainingMs(7_000))
        assertEquals("录音中 0:07 / 最长 60 秒", AudioRec.recordingLabel(7_000))
    }

    // ------------------------------------------------------------ transcript append

    @Test
    fun transcriptAppendsToEditableInput() {
        assertEquals("你好", Transcript.append("", "  你好  "))
        assertEquals("你好", Transcript.append("你好", "   "))
        assertEquals("你好 世界", Transcript.append("你好", "世界"))
        assertEquals("你好 世界", Transcript.append("你好 ", "世界"))
        assertEquals("你好\n世界", Transcript.append("你好\n", " 世界 "))
        assertEquals("你好 世界 再见", Transcript.append(Transcript.append("你好", "世界"), "再见"))
    }

    // ------------------------------------------------------------ speech text cleaning

    @Test
    fun speechText_dropsCodeBlocksAndUnwrapsMarkdown() {
        val raw = """
            ## 要点

            甲方应在 **三日内** 付款，详见 [`合同`](https://example.com/a)。

            ```python
            print("ignore me")
            ```

            ![图](https://example.com/x.png)
            以上。
        """.trimIndent()
        val clean = SpeechText.clean(raw)!!
        assertFalse(clean.contains("```"))
        assertFalse(clean.contains("print"))
        assertFalse(clean.contains("##"))
        assertFalse(clean.contains("**"))
        assertFalse(clean.contains("https://"))
        assertTrue(clean.contains("要点"))
        assertTrue(clean.contains("甲方应在 三日内 付款，详见 合同。"))
        assertTrue(clean.contains("以上。"))
        assertFalse(clean.contains("\n\n\n"))
    }

    @Test
    fun speechText_blankAfterCleaningIsNull() {
        assertNull(SpeechText.clean("   \n\n "))
        assertNull(SpeechText.clean("```js\nconsole.log(1)\n```"))
        assertNull(SpeechText.clean("![](https://example.com/a.png)"))
    }

    @Test
    fun speechText_truncatesAt4000Chars() {
        val long = "朗".repeat(4500)
        val clean = SpeechText.clean(long)!!
        assertEquals(SpeechText.MAX_CHARS, clean.length)
        assertTrue(clean.all { it == '朗' })
        // no split surrogate pair at the cut
        val emoji = "a".repeat(3999) + "\uD83D\uDE00" + "b".repeat(50)
        val cutEmoji = SpeechText.clean(emoji)!!
        assertTrue(cutEmoji.length <= SpeechText.MAX_CHARS)
        assertFalse(Character.isHighSurrogate(cutEmoji.last()))
    }

    // ------------------------------------------------------------ response parsing

    @Test
    fun parseTranscript_readsLocalProviderResponse() {
        assertEquals("你好世界", AudioApi.parseTranscript("""{"ok":true,"transcript":" 你好世界 ","provider":"local"}"""))
        assertEquals("", AudioApi.parseTranscript("""{"transcript":""}"""))
        assertNull(AudioApi.parseTranscript("""{"ok":true,"provider":"local"}""")) // missing transcript
        assertNull(AudioApi.parseTranscript("""{"ok":false,"transcript":"x"}"""))
        assertNull(AudioApi.parseTranscript("""{"transcript":123}"""))
        assertNull(AudioApi.parseTranscript("not json"))
        assertNull(AudioApi.parseTranscript(null))
    }

    @Test
    fun parseDataUrl_acceptsOnlyBase64Audio() {
        val ok = """{"ok":true,"data_url":"data:audio/mpeg;base64,${Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))}","mime_type":"audio/mpeg"}"""
        assertEquals("data:audio/mpeg;base64,AQID", AudioApi.parseDataUrl(ok))
        assertNull(AudioApi.parseDataUrl("""{"ok":true}"""))
        assertNull(AudioApi.parseDataUrl("""{"ok":true,"data_url":"data:audio/mpeg;base64,"}"""))
        assertNull(AudioApi.parseDataUrl("""{"ok":true,"data_url":"data:text/plain;base64,AQID"}"""))
        assertNull(AudioApi.parseDataUrl("""{"ok":false,"data_url":"data:audio/mpeg;base64,AQID"}"""))
        assertNull(AudioApi.parseDataUrl("oops"))
    }

    // ------------------------------------------------------------ Chinese error mapping

    @Test
    fun transcribeErrors_areMappedToChinese() {
        assertTrue(AudioApi.transcribeErrorMessage(401, "{}").contains("登录已失效"))
        assertTrue(AudioApi.transcribeErrorMessage(403, """{"detail":"bad_origin"}""").contains("403"))
        assertTrue(AudioApi.transcribeErrorMessage(404, "{}").contains("不支持语音转写"))
        assertTrue(AudioApi.transcribeErrorMessage(409, "{}").contains("稍后再试"))
        assertTrue(AudioApi.transcribeErrorMessage(413, "{}").contains("录音太大"))
        assertTrue(AudioApi.transcribeErrorMessage(429, "{}", "7").contains("7 秒"))
        assertTrue(AudioApi.transcribeErrorMessage(502, "{}").contains("没有运行"))
        assertTrue(AudioApi.transcribeErrorMessage(503, "{}").contains("暂时不可用"))

        assertEquals("录音数据无效，请重试", AudioApi.transcribeErrorMessage(400, """{"detail":"Invalid audio payload"}"""))
        assertEquals("录音内容为空，请重试", AudioApi.transcribeErrorMessage(400, """{"detail":"Audio recording is empty"}"""))
        assertTrue(AudioApi.transcribeErrorMessage(400, """{"detail":"Audio payload is not valid base64"}""").contains("录音数据无效"))
        assertTrue(AudioApi.transcribeErrorMessage(400, """{"detail":"No STT provider available: configure stt"}""").contains("没有配置语音转写（STT）"))
        assertTrue(AudioApi.transcribeErrorMessage(422, """{"detail":"stt not configured"}""").contains("没有配置语音转写（STT）"))
        assertTrue(AudioApi.transcribeErrorMessage(400, """{"detail":"weird backend failure"}""").contains("转写失败：weird backend failure"))
        assertTrue(AudioApi.transcribeErrorMessage(400, "{}").contains("转写失败（400）"))
        // very long details are clipped
        val long = AudioApi.transcribeErrorMessage(400, """{"detail":"${"x".repeat(200)}"}""")
        assertTrue(long.length < 120)
    }

    @Test
    fun speakErrors_areMappedToChinese() {
        assertEquals("没有可朗读的文字", AudioApi.speakErrorMessage(400, """{"detail":"Text is required"}"""))
        assertTrue(AudioApi.speakErrorMessage(400, """{"detail":"No TTS provider available. Enable Edge TTS"}""").contains("没有配置语音朗读（TTS）"))
        assertTrue(AudioApi.speakErrorMessage(409, "{}").contains("稍后再试"))
        assertTrue(AudioApi.speakErrorMessage(413, "{}").contains("文字太长"))
        assertTrue(AudioApi.speakErrorMessage(404, "{}").contains("不支持语音朗读"))
        assertTrue(AudioApi.speakErrorMessage(500, "{}").contains("语音服务出错"))
        assertTrue(AudioApi.speakErrorMessage(400, """{"detail":"boom"}""").contains("朗读失败：boom"))
    }

    // ------------------------------------------------------------ HubApi against a stub HTTP server

    @Test
    fun transcribeAudio_postsDataUrlWithProfileAndParsesLocalTranscript() {
        val clip = byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
        val stub = Stub { _, _, _ -> StubReply(200, """{"ok":true,"transcript":" 请把合同发给我 ","provider":"local"}""") }
        val api = HubApi(HubApi.buildClient(noCookies))
        try {
            val text = runBlocking { api.transcribeAudio("http://127.0.0.1:${stub.port}", " default ", "audio/mp4", clip) }
            assertEquals("请把合同发给我", text)
            val req = stub.requests.single()
            assertEquals("POST /api/audio/transcribe?profile=default HTTP/1.1", req.line)
            assertEquals("1", req.headers["x-hub-client"])
            assertTrue(req.headers["content-type"].orEmpty().startsWith("application/json"))
            val o = JSONObject(req.body)
            assertEquals("audio/mp4", o.getString("mime_type"))
            assertTrue(o.getString("data_url").startsWith("data:audio/mp4;base64,"))
            assertTrue(AudioDataUrl.decode(o.getString("data_url"))!!.bytes.contentEquals(clip))
        } finally {
            stub.close()
        }
    }

    @Test
    fun transcribeAudio_mapsHttpErrorsAndSkipsNetworkForOversize() {
        val stub = Stub { _, _, _ -> StubReply(409, """{"detail":"busy"}""") }
        val api = HubApi(HubApi.buildClient(noCookies))
        try {
            val e = runCatching { runBlocking { api.transcribeAudio("http://127.0.0.1:${stub.port}", "default", "audio/mp4", byteArrayOf(1, 2, 3)) } }.exceptionOrNull()
            assertTrue(e is HubException)
            assertEquals(409, (e as HubException).httpCode)
            assertTrue(e.message!!.contains("稍后再试"))
            assertEquals(1, stub.requests.size)
            // client-side cap: rejected before any request is sent
            val tooBig = ByteArray((AudioLimits.MAX_RECORD_BYTES + 1).toInt())
            val big = runCatching { runBlocking { api.transcribeAudio("http://127.0.0.1:${stub.port}", "default", "audio/mp4", tooBig) } }.exceptionOrNull()
            assertEquals(413, (big as HubException).httpCode)
            assertTrue(big.message!!.contains("8MB"))
            val empty = runCatching { runBlocking { api.transcribeAudio("http://127.0.0.1:${stub.port}", "default", "audio/mp4", ByteArray(0)) } }.exceptionOrNull()
            assertTrue(empty is HubException)
            assertEquals(1, stub.requests.size)
        } finally {
            stub.close()
        }
    }

    @Test
    fun speakText_postsTrimmedTextCappedAt4000AndReturnsDataUrl() {
        val mp3 = "fake-mp3-bytes".toByteArray()
        val dataUrl = "data:audio/mpeg;base64," + Base64.getEncoder().encodeToString(mp3)
        val stub = Stub { _, _, _ -> StubReply(200, """{"ok":true,"data_url":"$dataUrl","mime_type":"audio/mpeg","provider":"local"}""") }
        val api = HubApi(HubApi.buildClient(noCookies))
        try {
            val got = runBlocking { api.speakText("http://127.0.0.1:${stub.port}", "work", "  朗读我  ") }
            assertEquals(dataUrl, got)
            var req = stub.requests.single()
            assertEquals("POST /api/audio/speak?profile=work HTTP/1.1", req.line)
            assertEquals("朗读我", JSONObject(req.body).getString("text"))
            assertEquals("1", req.headers["x-hub-client"])

            // >4000 chars are cut before sending; empty text never hits the network
            runBlocking { api.speakText("http://127.0.0.1:${stub.port}", "work", "长".repeat(4500)) }
            req = stub.requests.last()
            assertEquals(4000, JSONObject(req.body).getString("text").length)

            val blank = runCatching { runBlocking { api.speakText("http://127.0.0.1:${stub.port}", "work", "   ") } }.exceptionOrNull()
            assertTrue(blank is HubException)
            assertTrue(blank!!.message!!.contains("没有可朗读的文字"))
            assertEquals(2, stub.requests.size)
        } finally {
            stub.close()
        }
    }

    @Test
    fun speakText_surfacesNotConfiguredMessage() {
        val stub = Stub { _, _, _ -> StubReply(400, """{"detail":"No TTS provider available. Enable Edge TTS with: hermes ..."}""") }
        val api = HubApi(HubApi.buildClient(noCookies))
        try {
            val e = runCatching { runBlocking { api.speakText("http://127.0.0.1:${stub.port}", "default", "你好") } }.exceptionOrNull()
            assertTrue(e is HubException)
            assertEquals(400, (e as HubException).httpCode)
            assertTrue(e.message!!.contains("没有配置语音朗读（TTS）"))
        } finally {
            stub.close()
        }
    }

    @Test
    fun speakText_rejectsSuccessBodyWithoutAudio() {
        val stub = Stub { _, _, _ -> StubReply(200, """{"ok":true}""") }
        val api = HubApi(HubApi.buildClient(noCookies))
        try {
            val e = runCatching { runBlocking { api.speakText("http://127.0.0.1:${stub.port}", "default", "你好") } }.exceptionOrNull()
            assertTrue(e is HubException)
            assertTrue(e!!.message!!.contains("没有音频"))
        } finally {
            stub.close()
        }
    }

    // ------------------------------------------------------------ tiny HTTP stub

    private class StubReply(val code: Int, val body: String)

    private class Captured(val line: String, val headers: Map<String, String>, val body: String)

    private class Stub(private val responder: (String, Map<String, String>, String) -> StubReply) {
        private val server = ServerSocket(0)
        val port: Int get() = server.localPort
        val requests = CopyOnWriteArrayList<Captured>()
        private val acceptor = thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = try {
                    server.accept()
                } catch (e: Exception) {
                    break
                }
                thread(isDaemon = true) {
                    sock.use { s ->
                        s.soTimeout = 5000
                        val input = s.getInputStream()
                        val head = readHead(input)
                        val lines = head.split("\r\n")
                        val line = lines.firstOrNull().orEmpty()
                        val headers = lines.drop(1).mapNotNull { l ->
                            val i = l.indexOf(':')
                            if (i <= 0) null else l.substring(0, i).trim().lowercase() to l.substring(i + 1).trim()
                        }.toMap()
                        val body = readN(input, headers["content-length"]?.toIntOrNull() ?: 0)
                        requests.add(Captured(line, headers, body))
                        val reply = responder(line, headers, body)
                        val bytes = reply.body.toByteArray(Charsets.UTF_8)
                        val out = s.getOutputStream()
                        out.write(("HTTP/1.1 ${reply.code} STUB\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.UTF_8))
                        out.write(bytes)
                        out.flush()
                    }
                }
            }
        }

        fun close() {
            runCatching { server.close() }
            acceptor.join(500)
        }

        private fun readHead(input: InputStream): String {
            val buf = ByteArrayOutputStream()
            var state = 0
            while (true) {
                val b = input.read()
                if (b < 0) break
                buf.write(b)
                state = when {
                    state == 0 && b == '\r'.code -> 1
                    state == 1 && b == '\n'.code -> 2
                    state == 2 && b == '\r'.code -> 3
                    state == 3 && b == '\n'.code -> 4
                    b == '\r'.code -> 1
                    else -> 0
                }
                if (state == 4) break
            }
            return buf.toString("UTF-8")
        }

        private fun readN(input: InputStream, n: Int): String {
            val buf = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = input.read(buf, off, n - off)
                if (r < 0) break
                off += r
            }
            return String(buf, 0, off, Charsets.UTF_8)
        }
    }
}
