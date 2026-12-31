package com.tangxy.agenthub

import com.tangxy.agenthub.data.ChunkAccumulator
import com.tangxy.agenthub.data.ChunkData
import com.tangxy.agenthub.data.ChunkFetch
import com.tangxy.agenthub.data.ChunkLoop
import com.tangxy.agenthub.data.ChunkProgress
import com.tangxy.agenthub.data.FileChunk
import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.data.HubException
import com.tangxy.agenthub.data.PreviewMode
import com.tangxy.agenthub.data.SaveNames
import com.tangxy.agenthub.data.Utf8ChunkDecoder
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave17DataTest {

    private fun b64(bytes: ByteArray): String = java.util.Base64.getEncoder().encodeToString(bytes)
    private fun b64(s: String): String = b64(s.toByteArray(Charsets.UTF_8))

    // ------------------------------------------------------------ previewMode

    @Test
    fun previewMode_textBoundaryAt500KB() {
        assertEquals(PreviewMode.TEXT_LEGACY, FileChunk.previewMode("a.txt", "text/plain", 500L * 1024L))
        assertEquals(PreviewMode.TEXT_CHUNK, FileChunk.previewMode("a.txt", "text/plain", 500L * 1024L + 1L))
        assertEquals(PreviewMode.TEXT_CHUNK, FileChunk.previewMode("a.log", null, 600L * 1024L))
        assertEquals(PreviewMode.TEXT_CHUNK, FileChunk.previewMode("a.txt", "text/plain", 10L * 1024L * 1024L))
        // unknown size never downloads an unbounded file
        assertEquals(PreviewMode.TOO_LARGE, FileChunk.previewMode("a.txt", "text/plain", null))
        // text mime wins over a non-text extension
        assertEquals(PreviewMode.TEXT_CHUNK, FileChunk.previewMode("blob.bin", "text/html", 700L * 1024L))
    }

    @Test
    fun previewMode_imageAndBinaryUnchanged() {
        assertEquals(PreviewMode.IMAGE, FileChunk.previewMode("a.png", "image/png", 1024L))
        assertEquals(PreviewMode.TOO_LARGE, FileChunk.previewMode("a.png", "image/png", 2L * 1024L * 1024L + 1L))
        assertEquals(PreviewMode.TOO_LARGE, FileChunk.previewMode("a.png", "image/png", null))
        assertEquals(PreviewMode.BINARY, FileChunk.previewMode("a.zip", "application/zip", 100L))
        assertEquals(PreviewMode.BINARY, FileChunk.previewMode("a.bin", null, null))
    }

    @Test
    fun legacyFallbackAllowed_onlyUpTo2MB() {
        assertTrue(FileChunk.legacyFallbackAllowed(600L * 1024L))
        assertTrue(FileChunk.legacyFallbackAllowed(2L * 1024L * 1024L))
        assertTrue(FileChunk.legacyFallbackAllowed(0L))
        assertFalse(FileChunk.legacyFallbackAllowed(2L * 1024L * 1024L + 1L))
        assertFalse(FileChunk.legacyFallbackAllowed(null))
    }

    // ------------------------------------------------------------ parse

    @Test
    fun parse_ok_readsAllFields() {
        val bytes = "hello 世界".toByteArray(Charsets.UTF_8)
        val res = FileChunk.parse(
            200,
            "application/json",
            """{"ok":true,"offset":0,"data_b64":"${b64(bytes)}","next_offset":12,"eof":false,"total_size":725143,"content_type":"text/plain; charset=utf-8"}""",
        )
        assertTrue(res is ChunkFetch.Ok)
        res as ChunkFetch.Ok
        assertEquals(0L, res.data.offset)
        assertEquals(12L, res.data.nextOffset)
        assertFalse(res.data.eof)
        assertEquals(725143L, res.data.totalSize)
        assertEquals("text/plain; charset=utf-8", res.data.contentType)
        assertEquals("hello 世界", res.data.bytes.toString(Charsets.UTF_8))
    }

    @Test
    fun parse_eofWithEmptyData() {
        val res = FileChunk.parse(
            200,
            "application/json",
            """{"ok":true,"offset":725143,"data_b64":"","next_offset":725143,"eof":true,"total_size":725143}""",
        ) as ChunkFetch.Ok
        assertTrue(res.data.eof)
        assertEquals(0, res.data.bytes.size)
        assertEquals(725143L, res.data.offset)
        assertEquals(725143L, res.data.nextOffset)
        assertNull(res.data.contentType)
    }

    @Test
    fun parse_missingNextOffsetFallsBackToOffsetPlusBytes() {
        val res = FileChunk.parse(
            200,
            "application/json",
            """{"ok":true,"offset":100,"data_b64":"${b64("abc")}"}""",
            0L,
        ) as ChunkFetch.Ok
        assertEquals(103L, res.data.nextOffset)
        // missing offset → request offset
        val res2 = FileChunk.parse(200, "application/json", """{"ok":true,"data_b64":"${b64("abc")}"}""", 42L) as ChunkFetch.Ok
        assertEquals(42L, res2.data.offset)
        assertEquals(45L, res2.data.nextOffset)
        // next_offset smaller than offset is ignored
        val res3 = FileChunk.parse(200, "application/json", """{"ok":true,"offset":10,"next_offset":3,"data_b64":"${b64("ab")}"}""") as ChunkFetch.Ok
        assertEquals(12L, res3.data.nextOffset)
    }

    @Test
    fun parse_negativeOrMissingTotalSizeIsNull() {
        val a = FileChunk.parse(200, "application/json", """{"ok":true,"data_b64":"${b64("a")}","total_size":-1}""") as ChunkFetch.Ok
        assertNull(a.data.totalSize)
        val b = FileChunk.parse(200, "application/json", """{"ok":true,"data_b64":"${b64("a")}"}""") as ChunkFetch.Ok
        assertNull(b.data.totalSize)
    }

    @Test
    fun parse_404IsUnsupported_oldHub() {
        assertEquals(ChunkFetch.Unsupported, FileChunk.parse(404, "text/html", "<html>Not Found</html>"))
        assertEquals(ChunkFetch.Unsupported, FileChunk.parse(404, "", ""))
    }

    @Test
    fun parse_2xxNonJsonIsUnsupported() {
        assertEquals(ChunkFetch.Unsupported, FileChunk.parse(200, "text/html; charset=utf-8", "<!doctype html><html></html>"))
        assertEquals(ChunkFetch.Unsupported, FileChunk.parse(200, "", "<html>old hub</html>"))
        // JSON content-type but broken body → Unsupported (old Hub / wrong endpoint)
        assertEquals(ChunkFetch.Unsupported, FileChunk.parse(200, "application/json", "not json"))
    }

    @Test
    fun parse_okFalseBranches() {
        val withDetail = FileChunk.parse(200, "application/json", """{"ok":false,"error":"bad_path","detail":"路径不存在"}""")
        assertTrue(withDetail is ChunkFetch.Error)
        withDetail as ChunkFetch.Error
        assertEquals("路径不存在", withDetail.detail)
        assertEquals("读取失败 200：路径不存在", FileChunk.statusText(withDetail.status, withDetail.detail))
        assertEquals(200, withDetail.status)

        // ok:false without detail/error → Unsupported (web: unsupported)
        assertEquals(ChunkFetch.Unsupported, FileChunk.parse(200, "application/json", """{"ok":false}"""))
        // missing data_b64 → Unsupported
        assertEquals(ChunkFetch.Unsupported, FileChunk.parse(200, "application/json", """{"ok":true,"offset":0,"eof":false}"""))
    }

    @Test
    fun parse_badBase64IsError() {
        val res = FileChunk.parse(200, "application/json", """{"ok":true,"data_b64":"A"}""")
        assertTrue(res is ChunkFetch.Error)
        assertEquals("分块内容解码失败", (res as ChunkFetch.Error).detail)
        assertNull((res as ChunkFetch.Error).status)
    }

    @Test
    fun parse_base64WithWhitespaceStillDecodes() {
        val raw = b64("hi")
        val spaced = raw.substring(0, 2) + "\\n " + raw.substring(2)
        val res = FileChunk.parse(200, "application/json", """{"ok":true,"data_b64":"$spaced"}""") as ChunkFetch.Ok
        assertEquals("hi", res.data.bytes.toString(Charsets.UTF_8))
    }

    @Test
    fun parse_errorStatuses() {
        val unauth = FileChunk.parse(401, "application/json", """{"ok":false,"error":"device_unpaired","detail":"这台设备还没配对"}""") as ChunkFetch.Error
        assertEquals("这台设备还没配对", unauth.detail)
        assertEquals(401, unauth.status)
        assertEquals("登录已过期，请重新登录后重试", FileChunk.statusText(unauth.status, unauth.detail))

        val forbidden = FileChunk.parse(403, "application/json", """{"error":"bad_origin"}""") as ChunkFetch.Error
        assertEquals("bad_origin", forbidden.detail)
        assertEquals("登录已过期，请重新登录后重试", FileChunk.statusText(forbidden.status, forbidden.detail))

        val badReq = FileChunk.parse(400, "application/json", """{"ok":false,"error":"bad_limit","detail":"limit 需在 1..524288"}""") as ChunkFetch.Error
        assertEquals("limit 需在 1..524288", badReq.detail)
        assertEquals("读取失败 400：limit 需在 1..524288", FileChunk.statusText(badReq.status, badReq.detail))

        val upstream = FileChunk.parse(502, "application/json", """{"ok":false,"error":"upstream_unreachable","detail":"connect timeout"}""") as ChunkFetch.Error
        assertEquals("connect timeout", upstream.detail)
        assertEquals("读取失败 502：connect timeout", FileChunk.statusText(upstream.status, upstream.detail))

        val html500 = FileChunk.parse(500, "text/html", "<html>boom</html>") as ChunkFetch.Error
        assertEquals("", html500.detail)
        assertEquals(500, html500.status)
        assertEquals("读取失败 500", FileChunk.statusText(html500.status, html500.detail))
    }

    @Test
    fun statusText_truncatesLongDetail() {
        val long = "x".repeat(300)
        val s = FileChunk.statusText(400, long)
        assertTrue(s.length <= 140)
        assertEquals("读取失败", FileChunk.statusText(null, ""))
        assertEquals("读取失败：boom", FileChunk.statusText(null, "boom"))
    }

    // ------------------------------------------------------------ chunk loop

    private fun chunk(offset: Long, bytes: ByteArray, eof: Boolean = false, total: Long? = null) =
        ChunkData(bytes = bytes, offset = offset, nextOffset = offset + bytes.size, eof = eof, totalSize = total, contentType = "text/plain")

    @Test
    fun loop_afterTracksOffsetAndTotal() {
        val p0 = ChunkProgress()
        val p1 = ChunkLoop.after(p0, chunk(0, ByteArray(131072), total = 725143))
        assertEquals(131072L, p1.loaded)
        assertEquals(131072L, p1.nextOffset)
        assertEquals(725143L, p1.totalSize)
        assertFalse(p1.eof)
        assertFalse(p1.capped)
        assertTrue(ChunkLoop.canContinue(p1))
        // total carried over when a later chunk omits it
        val p2 = ChunkLoop.after(p1, chunk(131072, ByteArray(131072), total = null))
        assertEquals(725143L, p2.totalSize)
    }

    @Test
    fun loop_capsAt1MBWithoutEof() {
        var p = ChunkProgress()
        var offset = 0L
        var n = 0
        while (true) {
            val c = chunk(offset, ByteArray(FileChunk.CHUNK_SIZE), eof = false, total = 5L * 1024L * 1024L)
            p = ChunkLoop.after(p, c)
            n++
            offset = p.nextOffset
            if (!ChunkLoop.canContinue(p)) break
            if (n > 20) break
        }
        assertEquals(8, n)
        assertEquals(FileChunk.CHUNK_MAX.toLong(), p.loaded)
        assertTrue(p.capped)
        assertFalse(p.eof)
        assertFalse(ChunkLoop.canContinue(p))
    }

    @Test
    fun loop_eofAtExactly1MBIsNotCapped() {
        var p = ChunkProgress()
        repeat(7) { i -> p = ChunkLoop.after(p, chunk(i * 131072L, ByteArray(131072), eof = false)) }
        p = ChunkLoop.after(p, chunk(7 * 131072L, ByteArray(131072), eof = true, total = FileChunk.CHUNK_MAX.toLong()))
        assertTrue(p.eof)
        assertFalse(p.capped)
        assertFalse(ChunkLoop.canContinue(p))
    }

    @Test
    fun loop_stuckChunkIsDetected() {
        val prev = ChunkProgress(loaded = 100, nextOffset = 100)
        assertTrue(ChunkLoop.isStuck(prev, ChunkData(ByteArray(0), 100, 100, eof = false, totalSize = null, contentType = null)))
        assertFalse(ChunkLoop.isStuck(prev, ChunkData(ByteArray(0), 100, 100, eof = true, totalSize = null, contentType = null)))
        assertFalse(ChunkLoop.isStuck(prev, chunk(100, ByteArray(5))))
    }

    // ------------------------------------------------------------ accumulator + UTF-8

    @Test
    fun accumulator_reads600KBFileInChunksToEof() {
        val text = buildString { repeat(16000) { append("第${it}行 0123456789abcdef 中文测试\n") } }
        val bytes = text.toByteArray(Charsets.UTF_8)
        assertTrue(bytes.size > 500 * 1024)
        val acc = ChunkAccumulator()
        var off = 0
        var calls = 0
        while (true) {
            val end = minOf(off + FileChunk.CHUNK_SIZE, bytes.size)
            val part = bytes.copyOfRange(off, end)
            val eof = end >= bytes.size
            val p = acc.append(ChunkData(part, off.toLong(), end.toLong(), eof, bytes.size.toLong(), "text/plain"))
            assertNotNull(p)
            calls++
            if (!ChunkLoop.canContinue(p!!)) break
            off = end
        }
        assertTrue(calls >= 4)
        assertTrue(acc.progress.eof)
        assertFalse(acc.progress.capped)
        assertEquals(bytes.size.toLong(), acc.progress.loaded)
        assertEquals(text, acc.text())
        assertFalse(acc.truncated)
    }

    @Test
    fun accumulator_capsAt1MBForLargeFile() {
        val bytes = ByteArray(1536 * 1024) { (it % 97 + 32).toByte() }
        val acc = ChunkAccumulator()
        var off = 0
        while (true) {
            val end = minOf(off + FileChunk.CHUNK_SIZE, bytes.size)
            val eof = end >= bytes.size
            val p = acc.append(ChunkData(bytes.copyOfRange(off, end), off.toLong(), end.toLong(), eof, bytes.size.toLong(), null))!!
            if (!ChunkLoop.canContinue(p)) break
            off = end
        }
        assertEquals(FileChunk.CHUNK_MAX.toLong(), acc.progress.loaded)
        assertTrue(acc.progress.capped)
        assertFalse(acc.progress.eof)
        assertTrue(acc.truncated)
        assertEquals(FileChunk.CHUNK_MAX, acc.text().length)
    }

    @Test
    fun accumulator_stuckChunkReturnsNullAndKeepsText() {
        val acc = ChunkAccumulator()
        assertNotNull(acc.append(chunk(0, "abc".toByteArray())))
        val before = acc.text()
        assertNull(acc.append(ChunkData(ByteArray(0), 3, 3, eof = false, totalSize = null, contentType = null)))
        assertEquals(before, acc.text())
        assertEquals(3L, acc.progress.nextOffset)
    }

    @Test
    fun utf8_threeByteCharSplitAcrossChunks() {
        val dec = Utf8ChunkDecoder()
        val bytes = "中".toByteArray(Charsets.UTF_8) // 3 bytes
        val a = dec.decode(bytes.copyOfRange(0, 1), endOfInput = false)
        val b = dec.decode(bytes.copyOfRange(1, 2), endOfInput = false)
        val c = dec.decode(bytes.copyOfRange(2, 3), endOfInput = false)
        assertEquals("", a)
        assertEquals("", b)
        assertEquals("中", c)
    }

    @Test
    fun utf8_fourByteEmojiSplitEveryByte() {
        val dec = Utf8ChunkDecoder()
        val text = "A😀B中😀"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder()
        for (i in bytes.indices) {
            sb.append(dec.decode(byteArrayOf(bytes[i]), endOfInput = i == bytes.lastIndex))
        }
        assertEquals(text, sb.toString())
    }

    @Test
    fun utf8_oddSizedChunksRoundTripMixedText() {
        val text = buildString {
            repeat(200) { i ->
                append("line$i: 中文测试 😀 emoji — dash ")
                if (i % 3 == 0) append("日本語テスト")
                append('\n')
            }
        }
        val bytes = text.toByteArray(Charsets.UTF_8)
        val dec = Utf8ChunkDecoder()
        val sb = StringBuilder()
        var off = 0
        val size = 7
        while (off < bytes.size) {
            val end = minOf(off + size, bytes.size)
            sb.append(dec.decode(bytes.copyOfRange(off, end), endOfInput = end >= bytes.size))
            off = end
        }
        assertEquals(text, sb.toString())
    }

    @Test
    fun utf8_eofFlushesIncompleteTailAsReplacement() {
        val dec = Utf8ChunkDecoder()
        val bytes = "中".toByteArray(Charsets.UTF_8)
        val head = dec.decode(bytes.copyOfRange(0, 2), endOfInput = false)
        assertEquals("", head)
        val tail = dec.decode(ByteArray(0), endOfInput = true)
        assertTrue(tail.contains('\uFFFD'))
    }

    @Test
    fun utf8_invalidBytesBecomeReplacementChar() {
        val dec = Utf8ChunkDecoder()
        val out = dec.decode(byteArrayOf(0x41, 0xFF.toByte(), 0x42), endOfInput = true)
        assertEquals("A\uFFFDB", out)
    }

    @Test
    fun accumulator_splitsMultiByteCharsAtChunkBoundary() {
        // 131072 is not a multiple of 3: a 3-byte char straddles the 128KB boundary.
        val unit = "中".toByteArray(Charsets.UTF_8)
        val count = 131072 / 3 + 10
        val bytes = ByteArray(count * 3)
        for (i in 0 until count) System.arraycopy(unit, 0, bytes, i * 3, 3)
        val expected = String(bytes, Charsets.UTF_8)
        val acc = ChunkAccumulator()
        val first = bytes.copyOfRange(0, 131072)
        acc.append(ChunkData(first, 0, 131072, eof = false, totalSize = bytes.size.toLong(), contentType = null))
        val second = bytes.copyOfRange(131072, bytes.size)
        acc.append(ChunkData(second, 131072, bytes.size.toLong(), eof = true, totalSize = bytes.size.toLong(), contentType = null))
        assertEquals(expected, acc.text())
        assertTrue(acc.progress.eof)
    }

    // ------------------------------------------------------------ save naming

    @Test
    fun sanitize_stripsIllegalAndControlChars() {
        assertEquals("a_b_c.txt", SaveNames.sanitize("a<b>c.txt"))
        assertEquals("report_2026_.txt", SaveNames.sanitize("report:2026?.txt"))
        assertEquals("name.txt", SaveNames.sanitize("dir/sub\\name.txt"))
        assertEquals("tab_here.txt", SaveNames.sanitize("tab\there.txt"))
        assertEquals("a_b.txt", SaveNames.sanitize("a\u0000b.txt"))
    }

    @Test
    fun sanitize_keepsUnicodeAndCollapsesSpaces() {
        assertEquals("合同 2026 终稿.md", SaveNames.sanitize("合同   2026   终稿.md"))
        assertEquals("中文文件名.txt", SaveNames.sanitize("  中文文件名.txt  "))
    }

    @Test
    fun sanitize_emptyAndDotOnlyFallsBack() {
        assertEquals("download.txt", SaveNames.sanitize(""))
        assertEquals("download.txt", SaveNames.sanitize("   "))
        assertEquals("download.txt", SaveNames.sanitize("..."))
        assertEquals("image.png", SaveNames.sanitize("/", fallback = "image.png"))
        assertEquals("a.txt", SaveNames.sanitize("a.txt."))
        assertEquals("a.txt", SaveNames.sanitize("a.txt   "))
    }

    @Test
    fun sanitize_capsVeryLongNameKeepingExtension() {
        val long = "x".repeat(300) + ".md"
        val out = SaveNames.sanitize(long)
        assertTrue(out.length <= 120)
        assertTrue(out.endsWith(".md"))
    }

    @Test
    fun withIndex_insertsBeforeExtension() {
        assertEquals("a.txt", SaveNames.withIndex("a.txt", 0))
        assertEquals("a (1).txt", SaveNames.withIndex("a.txt", 1))
        assertEquals("a (12).txt", SaveNames.withIndex("a.txt", 12))
        assertEquals("notes (2)", SaveNames.withIndex("notes", 2))
        assertEquals("a.b (1).c", SaveNames.withIndex("a.b.c", 1))
        assertEquals("a.txt", SaveNames.withIndex("a.txt", -1))
    }

    @Test
    fun withIndex_neverExceedsNameCap() {
        val long = "y".repeat(120) + ".txt"
        val out = SaveNames.withIndex(long, 3)
        assertTrue(out.length <= 140)
        assertTrue(out.endsWith(" (3).txt"))
    }

    @Test
    fun relativePaths_groupUnderAgentHub() {
        assertEquals("Download/AgentHub", SaveNames.downloadsRelative())
        assertEquals("Pictures/AgentHub", SaveNames.picturesRelative())
        assertEquals("Download/AgentHub", SaveNames.downloadsRelative(SaveNames.DOWNLOAD_SUBDIR))
    }

    @Test
    fun mimeFor_mapsExtensionsAndFallsBack() {
        assertEquals("text/plain", SaveNames.mimeFor("a.txt"))
        assertEquals("text/markdown", SaveNames.mimeFor("README.md"))
        assertEquals("application/json", SaveNames.mimeFor("data.json"))
        assertEquals("text/html", SaveNames.mimeFor("index.htm"))
        assertEquals("image/png", SaveNames.mimeFor("p.png"))
        assertEquals("image/jpeg", SaveNames.mimeFor("p.JPG"))
        assertEquals("application/octet-stream", SaveNames.mimeFor("a.unknown"))
        assertEquals("text/plain", SaveNames.mimeFor("a.unknown", "text/plain"))
        assertEquals("application/json", SaveNames.mimeFor("a.json", "text/plain"))
    }

    // ------------------------------------------------------------ notices

    @Test
    fun truncationNotice_cappedEofAndPartial() {
        val capped = ChunkProgress(loaded = 1024 * 1024, nextOffset = 1024 * 1024, totalSize = 1536 * 1024, eof = false, capped = true)
        val cappedText = FileChunk.truncationNotice(capped, null)!!
        assertTrue(cappedText.contains("仅预览前 1MB"))
        assertTrue(cappedText.contains("已截断"))
        assertTrue(cappedText.contains("1.5 MB"))

        val done = ChunkProgress(loaded = 725143, nextOffset = 725143, totalSize = 725143, eof = true)
        val doneText = FileChunk.truncationNotice(done, null)!!
        assertTrue(doneText.contains("已加载全部"))
        assertTrue(doneText.contains("708 KB") || doneText.contains("709 KB") || doneText.contains("725"))

        val partial = ChunkProgress(loaded = 131072, nextOffset = 131072, totalSize = 725143, eof = false)
        val partialText = FileChunk.truncationNotice(partial, 725143L)!!
        assertTrue(partialText.startsWith("已加载 "))
        assertTrue(partialText.contains("/"))
    }

    // ------------------------------------------------------------ display slice

    @Test
    fun displaySlice_capsRenderedCharsOnly() {
        val short = "abc"
        assertEquals(short, FileChunk.displaySlice(short))
        assertFalse(FileChunk.displaySliced(short))
        val exact = "x".repeat(FileChunk.DISPLAY_MAX_CHARS)
        assertEquals(exact, FileChunk.displaySlice(exact))
        assertFalse(FileChunk.displaySliced(exact))
        val long = "y".repeat(FileChunk.DISPLAY_MAX_CHARS + 5)
        val sliced = FileChunk.displaySlice(long)
        assertEquals(FileChunk.DISPLAY_MAX_CHARS, sliced.length)
        assertTrue(FileChunk.displaySliced(long))
        assertTrue(FileChunk.displaySlicedHint().contains("60 千字"))
        assertTrue(FileChunk.displaySlicedHint().contains("复制/保存"))
    }

    // ------------------------------------------------------------ URL builder

    @Test
    fun chunkUrl_encodesPathOffsetLimitProfile() {
        val url = HubApi.chunkUrl("http://10.0.2.2:9119/", "default", "D:\\data\\中文 文件.txt", 131072L, FileChunk.CHUNK_SIZE)
        assertTrue(url.startsWith("http://10.0.2.2:9119/hub/files/read-chunk?"))
        assertTrue(url.contains("offset=131072"))
        assertTrue(url.contains("limit=131072"))
        assertTrue(url.contains("profile=default"))
        assertFalse(url.contains(" "))
        assertTrue(url.contains("path="))
        val parsed = url.toHttpUrl()
        assertEquals("D:\\data\\中文 文件.txt", parsed.queryParameter("path"))
        assertEquals("131072", parsed.queryParameter("offset"))
        assertEquals("131072", parsed.queryParameter("limit"))
    }

    @Test
    fun chunkUrl_blankProfileBecomesDefault() {
        val url = HubApi.chunkUrl("192.168.1.10:9119", "  ", "/a/b.txt", 0L, 1)
        assertTrue(url.startsWith("http://192.168.1.10:9119/hub/files/read-chunk?"))
        assertEquals("default", url.toHttpUrl().queryParameter("profile"))
    }

    @Test
    fun chunkUrl_invalidBaseThrowsHubException() {
        var threw = false
        try {
            HubApi.chunkUrl("ftp://x", "default", "a.txt", 0L, 1)
        } catch (e: HubException) {
            threw = true
        }
        assertTrue(threw)
    }
}
