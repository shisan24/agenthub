package com.tangxy.agenthub

import com.tangxy.agenthub.data.DraftStore
import com.tangxy.agenthub.data.DraftSync
import com.tangxy.agenthub.data.PendingShare
import com.tangxy.agenthub.data.PendingShareStore
import com.tangxy.agenthub.data.ShareApplier
import com.tangxy.agenthub.data.ShareApplyOutcome
import com.tangxy.agenthub.data.ShareIds
import com.tangxy.agenthub.data.ShareLedger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DraftSyncTest {

    @Test
    fun externalShareWriteIsObservedAndNotOverwrittenByContinuedTyping() {
        val backing = MemoryStringStore()
        val drafts = DraftStore(backing)
        drafts.save("srv_a", "default", "s_1", "旧草稿")

        val mirror = DraftSync(drafts, "srv_a", "default", "s_1")
        assertEquals("旧草稿", mirror.initial())

        // Share panel writes to the currently open session from another path.
        val pending = PendingShareStore(backing)
        val ledger = ShareLedger(backing)
        val applier = ShareApplier(pending, ledger, drafts)
        val shareId = ShareIds.newId()
        assertTrue(pending.enqueue(PendingShare(shareId, "分享文本", 1L)))
        assertEquals(ShareApplyOutcome.Applied, applier.apply(shareId, "srv_a", "default", "s_1"))

        // The UI sees the external revision and refreshes the input box.
        val merged = mirror.onExternalChange()
        assertEquals("旧草稿\n\n分享文本", merged)
        assertNull(mirror.onExternalChange())

        // User keeps typing: the saved draft keeps the shared text and appends the new input.
        val typed = merged + "!"
        mirror.onUserInput(typed)
        assertEquals("旧草稿\n\n分享文本!", drafts.load("srv_a", "default", "s_1"))
        // Own keystroke does not re-trigger a reload.
        assertNull(mirror.onExternalChange())
    }

    @Test
    fun ownKeystrokesAreNotTreatedAsExternalChanges() {
        val drafts = DraftStore(MemoryStringStore())
        val mirror = DraftSync(drafts, "srv_a", "default", "s_1")
        assertEquals("", mirror.initial())
        mirror.onUserInput("你好")
        assertNull(mirror.onExternalChange())
        assertEquals("你好", drafts.load("srv_a", "default", "s_1"))

        // Another session's write bumps the global revision but not this draft's version.
        drafts.save("srv_a", "default", "s_2", "别的会话")
        assertNull(mirror.onExternalChange())
        assertEquals("你好", drafts.load("srv_a", "default", "s_1"))
    }

    @Test
    fun externalClearRefreshesInputToEmpty() {
        val drafts = DraftStore(MemoryStringStore())
        drafts.save("srv_a", "default", "s_1", "将被清除")
        val mirror = DraftSync(drafts, "srv_a", "default", "s_1")
        assertEquals("将被清除", mirror.initial())
        drafts.clear("srv_a", "default", "s_1")
        assertEquals("", mirror.onExternalChange())
        assertNull(mirror.onExternalChange())
    }
}
