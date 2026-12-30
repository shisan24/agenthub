package com.tangxy.agenthub

import com.tangxy.agenthub.data.AesGcmCookieProtector
import com.tangxy.agenthub.data.ChatMessage
import com.tangxy.agenthub.data.CookieCodec
import com.tangxy.agenthub.data.CookieEnvelope
import com.tangxy.agenthub.data.CookieStore
import com.tangxy.agenthub.data.EmptySessionsJson
import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.data.MessageCopy
import com.tangxy.agenthub.data.ModelInfoJson
import com.tangxy.agenthub.data.MutationSnapshot
import com.tangxy.agenthub.data.SessionStatsJson
import com.tangxy.agenthub.data.ToolRun
import com.tangxy.agenthub.data.UpdateCheckJson
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave7DataTest {

    // ------------------------------------------------------------ model info

    @Test
    fun modelInfoParsesRealGatewayResponse() {
        val body = """
            {"model":"deepseek-v4.1-flash","provider":"opencode-go","auto_context_length":1000000,
             "config_context_length":0,"effective_context_length":1000000,
             "capabilities":{"supports_tools":true,"supports_vision":true,"supports_reasoning":true,
             "context_window":1000000,"max_output_tokens":384000,"model_family":"deepseek-flash"}}
        """.trimIndent()
        val info = ModelInfoJson.parse(body)!!
        assertEquals("deepseek-v4.1-flash", info.model)
        assertEquals("opencode-go", info.provider)
        assertEquals(1_000_000L, info.effectiveContextLength)
        assertEquals(0L, info.configContextLength)
        assertEquals(1_000_000L, info.autoContextLength)
        assertEquals(384_000L, info.maxOutputTokens)
        assertEquals("deepseek-flash", info.modelFamily)
        assertEquals(listOf("工具", "看图", "推理"), info.capabilities)
    }

    @Test
    fun modelInfoToleratesMissingFields() {
        val info = ModelInfoJson.parse("""{"model":"m1"}""")!!
        assertEquals("m1", info.model)
        assertEquals("", info.provider)
        assertNull(info.effectiveContextLength)
        assertNull(info.configContextLength)
        assertTrue(info.capabilities.isEmpty())
        val capsAtRoot = ModelInfoJson.parse("""{"model":"m2","provider":"p","tools":true}""")!!
        assertEquals(listOf("工具"), capsAtRoot.capabilities)
        assertNull(ModelInfoJson.parse("not json"))
        assertNull(ModelInfoJson.parse("[1,2]"))
        // Missing-but-present nulls and string numbers are tolerated.
        val tolerant = ModelInfoJson.parse("""{"model":"m3","effective_context_length":"65536","config_context_length":null}""")!!
        assertEquals(65_536L, tolerant.effectiveContextLength)
        assertNull(tolerant.configContextLength)
    }

    // ------------------------------------------------------------ session stats

    @Test
    fun statsParsesRealObjectResponse() {
        val body = """{"total":686,"active_store":88,"archived":598,"messages":58843,
            "by_source":{"cron":503,"tool":44,"a2a":37,"desktop":35,"local":24}}"""
        val s = SessionStatsJson.parse(body)!!
        assertEquals(686L, s.total)
        assertEquals(88L, s.active)
        assertEquals(598L, s.archived)
        assertEquals(58843L, s.messages)
        assertEquals(5, s.bySource.size)
        assertEquals("定时任务", s.bySource.first { it.key == "cron" }.label)
        assertEquals("503", s.bySource.first { it.key == "cron" }.value)
        assertTrue(s.hasAny)
    }

    @Test
    fun statsToleratesArrayShape() {
        val body = """[{"key":"total","value":12},{"name":"消息数","count":"345"},
            {"label":"来源A","value":7},{"key":"active","count":3}]"""
        val s = SessionStatsJson.parse(body)!!
        assertEquals(12L, s.total)
        assertEquals(345L, s.messages)
        assertEquals(3L, s.active)
        assertNull(s.archived)
        assertEquals(1, s.extras.size)
        assertEquals("来源A", s.extras[0].label)
        assertEquals("7", s.extras[0].value)
    }

    @Test
    fun statsHandlesWrapperNullsAndInvalidInput() {
        val wrapped = SessionStatsJson.parse("""{"stats":{"total":5,"messages":9}}""")!!
        assertEquals(5L, wrapped.total)
        assertEquals(9L, wrapped.messages)
        val sparse = SessionStatsJson.parse("""{"total":null,"messages":10,"other_metric":42}""")!!
        assertNull(sparse.total)
        assertEquals(10L, sparse.messages)
        assertEquals(1, sparse.extras.size)
        assertEquals("other_metric", sparse.extras[0].key)
        assertNull(SessionStatsJson.parse(""))
        assertNull(SessionStatsJson.parse("not json"))
    }

    // ------------------------------------------------------------ empty sessions

    @Test
    fun emptyCountAndDeletedParseVariants() {
        assertEquals(0, EmptySessionsJson.parseCount("""{"count":0}"""))
        assertEquals(7, EmptySessionsJson.parseCount("""{"count":"7"}"""))
        assertEquals(4, EmptySessionsJson.parseCount("""{"empty_count":4}"""))
        assertEquals(2, EmptySessionsJson.parseCount("2"))
        assertEquals(6, EmptySessionsJson.parseCount("""{"count":{"value":6}}"""))
        assertNull(EmptySessionsJson.parseCount("""{"foo":1}"""))
        assertNull(EmptySessionsJson.parseCount("nope"))

        assertEquals(3, EmptySessionsJson.parseDeleted("""{"ok":true,"deleted":3}"""))
        assertEquals(0, EmptySessionsJson.parseDeleted("""{"ok":true,"deleted":0}"""))
        assertNull(EmptySessionsJson.parseDeleted("""{"ok":true}"""))
    }

    @Test
    fun pinnedConflictDetectedFrom409Body() {
        assertTrue(EmptySessionsJson.isPinnedConflict("""{"error":"session_pinned","detail":"the delete would remove a pinned chat"}"""))
        assertTrue(EmptySessionsJson.isPinnedConflict("""{"detail":{"code":"session_pinned"}}"""))
        assertTrue(EmptySessionsJson.isPinnedConflict("""{"detail":"命中置顶会话"}"""))
        assertFalse(EmptySessionsJson.isPinnedConflict("""{"detail":"revision conflict"}"""))
        assertFalse(EmptySessionsJson.isPinnedConflict(null))
        assertFalse(EmptySessionsJson.isPinnedConflict(""))
    }

    // ------------------------------------------------------------ update check

    @Test
    fun updateCheckParsesRealResponse() {
        val body = """{"install_method":"git","current_version":"1.1.0","behind":-1,
            "update_available":true,"can_apply":true,"channel_selectable":true,
            "update_command":"hermes update","message":null,"channel":"stable","branch":null,
            "source_version":"1.1.2","ahead_of_release":false,"commits":[]}"""
        val u = UpdateCheckJson.parse(body)!!
        assertEquals("1.1.0", u.currentVersion)
        assertEquals("1.1.2", u.latestVersion)
        assertEquals(true, u.updateAvailable)
        assertEquals(-1, u.behind)
        assertEquals(true, u.canApply)
        assertEquals("git", u.installMethod)
        assertEquals("stable", u.channel)
        assertEquals("hermes update", u.updateCommand)
        assertNull(u.message)
        assertEquals(0, u.commitCount)
    }

    @Test
    fun updateCheckToleratesAlternateAndMissingFields() {
        val alt = UpdateCheckJson.parse("""{"current":"2.0.0","latest_version":"2.1.0","has_update":true,"custom":"x"}""")!!
        assertEquals("2.0.0", alt.currentVersion)
        assertEquals("2.1.0", alt.latestVersion)
        assertEquals(true, alt.updateAvailable)
        assertEquals(listOf("custom" to "x"), alt.extraFields)

        val minimal = UpdateCheckJson.parse("""{"current_version":"1.0","behind":0}""")!!
        assertNull(minimal.latestVersion)
        assertEquals(false, minimal.updateAvailable)
        assertNull(minimal.canApply)

        val unknown = UpdateCheckJson.parse("""{"current_version":"1.0","behind":-1,"update_available":false}""")!!
        assertEquals(false, unknown.updateAvailable)
        assertNull(UpdateCheckJson.parse("[1]"))
        assertNull(UpdateCheckJson.parse("not-json"))
        assertNull(UpdateCheckJson.parse(""))
    }

    // ------------------------------------------------------------ message copy

    @Test
    fun messageCopyOnlyReturnsBodyText() {
        val assistant = ChatMessage(
            id = "a1",
            role = "assistant",
            text = "最终答案正文",
            reasoning = "深层推理内容不应复制",
            tools = listOf(ToolRun(id = "t1", name = "terminal.exec", status = "done", detail = "tool-output-should-not-copy")),
        )
        val copied = MessageCopy.body(assistant)
        assertEquals("最终答案正文", copied)
        assertFalse(copied.contains("推理"))
        assertFalse(copied.contains("terminal.exec"))
        assertFalse(copied.contains("tool-output"))

        val user = ChatMessage(id = "u1", role = "user", text = "用户问题")
        assertEquals("用户问题", MessageCopy.body(user))

        val streamingEmpty = ChatMessage(id = "a2", role = "assistant", text = "", streaming = true)
        assertEquals("", MessageCopy.body(streamingEmpty))
    }

    // ------------------------------------------------------------ cookie crypto

    private fun testKey(seed: Int = 7): ByteArray = ByteArray(32) { ((it * 31 + seed) and 0xFF).toByte() }

    private fun protector(seed: Int = 7) =
        AesGcmCookieProtector { AesGcmCookieProtector.rawKey(testKey(seed)) }

    private fun cookie(
        name: String = "hermes_hub_device",
        value: String = "secret-value",
        domain: String = "10.0.2.2",
    ): Cookie = Cookie.Builder()
        .name(name).value(value).hostOnlyDomain(domain).path("/")
        .expiresAt(5_000_000_000_000L).httpOnly().build()

    @Test
    fun cookieProtectorRoundTripsAndHidesPlaintext() {
        val p = protector()
        val plain = """[{"name":"hermes_hub_device","value":"secret-value"}]"""
        val env1 = p.protect(plain)
        val env2 = p.protect(plain)
        assertTrue(CookieEnvelope.isEncrypted(env1))
        assertTrue(env1.startsWith("v1:"))
        assertFalse(env1.contains("secret-value"))
        assertFalse(env1.contains("hermes_hub_device"))
        // Random IV → different ciphertext for identical input.
        assertTrue(env1 != env2)
        assertEquals(plain, p.unprotect(env1))
        assertEquals(plain, p.unprotect(env2))
    }

    @Test
    fun cookieProtectorRejectsTamperWrongKeyAndBadEnvelope() {
        val p = protector()
        val env = p.protect("""{"a":1}""")
        // Flip a character in the middle of the base64 payload (keeps length/format valid).
        val prefixLen = CookieEnvelope.PREFIX.length
        val idx = prefixLen + (env.length - prefixLen) / 2
        val flipped = env.substring(0, idx) + (if (env[idx] != 'A') 'A' else 'B') + env.substring(idx + 1)
        assertNull(p.unprotect(flipped))
        assertNull(protector(seed = 99).unprotect(env))
        assertNull(p.unprotect("v1:not-base64!!"))
        assertNull(p.unprotect("v1:"))
        assertNull(p.unprotect("plain-json"))
    }

    @Test
    fun cookieStoreEncryptsWritesAndSurvivesRestart() {
        val backing = MemoryStringStore()
        val p = protector()
        val url = "http://10.0.2.2:9119/hub/me".toHttpUrl()
        val store = CookieStore(backing, now = { 1_000_000L }, protector = p)
        store.saveFromResponse(url, listOf(cookie()))
        val originKey = CookieStore.keyForOrigin(CookieStore.originOf(url))
        val raw = backing.raw(originKey)!!
        assertTrue(CookieEnvelope.isEncrypted(raw))
        assertFalse(raw.contains("secret-value"))
        assertFalse(raw.contains("hermes_hub_device"))
        // Fresh instance (new process) decrypts with the same key.
        val reloaded = CookieStore(backing, now = { 1_000_000L }, protector = p)
        assertEquals("secret-value", reloaded.loadForRequest(url).single().value)
        assertTrue(reloaded.hasCookiesFor("10.0.2.2:9119"))
    }

    @Test
    fun cookieStoreMigratesLegacyPlaintextOnce() {
        val backing = MemoryStringStore()
        val url = "http://10.0.2.2:9119/hub/me".toHttpUrl()
        val originKey = CookieStore.keyForOrigin(CookieStore.originOf(url))
        backing.put(originKey, CookieCodec.encode(listOf(cookie(value = "legacy-v"))))
        assertFalse(CookieEnvelope.isEncrypted(backing.raw(originKey)))

        val store = CookieStore(backing, now = { 1_000_000L }, protector = protector())
        val loaded = store.loadForRequest(url)
        assertEquals(1, loaded.size)
        assertEquals("legacy-v", loaded[0].value)
        val migrated = backing.raw(originKey)!!
        assertTrue(CookieEnvelope.isEncrypted(migrated))
        assertFalse(migrated.contains("legacy-v"))

        // Second read decrypts (no plaintext fallback involved) and still yields the cookie.
        val again = CookieStore(backing, now = { 1_000_000L }, protector = protector())
        assertEquals("legacy-v", again.loadForRequest(url).single().value)
    }

    @Test
    fun cookieStoreTreatsUndecryptableValueAsNoCookie() {
        val backing = MemoryStringStore()
        val url = "http://10.0.2.2:9119/hub/me".toHttpUrl()
        val originKey = CookieStore.keyForOrigin(CookieStore.originOf(url))
        val env = protector(seed = 1).protect(CookieCodec.encode(listOf(cookie())))
        backing.put(originKey, env)

        // Different key (e.g. Keystore reset) → treated as logged out, not a crash.
        val wrongKey = CookieStore(backing, now = { 1_000_000L }, protector = protector(seed = 2))
        assertTrue(wrongKey.loadForRequest(url).isEmpty())
        assertFalse(wrongKey.hasCookiesFor("10.0.2.2:9119"))

        // No protector at all but encrypted blob present → also treated as no cookie.
        val noProtector = CookieStore(backing, now = { 1_000_000L })
        assertTrue(noProtector.loadForRequest(url).isEmpty())

        // Fresh login after key loss overwrites the broken blob with a readable one.
        val fresh = CookieStore(backing, now = { 1_000_000L }, protector = protector(seed = 2))
        fresh.saveFromResponse(url, listOf(cookie(value = "new-login")))
        assertEquals("new-login", fresh.loadForRequest(url).single().value)
    }

    // ------------------------------------------------------------ empty cleanup URL

    @Test
    fun emptyClearUrlCarriesRequiredParamsAndOptionalFence() {
        val withFence = HubApi.emptyClearUrl(
            "http://10.0.2.2:9119",
            "default",
            "req-123",
            MutationSnapshot(revision = 7, generation = 8),
        )
        assertTrue(withFence.contains("/api/sessions/empty?"))
        assertTrue(withFence.contains("profile=default"))
        assertTrue(withFence.contains("keep_pinned=false"))
        assertTrue(withFence.contains("request_id=req-123"))
        assertTrue(withFence.contains("expected_revision=7"))
        assertTrue(withFence.contains("expected_generation=8"))

        val noFence = HubApi.emptyClearUrl("http://10.0.2.2:9119/", "work", "req-9", null)
        assertTrue(noFence.contains("profile=work"))
        assertTrue(noFence.contains("keep_pinned=false"))
        assertTrue(noFence.contains("request_id=req-9"))
        assertFalse(noFence.contains("expected_revision"))
        assertFalse(noFence.contains("expected_generation"))
    }

    @Test
    fun requestIdLooksOpaque() {
        val id = HubApi.newRequestId()
        assertTrue(id.startsWith("r_"))
        assertTrue(id.length in 5..20)
        assertNotNull(id)
    }
}
