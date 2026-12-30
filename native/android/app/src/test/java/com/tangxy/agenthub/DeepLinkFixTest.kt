package com.tangxy.agenthub

import com.tangxy.agenthub.data.DeepLinkAction
import com.tangxy.agenthub.data.DeepLinkCoordinator
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.NotificationRules
import com.tangxy.agenthub.data.NotificationTargets
import com.tangxy.agenthub.data.PendingCards
import com.tangxy.agenthub.data.PendingCenter
import com.tangxy.agenthub.data.PendingNavStore
import com.tangxy.agenthub.data.SessionRouting
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepLinkFixTest {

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

    private fun target(
        serverId: String = "srv_3k9x",
        origin: String = "http://192.168.1.10:9119",
        profile: String = "default",
        sid: String = "s_4f1c8a2b",
    ) = NotificationTargets.parse(
        JSONObject(
            """{"v":2,"eventId":"ev_1","serverId":"$serverId","origin":"$origin",
               "profile":"$profile","sid":"$sid","kind":"ask","requestId":"p_1","createdAt":1800000123456}"""
        )
    )!!

    // ---------------------------------------------------------------- P1-1 deep link

    @Test
    fun deepLink_withoutCookies_guidesLoginOnce_thenOpensOnlyAfterMatchingLogin() {
        val coordinator = DeepLinkCoordinator()
        val t = target()
        val first = coordinator.decide(t, hosts) { false }
        assertEquals(DeepLinkAction.NeedLogin("srv_3k9x"), first)
        assertTrue(coordinator.hasDeferred())
        // User backs out: nothing re-decides; deferred stays in memory only. Logging in later
        // consumes the target exactly once.
        val opened = coordinator.onLoginSuccess("srv_3k9x", hosts)
        assertNotNull(opened)
        assertEquals("s_4f1c8a2b", opened!!.sid)
        assertNull(coordinator.onLoginSuccess("srv_3k9x", hosts))
        assertFalse(coordinator.hasDeferred())
    }

    @Test
    fun deepLink_withCookies_opensDirectly() {
        val coordinator = DeepLinkCoordinator()
        val action = coordinator.decide(target(), hosts) { true }
        assertEquals(DeepLinkAction.Open("srv_3k9x", "default", "s_4f1c8a2b"), action)
        assertFalse(coordinator.hasDeferred())
        assertNull(coordinator.onLoginSuccess("srv_3k9x", hosts))
    }

    @Test
    fun deepLink_invalidTarget_clearsDeferred() {
        val coordinator = DeepLinkCoordinator()
        coordinator.decide(target(), hosts) { false }
        assertTrue(coordinator.hasDeferred())
        val bad = target(serverId = "srv_gone", origin = "http://10.9.9.9:9119")
        assertEquals(DeepLinkAction.Invalid, coordinator.decide(bad, hosts) { false })
        assertFalse(coordinator.hasDeferred())
        assertNull(coordinator.onLoginSuccess("srv_3k9x", hosts))
    }

    @Test
    fun deepLink_loginAsOtherHost_keepsDeferredForTheTargetHost() {
        val coordinator = DeepLinkCoordinator()
        coordinator.decide(target(), hosts) { false }
        assertNull(coordinator.onLoginSuccess("srv_other", hosts))
        assertTrue(coordinator.hasDeferred())
        assertNotNull(coordinator.onLoginSuccess("srv_3k9x", hosts))
    }

    @Test
    fun deepLink_pendingNavIsClearedBeforeActing_soNoReplayOnRouteChange() {
        val backing = MemoryStringStore()
        val store = PendingNavStore(backing)
        store.save(target())
        // AgentHubRoot consumes the persisted target before deciding.
        val loaded = store.load()
        store.clear()
        assertNull(store.load())
        val coordinator = DeepLinkCoordinator()
        assertEquals(DeepLinkAction.NeedLogin("srv_3k9x"), coordinator.decide(loaded, hosts) { false })
        // A recomposition/route change re-reads pendingNav: nothing left to replay.
        assertNull(store.load())
    }

    // ---------------------------------------------------------------- P1-3 session route scope

    @Test
    fun sessionRouting_explicitHostMustExist_neverFallsBackToCurrent() {
        val current = hosts[0]
        assertNull(SessionRouting.resolveHost(hosts, current, "srv_deleted", "default"))
        val h = SessionRouting.resolveHost(hosts, current, "srv_3k9x", "work")
        assertNotNull(h)
        assertEquals("work", h!!.profile)
        val byId = SessionRouting.resolveHost(hosts, current, "srv_other", null)
        assertEquals("work", byId!!.profile)
    }

    @Test
    fun sessionRouting_withoutHostId_usesCurrentHostAndProfileOverride() {
        val current = hosts[0]
        assertEquals("default", SessionRouting.resolveHost(hosts, current, null, null)!!.profile)
        assertEquals("work", SessionRouting.resolveHost(hosts, current, null, "work")!!.profile)
        assertNull(SessionRouting.resolveHost(hosts, null, null, null))
        assertNull(SessionRouting.resolveHost(hosts, null, "  ", null))
    }

    @Test
    fun pendingCenter_scopesByProfileAndMergesBackgroundCards() {
        val center = PendingCenter()
        val card1 = PendingCards.parse(
            "approval",
            JSONObject("""{"session_id":"s_1","prompt_id":"p_1","command":"rm -rf x","description":"删除"}"""),
        )!!
        val card2 = PendingCards.parse(
            "clarify",
            JSONObject("""{"session_id":"s_1","prompt_id":"p_2","question":"选哪个？","choices":["A","B"]}"""),
        )!!
        center.addCard("srv_a", "default", "s_1", "默认", card1)
        center.addCard("srv_a", "default", "s_1", "默认", card1) // dedupe by key
        center.addCard("srv_a", "default", "s_1", "默认", card2)
        center.addCard("srv_a", "work", "s_1", "工作", card1)
        assertEquals(3, center.count())
        assertEquals(2, center.all().count { it.profile == "default" })
        assertEquals(1, center.all().count { it.profile == "work" })

        center.settle("srv_a", "default", "s_1", setOf("p_1"))
        assertEquals(2, center.count())
        assertEquals(listOf("p_2"), center.all().filter { it.profile == "default" }.map { it.card.key })
        // Other profile untouched.
        assertEquals(1, center.all().count { it.profile == "work" })
        // update() replaces authoritatively and clears when empty.
        center.update("srv_a", "default", "s_1", "默认", emptyList())
        assertEquals(1, center.count())
    }

    @Test
    fun notificationKind_mapsApprovalAndClarifyToProtocolAsk() {
        assertEquals("ask", NotificationRules.targetKind(NotificationRules.KIND_APPROVAL))
        assertEquals("ask", NotificationRules.targetKind(NotificationRules.KIND_CLARIFY))
        assertEquals("done", NotificationRules.targetKind(NotificationRules.KIND_DONE))
        // A target with kind=ask passes strict V2 validation.
        assertNotNull(
            NotificationTargets.fromValues(
                eventId = "ev_1", serverId = "srv_3k9x", origin = "http://192.168.1.10:9119",
                profile = "default", sessionId = "s_1", requestId = "p_1", kind = "ask", createdAt = 1L,
            )
        )
    }
}
