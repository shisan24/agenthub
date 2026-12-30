package com.tangxy.agenthub

import com.tangxy.agenthub.data.DraftStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DraftStoreTest {

    @Test
    fun draftRoundTripAndPersistsAcrossInstances() {
        val backing = MemoryStringStore()
        val store = DraftStore(backing)
        store.save("srv_a", "default", "s_1", "帮我看下第三条")

        assertEquals("帮我看下第三条", store.load("srv_a", "default", "s_1"))
        // New instance over the same StringStore (simulates app restart).
        assertEquals("帮我看下第三条", DraftStore(backing).load("srv_a", "default", "s_1"))
    }

    @Test
    fun draftsAreScopedByHostProfileAndSession() {
        val store = DraftStore(MemoryStringStore())
        store.save("srv_a", "default", "s_1", "A/default/1")
        store.save("srv_a", "default", "s_2", "A/default/2")
        store.save("srv_a", "work", "s_1", "A/work/1")
        store.save("srv_b", "default", "s_1", "B/default/1")

        assertEquals("A/default/1", store.load("srv_a", "default", "s_1"))
        assertEquals("A/default/2", store.load("srv_a", "default", "s_2"))
        assertEquals("A/work/1", store.load("srv_a", "work", "s_1"))
        assertEquals("B/default/1", store.load("srv_b", "default", "s_1"))
        assertEquals("", store.load("srv_b", "default", "s_2"))
        assertEquals("", store.load("srv_c", "default", "s_1"))
    }

    @Test
    fun clearAndBlankRemoveOnlyTheTargetScope() {
        val store = DraftStore(MemoryStringStore())
        store.save("srv_a", "default", "s_1", "one")
        store.save("srv_a", "default", "s_2", "two")

        store.clear("srv_a", "default", "s_1")
        assertEquals("", store.load("srv_a", "default", "s_1"))
        assertEquals("two", store.load("srv_a", "default", "s_2"))

        store.save("srv_a", "default", "s_2", "")
        assertEquals("", store.load("srv_a", "default", "s_2"))
    }

    @Test
    fun keysDoNotCollideOnSeparatorCharacters() {
        val backing = MemoryStringStore()
        val store = DraftStore(backing)
        store.save("a|b", "c", "d", "first")
        store.save("a", "b|c", "d", "second")
        store.save("a", "b", "c|d", "third")

        assertEquals("first", store.load("a|b", "c", "d"))
        assertEquals("second", store.load("a", "b|c", "d"))
        assertEquals("third", store.load("a", "b", "c|d"))
        assertEquals(3, backing.keys().size)
        assertTrue(backing.keys().all { it.startsWith("hermes.ndraft.v2|") })
    }
}
