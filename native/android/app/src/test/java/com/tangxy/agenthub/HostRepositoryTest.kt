package com.tangxy.agenthub

import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.HostRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostRepositoryTest {

    @Test
    fun addNormalizesUrlNameAndProfile() {
        val store = MemoryStringStore()
        val repo = HostRepository(store)

        val saved = repo.addOrUpdate(
            HostEntry(id = "", name = "   ", url = " 192.168.1.10:9119/ ", username = " tangxy ", profile = "  ")
        )
        assertTrue(saved != null)
        assertTrue(saved!!.id.startsWith("srv_"))
        assertEquals("http://192.168.1.10:9119", saved.url)
        assertEquals("192.168.1.10", saved.name)
        assertEquals("tangxy", saved.username)
        assertEquals("default", saved.profile)

        val loaded = repo.load()
        assertEquals(1, loaded.size)
        assertEquals(saved.id, loaded[0].id)
        assertEquals("http://192.168.1.10:9119", loaded[0].url)
    }

    @Test
    fun addRejectsInvalidUrl() {
        val repo = HostRepository(MemoryStringStore())
        assertNull(repo.addOrUpdate(HostEntry(id = "", name = "x", url = "ftp://bad")))
        assertTrue(repo.load().isEmpty())
    }

    @Test
    fun nameIsTruncatedTo80Chars() {
        val longName = "a".repeat(120)
        val repo = HostRepository(MemoryStringStore())
        val saved = repo.addOrUpdate(HostEntry(id = "", name = longName, url = "10.0.2.2:9119"))
        assertEquals(80, saved!!.name.length)
    }

    @Test
    fun currentHostAndSetCurrentPersist() {
        val store = MemoryStringStore()
        val repo = HostRepository(store)
        val first = repo.addOrUpdate(HostEntry(id = "srv_1", name = "A", url = "192.168.1.10:9119"))!!
        val second = repo.addOrUpdate(HostEntry(id = "srv_2", name = "B", url = "192.168.1.11:9119"))!!
        assertNull(repo.currentHost())

        val touched = repo.setCurrent(first.id)
        assertEquals("srv_1", touched!!.id)
        assertTrue(touched.lastUsed > 0L)
        assertEquals("srv_1", repo.currentId())
        assertEquals("A", repo.currentHost()!!.name)

        // Reload from the same backing store simulates app restart.
        val reloaded = HostRepository(store)
        assertEquals("srv_1", reloaded.currentHost()!!.id)
        assertEquals(2, reloaded.load().size)
        assertEquals(second.id, reloaded.load()[1].id)
    }

    @Test
    fun updateExistingKeepsIdAndOrder() {
        val repo = HostRepository(MemoryStringStore())
        repo.addOrUpdate(HostEntry(id = "srv_1", name = "A", url = "192.168.1.10:9119"))
        repo.addOrUpdate(HostEntry(id = "srv_2", name = "B", url = "192.168.1.11:9119"))
        repo.addOrUpdate(HostEntry(id = "srv_1", name = "A2", url = "http://192.168.1.10:9119/", profile = "work"))

        val list = repo.load()
        assertEquals(2, list.size)
        assertEquals("srv_1", list[0].id)
        assertEquals("A2", list[0].name)
        assertEquals("work", list[0].profile)
    }

    @Test
    fun deleteRemovesHostAndClearsCurrent() {
        val repo = HostRepository(MemoryStringStore())
        repo.addOrUpdate(HostEntry(id = "srv_1", name = "A", url = "192.168.1.10:9119"))
        repo.setCurrent("srv_1")

        val removed = repo.delete("srv_1")
        assertEquals("srv_1", removed!!.id)
        assertTrue(repo.load().isEmpty())
        assertNull(repo.currentId())
        assertNull(repo.currentHost())
    }

    @Test
    fun loadSkipsCorruptEntriesAndNormalizes() {
        val store = MemoryStringStore()
        store.put(
            "hosts_v1",
            "[{\"id\":\"srv_ok\",\"name\":\"\",\"url\":\"http://10.0.2.2:9119/\",\"username\":\"u\",\"profile\":\"\",\"lastUsed\":123}," +
                "{\"id\":\"\",\"name\":\"bad\",\"url\":\"http://10.0.2.3:9119\"}," +
                "{\"id\":\"srv_bad\",\"name\":\"bad\",\"url\":\"ftp://nope\"}]"
        )
        val list = HostRepository(store).load()
        assertEquals(1, list.size)
        assertEquals("srv_ok", list[0].id)
        assertEquals("10.0.2.2", list[0].name)
        assertEquals("default", list[0].profile)
        assertEquals(123L, list[0].lastUsed)
    }
}
