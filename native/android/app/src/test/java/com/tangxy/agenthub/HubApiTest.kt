package com.tangxy.agenthub

import com.tangxy.agenthub.data.HubApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class HubApiTest {

    @Test
    fun normalizeBase_addsSchemeAndKeepsPort() {
        assertEquals("http://192.168.1.10:9119", HubApi.normalizeBase("192.168.1.10:9119"))
        assertEquals("http://10.0.2.2:9119", HubApi.normalizeBase("  10.0.2.2:9119  "))
        assertEquals("http://localhost:9119", HubApi.normalizeBase("localhost:9119"))
    }

    @Test
    fun normalizeBase_stripsPathQueryAndDefaultPort() {
        assertEquals("http://192.168.1.10:9119", HubApi.normalizeBase("http://192.168.1.10:9119/"))
        assertEquals("http://192.168.1.10:9119", HubApi.normalizeBase("HTTP://192.168.1.10:9119/some/path?x=1#frag"))
        assertEquals("http://example.com", HubApi.normalizeBase("http://Example.COM:80/path"))
        assertEquals("https://example.com", HubApi.normalizeBase("https://Example.com:443/path"))
    }

    @Test
    fun normalizeBase_rejectsInvalidInput() {
        assertNull(HubApi.normalizeBase(""))
        assertNull(HubApi.normalizeBase("   "))
        assertNull(HubApi.normalizeBase("ftp://192.168.1.10:9119"))
        assertNull(HubApi.normalizeBase("http://"))
        assertNull(HubApi.normalizeBase("192.168.1.10:notaport"))
        assertNull(HubApi.normalizeBase("192.168.1.10 9119"))
    }

    @Test
    fun httpErrorMessage_mapsLoginErrorsToChinese() {
        assertEquals("用户名或密码不对", HubApi.httpErrorMessage(401, "{\"detail\":\"Invalid credentials\"}", forLogin = true))
        assertEquals("登录已失效，请重新登录", HubApi.httpErrorMessage(401, null))
        assertEquals("这台电脑不支持密码登录", HubApi.httpErrorMessage(404, "{\"detail\":\"Unknown provider\"}", forLogin = true))
        assertEquals("尝试太频繁，请 30 秒后重试", HubApi.httpErrorMessage(429, "{\"error\":\"rate_limited\"}", retryAfter = "30"))
        assertTrue(HubApi.httpErrorMessage(503, "{\"detail\":\"Provider unreachable\"}").contains("暂时不可用"))
        assertTrue(HubApi.httpErrorMessage(502, "{\"error\":\"upstream_unreachable\"}").contains("Hermes"))
        assertTrue(HubApi.httpErrorMessage(403, "{\"error\":\"bad_origin\"}").contains("403"))
    }

    @Test
    fun networkErrorMessage_mapsTimeouts() {
        assertTrue(HubApi.networkErrorMessage(SocketTimeoutException("t")).contains("超时"))
        assertTrue(HubApi.networkErrorMessage(ConnectException(" refused ")).contains("无法连接"))
        assertTrue(HubApi.networkErrorMessage(UnknownHostException("x")).contains("找不到"))
    }

    @Test
    fun parseSessions_readsFixtureShape() {
        val body = """
            {
              "sessions": [
                {
                  "id": "s_4f1c8a2b",
                  "session_id": "s_4f1c8a2b",
                  "title": "合同第三条付款条款",
                  "last_active_at": 1800000100.0,
                  "message_count": 4,
                  "running": false,
                  "pinned": false
                },
                {
                  "session_id": "s_legacy",
                  "title": "",
                  "last_active_at": 1800000100000,
                  "message_count": 2,
                  "running": true,
                  "pinned": true
                },
                {
                  "id": "s_started_only",
                  "title": "只有 started_at",
                  "started_at": 1797065517.486566,
                  "message_count": 1
                }
              ],
              "total": 2
            }
        """.trimIndent()
        val items = HubApi.parseSessions(body)
        assertEquals(3, items.size)
        assertEquals("s_4f1c8a2b", items[0].id)
        assertEquals("合同第三条付款条款", items[0].title)
        assertEquals(1_800_000_100_000L, items[0].lastActiveAt)
        assertEquals(4, items[0].messageCount)
        assertEquals("s_legacy", items[1].id)
        assertEquals("未命名会话", items[1].title)
        assertEquals(1_800_000_100_000L, items[1].lastActiveAt)
        assertTrue(items[1].running)
        assertTrue(items[1].pinned)
        assertEquals("s_started_only", items[2].id)
        assertEquals(1_797_065_517_486L, items[2].lastActiveAt)
    }

    @Test
    fun parseSessions_handlesEmptyAndMalformed() {
        assertTrue(HubApi.parseSessions("{\"sessions\":[]}").isEmpty())
        assertTrue(HubApi.parseSessions("not json").isEmpty())
        assertTrue(HubApi.parseSessions("{\"sessions\":[{\"title\":\"no id\"}]}").isEmpty())
    }
}
