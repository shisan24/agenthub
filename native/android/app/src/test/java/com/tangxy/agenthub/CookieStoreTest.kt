package com.tangxy.agenthub

import com.tangxy.agenthub.data.CookieCodec
import com.tangxy.agenthub.data.CookieStore
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CookieStoreTest {

    private fun cookie(
        name: String = "hermes_hub_device",
        value: String = "secret-value",
        domain: String = "192.168.1.10",
        path: String = "/",
        expiresAt: Long = 5_000_000_000_000L,
        secure: Boolean = false,
        httpOnly: Boolean = true,
        persistent: Boolean = true,
        hostOnly: Boolean = true,
    ): Cookie {
        val builder = Cookie.Builder().name(name).value(value).path(path)
        if (hostOnly) builder.hostOnlyDomain(domain) else builder.domain(".$domain")
        if (persistent) builder.expiresAt(expiresAt)
        if (secure) builder.secure()
        if (httpOnly) builder.httpOnly()
        return builder.build()
    }

    @Test
    fun codec_roundTripsAllFields() {
        val original = listOf(
            cookie(),
            cookie(name = "session", value = "abc=123", path = "/api", expiresAt = 4_000_000_000_000L),
        )
        val encoded = CookieCodec.encode(original)
        assertFalse(encoded.contains("\n"))
        val decoded = CookieCodec.decode(encoded)
        assertEquals(2, decoded.size)
        assertEquals(original[0], decoded[0])
        assertEquals(original[1], decoded[1])
        assertEquals("hermes_hub_device", decoded[0].name)
        assertEquals("secret-value", decoded[0].value)
        assertEquals(5_000_000_000_000L, decoded[0].expiresAt)
        assertTrue(decoded[0].httpOnly)
        assertTrue(decoded[0].hostOnly)
        assertTrue(decoded[0].persistent)
        assertFalse(decoded[0].secure)
        assertEquals("/api", decoded[1].path)
    }

    @Test
    fun codec_handlesCorruptAndEmptyInput() {
        assertTrue(CookieCodec.decode(null).isEmpty())
        assertTrue(CookieCodec.decode("").isEmpty())
        assertTrue(CookieCodec.decode("not-json").isEmpty())
        assertTrue(CookieCodec.decode("[{\"name\":\"\",\"domain\":\"x\"}]").isEmpty())
        assertTrue(CookieCodec.decode("[{\"name\":\"a\",\"domain\":\"\"}]").isEmpty())
    }

    @Test
    fun storeIsolatesCookiesByOrigin() {
        val backing = MemoryStringStore()
        val store = CookieStore(backing, now = { 1_000_000L })
        val urlA = "http://192.168.1.10:9119/hub/me".toHttpUrl()
        val urlB = "http://192.168.1.11:9119/hub/me".toHttpUrl()
        val urlA2 = "http://192.168.1.10:9118/hub/me".toHttpUrl()

        store.saveFromResponse(urlA, listOf(cookie()))
        store.saveFromResponse(urlB, listOf(cookie(domain = "192.168.1.11")))
        assertTrue(store.loadForRequest(urlB).size == 1)
        assertTrue(store.loadForRequest(urlA2).isEmpty())
        val loaded = store.loadForRequest(urlA)
        assertEquals(1, loaded.size)
        assertEquals("secret-value", loaded[0].value)
        // Two distinct stored origins + origin keys are hashed, not raw values.
        assertEquals(2, backing.keys().size)
        val key = backing.keys().first()
        assertTrue(key.startsWith("c_"))
        assertFalse(key.contains("192.168"))
    }

    @Test
    fun storeReplacesCookieWithSameIdentityAndKeepsOthers() {
        val backing = MemoryStringStore()
        val store = CookieStore(backing, now = { 1_000_000L })
        val url = "http://10.0.2.2:9119/api/sessions".toHttpUrl()

        store.saveFromResponse(url, listOf(cookie(domain = "10.0.2.2", value = "v1"), cookie(domain = "10.0.2.2", name = "other", value = "x")))
        store.saveFromResponse(url, listOf(cookie(domain = "10.0.2.2", value = "v2")))

        val loaded = store.loadForRequest(url).associateBy { it.name }
        assertEquals(2, loaded.size)
        assertEquals("v2", loaded["hermes_hub_device"]?.value)
        assertEquals("x", loaded["other"]?.value)
    }

    @Test
    fun storeDropsExpiredCookiesOnWriteAndRead() {
        val backing = MemoryStringStore()
        var now = 1_000_000L
        val store = CookieStore(backing, now = { now })
        val url = "http://10.0.2.2:9119/hub/me".toHttpUrl()

        store.saveFromResponse(url, listOf(cookie(domain = "10.0.2.2", expiresAt = now + 10_000L)))
        assertEquals(1, store.loadForRequest(url).size)

        now += 20_000L
        assertTrue(store.loadForRequest(url).isEmpty())

        store.saveFromResponse(url, listOf(cookie(domain = "10.0.2.2", expiresAt = now - 1L)))
        assertTrue(store.loadForRequest(url).isEmpty())
    }

    @Test
    fun clearOriginRemovesOnlyThatOrigin() {
        val backing = MemoryStringStore()
        val store = CookieStore(backing, now = { 1_000_000L })
        val urlA = "http://192.168.1.10:9119/hub/me".toHttpUrl()
        val urlB = "http://192.168.1.11:9119/hub/me".toHttpUrl()

        store.saveFromResponse(urlA, listOf(cookie(domain = "192.168.1.10")))
        store.saveFromResponse(urlB, listOf(cookie(domain = "192.168.1.11")))

        store.clearOrigin("http://192.168.1.10:9119")
        assertTrue(store.loadForRequest(urlA).isEmpty())
        assertEquals(1, store.loadForRequest(urlB).size)
        assertNotNull(backing.keys().firstOrNull { it.startsWith("c_") })
    }
}
