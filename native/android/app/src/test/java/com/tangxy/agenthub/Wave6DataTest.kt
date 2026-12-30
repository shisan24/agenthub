package com.tangxy.agenthub

import com.tangxy.agenthub.data.AttachmentCodec
import com.tangxy.agenthub.data.AttachmentSubmit
import com.tangxy.agenthub.data.ChatStore
import com.tangxy.agenthub.data.DataUrl
import com.tangxy.agenthub.data.FileBreadcrumbs
import com.tangxy.agenthub.data.FilePreviewKind
import com.tangxy.agenthub.data.FilesJson
import com.tangxy.agenthub.data.GitReviewJson
import com.tangxy.agenthub.data.OutboxAttachment
import com.tangxy.agenthub.data.OutboxItem
import com.tangxy.agenthub.data.OutboxStatus
import com.tangxy.agenthub.data.OutboxStore
import com.tangxy.agenthub.data.PreviewPolicy
import com.tangxy.agenthub.data.UploadLimits
import com.tangxy.agenthub.data.UploadMime
import com.tangxy.agenthub.data.UploadNaming
import com.tangxy.agenthub.data.HubApi
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave6DataTest {

    // ------------------------------------------------------------ mime / naming / limits

    @Test
    fun uploadMime_prefersReportedThenExtensionThenOctetStream() {
        assertEquals("image/png", UploadMime.resolve("photo.PNG", "image/png"))
        assertEquals("text/plain", UploadMime.resolve("note.txt", "application/octet-stream"))
        assertEquals("text/plain", UploadMime.resolve("note.txt", "*/*"))
        assertEquals("text/markdown", UploadMime.resolve("README.md", null))
        assertEquals("application/json", UploadMime.resolve("data.json", "  "))
        assertEquals("application/octet-stream", UploadMime.resolve("noext", null))
        // Reported value wins over extension (e.g. .ts served as video/mp2t is rare; trust resolver).
        assertEquals("video/mp4", UploadMime.resolve("clip.bin", "video/mp4"))
    }

    @Test
    fun uploadNaming_sanitizesIllegalCharactersAndLongNames() {
        assertEquals("a_b_c.txt", UploadNaming.sanitize("a/b:c.txt"))
        assertEquals("attachment", UploadNaming.sanitize("   "))
        assertEquals("attachment", UploadNaming.sanitize(".."))
        assertEquals("name", UploadNaming.sanitize("name..."))
        val long = "x".repeat(300) + ".txt"
        val safe = UploadNaming.sanitize(long)
        assertEquals(160, safe.length)
        assertTrue(safe.endsWith(".txt"))
        assertEquals("plain.txt", UploadNaming.sanitize("plain.txt"))
    }

    @Test
    fun uploadLimits_thresholdsMatchProtocol() {
        assertEquals(16L * 1024 * 1024, UploadLimits.MAX_ATTACHMENT_BYTES)
        assertFalse(UploadLimits.exceedsLimit(16L * 1024 * 1024))
        assertTrue(UploadLimits.exceedsLimit(16L * 1024 * 1024 + 1))
        assertFalse(UploadLimits.shouldChunk(8L * 1024 * 1024))
        assertTrue(UploadLimits.shouldChunk(8L * 1024 * 1024 + 1))
        assertTrue(UploadLimits.validSize(0))
        assertFalse(UploadLimits.validSize(-1))
    }

    // ------------------------------------------------------------ attachment encoding

    @Test
    fun promptAttachmentJson_keepsOnlyPathAndMimeAndSkipsBlankPaths() {
        val list = listOf(
            OutboxAttachment("a.txt", "C:\\up\\a.txt", "text/plain", "staged-object"),
            OutboxAttachment("empty.txt", "   ", "text/plain"),
            OutboxAttachment("b.pdf", "C:\\up\\b.pdf", ""),
        )
        val arr = AttachmentCodec.promptJson(list)
        assertEquals(2, arr.length())
        assertEquals("C:\\up\\a.txt", arr.getJSONObject(0).getString("path"))
        assertEquals("text/plain", arr.getJSONObject(0).getString("mime"))
        assertFalse(arr.getJSONObject(0).has("name"))
        assertEquals("application/octet-stream", arr.getJSONObject(1).getString("mime"))
    }

    @Test
    fun storedAttachmentJson_roundTripsNamePathMimeAndStagedUpload() {
        val list = listOf(
            OutboxAttachment("报告.docx", "C:\\up\\报告.docx", "application/msword", "{\"path\":\"x\"}", "@file:报告.docx"),
            OutboxAttachment("pic.png", "C:\\up\\pic.png", "image/png"),
        )
        val arr = AttachmentCodec.storedJson(list)
        val back = AttachmentCodec.parseStored(arr)
        assertEquals(2, back.size)
        assertEquals("报告.docx", back[0].name)
        assertEquals("C:\\up\\报告.docx", back[0].path)
        assertEquals("application/msword", back[0].mime)
        assertEquals("{\"path\":\"x\"}", back[0].stagedUpload)
        assertEquals("@file:报告.docx", back[0].ref)
        assertEquals("pic.png", back[1].name)
        assertNull(back[1].stagedUpload)
        assertTrue(AttachmentCodec.parseStored(null).isEmpty())
    }

    @Test
    fun attachmentSubmit_fallbackUsesRefLinesAndDropsAttachmentsField() {
        val base = JSONObject()
            .put("session_id", "s_1")
            .put("text", "看下附件")
            .put("submission_id", "k1")
            .put(
                "attachments",
                org.json.JSONArray().put(JSONObject().put("path", "C:\\up\\a.txt").put("mime", "text/plain")),
            )
        val atts = listOf(
            OutboxAttachment("a.txt", "C:\\up\\a.txt", "text/plain", ref = "@file:a.txt"),
            OutboxAttachment("b.txt", "C:\\up\\b.txt", "text/plain"),
        )
        val fallback = AttachmentSubmit.fallbackParams(base, "看下附件", atts)
        assertFalse(fallback.has("attachments"))
        assertEquals("s_1", fallback.getString("session_id"))
        assertEquals("k1", fallback.getString("submission_id"))
        assertEquals("@file:a.txt\nC:\\up\\b.txt\n\n看下附件", fallback.getString("text"))
        assertTrue(AttachmentSubmit.isUnsupportedMessage("invalid_params"))
        assertTrue(AttachmentSubmit.isUnsupportedMessage("rpc error: attachments unsupported"))
        assertFalse(AttachmentSubmit.isUnsupportedMessage("请求超时"))
    }

    @Test
    fun attachmentNamesOf_readsObjectAndStringEntries() {
        val o = JSONObject("""{"attachments":[{"name":"a.txt","path":"/x/a.txt"},{"path":"/x/b.md"},"c.bin"]}""")
        assertEquals(listOf("a.txt", "b.md", "c.bin"), AttachmentCodec.namesOf(o))
        assertTrue(AttachmentCodec.namesOf(JSONObject()).isEmpty())
    }

    // ------------------------------------------------------------ outbox persistence

    private fun outboxItem(
        id: String = "k1234567890ab",
        text: String = "看下附件",
        attachments: List<OutboxAttachment> = listOf(OutboxAttachment("a.txt", "C:\\up\\a.txt", "text/plain")),
        status: String = OutboxStatus.PENDING,
    ) = OutboxItem(
        submissionId = id,
        hostId = "srv_a",
        profile = "default",
        sessionId = "s_1",
        text = text,
        createdAt = 1_800_000_000_000L,
        status = status,
        attachments = attachments,
    )

    @Test
    fun outbox_attachmentsSurviveRestart() {
        val backing = MemoryStringStore()
        val store = OutboxStore(backing)
        assertTrue(store.enqueue(outboxItem()))

        val reopened = OutboxStore(backing)
        val item = reopened.find("k1234567890ab")!!
        assertEquals("看下附件", item.text)
        assertEquals(1, item.attachments.size)
        assertEquals("a.txt", item.attachments[0].name)
        assertEquals("C:\\up\\a.txt", item.attachments[0].path)
        assertEquals("text/plain", item.attachments[0].mime)
    }

    @Test
    fun outbox_resendKeepsOriginalAttachmentsAndAllowsAttachmentOnlyMessage() {
        val backing = MemoryStringStore()
        val store = OutboxStore(backing)
        val att = OutboxAttachment("only.txt", "C:\\up\\only.txt", "text/plain")
        assertTrue(store.enqueue(outboxItem(id = "k_att_only", text = "", attachments = listOf(att))))
        store.markUnknown("k_att_only")

        val resent = OutboxStore(backing).resend("k_att_only")
        assertNotNull(resent)
        assertEquals(OutboxStatus.SENDING, resent!!.status)
        assertEquals("", resent.text)
        assertEquals(1, resent.attachments.size)
        assertEquals("C:\\up\\only.txt", resent.attachments[0].path)
        assertEquals("text/plain", resent.attachments[0].mime)
    }

    @Test
    fun outbox_rejectsEmptyTextWithoutAttachments() {
        val store = OutboxStore(MemoryStringStore())
        assertFalse(store.enqueue(outboxItem(id = "k_empty", text = "   ", attachments = emptyList())))
        assertEquals(0, store.count())
    }

    // ------------------------------------------------------------ file preview / parsing

    @Test
    fun previewPolicy_appliesText512KbAndImage2MbLimits() {
        assertEquals(FilePreviewKind.TEXT, PreviewPolicy.decide("README.md", "application/octet-stream", 512L * 1024))
        assertEquals(FilePreviewKind.TOO_LARGE, PreviewPolicy.decide("README.md", "text/markdown", 512L * 1024 + 1))
        assertEquals(FilePreviewKind.IMAGE, PreviewPolicy.decide("a.png", "image/png", 2L * 1024 * 1024))
        assertEquals(FilePreviewKind.TOO_LARGE, PreviewPolicy.decide("a.png", "image/png", 2L * 1024 * 1024 + 1))
        assertEquals(FilePreviewKind.IMAGE, PreviewPolicy.decide("a.jpg", "application/octet-stream", 100))
        assertEquals(FilePreviewKind.BINARY, PreviewPolicy.decide("a.exe", "application/octet-stream", 100))
        assertEquals(FilePreviewKind.TEXT, PreviewPolicy.decide("icon.svg", "image/svg+xml", 100))
        assertEquals(FilePreviewKind.TEXT, PreviewPolicy.decide("unknown", "text/plain", 1))
    }

    @Test
    fun dataUrl_decodesBase64AndRejectsMalformed() {
        assertEquals("hello", DataUrl.decodeText("data:text/plain;base64,aGVsbG8="))
        assertEquals("中文", DataUrl.decodeText("data:text/plain;base64,5Lit5paH"))
        assertNull(DataUrl.decode("no-comma"))
        assertNull(DataUrl.decode("data:text/plain;base64,!!!not-base64!!!"))
        assertEquals(5, DataUrl.decode("data:text/plain;base64,aGVsbG8=")!!.size)
    }

    @Test
    fun filesJson_parsesRealListingShapeAndSortsDirectoriesFirst() {
        val body = """
            {"path":"D:\\work\\app","parent":"D:\\work",
             "entries":[
               {"name":"z.txt","path":"D:\\work\\app\\z.txt","is_directory":false,"size":12,"mime_type":"text/plain"},
               {"name":"App","path":"D:\\work\\app\\App","is_directory":true,"size":null,"mime_type":null},
               {"name":"build.gradle.kts","path":"D:\\work\\app\\build.gradle.kts","is_directory":false,"size":"218","mime_type":null}
             ]}
        """.trimIndent()
        val listing = FilesJson.parseListing(body)!!
        assertEquals("D:\\work\\app", listing.path)
        assertEquals("D:\\work", listing.parent)
        assertEquals(listOf("App", "build.gradle.kts", "z.txt"), listing.entries.map { it.name })
        assertTrue(listing.entries[0].isDirectory)
        assertNull(listing.entries[0].size)
        assertEquals(218L, listing.entries[1].size)
        assertEquals(12L, listing.entries[2].size)
        assertEquals("text/plain", listing.entries[2].mimeType)
        assertNull(FilesJson.parseListing("not json"))
    }

    @Test
    fun filesJson_parsesReadResult() {
        val read = FilesJson.parseRead(
            """{"name":"a.txt","path":"D:\\a.txt","size":5,"mime_type":"text/plain","data_url":"data:text/plain;base64,aGVsbG8="}"""
        )!!
        assertEquals("a.txt", read.name)
        assertEquals(5L, read.size)
        assertEquals("text/plain", read.mimeType)
        assertEquals("hello", DataUrl.decodeText(read.dataUrl))
        assertNull(FilesJson.parseRead("""{"name":"x"}"""))
    }

    @Test
    fun fileBreadcrumbs_buildsWindowsAndPosixPaths() {
        val win = FileBreadcrumbs.build("C:\\Users\\tangxy")
        assertEquals(listOf("C:", "Users", "tangxy"), win.map { it.label })
        assertEquals(listOf("C:", "C:\\Users", "C:\\Users\\tangxy"), win.map { it.path })
        val posix = FileBreadcrumbs.build("/home/tangxy/")
        assertEquals(listOf("/", "home", "tangxy"), posix.map { it.label })
        assertEquals(listOf("/", "/home", "/home/tangxy"), posix.map { it.path })
        assertTrue(FileBreadcrumbs.build("").isEmpty())
    }

    @Test
    fun gitReviewJson_parsesRealShapeAndFallbackAliases() {
        val body = """
            {"files":[
              {"path":".gitignore","added":1,"removed":1,"status":"M","staged":false},
              {"file":"new.md","additions":"30","deletions":2,"state":"?","staged":true}
            ],"base":"main"}
        """.trimIndent()
        val parsed = GitReviewJson.parseList(body)!!
        assertEquals("main", parsed.base)
        assertEquals(2, parsed.files.size)
        assertEquals(".gitignore", parsed.files[0].path)
        assertEquals(1, parsed.files[0].added)
        assertEquals("M", parsed.files[0].status)
        assertFalse(parsed.files[0].staged)
        assertEquals("new.md", parsed.files[1].path)
        assertEquals(30, parsed.files[1].added)
        assertEquals(2, parsed.files[1].removed)
        assertTrue(parsed.files[1].staged)
        assertNull(GitReviewJson.parseList("{}")!!.base)
    }

    @Test
    fun gitReviewJson_parsesDiffText() {
        assertEquals("diff --git a/x b/x\n+hi\n", GitReviewJson.parseDiff("{\"diff\":\"diff --git a/x b/x\\n+hi\\n\"}"))
        assertEquals("", GitReviewJson.parseDiff("{\"diff\":null}"))
        assertEquals("", GitReviewJson.parseDiff("{}"))
    }

    // ------------------------------------------------------------ chat submit with attachments

    @Test
    fun chatSubmit_includesAttachmentsOnlyWhenAllowedAndNonEmpty() {
        val s = ChatStore("s_1")
        val att = OutboxAttachment("a.txt", "C:\\up\\a.txt", "text/plain")
        val sub = s.submit("看下附件", submissionId = "k1", attachments = listOf(att))!!
        val arr = sub.params.getJSONArray("attachments")
        assertEquals(1, arr.length())
        assertEquals("C:\\up\\a.txt", arr.getJSONObject(0).getString("path"))
        assertEquals("text/plain", arr.getJSONObject(0).getString("mime"))
        val msg = s.state.messages.last()
        assertEquals("user", msg.role)
        assertEquals(listOf("a.txt"), msg.attachments)

        val s2 = ChatStore("s_1")
        s2.updateCapabilities(false, emptySet(), attachmentsAllowed = false)
        val sub2 = s2.submit("看下附件", submissionId = "k2", attachments = listOf(att))!!
        assertFalse(sub2.params.has("attachments"))
        assertEquals(listOf("a.txt"), s2.state.messages.last().attachments)

        val s3 = ChatStore("s_1")
        val sub3 = s3.submit("纯文本", submissionId = "k3")!!
        assertFalse(sub3.params.has("attachments"))
    }

    @Test
    fun chatSubmit_allowsAttachmentOnlyOptimisticMessage() {
        val s = ChatStore("s_1")
        val att = OutboxAttachment("b.pdf", "C:\\up\\b.pdf", "application/pdf")
        val sub = s.submit("", submissionId = "k_att", attachments = listOf(att))!!
        assertEquals("", sub.params.getString("text"))
        assertEquals(1, sub.params.getJSONArray("attachments").length())
        assertEquals(listOf("b.pdf"), s.state.messages.last().attachments)
        assertNull(s.submit("", submissionId = "k_none"))
    }

    @Test
    fun chatResume_parsesAttachmentNamesFromMessageRows() {
        val s = ChatStore()
        val snap = JSONObject(
            """{"session_id":"s_1","messages":[{"row_id":1,"role":"user","text":"hi","attachments":[{"name":"a.txt"}]}]}"""
        )
        s.applyResume(snap)
        assertEquals(listOf("a.txt"), s.state.messages.single().attachments)
    }

    @Test
    fun parseSessions_readsCwdAndNullCwdBecomesEmpty() {
        val body = """{"sessions":[{"id":"s1","title":"T","cwd":"D:/repo","last_active_at":1798558500.0},{"id":"s2","title":"U","cwd":null}]}"""
        val items = HubApi.parseSessions(body)
        assertEquals("D:/repo", items[0].cwd)
        assertEquals("", items[1].cwd)
    }
}
