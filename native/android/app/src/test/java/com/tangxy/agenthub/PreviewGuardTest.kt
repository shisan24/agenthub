package com.tangxy.agenthub

import com.tangxy.agenthub.data.BoundedBody
import com.tangxy.agenthub.data.FilePreviewKind
import com.tangxy.agenthub.data.FilesJson
import com.tangxy.agenthub.data.HubException
import com.tangxy.agenthub.data.PreviewPolicy
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewGuardTest {

    @Test
    fun unknownSizeIsTreatedAsTooLargeForTextAndImage() {
        assertEquals(FilePreviewKind.TOO_LARGE, PreviewPolicy.decide("a.txt", "text/plain", null))
        assertEquals(FilePreviewKind.TOO_LARGE, PreviewPolicy.decide("a.png", "image/png", null))
        assertEquals(FilePreviewKind.BINARY, PreviewPolicy.decide("a.bin", "application/octet-stream", null))
        assertEquals(FilePreviewKind.TEXT, PreviewPolicy.decide("a.txt", "text/plain", 0L))
    }

    @Test
    fun parseReadKeepsUnknownSizeAsNull() {
        val missing = FilesJson.parseRead(
            """{"name":"a.txt","path":"D:\\a.txt","mime_type":"text/plain","data_url":"data:text/plain;base64,aGk="}"""
        )!!
        assertNull(missing.size)

        val badString = FilesJson.parseRead(
            """{"name":"a.txt","size":"nope","data_url":"data:text/plain;base64,aGk="}"""
        )!!
        assertNull(badString.size)

        val zero = FilesJson.parseRead(
            """{"name":"a.txt","size":0,"data_url":"data:text/plain;base64,aGk="}"""
        )!!
        assertEquals(0L, zero.size)

        val str = FilesJson.parseRead(
            """{"name":"a.txt","size":"218","data_url":"data:text/plain;base64,aGk="}"""
        )!!
        assertEquals(218L, str.size)
    }

    @Test
    fun checkReadRejectsOversizedDeclaredDataUrlAndDecodedBytes() {
        val ok = "data:text/plain;base64,aGVsbG8="
        assertNull(PreviewPolicy.checkRead(FilePreviewKind.TEXT, 5L, ok, 5L))
        assertNotNull(PreviewPolicy.checkRead(FilePreviewKind.TEXT, PreviewPolicy.TEXT_LIMIT + 1, ok, 5L))
        assertNotNull(PreviewPolicy.checkRead(FilePreviewKind.IMAGE, PreviewPolicy.IMAGE_LIMIT + 1, ok, 5L))
        // data_url larger than the kind's char budget is rejected before decoding.
        val huge = "data:text/plain;base64," + "A".repeat((PreviewPolicy.TEXT_LIMIT * 3 + 600).toInt())
        assertNotNull(PreviewPolicy.checkRead(FilePreviewKind.TEXT, null, huge, null))
        // Decoded size exceeding the limit is rejected even if the declared size lied.
        assertNotNull(PreviewPolicy.checkRead(FilePreviewKind.TEXT, 10L, ok, PreviewPolicy.TEXT_LIMIT + 1))
        assertNotNull(PreviewPolicy.checkRead(FilePreviewKind.IMAGE, 10L, ok, PreviewPolicy.IMAGE_LIMIT + 1))
    }

    @Test
    fun boundedBodyReadsWithinLimitAndStopsWhenExceeded() {
        val exact = Buffer().writeUtf8("hello")
        assertEquals("hello", BoundedBody.read(exact, 5L))

        val over = Buffer().writeUtf8("hello!")
        var threw = false
        try {
            BoundedBody.read(over, 5L)
        } catch (e: HubException) {
            threw = true
            assertTrue(e.message!!.contains("过大"))
        }
        assertTrue("expected HubException", threw)

        // Streams (not just in-memory buffers) are consumed in chunks under the cap.
        val big = Buffer().write(ByteArray(64 * 1024) { 'x'.code.toByte() })
        var threwBig = false
        try {
            BoundedBody.read(big, 1024L)
        } catch (e: HubException) {
            threwBig = true
        }
        assertTrue("expected HubException for 64KB with 1KB cap", threwBig)
    }

    @Test
    fun responseCapCoversMaxPreviewPayload() {
        // 2MB image -> ~2.67MB base64 + JSON overhead; 4MB cap leaves headroom.
        assertTrue(PreviewPolicy.MAX_READ_RESPONSE_BYTES > PreviewPolicy.IMAGE_LIMIT * 4 / 3)
    }
}
