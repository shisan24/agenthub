package com.tangxy.agenthub

import com.tangxy.agenthub.data.CookieStore
import com.tangxy.agenthub.data.DeviceAdmin
import com.tangxy.agenthub.data.DeviceInfo
import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.data.PairInfo
import com.tangxy.agenthub.data.RevokeEffect
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class Wave9DataTest {

    // ------------------------------------------------------------ pairing code validation

    @Test
    fun pairCode_requiresExactlySixAsciiDigits() {
        assertEquals("418302", HubApi.normalizePairCode("418302"))
        assertEquals("418302", HubApi.normalizePairCode("  418302 \n"))
        assertNull(HubApi.normalizePairCode(""))
        assertNull(HubApi.normalizePairCode("   "))
        assertNull(HubApi.normalizePairCode("41830"))
        assertNull(HubApi.normalizePairCode("4183021"))
        assertNull(HubApi.normalizePairCode("41830a"))
        assertNull(HubApi.normalizePairCode("418 302"))
        assertNull(HubApi.normalizePairCode("418-302"))
        assertNull(HubApi.normalizePairCode("４１８３０２"))
    }

    @Test
    fun pairDeviceName_defaultsTrimmedAndCapped() {
        assertEquals("安卓设备", HubApi.sanitizePairDeviceName(""))
        assertEquals("安卓设备", HubApi.sanitizePairDeviceName("   "))
        assertEquals("安卓M9测试", HubApi.sanitizePairDeviceName("  安卓M9测试  "))
        assertEquals(32, HubApi.sanitizePairDeviceName("x".repeat(80)).length)
    }

    // ------------------------------------------------------------ pair error mapping

    @Test
    fun pairError_badPairCodeAndBadOrigin() {
        val badCode = """{"ok":false,"error":"bad_pair_code","detail":"配对码错误或已过期"}"""
        assertTrue(HubApi.pairErrorMessage(403, badCode).contains("配对码错误或已过期"))
        assertEquals("bad_pair_code", HubApi.errorCodeOf(badCode))

        val badOrigin = HubApi.pairErrorMessage(403, """{"ok":false,"error":"bad_origin"}""")
        assertTrue(badOrigin.contains("来源校验"))
        assertTrue(badOrigin.contains("403") || badOrigin.contains("拒绝"))

        val rate403 = HubApi.pairErrorMessage(403, """{"ok":false,"error":"rate_limited"}""")
        assertTrue(rate403.contains("频繁"))
    }

    @Test
    fun pairError_rateLimited429UsesRetryAfterOrDetail() {
        assertEquals(
            "尝试太频繁，请 600 秒后重试",
            HubApi.pairErrorMessage(
                429,
                """{"ok":false,"error":"rate_limited","detail":"配对码错误次数过多，请 10 分钟后再试"}""",
                retryAfter = "600",
            ),
        )
        val withDetail = HubApi.pairErrorMessage(
            429,
            """{"ok":false,"error":"rate_limited","detail":"配对失败次数过多，请 10 分钟后再试"}""",
        )
        assertTrue(withDetail.contains("10 分钟"))
        assertTrue(HubApi.pairErrorMessage(429, null).contains("频繁"))
    }

    @Test
    fun pairError_otherCodesAndUnsupportedHub() {
        assertTrue(HubApi.pairErrorMessage(401, null).contains("重新配对"))
        assertTrue(HubApi.pairErrorMessage(404, null).contains("不支持"))
        assertTrue(HubApi.pairErrorMessage(502, null).contains("Hermes"))
        assertTrue(HubApi.pairErrorMessage(503, null).contains("暂时不可用"))
        assertTrue(HubApi.pairErrorMessage(500, """{"detail":"boom"}""").contains("500"))
    }

    // ------------------------------------------------------------ pair / me / devices parsing

    @Test
    fun parsePair_readsDeviceAndRejectsNonOk() {
        assertEquals(
            PairInfo("d_abc123", "安卓M9测试"),
            HubApi.parsePair("""{"ok":true,"device":{"id":"d_abc123","name":"安卓M9测试"}}"""),
        )
        assertNull(HubApi.parsePair("""{"ok":false,"error":"bad_pair_code"}"""))
        assertNull(HubApi.parsePair("""{"ok":true}"""))
        assertNull(HubApi.parsePair("""{"ok":true,"device":{"name":"x"}}"""))
        assertNull(HubApi.parsePair("not-json"))
    }

    @Test
    fun parseMe_readsDeviceIdAndExpiryMillis() {
        val me = HubApi.parseMe(
            """{"paired":true,"device":{"id":"d_abc123","name":"安卓M9测试","expires":1806246961.125}}"""
        )
        assertNotNull(me)
        assertEquals(true, me!!.paired)
        assertEquals("安卓M9测试", me.deviceName)
        assertEquals("d_abc123", me.deviceId)
        assertEquals(1806246961125L, me.expiresAt)

        val unpaired = HubApi.parseMe("""{"paired":false,"device":null}""")
        assertEquals(false, unpaired!!.paired)
        assertNull(unpaired.deviceName)
        assertNull(unpaired.deviceId)
        assertEquals(0L, unpaired.expiresAt)

        val noExpiry = HubApi.parseMe("""{"paired":true,"device":{"id":"d_1","name":"n","expires":null}}""")
        assertEquals(0L, noExpiry!!.expiresAt)
        assertNull(HubApi.parseMe("<html>"))
    }

    @Test
    fun parseDevices_readsRowsSelfAndTimestamps() {
        val body = """
            {"devices":[
              {"id":"d_2e7f1169f620","name":"安卓M9测试","created":1798470961.125,"last_seen":1798563956.86,"expires":1806246961.125,"self":true},
              {"id":"d_old","name":"手机","created":1798041920.8,"last_seen":0,"expires":null,"self":false},
              {"id":"","name":"ghost","created":1},
              {"id":"d_noname","name":"   ","created":1700000000000,"self":false}
            ]}
        """.trimIndent()
        val rows = HubApi.parseDevices(body)
        assertEquals(3, rows.size)
        val self = rows[0]
        assertEquals("d_2e7f1169f620", self.id)
        assertEquals("安卓M9测试", self.name)
        assertEquals(1798470961125L, self.created)
        assertEquals(1798563956860L, self.lastSeen)
        assertEquals(1806246961125L, self.expires)
        assertTrue(self.self)
        val old = rows[1]
        assertFalse(old.self)
        assertEquals(0L, old.lastSeen)
        assertEquals(0L, old.expires)
        val noName = rows[2]
        assertEquals("未命名设备", noName.name)
        assertEquals(1700000000000L, noName.created)
    }

    @Test
    fun parseDevices_handlesEmptyAndMalformed() {
        assertTrue(HubApi.parseDevices("""{"devices":[]}""").isEmpty())
        assertTrue(HubApi.parseDevices("""[]""").isEmpty())
        assertTrue(HubApi.parseDevices("not json").isEmpty())
        assertTrue(HubApi.parseDevices("""{"ok":true}""").isEmpty())
    }

    // ------------------------------------------------------------ device errors and pure rules

    @Test
    fun deviceError_maps401_403_404() {
        assertTrue(HubApi.deviceErrorMessage(401, """{"detail":"未配对"}""").contains("重新登录"))
        val forbidden = HubApi.deviceErrorMessage(
            403,
            """{"detail":"只能解除本机配对；其他设备请在电脑上管理"}""",
        )
        assertTrue(forbidden.contains("只能解除本机配对"))
        assertTrue(forbidden.contains("其他设备请在电脑上管理"))
        assertTrue(HubApi.deviceErrorMessage(403, """{"error":"bad_origin"}""").contains("来源校验"))
        assertTrue(HubApi.deviceErrorMessage(404, null).contains("不存在"))
        assertTrue(HubApi.deviceErrorMessage(429, null).contains("频繁"))
    }

    @Test
    fun deviceRules_selfOnlyAndShortId() {
        val self = DeviceInfo(id = "d_2e7f1169f620", name = "安卓", self = true)
        val other = DeviceInfo(id = "d_other", name = "手机", self = false)
        assertTrue(DeviceAdmin.isSelfOnly(listOf(self)))
        assertFalse(DeviceAdmin.isSelfOnly(listOf(self, other)))
        assertFalse(DeviceAdmin.isSelfOnly(listOf(other)))
        assertFalse(DeviceAdmin.isSelfOnly(emptyList()))

        assertEquals("d_2e7f11…", DeviceAdmin.shortId("d_2e7f1169f620"))
        assertEquals("d_abc", DeviceAdmin.shortId("d_abc"))
        assertEquals("d_2e7f11…", DeviceAdmin.shortId("  d_2e7f1169f620  "))
    }

    @Test
    fun deviceRules_revokeEffectDecidesNavigation() {
        val self = DeviceInfo(id = "d_self", name = "安卓", self = true)
        val other = DeviceInfo(id = "d_other", name = "手机", self = false)
        assertEquals(RevokeEffect.SelfRevoked, DeviceAdmin.revokeEffect(self, true))
        assertEquals(RevokeEffect.RemovedOther, DeviceAdmin.revokeEffect(other, true))
        assertEquals(RevokeEffect.Failed, DeviceAdmin.revokeEffect(self, false))
        assertEquals(RevokeEffect.Failed, DeviceAdmin.revokeEffect(other, false))
    }

    @Test
    fun deviceRules_formatTimeUsesMillisecondsAndHandlesMissing() {
        val utc = TimeZone.getTimeZone("UTC")
        assertEquals("—", DeviceAdmin.formatTime(0L, utc))
        assertEquals("—", DeviceAdmin.formatTime(-1L, utc))
        assertEquals("2023-11-14 22:13", DeviceAdmin.formatTime(1_700_000_000_000L, utc))
    }

    // ------------------------------------------------------------ upstream cookie hint after pairing

    private fun cookie(name: String, value: String, expiresAt: Long): Cookie =
        Cookie.Builder()
            .name(name)
            .value(value)
            .hostOnlyDomain("10.0.2.2")
            .path("/")
            .expiresAt(expiresAt)
            .build()

    @Test
    fun cookieStore_detectsUpstreamCookiesBesidesDeviceCookie() {
        val store = CookieStore(MemoryStringStore(), now = { 1_000_000L })
        val url = "http://10.0.2.2:9119/hub/pair".toHttpUrl()
        store.saveFromResponse(url, listOf(cookie("hermes_hub_device", "dev", 5_000_000_000_000L)))
        assertTrue(store.hasCookiesFor("10.0.2.2:9119"))
        assertFalse(store.hasUpstreamCookiesFor("10.0.2.2:9119"))

        store.saveFromResponse(url, listOf(cookie("hermes_webapp_session", "sess", 5_000_000_000_000L)))
        assertTrue(store.hasUpstreamCookiesFor("10.0.2.2:9119"))

        val expiredOnly = CookieStore(MemoryStringStore(), now = { 1_000_000L })
        expiredOnly.saveFromResponse(url, listOf(cookie("session", "old", 500_000L)))
        assertFalse(expiredOnly.hasUpstreamCookiesFor("10.0.2.2:9119"))
        assertFalse(expiredOnly.hasUpstreamCookiesFor("not a url"))
    }
}
