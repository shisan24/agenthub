package com.tangxy.agenthub

import com.tangxy.agenthub.data.ChatStore
import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.data.ThemeStore
import com.tangxy.agenthub.data.AhThemeMode
import com.tangxy.agenthub.data.useDark
import com.tangxy.agenthub.data.PendingCard
import com.tangxy.agenthub.data.PendingCenter
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class M3DataTest {

    @Test
    fun parseMutationSnapshot_readsRuntimeFenceFields() {
        val snap = HubApi.parseMutationSnapshot(
            """{"session_id":"s_1","exists":true,"runtime_revision":12,"runtime_generation":7,"project_id":null}"""
        )
        assertEquals(12, snap.revision)
        assertEquals(7, snap.generation)
    }

    @Test
    fun parseMutationSnapshot_ignoresMissingOrMalformedFields() {
        assertNull(HubApi.parseMutationSnapshot("""{"session_id":"s_1","exists":true}""").revision)
        assertNull(HubApi.parseMutationSnapshot("""{"session_id":"s_1"}""").generation)
        val snap = HubApi.parseMutationSnapshot("""{"runtime_revision":"9","runtime_generation":"3"}""")
        assertEquals(9, snap.revision)
        assertEquals(3, snap.generation)
        val missing = HubApi.parseMutationSnapshot("not json")
        assertNull(missing.revision)
        assertNull(missing.generation)
    }

    @Test
    fun submitWithProvidedSubmissionIdReusesIt() {
        val store = ChatStore("s_1")
        val sub = store.submit("你好", submissionId = "kfixed123456")!!
        assertEquals("kfixed123456", sub.submissionId)
        assertEquals("kfixed123456", sub.params.getString("submission_id"))
        assertEquals("kfixed123456", store.state.messages.last().submissionId)
        assertEquals("u_kfixed123456", store.state.messages.last().id)
    }

    @Test
    fun themeStorePersistsAndResolvesMode() {
        val backing = MemoryStringStore()
        val store = ThemeStore(backing)
        assertEquals(AhThemeMode.SYSTEM, store.load())

        store.save(AhThemeMode.DARK)
        assertEquals(AhThemeMode.DARK, ThemeStore(backing).load())
        assertTrue(AhThemeMode.DARK.useDark(systemDark = false))
        assertFalse(AhThemeMode.LIGHT.useDark(systemDark = true))
        assertTrue(AhThemeMode.SYSTEM.useDark(systemDark = true))
        assertEquals("dark", backing.get(ThemeStore.KEY))

        store.save(AhThemeMode.LIGHT)
        assertEquals(AhThemeMode.LIGHT, ThemeStore(backing).load())
        // Unknown stored value falls back to system.
        backing.put(ThemeStore.KEY, "weird")
        assertEquals(AhThemeMode.SYSTEM, store.load())
    }

    @Test
    fun pendingCenterCollectsAndClearsCards() {
        val center = PendingCenter()
        val card = PendingCard(
            key = "p1",
            kind = "approval",
            form = "A",
            sessionId = "s_1",
            promptId = "p1",
            command = "rm -rf /tmp/x",
        )
        center.update("srv_a", "default", "s_1", "会话一", listOf(card))
        assertEquals(1, center.count())
        assertEquals("srv_a", center.all()[0].hostId)
        assertEquals("会话一", center.all()[0].sessionTitle)

        center.update("srv_a", "default", "s_1", "会话一", emptyList())
        assertEquals(0, center.count())
        center.update("srv_a", "default", "s_1", "会话一", listOf(card))
        center.clear("srv_a", "s_1")
        assertEquals(0, center.count())
        assertTrue(center.all().isEmpty())
    }

    @Test
    fun outboxJsonUsesSnapshotAndSessionKeys() {
        val backing = MemoryStringStore()
        val store = com.tangxy.agenthub.data.OutboxStore(backing)
        store.enqueue(
            com.tangxy.agenthub.data.OutboxItem(
                submissionId = "k000000000001",
                hostId = "srv_a",
                profile = "default",
                sessionId = "s_1",
                text = "hi",
                createdAt = 1L,
                status = com.tangxy.agenthub.data.OutboxStatus.PENDING,
            )
        )
        val raw = backing.get(com.tangxy.agenthub.data.OutboxStore.KEY)!!
        val arr = org.json.JSONArray(raw)
        val o = arr.getJSONObject(0)
        assertEquals("k000000000001", o.getString("submission_id"))
        assertEquals("srv_a", o.getString("hostId"))
        assertEquals("default", o.getString("profile"))
        assertEquals("s_1", o.getString("sessionId"))
        assertEquals("hi", o.getString("text"))
        assertEquals(1L, o.getLong("createdAt"))
        assertEquals("pending", o.getString("status"))
        assertTrue(o.has("status"))
    }
}
