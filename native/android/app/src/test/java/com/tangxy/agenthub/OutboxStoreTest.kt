package com.tangxy.agenthub

import com.tangxy.agenthub.data.OutboxItem
import com.tangxy.agenthub.data.OutboxStatus
import com.tangxy.agenthub.data.OutboxStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OutboxStoreTest {

    private fun item(
        id: String = "k1234567890ab",
        host: String = "srv_a",
        profile: String = "default",
        session: String = "s_1",
        text: String = "帮我看下这份合同第三条",
        at: Long = 1_800_000_000_000L,
        status: String = OutboxStatus.PENDING,
    ) = OutboxItem(
        submissionId = id,
        hostId = host,
        profile = profile,
        sessionId = session,
        text = text,
        createdAt = at,
        status = status,
    )

    @Test
    fun enqueuePersistsAndSurvivesRestart() {
        val backing = MemoryStringStore()
        val store = OutboxStore(backing, clockMs = { 1_800_000_000_000L })
        assertTrue(store.enqueue(item()))

        val reopened = OutboxStore(backing)
        val items = reopened.all()
        assertEquals(1, items.size)
        val it = items[0]
        assertEquals("k1234567890ab", it.submissionId)
        assertEquals("srv_a", it.hostId)
        assertEquals("default", it.profile)
        assertEquals("s_1", it.sessionId)
        assertEquals("帮我看下这份合同第三条", it.text)
        assertEquals(1_800_000_000_000L, it.createdAt)
        assertEquals(OutboxStatus.PENDING, it.status)
    }

    @Test
    fun deliveredReceiptRemovesItem() {
        val store = OutboxStore(MemoryStringStore())
        store.enqueue(item())
        assertTrue(store.markSending("k1234567890ab"))
        assertEquals(OutboxStatus.SENDING, store.find("k1234567890ab")!!.status)
        assertTrue(store.markDelivered("k1234567890ab"))
        assertNull(store.find("k1234567890ab"))
        assertEquals(0, store.count())
    }

    @Test
    fun sendingBecomesUnknownAfterProcessRestartAndStaysUnknown() {
        val backing = MemoryStringStore()
        val store = OutboxStore(backing)
        store.enqueue(item())
        store.markSending("k1234567890ab")

        // Process killed before receipt -> next launch downgrades to unknown.
        val restarted = OutboxStore(backing)
        assertEquals(1, restarted.count())
        val it = restarted.find("k1234567890ab")!!
        assertEquals(OutboxStatus.UNKNOWN, it.status)
        // Persisted as unknown, never dropped and never resent automatically.
        val third = OutboxStore(backing)
        assertEquals(OutboxStatus.UNKNOWN, third.find("k1234567890ab")!!.status)
        assertEquals(1, third.count())
        assertEquals("帮我看下这份合同第三条", third.find("k1234567890ab")!!.text)
    }

    @Test
    fun unknownIsNotAutoResentOrAutoRemoved() {
        val backing = MemoryStringStore()
        val store = OutboxStore(backing)
        store.enqueue(item())
        store.markSending("k1234567890ab")
        store.markUnknown("k1234567890ab")
        assertEquals(OutboxStatus.UNKNOWN, store.find("k1234567890ab")!!.status)

        // Loading again repeatedly must not change status or count.
        repeat(3) {
            val reloaded = OutboxStore(backing)
            assertEquals(OutboxStatus.UNKNOWN, reloaded.find("k1234567890ab")!!.status)
            assertEquals(1, reloaded.count())
        }
    }

    @Test
    fun resendReusesOriginalSubmissionIdAndSession() {
        val store = OutboxStore(MemoryStringStore())
        store.enqueue(item(status = OutboxStatus.UNKNOWN))
        val before = store.all()

        val resent = store.resend("k1234567890ab")
        assertNotNull(resent)
        assertEquals("k1234567890ab", resent!!.submissionId)
        assertEquals("s_1", resent.sessionId)
        assertEquals("srv_a", resent.hostId)
        assertEquals("default", resent.profile)
        assertEquals("帮我看下这份合同第三条", resent.text)
        assertEquals(OutboxStatus.SENDING, resent.status)

        // No new item is generated and the submission id is unchanged.
        val after = store.all()
        assertEquals(1, after.size)
        assertEquals(before.map { it.submissionId }, after.map { it.submissionId })
        assertEquals("k1234567890ab", after[0].submissionId)
        assertEquals(OutboxStatus.SENDING, after[0].status)
    }

    @Test
    fun resendOfMissingItemReturnsNull() {
        val store = OutboxStore(MemoryStringStore())
        assertNull(store.resend("k_missing"))
        assertEquals(0, store.count())
    }

    @Test
    fun discardRemovesOnlyLocalRow() {
        val backing = MemoryStringStore()
        val store = OutboxStore(backing)
        store.enqueue(item(id = "k111111111111", text = "第一条"))
        store.enqueue(item(id = "k222222222222", text = "第二条", status = OutboxStatus.UNKNOWN))

        val removed = store.discard("k111111111111")
        assertNotNull(removed)
        assertEquals("第一条", removed!!.text)
        assertEquals(1, store.count())
        assertNull(store.find("k111111111111"))
        assertEquals("第二条", store.find("k222222222222")!!.text)

        // Persisted removal survives restart.
        val reopened = OutboxStore(backing)
        assertEquals(1, reopened.count())
        assertNull(reopened.find("k111111111111"))
    }

    @Test
    fun capacityRejectsNewItemsWithoutDroppingOld() {
        val store = OutboxStore(MemoryStringStore())
        for (i in 0 until OutboxStore.MAX_ITEMS) {
            assertTrue(store.enqueue(item(id = "k%011d".format(i), text = "消息 $i")))
        }
        assertEquals(200, store.count())
        assertFalse(store.enqueue(item(id = "k_overflow", text = "第 201 条")))
        assertEquals(200, store.count())
        // Old items untouched, overflow not present.
        assertEquals("消息 0", store.all().first().text)
        assertEquals("k%011d".format(0), store.all().first().submissionId)
        assertEquals("消息 199", store.all().last().text)
        assertNull(store.find("k_overflow"))

        // Discarding one frees a slot for a new item.
        assertNotNull(store.discard("k%011d".format(0)))
        assertEquals(199, store.count())
        assertTrue(store.enqueue(item(id = "k_overflow", text = "第 201 条")))
        assertEquals(200, store.count())
        assertEquals("k_overflow", store.all().last().submissionId)
    }

    @Test
    fun explicitServerRejectMarksFailedAndStaysVisible() {
        val store = OutboxStore(MemoryStringStore())
        store.enqueue(item())
        assertTrue(store.markFailed("k1234567890ab"))
        assertEquals(OutboxStatus.FAILED, store.find("k1234567890ab")!!.status)
        assertEquals(1, store.count())
    }

    @Test
    fun duplicateSubmissionIdIsRejected() {
        val store = OutboxStore(MemoryStringStore())
        assertTrue(store.enqueue(item()))
        assertFalse(store.enqueue(item(text = "重复提交")))
        assertEquals(1, store.count())
        assertEquals("帮我看下这份合同第三条", store.all()[0].text)
    }

    @Test
    fun newSubmissionIdFormat() {
        val id = OutboxStore.newSubmissionId()
        assertEquals(13, id.length)
        assertTrue(id.startsWith("k"))
        assertTrue(id.drop(1).all { it in '0'..'9' || it in 'a'..'f' })
    }
}
