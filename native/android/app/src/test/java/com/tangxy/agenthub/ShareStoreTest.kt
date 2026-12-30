package com.tangxy.agenthub

import com.tangxy.agenthub.data.DraftStore
import com.tangxy.agenthub.data.PendingShare
import com.tangxy.agenthub.data.PendingShareStore
import com.tangxy.agenthub.data.ShareApplier
import com.tangxy.agenthub.data.ShareApplyOutcome
import com.tangxy.agenthub.data.ShareIds
import com.tangxy.agenthub.data.ShareLedger
import com.tangxy.agenthub.data.StringStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareStoreTest {

    private class FailingStore(private val delegate: MemoryStringStore) : StringStore {
        var failPuts = false
        override fun get(key: String): String? = delegate.get(key)
        override fun put(key: String, value: String): Boolean {
            if (failPuts) throw IllegalStateException("disk full")
            return delegate.put(key, value)
        }
        override fun remove(key: String): Boolean = delegate.remove(key)
    }

    @Test
    fun newShareId_isFreshAndMatchesRules() {
        val a = ShareIds.newId()
        val b = ShareIds.newId()
        assertNotEquals(a, b)
        assertTrue(ShareIds.isValid(a))
        assertTrue(ShareIds.isValid(b))
        assertTrue(Regex("^[A-Za-z0-9_-]{8,96}$").matches(a))
        assertFalse(ShareIds.isValid("short"))
        assertFalse(ShareIds.isValid("sh_bad id!"))
        assertFalse(ShareIds.isValid("a".repeat(97)))
        assertFalse(ShareIds.isValid("sh_中文123"))
    }

    @Test
    fun pendingStore_enqueueDedupesByShareIdAndAckRemoves() {
        val backing = MemoryStringStore()
        val store = PendingShareStore(backing)
        val s1 = PendingShare("sh_aaaaaaaaaaaa", "第一条分享", 100L)
        assertTrue(store.enqueue(s1))
        assertFalse(store.enqueue(s1.copy(text = "重复投递")))
        assertTrue(store.enqueue(PendingShare("sh_bbbbbbbbbbbb", "第二条", 200L)))
        assertEquals(listOf("sh_aaaaaaaaaaaa", "sh_bbbbbbbbbbbb"), store.list().map { it.shareId })
        assertEquals("第一条分享", store.find("sh_aaaaaaaaaaaa")?.text)

        // Persists across instances (process restart) until ACKed.
        assertEquals(2, PendingShareStore(backing).list().size)
        store.ack("sh_aaaaaaaaaaaa")
        assertEquals(listOf("sh_bbbbbbbbbbbb"), store.list().map { it.shareId })
        store.ack("sh_unknown0000")
        assertEquals(1, store.list().size)
        store.ack("sh_bbbbbbbbbbbb")
        assertTrue(store.list().isEmpty())
        assertNull(backing.raw(PendingShareStore.KEY))

        // Invalid ids/text are rejected.
        assertFalse(store.enqueue(PendingShare("bad id", "x", 1L)))
        assertFalse(store.enqueue(PendingShare("sh_cccccccccccc", "", 1L)))
    }

    @Test
    fun apply_writesDraftRecordsLedgerAndAcks() {
        val backing = MemoryStringStore()
        val pending = PendingShareStore(backing)
        val ledger = ShareLedger(backing) { 5_000L }
        val drafts = DraftStore(backing)
        val applier = ShareApplier(pending, ledger, drafts)

        pending.enqueue(PendingShare("sh_8f3a2c1d", "《民法典》第 577 条", 1_000L))
        val outcome = applier.apply("sh_8f3a2c1d", "srv_a", "default", "s_1")
        assertEquals(ShareApplyOutcome.Applied, outcome)
        assertEquals("《民法典》第 577 条", drafts.load("srv_a", "default", "s_1"))
        assertTrue(ledger.isApplied("sh_8f3a2c1d"))
        val entry = ledger.entry("sh_8f3a2c1d")!!
        assertEquals("srv_a:default", entry.scope)
        assertEquals("s_1", entry.sid)
        assertEquals(5_000L, entry.at)
        assertTrue(pending.list().isEmpty())
        // Draft key stays scoped to that host/profile/session.
        assertEquals("", drafts.load("srv_a", "default", "s_2"))
        assertEquals("", drafts.load("srv_b", "default", "s_1"))
    }

    @Test
    fun apply_preservesExistingDraftAndAppendsAtEnd() {
        assertEquals("old\n\nnew", ShareApplier.appendDraft("old", "new"))
        assertEquals("old\n\nnew", ShareApplier.appendDraft("old\n", "new"))
        assertEquals("old\n\nnew", ShareApplier.appendDraft("old\n\n", "new"))
        assertEquals("new", ShareApplier.appendDraft("", "new"))

        val backing = MemoryStringStore()
        val pending = PendingShareStore(backing)
        val ledger = ShareLedger(backing)
        val drafts = DraftStore(backing)
        drafts.save("srv_a", "default", "s_1", "已有草稿")
        pending.enqueue(PendingShare("sh_111111111111", "分享追加", 1L))
        val applier = ShareApplier(pending, ledger, drafts)
        assertEquals(ShareApplyOutcome.Applied, applier.apply("sh_111111111111", "srv_a", "default", "s_1"))
        assertEquals("已有草稿\n\n分享追加", drafts.load("srv_a", "default", "s_1"))
        assertTrue(pending.list().isEmpty())
    }

    @Test
    fun replayingSameShareId_onlyAcksWithoutDoubleWrite() {
        val backing = MemoryStringStore()
        val pending = PendingShareStore(backing)
        val ledger = ShareLedger(backing)
        val drafts = DraftStore(backing)
        val applier = ShareApplier(pending, ledger, drafts)

        val share = PendingShare("sh_8f3a2c1d", "只应出现一次", 1L)
        pending.enqueue(share)
        assertEquals(ShareApplyOutcome.Applied, applier.apply("sh_8f3a2c1d", "srv_a", "default", "s_1"))
        assertEquals("只应出现一次", drafts.load("srv_a", "default", "s_1"))

        // Re-delivery of the same shareId (e.g. ACK lost / broadcast repeated): enqueue accepts the
        // pending item again, but apply must only ACK it and leave the draft untouched.
        assertTrue(pending.enqueue(share))
        val replay = applier.apply("sh_8f3a2c1d", "srv_a", "default", "s_1")
        assertEquals(ShareApplyOutcome.AlreadyApplied, replay)
        assertEquals("只应出现一次", drafts.load("srv_a", "default", "s_1"))
        assertTrue(pending.list().isEmpty())
        assertEquals(1, ledger.count())

        // Even a re-delivery aimed at another session is not re-applied or moved.
        assertTrue(pending.enqueue(share))
        assertEquals(ShareApplyOutcome.AlreadyApplied, applier.apply("sh_8f3a2c1d", "srv_a", "default", "s_2"))
        assertEquals("", drafts.load("srv_a", "default", "s_2"))
        assertTrue(pending.list().isEmpty())
    }

    @Test
    fun twoSeparateSharesWithSameText_applyTwice() {
        val backing = MemoryStringStore()
        val pending = PendingShareStore(backing)
        val ledger = ShareLedger(backing)
        val drafts = DraftStore(backing)
        val applier = ShareApplier(pending, ledger, drafts)

        pending.enqueue(PendingShare(ShareIds.newId(), "同文", 1L))
        pending.enqueue(PendingShare(ShareIds.newId(), "同文", 2L))
        val first = pending.list()[0].shareId
        val second = pending.list()[1].shareId
        assertEquals(ShareApplyOutcome.Applied, applier.apply(first, "srv_a", "default", "s_1"))
        assertEquals(ShareApplyOutcome.Applied, applier.apply(second, "srv_a", "default", "s_1"))
        assertEquals("同文\n\n同文", drafts.load("srv_a", "default", "s_1"))
        assertEquals(2, ledger.count())
    }

    @Test
    fun failedDraftWrite_keepsSharePendingForRetryAndCopy() {
        val backing = MemoryStringStore()
        val failing = FailingStore(backing)
        val pending = PendingShareStore(backing)
        val ledger = ShareLedger(backing)
        val drafts = DraftStore(failing)
        val applier = ShareApplier(pending, ledger, drafts)

        pending.enqueue(PendingShare("sh_8f3a2c1d", "失败也要保留原文", 1L))
        failing.failPuts = true
        val failed = applier.apply("sh_8f3a2c1d", "srv_a", "default", "s_1")
        assertTrue(failed is ShareApplyOutcome.Failed)
        assertTrue((failed as ShareApplyOutcome.Failed).message.isNotBlank())
        // Not ACKed, not ledgered, draft untouched; original text still available for copy/retry.
        assertEquals("失败也要保留原文", pending.find("sh_8f3a2c1d")?.text)
        assertFalse(ledger.isApplied("sh_8f3a2c1d"))
        assertEquals("", drafts.load("srv_a", "default", "s_1"))

        // Retry after storage recovers succeeds and ACKs exactly once.
        failing.failPuts = false
        assertEquals(ShareApplyOutcome.Applied, applier.apply("sh_8f3a2c1d", "srv_a", "default", "s_1"))
        assertEquals("失败也要保留原文", drafts.load("srv_a", "default", "s_1"))
        assertTrue(pending.list().isEmpty())
    }

    @Test
    fun newSessionDraft_usesUnboundKey() {
        val backing = MemoryStringStore()
        val pending = PendingShareStore(backing)
        val ledger = ShareLedger(backing)
        val drafts = DraftStore(backing)
        val applier = ShareApplier(pending, ledger, drafts)

        pending.enqueue(PendingShare("sh_8f3a2c1d", "给新会话的草稿", 1L))
        val outcome = applier.apply("sh_8f3a2c1d", "srv_a", "default", ShareApplier.NEW_SESSION_DRAFT)
        assertEquals(ShareApplyOutcome.Applied, outcome)
        assertEquals("给新会话的草稿", drafts.load("srv_a", "default", "__new__"))
        assertEquals("__new__", ledger.entry("sh_8f3a2c1d")?.sid)
    }

    @Test
    fun ledger_capsEntriesAt60EvictingOldest() {
        val store = MemoryStringStore()
        val ledger = ShareLedger(store)
        val ids = (1..65).map { String.format("sh_%012d", it) }
        ids.forEachIndexed { index, id ->
            assertTrue(ledger.record(id, "srv:default", "s_1", 1_000L + index))
        }
        assertEquals(60, ledger.count())
        assertFalse(ledger.isApplied(ids.first()))
        assertTrue(ledger.isApplied(ids.last()))
        assertFalse(ledger.record("bad id", "srv:default", "s_1"))
        // Ledger survives a new instance over the same store.
        assertEquals(60, ShareLedger(store).count())
    }
}
