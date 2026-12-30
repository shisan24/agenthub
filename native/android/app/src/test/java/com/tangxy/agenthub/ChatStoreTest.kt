package com.tangxy.agenthub

import com.tangxy.agenthub.data.ChatStore
import com.tangxy.agenthub.data.Reply
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatStoreTest {

    private fun store(): ChatStore = ChatStore("s_4f1c8a2b")

    private fun event(s: ChatStore, type: String, payload: String = "{}") {
        s.applyEvent(type, JSONObject(payload), "s_4f1c8a2b")
    }

    @Test
    fun deltaDedupeBoundaryAndAppend() {
        val s = store()
        event(s, "message.start", """{"turn_id":"t1"}""")
        event(s, "message.delta", """{"text":"第三条","turn_id":"t1","segment":0,"offset":0}""")
        event(s, "message.delta", """{"text":"第三条","turn_id":"t1","segment":0,"offset":0}""") // duplicate
        event(s, "message.delta", """{"text":"约定","turn_id":"t1","segment":0,"offset":3}""")
        event(s, "message.delta", """{"text":null,"turn_id":"t1","segment":0,"offset":5}""") // boundary
        val a = s.state.messages.last()
        assertEquals("assistant", a.role)
        assertEquals("第三条约定", a.text)
        assertTrue(a.streaming)
        assertFalse(s.state.gap)
    }

    @Test
    fun deltaGapTriggersResyncOnceAndDoesNotSplice() {
        val s = store()
        var resync = 0
        s.onResync = { resync++ }
        event(s, "message.start", """{"turn_id":"t1"}""")
        event(s, "message.delta", """{"text":"abc","turn_id":"t1","segment":0,"offset":0}""")
        event(s, "message.delta", """{"text":"应当先付款。","turn_id":"t1","segment":0,"offset":40}""")
        assertEquals("abc", s.state.messages.last().text)
        assertTrue(s.state.gap)
        assertEquals(1, resync)
        event(s, "message.delta", """{"text":"more","turn_id":"t1","segment":0,"offset":60}""")
        assertEquals(1, resync)
        assertEquals("abc", s.state.messages.last().text)
    }

    @Test
    fun messageCompleteOverridesTextAndClearsBusy() {
        val s = store()
        val sub = s.submit("你好")!!
        s.applySubmitResult(
            sub.submissionId,
            JSONObject("""{"status":"streaming","user_row_id":11,"execution_generation":3}"""),
        )
        event(s, "message.start", """{"turn_id":"t1"}""")
        event(s, "message.delta", """{"text":"半截","turn_id":"t1","segment":0,"offset":0}""")
        event(
            s,
            "message.complete",
            """{"text":"完整回复","status":"complete","persisted_turn":{"row_ids":[12],"complete":true,"user_row_id":11,"final_assistant_row_id":12}}""",
        )
        val st = s.state
        val last = st.messages.last()
        assertEquals("完整回复", last.text)
        assertFalse(last.streaming)
        assertEquals("complete", last.status)
        assertEquals(12L, last.rowId!!)
        assertFalse(st.running)
        assertFalse(st.busy)
        assertEquals(11L, st.messages.first { it.role == "user" }.rowId!!)
        assertEquals(3, st.executionGeneration)
    }

    @Test
    fun messageCompletePausedKeepsStreaming() {
        val s = store()
        event(s, "message.start", """{"turn_id":"t1"}""")
        event(s, "message.delta", """{"text":"部分","turn_id":"t1","segment":0,"offset":0}""")
        event(s, "message.complete", """{"text":"部分","status":"interrupted","paused":true}""")
        assertTrue(s.state.running)
        assertTrue(s.state.messages.last().streaming)
        assertEquals("paused", s.state.messages.last().status)
    }

    @Test
    fun settledPromptTombstoneBlocksReplay() {
        val s = store()
        event(
            s,
            "approval.request",
            """{"kind":"approval","prompt_id":"p_2b91","execution_generation":7,"choices":["once","session","always","deny"],"command":"rm -rf ./tmp/build","tool_name":"terminal"}""",
        )
        val card = s.state.pending.single()
        assertEquals("A", card.form)
        val rpc = s.approvalReply(card.key, "deny")!!.single() as Reply.Rpc
        assertEquals("approval.respond", rpc.method)
        assertEquals("p_2b91", rpc.params.getString("prompt_id"))
        assertEquals("deny", rpc.params.getString("choice"))
        assertEquals(7, rpc.params.getInt("execution_generation"))
        assertTrue(s.state.pending.single().sending)
        s.replySucceeded(card.key)
        assertTrue(s.state.pending.isEmpty())
        event(s, "approval.settled", """{"prompt_id":"p_2b91"}""")
        event(s, "approval.request", """{"kind":"approval","prompt_id":"p_2b91","choices":["once"],"command":"x"}""")
        assertTrue(s.state.pending.isEmpty())
    }

    @Test
    fun approvalFailureKeepsCardWithError() {
        val s = store()
        event(s, "approval.request", """{"prompt_id":"p_2","choices":["once"],"command":"x"}""")
        s.approvalReply("p_2", "once")
        s.replyFailed("p_2", "网络错误")
        val card = s.state.pending.single()
        assertFalse(card.sending)
        assertEquals("网络错误", card.sendError)
    }

    @Test
    fun legacyServerRequestApprovalRepliesWithSameFrameId() {
        val s = store()
        val ok = s.applyServerRequest(
            "req_88f1",
            "approval",
            JSONObject(
                """{"session_id":"s_4f1c8a2b","request_id":"req_88f1","command":"rm -rf ./tmp/build","description":"删除构建目录","choices":["once","session","always","deny"],"tool_name":"terminal"}""",
            ),
        )
        assertTrue(ok)
        val card = s.state.pending.single()
        assertEquals("FRAME", card.form)
        val reply = s.approvalReply(card.key, "once")!!.single() as Reply.ServerResult
        assertEquals("req_88f1", reply.frameId)
        assertEquals("once", reply.result.getString("choice"))
        assertFalse(s.applyServerRequest("x", "unknown", JSONObject()))
    }

    @Test
    fun legacyEventApprovalWithRequestIdUsesRespondRpc() {
        val s = store()
        event(s, "approval.request", """{"request_id":"req_x","choices":["once"],"command":"x"}""")
        val card = s.state.pending.single()
        assertEquals("B", card.form)
        val rpc = s.approvalReply(card.key, "once")!!.single() as Reply.Rpc
        assertEquals("approval.respond", rpc.method)
        assertEquals("req_x", rpc.params.getString("request_id"))
        assertFalse(rpc.params.getBoolean("all"))
    }

    @Test
    fun clarifyPromptFormAndFrameForm() {
        val s = store()
        event(
            s,
            "clarify.request",
            """{"prompt_id":"p_5d20","execution_generation":7,"kind":"clarify","question":"付款日期用哪个？","choices":["2026-01-15","2026-02-01"],"multi_select":false}""",
        )
        val card = s.state.pending.single()
        assertEquals("A", card.form)
        val rpc = s.clarifyReply(card.key, mapOf("" to "2026-01-15"))!!.single() as Reply.Rpc
        assertEquals("clarify.respond", rpc.method)
        assertEquals("2026-01-15", rpc.params.getString("answer"))
        assertEquals("p_5d20", rpc.params.getString("prompt_id"))
        assertEquals(7, rpc.params.getInt("execution_generation"))
        assertFalse(rpc.params.has("qid"))
        s.replySucceeded(card.key)
        event(s, "clarify.settled", """{"prompt_id":"p_5d20"}""")

        val ok = s.applyServerRequest(
            "req_9a02",
            "clarify",
            JSONObject(
                """{"session_id":"s_4f1c8a2b","questions":[{"qid":"q0","question":"付款日期用哪个？","choices":["2026-01-15","2026-02-01"],"multi_select":false},{"qid":"q1","question":"是否加违约金条款？","choices":["是","否"],"multi_select":false}]}""",
            ),
        )
        assertTrue(ok)
        val c2 = s.state.pending.single()
        assertEquals("FRAME", c2.form)
        val res = s.clarifyReply(c2.key, mapOf("q0" to "2026-01-15", "q1" to "是"))!!.single() as Reply.ServerResult
        assertEquals("req_9a02", res.frameId)
        assertEquals("submitted", res.result.getString("outcome"))
        assertEquals("是", res.result.getJSONObject("answers").getString("q1"))
    }

    @Test
    fun cancelAndResolvedTombstoneBlocksReplay() {
        val s = store()
        s.applyServerRequest(
            "req_88f1",
            "approval",
            JSONObject("""{"session_id":"s_4f1c8a2b","request_id":"req_88f1","command":"x","choices":["once"]}"""),
        )
        event(s, "request.cancel", """{"id":"req_88f1"}""")
        assertTrue(s.state.pending.isEmpty())
        event(s, "approval.request", """{"request_id":"req_88f1","command":"x","choices":["once"]}""")
        assertTrue(s.state.pending.isEmpty())

        event(s, "approval.request", """{"prompt_id":"p_9","command":"x","choices":["once"]}""")
        assertEquals(1, s.state.pending.size)
        event(s, "approval.resolved", """{"request_id":"p_9"}""")
        assertTrue(s.state.pending.isEmpty())
        event(s, "approval.request", """{"prompt_id":"p_9","command":"x","choices":["once"]}""")
        assertTrue(s.state.pending.isEmpty())
    }

    @Test
    fun submitBuildsSubmissionIdAndOptimisticUserMessage() {
        val s = store()
        s.clarifyBatchAllowed = true
        val sub = s.submit("帮我看下这份合同第三条")!!
        val params = sub.params
        assertEquals("s_4f1c8a2b", params.getString("session_id"))
        assertEquals("帮我看下这份合同第三条", params.getString("text"))
        assertEquals(sub.submissionId, params.getString("submission_id"))
        assertTrue(sub.submissionId.isNotBlank())
        assertTrue(params.getBoolean("clarify_batch"))
        val user = s.state.messages.last()
        assertEquals("user", user.role)
        assertEquals(sub.submissionId, user.submissionId)
        assertEquals("sending", user.status)
        assertTrue(s.state.busy)

        s.applySubmitResult(
            sub.submissionId,
            JSONObject("""{"status":"streaming","execution_generation":9,"user_row_id":21}"""),
        )
        assertEquals(21L, s.state.messages.last().rowId!!)
        assertEquals(9, s.state.executionGeneration)
        val intParams = s.interruptParams()!!
        assertEquals("session.interrupt", "session.interrupt")
        assertEquals("s_4f1c8a2b", intParams.getString("session_id"))
        assertEquals(9, intParams.getInt("execution_generation"))

        val s2 = store()
        s2.clarifyBatchAllowed = false
        val sub2 = s2.submit("hi", clarifyBatch = true)!!
        assertFalse(sub2.params.has("clarify_batch"))
        s2.submitFailed(sub2.submissionId, "网络错误")
        assertEquals("failed", s2.state.messages.last().status)
        assertFalse(s2.state.busy)
        assertEquals("网络错误", s2.state.error)
    }

    @Test
    fun resumeParsesSnapshotMessagesAndPrompts() {
        val s = store()
        val snap = JSONObject(
            """{"session_id":"s_rt","stored_session_id":"s_4f1c8a2b","messages":[{"role":"user","content":"帮我看下这份合同第三条","row_id":1841,"submission_id":"k3n8x1q2z9ab"},{"role":"assistant","content":[{"type":"text","text":"第三条"}],"row_id":1842}],"running":false,"revision":12,"execution_generation":7,"info":{"title":"合同第三条付款条款"},"prompts":[{"kind":"approval","prompt_id":"p_2b91","execution_generation":7,"choices":["once","deny"],"command":"rm -rf ./tmp/build"}]}""",
        )
        s.applyResume(snap)
        val st = s.state
        assertEquals("s_rt", st.sessionId)
        assertEquals("s_4f1c8a2b", st.storedSessionId)
        assertEquals("合同第三条付款条款", st.title)
        assertEquals(2, st.messages.size)
        assertEquals("k3n8x1q2z9ab", st.messages[0].submissionId)
        assertEquals(1841L, st.messages[0].rowId!!)
        assertEquals("第三条", st.messages[1].text)
        assertEquals(7, st.executionGeneration)
        assertEquals(12, st.revision)
        assertEquals(1, st.pending.size)
        assertEquals("A", st.pending[0].form)
        assertTrue(st.loaded)
        assertNull(st.error)
    }

    @Test
    fun resumeMidStreamKeepsDeltaCursorAndContinues() {
        val s = store()
        var resync = 0
        s.onResync = { resync++ }
        event(s, "message.start", """{"turn_id":"t1"}""")
        event(s, "message.delta", """{"text":"abc","turn_id":"t1","segment":0,"offset":0}""")
        assertEquals("abc", s.state.messages.last().text)

        val snap = JSONObject(
            """{"session_id":"s_4f1c8a2b","running":true,"messages":[{"role":"user","content":"你好","row_id":1},{"role":"assistant","content":"abc","row_id":2}],"revision":13,"execution_generation":7}""",
        )
        s.applyResume(snap)
        assertTrue(s.state.running)
        assertEquals("abc", s.state.messages.last().text)
        assertFalse(s.state.gap)

        event(s, "message.delta", """{"text":"def","turn_id":"t1","segment":0,"offset":3}""")
        assertEquals("abcdef", s.state.messages.last().text)
        assertFalse(s.state.gap)
        assertEquals(0, resync)
    }

    @Test
    fun autoResumeThrottledPerTurnForTenSeconds() {
        var now = 1_000L
        val s = ChatStore("s_4f1c8a2b", clockMs = { now })
        var resync = 0
        s.onResync = { resync++ }
        event(s, "message.start", """{"turn_id":"t1"}""")
        event(s, "message.delta", """{"text":"abc","turn_id":"t1","segment":0,"offset":0}""")
        event(s, "message.delta", """{"text":"lost","turn_id":"t1","segment":0,"offset":10}""")
        assertEquals(1, resync)

        s.applyResume(
            JSONObject(
                """{"session_id":"s_4f1c8a2b","running":true,"messages":[{"role":"assistant","content":"abc","row_id":2}]}""",
            ),
        )
        now += 1_000L
        event(s, "message.delta", """{"text":"still-lost","turn_id":"t1","segment":0,"offset":20}""")
        assertEquals(1, resync)

        now += 10_000L
        event(s, "message.delta", """{"text":"retry","turn_id":"t1","segment":0,"offset":30}""")
        assertEquals(2, resync)
    }

    @Test
    fun capabilitiesUpdateGatesClarifyBatchOnPromptSubmit() {
        val s = store()
        val first = s.submit("第一条")!!
        assertFalse(first.params.has("clarify_batch"))

        s.updateCapabilities(true, setOf("approval", "clarify", "device.exec"))
        assertTrue(s.clarifyBatchAllowed)
        assertEquals(setOf("approval", "clarify", "device.exec"), s.serverRequests)
        val second = s.submit("第二条")!!
        assertTrue(second.params.getBoolean("clarify_batch"))

        s.updateCapabilities(false, emptySet())
        val third = s.submit("第三条")!!
        assertFalse(third.params.has("clarify_batch"))
    }

    @Test
    fun reasoningToolsAndErrorEvent() {
        val s = store()
        event(s, "message.start", """{"turn_id":"t1"}""")
        event(s, "reasoning.delta", """{"text":"需要核对"}""")
        event(s, "thinking.delta", """{"text":"第三条"}""")
        event(s, "tool.start", """{"tool_id":"tl1","name":"terminal","args_text":"ls"}""")
        event(s, "tool.progress", """{"tool_id":"tl1","text":"running"}""")
        event(s, "tool.complete", """{"tool_id":"tl1","name":"terminal","summary":"ok","duration_s":0.4}""")
        event(s, "message.delta", """{"text":"答案","turn_id":"t1","segment":0,"offset":0}""")
        val msg = s.state.messages.last()
        assertEquals("需要核对第三条", msg.reasoning)
        assertEquals("done", msg.tools.single().status)
        assertEquals("ok", msg.tools.single().detail)
        assertEquals("答案", msg.text)

        event(s, "tool.start", """{"tool_id":"tl2","name":"read_file"}""")
        event(s, "message.complete", """{"text":"最终","status":"complete"}""")
        event(s, "message.start", """{"turn_id":"t2"}""")
        event(s, "tool.start", """{"tool_id":"tl3","name":"terminal"}""")
        event(s, "error", """{"message":"模型服务暂时不可用"}""")
        assertEquals("模型服务暂时不可用", s.state.error)
        assertFalse(s.state.running)
        assertFalse(s.state.messages.last().streaming)
        event(s, "unknown.event", """{"x":1}""")
    }

    @Test
    fun realGatewayApprovalRequestPayloadRepliesWithPromptIdAndGeneration() {
        // Exact shape captured from the real gateway (Hub 9119 -> gateway 9120, approvals.mode=smart):
        // event approval.request with prompt_id/execution_generation, kind=approval, no tool_name,
        // choices in gateway order, plus deadline/boundary/why fields.
        val s = store()
        val payload = """{"kind":"approval","prompt_id":"1e05856f9f554032a3705acc43213e4c","execution_generation":1,""" +
            """"command":"echo '<command>' && powershell -EncodedCommand VwByAGkAdABlAC0ATwB1AHQAcAB1AHQAIAAnAGEAcABwAHIAbwB2AGEAbAAtAGUAMgBlAC0AbwBrACcA",""" +
            """"description":"PowerShell encoded command execution","choices":["once","deny","session","always"],""" +
            """"runs_on":"local","boundary":{"host":"tool_host","availability":"verified"},""" +
            """"why":"smart review could not approve","timeout_s":60,"created_at":1798649101.05,"deadline_at":1798649161.05}"""
        event(s, "approval.request", payload)
        val card = s.state.pending.single()
        assertEquals("A", card.form)
        assertEquals("1e05856f9f554032a3705acc43213e4c", card.key)
        assertEquals("approval", card.kind)
        assertEquals(1, card.executionGeneration)
        assertEquals(listOf("once", "deny", "session", "always"), card.choices)
        assertEquals("PowerShell encoded command execution", card.description)
        assertTrue(card.command!!.startsWith("echo '<command>'"))
        val rpc = s.approvalReply(card.key, "once")!!.single() as Reply.Rpc
        assertEquals("approval.respond", rpc.method)
        assertEquals("s_4f1c8a2b", rpc.params.getString("session_id"))
        assertEquals("1e05856f9f554032a3705acc43213e4c", rpc.params.getString("prompt_id"))
        assertEquals(1, rpc.params.getInt("execution_generation"))
        assertEquals("once", rpc.params.getString("choice"))
        s.replySucceeded(card.key)
        assertTrue(s.state.pending.isEmpty())
    }

    @Test
    fun realGatewayDenyAndTimeoutSettlementClearCard() {
        val s = store()
        val payload = """{"kind":"approval","prompt_id":"p_real_deny","execution_generation":1,"command":"x","description":"d","choices":["once","deny","session","always"]}"""
        event(s, "approval.request", payload)
        val deny = s.approvalReply("p_real_deny", "deny")!!.single() as Reply.Rpc
        assertEquals("deny", deny.params.getString("choice"))
        s.replySucceeded("p_real_deny")
        assertTrue(s.state.pending.isEmpty())

        // Real timeout order observed: tool.complete(BLOCKED) arrives first, then approval.settled.
        event(s, "approval.request", payload.replace("p_real_deny", "p_real_timeout"))
        assertEquals(1, s.state.pending.size)
        event(s, "tool.complete", """{"tool_name":"terminal","tool_call_id":"call_1","output":"{\"output\":\"\",\"exit_code\":-1,\"error\":\"BLOCKED: timed out\"}"}""")
        event(s, "approval.settled", """{"prompt_id":"p_real_timeout","execution_generation":1}""")
        assertTrue(s.state.pending.isEmpty())
    }
}
