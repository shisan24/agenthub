package com.tangxy.agenthub

import com.tangxy.agenthub.data.AppPresence
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.NotificationGate
import com.tangxy.agenthub.data.NotificationRules
import com.tangxy.agenthub.data.NotificationTargets
import com.tangxy.agenthub.data.PendingNavStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationTest {

    private val fixtureJson = """
        {"v":2,"eventId":"ev_2f9c1a7b","serverId":"srv_3k9x","origin":"http://192.168.1.10:9119",
         "profile":"default","sid":"s_4f1c8a2b","kind":"done","requestId":"p_2b91","createdAt":1800000123456}
    """.trimIndent()

    private val host = HostEntry(
        id = "srv_3k9x",
        name = "书房电脑",
        url = "http://192.168.1.10:9119",
        profile = "default",
    )

    private val hosts = listOf(
        host,
        HostEntry(id = "srv_other", name = "另一台", url = "http://192.168.1.20:9119", profile = "work"),
    )

    @Test
    fun parseFixtureTarget_acceptsValidV2() {
        val t = NotificationTargets.parse(JSONObject(fixtureJson))!!
        assertEquals(2, t.v)
        assertEquals("ev_2f9c1a7b", t.eventId)
        assertEquals("srv_3k9x", t.serverId)
        assertEquals("http://192.168.1.10:9119", t.origin)
        assertEquals("default", t.profile)
        assertEquals("s_4f1c8a2b", t.sid)
        assertEquals("done", t.kind)
        assertEquals("p_2b91", t.requestId)
        assertEquals(1800000123456L, t.createdAt)
    }

    @Test
    fun parseTarget_rejectsInvalidFields() {
        fun mutate(block: (JSONObject) -> Unit): JSONObject = JSONObject(fixtureJson).also(block)

        assertNull(NotificationTargets.parse(mutate { it.put("v", 1) }))
        assertNull(NotificationTargets.parse(mutate { it.remove("eventId") }))
        assertNull(NotificationTargets.parse(mutate { it.put("eventId", "  ") }))
        assertNull(NotificationTargets.parse(mutate { it.put("eventId", "a".repeat(161)) }))
        assertNull(NotificationTargets.parse(mutate { it.put("sid", "s_1\u0007") }))
        assertNull(NotificationTargets.parse(mutate { it.put("profile", "de\nfault") }))
        assertNull(NotificationTargets.parse(mutate { it.put("origin", "javascript:alert(1)") }))
        assertNull(NotificationTargets.parse(mutate { it.put("origin", "file:///etc/passwd") }))
        assertNull(NotificationTargets.parse(mutate { it.put("origin", "http://192.168.1.10:9119/path") }))
        assertNull(NotificationTargets.parse(mutate { it.put("origin", "http://user:pw@192.168.1.10:9119") }))
        assertNull(NotificationTargets.parse(mutate { it.put("origin", "192.168.1.10:9119") }))
        assertNull(NotificationTargets.parse(mutate { it.put("kind", "k".repeat(65)) }))
        assertNull(NotificationTargets.parse(mutate { it.put("createdAt", 0) }))
        assertNull(NotificationTargets.parse(mutate { it.put("createdAt", -5) }))
        assertNull(NotificationTargets.parse(mutate { it.put("requestId", 123) }))
        assertNull(NotificationTargets.parse(mutate { it.put("serverId", true) }))
    }

    @Test
    fun fromValues_matchesExtrasContract() {
        val t = NotificationTargets.fromValues(
            eventId = "ev_1",
            serverId = "srv_3k9x",
            origin = "http://192.168.1.10:9119",
            profile = "default",
            sessionId = "s_4f1c8a2b",
            requestId = "",
            kind = "approval",
            createdAt = 1800000123456L,
        )
        assertNotNull(t)
        assertNull(t!!.requestId)
        assertEquals("s_4f1c8a2b", t.sid)
        assertNull(
            NotificationTargets.fromValues(
                eventId = "ev_1", serverId = null, origin = "http://192.168.1.10:9119",
                profile = "default", sessionId = "s_1", requestId = null, kind = "approval", createdAt = 1L,
            )
        )
        assertNull(
            NotificationTargets.fromValues(
                eventId = "ev_1", serverId = "srv_3k9x", origin = "http://192.168.1.10:9119",
                profile = "default", sessionId = "s_1", requestId = null, kind = "approval", createdAt = 0L,
            )
        )
    }

    @Test
    fun resolveTarget_requiresMatchingHostOriginAndProfile() {
        val t = NotificationTargets.parse(JSONObject(fixtureJson))!!
        assertEquals("srv_3k9x", NotificationTargets.resolve(t, hosts)?.id)

        // Wrong origin for a known serverId is rejected (no misrouting to another host).
        assertNull(NotificationTargets.resolve(t.copy(origin = "http://192.168.1.99:9119"), hosts))
        // Wrong profile is rejected.
        assertNull(NotificationTargets.resolve(t.copy(profile = "work"), hosts))
        // Unknown serverId falls back to origin + profile.
        assertEquals("srv_3k9x", NotificationTargets.resolve(t.copy(serverId = "srv_gone"), hosts)?.id)
        assertNull(NotificationTargets.resolve(t.copy(serverId = "srv_gone", profile = "work"), hosts))
        // Nothing matches.
        assertNull(NotificationTargets.resolve(t.copy(serverId = "srv_gone", origin = "http://10.0.0.5:9119"), hosts))
        // Another host's profile/origin pair still resolves by origin.
        assertEquals(
            "srv_other",
            NotificationTargets.resolve(
                t.copy(serverId = "srv_gone", origin = "http://192.168.1.20:9119", profile = "work"),
                hosts,
            )?.id,
        )
    }

    @Test
    fun pendingNavStore_persistsValidTargetAndDropsGarbage() {
        val backing = MemoryStringStore()
        val store = PendingNavStore(backing)
        val t = NotificationTargets.parse(JSONObject(fixtureJson))!!
        store.save(t)
        assertEquals("s_4f1c8a2b", PendingNavStore(backing).load()?.sid)
        backing.put(PendingNavStore.KEY, "{\"v\":2,\"sid\":\"x\"}")
        assertNull(store.load())
        backing.put(PendingNavStore.KEY, "not json")
        assertNull(store.load())
        store.clear()
        assertNull(store.load())
    }

    @Test
    fun rules_useOnlyFixedCopyAndSessionTitle() {
        val payload = JSONObject(
            """{"prompt_id":"p_2b91","command":"rm -rf ./tmp/build","description":"删除构建目录","tool_name":"terminal"}"""
        )
        val item = NotificationRules.forPrompt(
            kind = NotificationRules.KIND_APPROVAL,
            host = host,
            sessionId = "s_4f1c8a2b",
            requestId = payload.getString("prompt_id"),
            sessionTitle = "修复登录\n第二行",
        )!!
        assertEquals("需要你审批", item.title)
        assertEquals("修复登录 第二行", item.body)
        assertEquals("approval", item.channelId)
        assertEquals("approval|srv_3k9x|default|s_4f1c8a2b|p_2b91", item.dedupeKey)
        assertFalse(item.body.contains("rm -rf"))
        assertFalse(item.body.contains("删除构建目录"))
        assertFalse(item.body.contains("terminal"))

        val clarify = NotificationRules.forPrompt(
            NotificationRules.KIND_CLARIFY, host, "s_4f1c8a2b", "p_5d20", null
        )!!
        assertEquals("请你回答", clarify.title)
        assertEquals("会话", clarify.body)
        assertEquals("approval", clarify.channelId)

        val done = NotificationRules.forDone(host, "s_4f1c8a2b", "row1842", "修复登录")!!
        assertEquals("回复已完成", done.title)
        assertEquals("修复登录", done.body)
        assertEquals("general", done.channelId)
        assertNull(NotificationRules.forPrompt("approval", host, "s_1", "  ", "t"))
        assertNull(NotificationRules.forPrompt("approval", host, "", "p_1", "t"))
    }

    @Test
    fun gate_dedupesAndSuppressesForegroundOpenSession() {
        val gate = NotificationGate()
        val item = NotificationRules.forPrompt("approval", host, "s_4f1c8a2b", "p_2b91", "修复登录")!!
        val presence = AppPresence()
        presence.foreground = true
        presence.enterSession(host.id, "default", "s_4f1c8a2b")

        // Foreground + same session open: suppressed (not marked seen).
        assertFalse(gate.allow(item, presence))
        // Background: allowed once.
        presence.foreground = false
        assertTrue(gate.allow(item, presence))
        // Same prompt_id replayed: deduped.
        assertFalse(gate.allow(item, presence))
        // Same prompt while foreground on another session: still deduped.
        presence.foreground = true
        presence.enterSession(host.id, "default", "s_other")
        assertFalse(gate.allow(item, presence))
        // Different prompt_id is allowed even while foreground on another session.
        val other = NotificationRules.forPrompt("approval", host, "s_4f1c8a2b", "p_new", "修复登录")!!
        assertTrue(gate.allow(other, presence))
        // Same session/server but different origin/profile is not treated as "that session".
        presence.enterSession("srv_other", "work", "s_4f1c8a2b")
        val third = NotificationRules.forPrompt("clarify", host, "s_4f1c8a2b", "p_3", "修复登录")!!
        assertTrue(gate.allow(third, presence))
        gate.clear()
        assertTrue(gate.allow(item, presence))
    }

    @Test
    fun gate_evictsOldKeysBeyondLimit() {
        val gate = NotificationGate(maxSeen = 2)
        val a = NotificationRules.forDone(host, "s", "a", "t")!!
        val b = NotificationRules.forDone(host, "s", "b", "t")!!
        val c = NotificationRules.forDone(host, "s", "c", "t")!!
        assertTrue(gate.allow(a, false, null, null, null))
        assertTrue(gate.allow(b, false, null, null, null))
        assertTrue(gate.allow(c, false, null, null, null))
        assertFalse(gate.allow(c, false, null, null, null))
        // "a" was evicted, so it may notify again (old events are not kept forever).
        assertTrue(gate.allow(a, false, null, null, null))
    }
}
