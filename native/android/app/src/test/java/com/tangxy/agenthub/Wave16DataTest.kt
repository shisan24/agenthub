package com.tangxy.agenthub

import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.data.PeerApi
import com.tangxy.agenthub.data.PeerCandidate
import com.tangxy.agenthub.data.PeerGroup
import com.tangxy.agenthub.data.PeerMessagesResult
import com.tangxy.agenthub.data.PeerSession
import com.tangxy.agenthub.data.PeersResult
import com.tangxy.agenthub.data.PeersUi
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave16DataTest {

    private fun j(s: String): JSONObject = JSONObject(s)

    // ------------------------------------------------------------ limit rules

    @Test
    fun limitRules_idle4_search20() {
        assertEquals(4, PeerApi.LIMIT_IDLE)
        assertEquals(20, PeerApi.LIMIT_SEARCH)
        assertEquals(4, PeerApi.limitFor(""))
        assertEquals(4, PeerApi.limitFor("   "))
        assertEquals(20, PeerApi.limitFor("设计"))
        assertEquals(20, PeerApi.limitFor("  abc "))
    }

    // ------------------------------------------------------------ peers ok / grouping

    @Test
    fun parsePeers_ok_groupsSessionsAndNewFields() {
        val res = PeerApi.parsePeers(
            200,
            j(
                """
                {"ok":true,"status":"ok","peers":[
                  {"peerId":"p_office","name":"办公室 PC","sourceLabel":"办公室 PC","url":"http://192.168.1.5:9119",
                   "effectiveProfile":"work","ok":true,"status":"ok","errorCode":"","retryable":false,"sessions":[
                     {"id":"s1","title":"季度总结","preview":"先看数据","last_activity_at":1800000000,"message_count":12,"pinned":true,"source":"desktop"},
                     {"id":"s2","title":"","preview":"","started_at":"2026-12-30T08:00:00Z","message_count":0}
                   ]},
                  {"peerId":"p_home","name":"家里 Mac","url":"http://10.0.0.8:9119","effectiveProfile":"default",
                   "ok":false,"status":"unreachable","errorCode":"peer_timeout","retryable":true,"error":"timeout","sessions":[]}
                ]}
                """.trimIndent()
            )
        )
        assertTrue(res is PeersResult.Ok)
        res as PeersResult.Ok
        assertEquals("ok", res.status)
        assertEquals(2, res.peers.size)

        val office = res.peers[0]
        assertTrue(office.ok)
        assertEquals("办公室 PC", office.displayName)
        assertEquals("p_office", office.ref)
        assertEquals("p_office", office.peerId)
        assertEquals("work", office.effectiveProfile)
        assertEquals("ok", office.status)
        assertFalse(office.retryable)
        assertEquals(2, office.sessions.size)

        val s1 = office.sessions[0]
        assertEquals("s1", s1.id)
        assertEquals("季度总结", s1.displayTitle)
        assertEquals("先看数据", s1.displayPreview)
        assertEquals(1_800_000_000_000L, s1.lastActiveAt)
        assertEquals(12, s1.messageCount)
        assertTrue(s1.pinned)
        assertEquals("desktop", s1.source)

        val s2 = office.sessions[1]
        assertEquals("未命名会话", s2.displayTitle)
        assertEquals("还没有消息", s2.displayPreview)
        assertEquals(1_798_617_600_000L, s2.lastActiveAt) // 2026-12-30T08:00:00Z

        val home = res.peers[1]
        assertFalse(home.ok)
        assertEquals("unreachable", home.status)
        assertEquals("peer_timeout", home.errorCode)
        assertTrue(home.retryable)
        assertTrue(home.errorText.contains("超时"))
        assertTrue(home.errorText.contains("可重试"))
        assertEquals(PeersUi.Groups(listOf(office, home)), PeerApi.peersUi(res))
    }

    @Test
    fun parsePeers_legacyGroupWithoutOkField_isTreatedAsOk() {
        val res = PeerApi.parsePeers(
            200,
            j("""{"ok":true,"peers":[{"name":"旧对端","url":"http://10.0.0.2:9119","sessions":[{"id":"a","title":"旧会话"}]}]}""")
        ) as PeersResult.Ok
        val g = res.peers[0]
        assertTrue(g.ok)
        assertEquals("ok", g.status)
        assertEquals("旧对端", g.sourceLabel)
        assertNull(g.peerId)
        assertNull(g.effectiveProfile)
        assertEquals("旧对端", g.ref) // 无 peerId 回落名称
        assertFalse(g.retryable)
    }

    @Test
    fun parsePeers_groupOkFalseWithError_isFailureNotSuccess() {
        val res = PeerApi.parsePeers(
            200,
            j(
                """{"ok":true,"peers":[{"peerId":"p1","name":"书房","url":"http://10.0.0.3:9119",
                   "ok":false,"error":"HTTP 503","errorCode":"peer_unreachable","retryable":true,"sessions":[]}]}"""
            )
        ) as PeersResult.Ok
        val g = res.peers[0]
        assertFalse(g.ok)
        assertEquals("error", g.status) // 缺 status → ok=false 时为 error
        assertEquals("peer_unreachable", g.errorCode)
        assertTrue(g.retryable)
        assertEquals("书房", g.displayName)
        assertTrue(g.errorText.contains("连不上对端电脑"))
    }

    @Test
    fun parsePeers_skipsMalformedRowsAndSessions() {
        val res = PeerApi.parsePeers(
            200,
            j("""{"ok":true,"peers":[null, 1, "x", {"name":"A","ok":true,"sessions":[null, {"title":"no id"}, {"id":"k1","title":"ok"}]}]}""")
        ) as PeersResult.Ok
        assertEquals(1, res.peers.size)
        assertEquals(1, res.peers[0].sessions.size)
        assertEquals("k1", res.peers[0].sessions[0].id)
        assertTrue(res.peers[0].peers.isEmpty())
    }

    // ------------------------------------------------------------ peers unconfigured / empty

    @Test
    fun parsePeers_unconfigured_isUnconfiguredNotEmpty() {
        val res = PeerApi.parsePeers(
            200,
            j("""{"ok":true,"peers":[],"status":"unconfigured","errorCode":"peers_not_configured","retryable":false}""")
        )
        assertTrue(res is PeersResult.Ok)
        assertEquals("unconfigured", (res as PeersResult.Ok).status)
        assertEquals("peers_not_configured", res.errorCode)
        assertTrue(res.peers.isEmpty())
        assertEquals(PeersUi.Unconfigured, PeerApi.peersUi(res))
        assertTrue(
            PeerApi.peerFailureText("peers_not_configured", "unconfigured", "", false).contains("还没有配置其他电脑")
        )
    }

    @Test
    fun parsePeers_okEmptyPeers_statusOk_isEmpty() {
        val res = PeerApi.parsePeers(200, j("""{"ok":true,"peers":[]}""")) as PeersResult.Ok
        assertEquals("ok", res.status)
        assertEquals(PeersUi.Empty, PeerApi.peersUi(res))
    }

    // ------------------------------------------------------------ peers unsupported / unauthorized / ambiguous

    @Test
    fun parsePeers_404WithoutErrorCode_isUnsupportedOldHub() {
        for (body in listOf<String?>(null, """{"detail":"Not Found"}""", """{}""")) {
            val res = PeerApi.parsePeers(404, body?.let { j(it) })
            assertTrue("body=$body", res is PeersResult.Unsupported)
            res as PeersResult.Unsupported
            assertEquals(404, res.httpStatus)
            assertTrue(res.error.contains("Hub 版本较旧"))
            assertTrue(res.error.contains("其他电脑会话"))
            assertEquals(PeersUi.Unsupported(res.error), PeerApi.peersUi(res))
        }
        // 非 JSON 响应（body=null）同样不能当空列表
        assertEquals(PeersUi.Unsupported("当前电脑的 Hub 版本较旧，不支持查看其他电脑会话"), PeerApi.peersUi(PeerApi.parsePeers(404, null)))
    }

    @Test
    fun parsePeers_404WithErrorCode_isNotUnsupported() {
        val res = PeerApi.parsePeers(404, j("""{"ok":false,"errorCode":"peer_not_configured","detail":"peer not found"}"""))
        assertTrue(res is PeersResult.Error)
        res as PeersResult.Error
        assertEquals("peer_not_configured", res.errorCode)
        assertEquals(404, res.httpStatus)
        val ui = PeerApi.peersUi(res) as PeersUi.Failed
        assertEquals("Hub 未配置这台对端电脑", ui.message)
    }

    @Test
    fun parsePeers_401and403_areUnauthorized() {
        val r401 = PeerApi.parsePeers(401, j("""{"detail":"未配对"}"""))
        assertTrue(r401 is PeersResult.Unauthorized)
        r401 as PeersResult.Unauthorized
        assertEquals(401, r401.httpStatus)
        assertEquals("未配对", r401.error)
        assertEquals(PeersUi.Unauthorized("未配对"), PeerApi.peersUi(r401))

        val r403 = PeerApi.parsePeers(403, null)
        assertTrue(r403 is PeersResult.Unauthorized)
        assertEquals("登录已过期，请重新登录", (r403 as PeersResult.Unauthorized).error)
        assertEquals(403, r403.httpStatus)

        val r401b = PeerApi.parsePeers(401, j("""{"error":"登录已失效，请重新登录后再查看其他电脑的会话"}"""))
        assertEquals("登录已失效，请重新登录后再查看其他电脑的会话", (r401b as PeersResult.Unauthorized).error)
    }

    @Test
    fun parsePeers_409AndPeerAmbiguous_areAmbiguousWithCandidates() {
        val res = PeerApi.parsePeers(
            409,
            j(
                """{"ok":false,"errorCode":"peer_ambiguous","detail":"peer id required: duplicate peer name",
                    "peers":[{"peerId":"p_a","name":"办公电脑"},{"peerId":"p_b","name":"办公电脑"},{"name":"无 id"}]}"""
            )
        )
        assertTrue(res is PeersResult.Ambiguous)
        res as PeersResult.Ambiguous
        assertEquals("peer_ambiguous", res.errorCode)
        assertEquals(409, res.httpStatus)
        assertEquals(listOf(PeerCandidate("p_a", "办公电脑"), PeerCandidate("p_b", "办公电脑")), res.peers)
        val ui = PeerApi.peersUi(res) as PeersUi.Ambiguous
        assertTrue(ui.message.contains("peer id required"))
        assertEquals(2, ui.peers.size)

        // 200 + ok:false + peers 数组也按重名处理
        val amb2 = PeerApi.parsePeers(200, j("""{"ok":false,"peers":[{"peerId":"x","name":"X"}]}"""))
        assertTrue(amb2 is PeersResult.Ambiguous)
        assertEquals("有多台同名电脑，请选择要查看的电脑", (amb2 as PeersResult.Ambiguous).error)

        // errorCode=peer_ambiguous 但非 409 状态码同样归为重名
        val amb3 = PeerApi.parsePeers(400, j("""{"ok":false,"errorCode":"peer_ambiguous","peers":[{"peerId":"y","name":"Y"}]}"""))
        assertTrue(amb3 is PeersResult.Ambiguous)
    }

    // ------------------------------------------------------------ peers top-level failures

    @Test
    fun parsePeers_200OkFalse_isErrorNotSuccess() {
        val res = PeerApi.parsePeers(
            200,
            j("""{"ok":false,"status":"error","errorCode":"peer_db_unavailable","retryable":false,"error":"state.db not found"}""")
        )
        assertTrue(res is PeersResult.Error)
        res as PeersResult.Error
        assertEquals("peer_db_unavailable", res.errorCode)
        assertEquals("error", res.status)
        assertFalse(res.retryable)
        assertEquals(200, res.httpStatus)
        val ui = PeerApi.peersUi(res) as PeersUi.Failed
        assertEquals("对端电脑读不到会话数据库（state.db 不可用）", ui.message)
        assertFalse(ui.retryable)
    }

    @Test
    fun parsePeers_200WithErrorCodeAndNoPeers_isError() {
        val res = PeerApi.parsePeers(200, j("""{"ok":true,"errorCode":"peer_error","error":"boom"}"""))
        assertTrue(res is PeersResult.Error)
        res as PeersResult.Error
        assertEquals("peer_error", res.errorCode)
        assertEquals("boom", res.error)
        assertTrue(PeerApi.peersUi(res) is PeersUi.Failed)
    }

    @Test
    fun parsePeers_non2xxWithoutErrorCode_isErrorWithHttpStatusFallback() {
        val res = PeerApi.parsePeers(503, j("""{"detail":"无法确认当前登录状态（网关不可达或不支持），多机聚合已停用"}"""))
        assertTrue(res is PeersResult.Error)
        res as PeersResult.Error
        assertEquals(503, res.httpStatus)
        assertFalse(res.retryable)
        assertEquals("无法确认当前登录状态（网关不可达或不支持），多机聚合已停用", res.error)

        val bare = PeerApi.parsePeers(502, null) as PeersResult.Error
        assertEquals("读取其他电脑会话失败（502）", bare.error)
        assertEquals("error", bare.status)
        assertFalse(bare.retryable)

        // 旧对端没有 retryable：status=unreachable → 可重试
        val legacy = PeerApi.parsePeers(502, j("""{"status":"unreachable","error":"HTTP 503"}""")) as PeersResult.Error
        assertTrue(legacy.retryable)
        val ui = PeerApi.peersUi(legacy) as PeersUi.Failed
        assertTrue(ui.retryable)
        assertTrue(ui.message.contains("对端不可达"))
        assertTrue(ui.message.contains("可重试"))
    }

    @Test
    fun parsePeers_malformedBody_isFormatError() {
        for (body in listOf<JSONObject?>(null, j("""{"ok":true}"""), j("""{"ok":true,"peers":"oops"}"""))) {
            val res = PeerApi.parsePeers(200, body)
            assertTrue("body=$body", res is PeersResult.Error)
            res as PeersResult.Error
            assertEquals("返回格式异常", res.error)
            assertFalse(res.retryable)
        }
    }

    @Test
    fun networkError_resultAndMessage() {
        val e = PeerApi.peersNetworkError()
        assertEquals("unreachable", e.status)
        assertTrue(e.retryable)
        assertEquals(0, e.httpStatus)
        assertEquals("连不上电脑，未能读取其他电脑会话", e.error)
        val ui = PeerApi.peersUi(e) as PeersUi.Failed
        assertEquals("连不上电脑，未能读取其他电脑会话", ui.message) // 中文文案原样透出，不再加状态前缀

        val m = PeerApi.messagesNetworkError()
        assertTrue(m.retryable)
        assertEquals("连不上电脑，未能读取会话正文", m.error)
    }

    // ------------------------------------------------------------ messages response

    @Test
    fun parseMessages_ok_parsesRolesTimesAndMeta() {
        val res = PeerApi.parseMessages(
            200,
            j(
                """
                {"ok":true,"status":"ok","peerId":"p_office","effectiveProfile":"work","sourceLabel":"办公室 PC",
                 "session":{"id":"s1","title":"季度总结","source":"desktop","message_count":2},
                 "messages":[
                   {"id":11,"role":"user","content":"帮我看看数据","timestamp":1798658501},
                   {"id":12,"role":"assistant","content":"## 结论\n增长 12%","timestamp":1798658510.5},
                   {"id":13,"role":"tool","content":"tool call"},
                   {"id":14,"role":"assistant","content":"","timestamp":"2026-12-30T08:00:00Z"}
                 ]}
                """.trimIndent()
            )
        )
        assertTrue(res is PeerMessagesResult.Ok)
        res as PeerMessagesResult.Ok
        assertEquals("p_office", res.peerId)
        assertEquals("work", res.effectiveProfile)
        assertEquals("办公室 PC", res.sourceLabel)
        assertEquals("ok", res.status)
        val meta = res.session
        assertNotNull(meta)
        assertEquals("季度总结", meta!!.title)
        assertEquals(2, meta.messageCount)

        assertEquals(3, res.messages.size) // tool 角色被跳过
        val u = res.messages[0]
        assertEquals("11", u.id)
        assertTrue(u.isUser)
        assertEquals("你", u.roleLabel)
        assertEquals(1_798_658_501_000L, u.timestampMillis)
        val a = res.messages[1]
        assertEquals("12", a.id)
        assertFalse(a.isUser)
        assertEquals("Hermes", a.roleLabel)
        assertEquals(1_798_658_510_500L, a.timestampMillis)
        assertEquals("## 结论\n增长 12%", a.content)
        assertEquals(1_798_617_600_000L, res.messages[2].timestampMillis)
        assertEquals("", res.messages[2].content)
    }

    @Test
    fun parseMessages_okNullPeerIdAndProfile_allowed() {
        val res = PeerApi.parseMessages(
            200,
            j("""{"ok":true,"peerId":null,"effectiveProfile":null,"sourceLabel":"","status":"ok","messages":[]}""")
        ) as PeerMessagesResult.Ok
        assertNull(res.peerId)
        assertNull(res.effectiveProfile)
        assertEquals("", res.sourceLabel)
        assertNull(res.session)
        assertTrue(res.messages.isEmpty())
    }

    @Test
    fun parseMessages_404WithoutErrorCode_isUnsupported() {
        val res = PeerApi.parseMessages(404, j("""{"detail":"Not Found"}"""))
        assertTrue(res is PeerMessagesResult.Unsupported)
        res as PeerMessagesResult.Unsupported
        assertTrue(res.error.contains("Hub 版本较旧"))
        assertTrue(res.error.contains("正文"))
        assertTrue(PeerApi.messagesErrorText(res).contains("升级 Hub"))
    }

    @Test
    fun parseMessages_401_403_areUnauthorizedForRelogin() {
        val r = PeerApi.parseMessages(401, null)
        assertTrue(r is PeerMessagesResult.Unauthorized)
        r as PeerMessagesResult.Unauthorized
        assertEquals("登录已过期，请重新登录", r.error)
        assertTrue(PeerApi.messagesErrorText(r).contains("重新登录"))

        val r403 = PeerApi.parseMessages(403, j("""{"error":"登录已失效，请重新登录后再查看其他电脑的会话"}"""))
        assertTrue(r403 is PeerMessagesResult.Unauthorized)
        assertEquals("登录已失效，请重新登录后再查看其他电脑的会话", (r403 as PeerMessagesResult.Unauthorized).error)
    }

    @Test
    fun parseMessages_409_isAmbiguousWithCandidates() {
        val res = PeerApi.parseMessages(
            409,
            j("""{"ok":false,"errorCode":"peer_ambiguous","detail":"peer id required: duplicate peer name","peers":[{"peerId":"p_a","name":"办公电脑"},{"peerId":"p_b","name":"办公电脑"}]}""")
        )
        assertTrue(res is PeerMessagesResult.Ambiguous)
        res as PeerMessagesResult.Ambiguous
        assertEquals("peer_ambiguous", res.errorCode)
        assertEquals(2, res.peers.size)
        val text = PeerApi.messagesErrorText(res)
        assertTrue(text.contains("peer id required"))
        assertTrue(text.contains("候选：办公电脑、办公电脑"))
    }

    @Test
    fun parseMessages_okFalseAndMalformed_areErrors() {
        // 200 + ok:false + peer_session_not_found → 中文映射
        val nf = PeerApi.parseMessages(
            200,
            j("""{"ok":false,"status":"error","errorCode":"peer_session_not_found","retryable":false,"error":"session not found","messages":[]}""")
        )
        assertTrue(nf is PeerMessagesResult.Error)
        assertEquals("对端找不到这个会话（可能已被删除）", PeerApi.messagesErrorText(nf))

        // 502 + auth_failed → 中文映射
        val af = PeerApi.parseMessages(
            502,
            j("""{"ok":false,"status":"auth_failed","errorCode":"peer_auth_failed","retryable":false,"detail":"HTTP 403"}""")
        )
        assertTrue(af is PeerMessagesResult.Error)
        assertTrue(PeerApi.messagesErrorText(af).contains("共享令牌"))

        // 200 但不是 ok:true → 失败，不能当成功
        val notOk = PeerApi.parseMessages(200, j("""{"messages":[]}"""))
        assertTrue(notOk is PeerMessagesResult.Error)
        assertEquals("读取会话正文失败", PeerApi.messagesErrorText(notOk))

        // ok:true 但 messages 不是数组 → 返回格式异常
        val bad = PeerApi.parseMessages(200, j("""{"ok":true,"messages":{}}""")) as PeerMessagesResult.Error
        assertEquals("返回格式异常", bad.error)
        assertFalse(bad.retryable)

        // null body
        val nil = PeerApi.parseMessages(200, null) as PeerMessagesResult.Error
        assertEquals("读取会话正文失败", nil.error)

        // 非 2xx 无 detail → 带状态码兜底
        val bare = PeerApi.parseMessages(500, null) as PeerMessagesResult.Error
        assertEquals("读取会话正文失败（500）", bare.error)
    }

    // ------------------------------------------------------------ visible sessions / labels

    @Test
    fun visibleSessions_limitsTo4IdleAnd20WithSearch_andDropsLocalIds() {
        val sessions = (1..25).map { PeerSession(id = "s$it", title = "会话$it") }
        val g = PeerGroup(name = "P", ok = true, sessions = sessions, peerId = "p1")

        assertEquals(4, PeerApi.visibleSessions(g, "").size)
        assertEquals(listOf("s1", "s2", "s3", "s4"), PeerApi.visibleSessions(g, "  ").map { it.id })
        assertEquals(20, PeerApi.visibleSessions(g, "会话").size)

        // 本机已有的同 id 会话不重复展示，再截断到 4
        val local = setOf("s1", "s2", "s3")
        assertEquals(listOf("s4", "s5", "s6", "s7"), PeerApi.visibleSessions(g, "", local).map { it.id })
        assertEquals(20, PeerApi.visibleSessions(g, "x", local).size)

        // 失败的组没有会话行
        val bad = PeerGroup(name = "B", ok = false, sessions = sessions)
        assertFalse(bad.ok)
    }

    @Test
    fun peerStatusLabels_andFailureTexts_areChinese() {
        assertEquals("正常", PeerApi.peerStatusLabel("ok"))
        assertEquals("不可达", PeerApi.peerStatusLabel("unreachable"))
        assertEquals("鉴权失败", PeerApi.peerStatusLabel("auth_failed"))
        assertEquals("不支持", PeerApi.peerStatusLabel("unsupported"))
        assertEquals("未配置", PeerApi.peerStatusLabel("unconfigured"))
        assertEquals("出错", PeerApi.peerStatusLabel("error"))
        assertEquals("出错", PeerApi.peerStatusLabel(""))
        assertEquals("自定义", PeerApi.peerStatusLabel("自定义"))

        val cases = mapOf(
            "peer_timeout" to "超时",
            "peer_unreachable" to "连不上对端电脑",
            "peer_auth_failed" to "共享令牌",
            "peer_unsupported" to "版本较旧",
            "peer_rate_limited" to "限流",
            "peer_db_unavailable" to "state.db",
            "peer_session_not_found" to "找不到这个会话",
            "peer_bad_request" to "请求参数",
            "peer_token_unconfigured" to "共享令牌",
            "peer_config_invalid" to "不合规",
            "peer_not_configured" to "未配置",
            "peer_ambiguous" to "同名电脑",
        )
        for ((code, expect) in cases) {
            val text = PeerApi.peerFailureText(code, "error", "raw", false)
            assertTrue("$code → $text", text.contains(expect))
            assertFalse("$code should be mapped", text == "raw")
        }

        // 未知 code：按 status 回落；中文 raw 原样返回
        assertEquals("读取其他电脑会话失败", PeerApi.peerFailureText("", "error", "", false))
        assertEquals("对端不支持只读查看（Hub 版本较旧）", PeerApi.peerFailureText("", "unsupported", "", false))
        assertEquals("对端鉴权失败（共享令牌不一致）：HTTP 401", PeerApi.peerFailureText("", "auth_failed", "HTTP 401", false))
        assertEquals("连不上电脑，未能读取其他电脑会话", PeerApi.peerFailureText("", "unreachable", "连不上电脑，未能读取其他电脑会话", true))
    }

    @Test
    fun timeParsing_handlesEpochIsoAndGarbage() {
        assertEquals(1_800_000_000_000L, PeerApi.parsePeerTime(1_800_000_000L))
        assertEquals(1_800_000_000_000L, PeerApi.parsePeerTime(1_800_000_000.0))
        assertEquals(1_800_000_000_000L, PeerApi.parsePeerTime("1800000000"))
        assertEquals(1_798_617_600_000L, PeerApi.parsePeerTime("2026-12-30T08:00:00Z"))
        assertEquals(1_798_617_600_000L, PeerApi.parsePeerTime("2026-12-30T08:00:00.000Z"))
        assertEquals(1_798_617_600_000L, PeerApi.parsePeerTime("2026-12-30 08:00:00"))
        assertEquals(0L, PeerApi.parsePeerTime(null))
        assertEquals(0L, PeerApi.parsePeerTime("not a date"))
        assertEquals(0L, PeerApi.parsePeerTime(""))
    }

    @Test
    fun groupDisplayFallbacks_andRefPreference() {
        assertEquals("书房", PeerGroup(name = "", sourceLabel = "书房", url = "http://x").displayName)
        assertEquals("书房", PeerGroup(name = "书房", url = "http://x").displayName)
        assertEquals("http://x", PeerGroup(name = "", url = "http://x").displayName)
        assertEquals("其他电脑", PeerGroup().displayName)
        assertEquals("p_1", PeerGroup(name = "书房", peerId = "p_1").ref)
        assertEquals("p_1", PeerGroup(name = "书房", peerId = "  p_1 ").ref)
        assertEquals("书房", PeerGroup(name = "书房", peerId = "  ").ref)
    }

    @Test
    fun parseEpochMillis_matchesHubApiForPeersTimestamps() {
        assertEquals(0L, HubApi.parseEpochMillis(""))
        assertEquals(1_800_000_000_000L, HubApi.parseEpochMillis(1_800_000_000L))
        assertNull(HubApi.normalizeBase(""))
    }
}
