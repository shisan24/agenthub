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

class OutboxPersistFailureTest {

    private fun item(
        id: String = "k1234567890ab",
        status: String = OutboxStatus.PENDING,
        text: String = "未发送的原文",
    ) = OutboxItem(
        submissionId = id,
        hostId = "srv_a",
        profile = "default",
        sessionId = "s_1",
        text = text,
        createdAt = 1_800_000_000_000L,
        status = status,
    )

    @Test
    fun enqueueFailsAndRollsBackWhenStoreCannotPersist() {
        val backing = FailingStringStore()
        backing.failPuts = true
        val store = OutboxStore(backing)
        assertFalse(store.enqueue(item()))
        assertTrue(store.all().isEmpty())
        assertEquals(0, store.count())
        assertNull(backing.raw(OutboxStore.KEY))

        // Once storage recovers the same item can be persisted.
        backing.failPuts = false
        assertTrue(store.enqueue(item()))
        assertEquals(1, store.count())
        assertNotNull(backing.raw(OutboxStore.KEY))
    }

    @Test
    fun markSendingFailureKeepsPendingStatus() {
        val backing = FailingStringStore()
        val store = OutboxStore(backing)
        assertTrue(store.enqueue(item()))
        backing.failPuts = true
        assertFalse(store.markSending("k1234567890ab"))
        assertEquals(OutboxStatus.PENDING, store.find("k1234567890ab")!!.status)

        backing.failPuts = false
        assertTrue(store.markSending("k1234567890ab"))
        assertEquals(OutboxStatus.SENDING, store.find("k1234567890ab")!!.status)
    }

    @Test
    fun markDeliveredFailureKeepsItem() {
        val backing = FailingStringStore()
        val store = OutboxStore(backing)
        store.enqueue(item())
        store.markSending("k1234567890ab")
        backing.failPuts = true
        assertFalse(store.markDelivered("k1234567890ab"))
        assertNotNull(store.find("k1234567890ab"))
        assertEquals(OutboxStatus.SENDING, store.find("k1234567890ab")!!.status)
    }

    @Test
    fun resendFailureReturnsNullAndRestoresStatus() {
        val backing = FailingStringStore()
        val store = OutboxStore(backing)
        store.enqueue(item(status = OutboxStatus.UNKNOWN))
        backing.failPuts = true
        assertNull(store.resend("k1234567890ab"))
        assertEquals(OutboxStatus.UNKNOWN, store.find("k1234567890ab")!!.status)
        assertEquals(1, store.count())
    }

    @Test
    fun discardFailureReturnsNullAndKeepsItem() {
        val backing = FailingStringStore()
        val store = OutboxStore(backing)
        store.enqueue(item())
        store.enqueue(item(id = "k222222222222", text = "第二条"))
        backing.failPuts = true
        assertNull(store.discard("k1234567890ab"))
        assertEquals(2, store.count())
        assertNotNull(store.find("k1234567890ab"))
        assertEquals("第二条", store.all()[1].text)
    }

    @Test
    fun markUnknownAndFailedFailuresRollBack() {
        val backing = FailingStringStore()
        val store = OutboxStore(backing)
        store.enqueue(item(status = OutboxStatus.SENDING))
        backing.failPuts = true
        assertFalse(store.markUnknown("k1234567890ab"))
        assertFalse(store.markFailed("k1234567890ab"))
        assertEquals(OutboxStatus.SENDING, store.find("k1234567890ab")!!.status)
    }
}
