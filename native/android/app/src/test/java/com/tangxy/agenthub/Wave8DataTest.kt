package com.tangxy.agenthub

import com.tangxy.agenthub.data.ChatStore
import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.data.PendingCards
import com.tangxy.agenthub.data.Reply
import com.tangxy.agenthub.data.SessionCacheStore
import com.tangxy.agenthub.data.SessionItem
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave8DataTest {

    // ------------------------------------------------------------ session list offline cache

    @Test
    fun sessionCacheRoundTripKeepsMetadataOnly() {
        val store = MemoryStringStore()
        val cache = SessionCacheStore(store)
        assertNull(cache.load("h1", "default"))
        val items = listOf(
            SessionItem(
                id = "s1",
                title = "合同审查",
                lastActiveAt = 1_800_000_000_000L,
                messageCount = 12,
                running = true,
                pinned = true,
                preview = "这是绝对不该写入缓存的正文预览",
                cwd = "D:/secret",
                archived = true,
                profile = "work",
            ),
            SessionItem(id = "s2", title = "无预览", lastActiveAt = 1_700_000_000_000L),
        )
        assertTrue(cache.save("h1", "work", items))
        val raw = store.keys().first { it.startsWith(SessionCacheStore.KEY_PREFIX) }
        val json = store.get(raw)!!
        assertFalse(json.contains("正文预览"))
        assertFalse(json.contains("D:/secret"))
        val loaded = cache.load("h1", "work")!!
        assertEquals(2, loaded.size)
        val a = loaded[0]
        assertEquals("s1", a.id)
        assertEquals("合同审查", a.title)
        assertEquals(1_800_000_000_000L, a.lastActiveAt)
        assertEquals(12, a.messageCount)
        assertTrue(a.running)
        assertTrue(a.pinned)
        assertTrue(a.archived)
        assertEquals("work", a.profile)
        // Default profile falls back to the scoped profile.
        assertEquals("work", loaded[1].profile)
        assertNull(cache.load("h1", "other"))
    }

    @Test
    fun sessionCacheCapsAt200() {
        val cache = SessionCacheStore(MemoryStringStore())
        val items = (1..260).map {
            SessionItem(id = "s$it", title = "会话$it", lastActiveAt = it.toLong())
        }
        assertTrue(cache.save("h1", "default", items))
        val loaded = cache.load("h1", "default")!!
        assertEquals(200, loaded.size)
        assertEquals("s1", loaded.first().id)
        assertEquals("s200", loaded.last().id)
    }

    @Test
    fun sessionCacheCorruptAndClearHost() {
        val store = MemoryStringStore()
        val cache = SessionCacheStore(store)
        val item = SessionItem(id = "s1", title = "t", lastActiveAt = 1L)
        assertTrue(cache.save("h1", "default", listOf(item)))
        assertTrue(cache.save("h1", "work", listOf(item)))
        assertTrue(cache.save("h2", "default", listOf(item)))

        assertEquals(2, cache.clearHost("h1"))
        assertNull(cache.load("h1", "default"))
        assertNull(cache.load("h1", "work"))
        assertEquals(1, cache.load("h2", "default")!!.size)

        // Corrupt JSON is treated as no cache (caller shows the error state).
        val key = store.keys().first { it.startsWith(SessionCacheStore.KEY_PREFIX) && it.contains("h2") }
        store.put(key, "{not json")
        assertNull(cache.load("h2", "default"))
    }

    @Test
    fun sessionCacheWriteFailureReported() {
        val store = FailingStringStore()
        val cache = SessionCacheStore(store)
        store.failPuts = true
        assertFalse(cache.save("h1", "default", listOf(SessionItem("s1", "t", 1L))))
        assertNull(cache.load("h1", "default"))
    }

    // ------------------------------------------------------------ REST history fallback

    private fun chatStore(): ChatStore = ChatStore("s_4f1c8a2b")

    private fun event(s: ChatStore, type: String, payload: String = "{}") {
        s.applyEvent(type, JSONObject(payload), "s_4f1c8a2b")
    }

    @Test
    fun needsRestHistoryDecisions() {
        assertTrue(ChatStore.needsRestHistory(JSONObject("""{"messages_omitted":true,"message_count":0,"messages":[]}""")))
        assertTrue(ChatStore.needsRestHistory(JSONObject("""{"message_count":80,"messages":[{"role":"user","content":"a"}]}""")))
        assertTrue(ChatStore.needsRestHistory(JSONObject("""{"message_count":3,"messages":[]}""")))
        assertTrue(ChatStore.needsRestHistory(JSONObject("""{"messages":[]}""")))
        assertFalse(ChatStore.needsRestHistory(JSONObject("""{"message_count":2,"messages":[{"role":"user","content":"a"},{"role":"assistant","content":"b"}]}""")))
        assertFalse(ChatStore.needsRestHistory(JSONObject("""{"message_count":0,"messages":[]}""")))
        assertFalse(ChatStore.needsRestHistory(JSONObject("""{"messages":[{"role":"user","content":"a"}]}""")))
    }

    @Test
    fun resumeStoresCountAndKeepsLocalFailedBubble() {
        val s = chatStore()
        val snap = JSONObject(
            """{"session_id":"s_4f1c8a2b","message_count":2,"messages":[{"role":"user","content":"旧问题","row_id":10},{"role":"assistant","content":"旧回答","row_id":11}],"running":false}""",
        )
        s.applyResume(snap)
        assertEquals(2, s.state.messageCount)
        assertEquals(10L, s.state.messages[0].rowId)

        val sub = s.submit("失败的问题", submissionId = "kfail")!!
        s.submitFailed(sub.submissionId, "网络错误", kind = "unknown")
        assertEquals("unknown", s.state.messages.last().status)

        // A resync snapshot that does not contain the failed row must keep the local bubble.
        s.applyResume(
            JSONObject(
                """{"session_id":"s_4f1c8a2b","message_count":3,"messages":[{"role":"user","content":"旧问题","row_id":10},{"role":"assistant","content":"旧回答","row_id":11},{"role":"assistant","content":"新回答","row_id":12}],"running":false}""",
            ),
        )
        assertEquals(4, s.state.messages.size)
        val kept = s.state.messages.last()
        assertEquals("kfail", kept.submissionId)
        assertEquals("unknown", kept.status)
    }

    @Test
    fun restHistoryMergesDedupesSortsAndKeepsStreaming() {
        val s = chatStore()
        s.applyResume(
            JSONObject(
                """{"session_id":"s_4f1c8a2b","message_count":5,"messages":[{"role":"user","content":"q4","row_id":4},{"role":"assistant","content":"a5","row_id":5}],"running":true}""",
            ),
        )
        assertTrue(ChatStore.needsRestHistory(JSONObject("""{"message_count":5,"messages":[{"role":"user","content":"q4"}]}""")))
        // streaming assistant delta in progress
        event(s, "message.start", """{"turn_id":"t9"}""")
        event(s, "message.delta", """{"text":"正在流式","turn_id":"t9","segment":0,"offset":0}""")
        val sub = s.submit("发送失败的一条", submissionId = "klocal")!!
        s.submitFailed(sub.submissionId, "失败")

        val page = JSONObject(
            """{"messages":[
                {"id":1,"role":"user","content":"q1","timestamp":1800000001.0},
                {"id":2,"role":"assistant","content":[{"type":"text","text":"a2"}],"timestamp":1800000002.0,"reasoning":"想一下"},
                {"id":3,"role":"tool","content":"ignored","timestamp":1800000002.5},
                {"id":4,"role":"user","content":"q4-rest","timestamp":1800000004.0,"submission_id":"k4"},
                {"id":5,"role":"assistant","content":"a5","timestamp":1800000005.0}
            ],"pagination":{"limit":100,"offset":0,"order":"latest","returned":5,"has_more":true,"next_cursor":"cur_1"}}""",
        )
        s.applyRestHistory(page)
        val st = s.state
        assertEquals(listOf(1L, 2L, 4L, 5L), st.messages.filter { it.rowId != null && it.status !in setOf("failed", "sending", "unknown", "queued") }.map { it.rowId })
        assertEquals("q4-rest", st.messages.first { it.rowId == 4L }.text)
        assertEquals("a2", st.messages.first { it.rowId == 2L }.text)
        assertEquals("想一下", st.messages.first { it.rowId == 2L }.reasoning)
        assertEquals("k4", st.messages.first { it.rowId == 4L }.submissionId)
        // Local failed bubble and the streaming assistant stay at the end.
        assertTrue(st.messages.any { it.submissionId == "klocal" && it.status == "failed" })
        val streaming = st.messages.single { it.streaming }
        assertEquals("正在流式", streaming.text)
        assertTrue(st.historyLoadedFromRest)
        assertTrue(st.historyHasMore)
        assertEquals("cur_1", st.historyCursor)
        assertTrue(st.loaded)
        // The active stream cursor is untouched: the next delta appends instead of gap-resyncing.
        event(s, "message.delta", """{"text":"！","turn_id":"t9","segment":0,"offset":4}""")
        assertEquals("正在流式！", s.state.messages.single { it.streaming }.text)
        assertFalse(s.state.gap)
    }

    @Test
    fun restHistoryPrependOlderPageDedupes() {
        val s = chatStore()
        s.applyResume(
            JSONObject(
                """{"session_id":"s_4f1c8a2b","message_count":4,"messages":[{"role":"user","content":"q3","row_id":3},{"role":"assistant","content":"a4","row_id":4}],"running":false}""",
            ),
        )
        s.applyRestHistory(
            JSONObject(
                """{"messages":[{"id":1,"role":"user","content":"q1"},{"id":2,"role":"assistant","content":"a2"}],"pagination":{"has_more":true,"next_cursor":"cur_old"}}""",
            ),
            prepend = true,
        )
        assertEquals(listOf(1L, 2L, 3L, 4L), s.state.messages.map { it.rowId })
        assertEquals("cur_old", s.state.historyCursor)

        // Overlapping older page must not duplicate existing rows.
        s.applyRestHistory(
            JSONObject(
                """{"messages":[{"id":1,"role":"user","content":"q1-dup"},{"id":2,"role":"assistant","content":"a2"},{"id":3,"role":"user","content":"q3"}],"pagination":{"has_more":false,"next_cursor":null}}""",
            ),
            prepend = true,
        )
        assertEquals(listOf(1L, 2L, 3L, 4L), s.state.messages.map { it.rowId })
        assertEquals("q1", s.state.messages.first().text)
        assertFalse(s.state.historyHasMore)
        assertNull(s.state.historyCursor)
    }

    @Test
    fun restHistoryItemsAliasAndFailureKeepsUsable() {
        val s = chatStore()
        s.applyResume(JSONObject("""{"session_id":"s_4f1c8a2b","message_count":1,"messages":[],"running":false}"""))
        assertTrue(s.state.loaded)
        s.historyStarted()
        assertTrue(s.state.historyLoading)
        s.historyFailed("网络超时")
        assertFalse(s.state.historyLoading)
        assertEquals("网络超时", s.state.historyError)
        assertTrue(s.state.loaded)

        s.applyRestHistory(JSONObject("""{"items":[{"role":"user","text":"hi","created_at":1800000001}]}"""))
        assertEquals(1, s.state.messages.size)
        assertEquals("hi", s.state.messages[0].text)
        assertFalse(s.state.historyHasMore)
        assertNull(s.state.historyError)
    }

    // ------------------------------------------------------------ failed retry / queued

    @Test
    fun submitReceiptStatusesAndRetryReusesBubble() {
        val s = chatStore()
        val sub = s.submit("排队消息", submissionId = "kq")!!
        s.applySubmitResult("kq", JSONObject("""{"status":"queued","user_row_id":91}"""))
        assertEquals("queued", s.state.messages.single().status)
        assertEquals(91L, s.state.messages.single().rowId)

        val s2 = chatStore()
        val sub2 = s2.submit("会被拒", submissionId = "kf")!!
        s2.submitFailed(sub2.submissionId, "权限不足")
        assertEquals("failed", s2.state.messages.single().status)
        assertEquals("kf", s2.state.messages.single().submissionId)

        val sub3 = s2.submit("会被拒", submissionId = "kf")!!
        assertEquals("kf", sub3.submissionId)
        assertEquals(1, s2.state.messages.size)
        assertEquals("sending", s2.state.messages.single().status)
        assertNull(s2.state.messages.single().error)
        assertNull(s2.state.error)

        // After resume restored the same submission_id row (already delivered server-side),
        // retrying reuses that row rather than appending a duplicate bubble.
        val s3 = chatStore()
        s3.applyResume(
            JSONObject(
                """{"session_id":"s_4f1c8a2b","message_count":1,"running":false,"messages":[{"role":"user","content":"已送达","row_id":7,"submission_id":"kdup"}]}""",
            ),
        )
        val retry = s3.submit("已送达", submissionId = "kdup")!!
        assertEquals("kdup", retry.submissionId)
        assertEquals(1, s3.state.messages.size)
        assertEquals(7L, s3.state.messages.single().rowId)
        assertEquals("sending", s3.state.messages.single().status)
    }

    @Test
    fun submitFailedUnknownDistinctFromRejected() {
        val s = chatStore()
        val sub = s.submit("回执不明", submissionId = "ku")!!
        s.submitFailed(sub.submissionId, "连接断开", kind = "unknown")
        assertEquals("unknown", s.state.messages.single().status)
        assertFalse(s.state.busy)
        val again = s.submit("回执不明", submissionId = "ku")!!
        assertEquals("ku", again.submissionId)
        assertEquals(1, s.state.messages.size)
        assertEquals("sending", s.state.messages.single().status)
    }

    // ------------------------------------------------------------ clarify multi-select / optional

    @Test
    fun clarifyParsesRequiredAndMultiSelect() {
        val card = PendingCards.parse(
            "clarify",
            JSONObject(
                """{"request_id":"req1","questions":[
                    {"qid":"q0","question":"选哪些","choices":["a","b"],"multi_select":true,"required":true},
                    {"qid":"q1","question":"备注","required":false},
                    {"qid":"q2","question":"补充","optional":true},
                    {"qid":"q3","question":"任意","allow_skip":"true"}
                ]}""",
            ),
        )!!
        assertEquals(4, card.questions.size)
        assertTrue(card.questions[0].required)
        assertTrue(card.questions[0].multiSelect)
        assertFalse(card.questions[1].required)
        assertFalse(card.questions[2].required)
        assertFalse(card.questions[3].required)

        // Real gateway omits `required`: default skippable like the Web client.
        val single = PendingCards.parse(
            "clarify",
            JSONObject("""{"prompt_id":"p1","question":"付款日期？","choices":["1","2"],"multi_select":true}"""),
        )!!
        assertTrue(single.questions.single().multiSelect)
        assertFalse(single.questions.single().required)
    }

    @Test
    fun clarifyValidatesRequiredAndAllowsOptionalSkip() {
        val s = chatStore()
        s.applyServerRequest(
            "req_9a02",
            "clarify",
            JSONObject(
                """{"session_id":"s_4f1c8a2b","questions":[
                    {"qid":"q0","question":"付款日期？","choices":["2026-01-15","2026-02-01"],"required":true},
                    {"qid":"q1","question":"备注？","required":false}
                ]}""",
            ),
        )
        val card = s.state.pending.single()
        // Missing required answer: rejected without locking the card.
        assertNull(s.clarifyReplySelections(card.key, mapOf("q0" to emptyList(), "q1" to emptyList())))
        assertFalse(s.state.pending.single().sending)

        // Required answered, optional left blank: allowed (blank optional sent as null).
        val res = s.clarifyReplySelections(
            card.key,
            mapOf("q0" to listOf("2026-01-15"), "q1" to emptyList()),
        )!!.single() as Reply.ServerResult
        assertEquals("submitted", res.result.getString("outcome"))
        val answers = res.result.getJSONObject("answers")
        assertEquals("2026-01-15", answers.getString("q0"))
        assertTrue(answers.isNull("q1"))
        assertTrue(s.state.pending.single().sending)
    }

    @Test
    fun clarifyMultiSelectSubmitsArrayOrJoinedString() {
        // Frame form: multi-select question -> JSON array in answers.
        val s = chatStore()
        s.applyServerRequest(
            "req_multi",
            "clarify",
            JSONObject(
                """{"session_id":"s_4f1c8a2b","questions":[
                    {"qid":"q0","question":"选哪些？","choices":["a","b","c"],"multi_select":true,"required":true}
                ]}""",
            ),
        )
        val card = s.state.pending.single()
        val res = s.clarifyReplySelections(card.key, mapOf("q0" to listOf("a", "c")))!!.single() as Reply.ServerResult
        val arr: JSONArray = res.result.getJSONObject("answers").getJSONArray("q0")
        assertEquals(2, arr.length())
        assertEquals("a", arr.getString(0))
        assertEquals("c", arr.getString(1))

        // Authoritative event form A: clarify.respond takes a single string, multi values joined.
        val s2 = chatStore()
        event(
            s2,
            "clarify.request",
            """{"prompt_id":"p_multi","execution_generation":7,"kind":"clarify","question":"选哪些？","choices":["a","b"],"multi_select":true,"required":true}""",
        )
        val c2 = s2.state.pending.single()
        val rpc = s2.clarifyReplySelections(c2.key, mapOf("" to listOf("a", "b")))!!.single() as Reply.Rpc
        assertEquals("clarify.respond", rpc.method)
        assertEquals("a, b", rpc.params.getString("answer"))
        assertEquals("p_multi", rpc.params.getString("prompt_id"))
        assertEquals(7, rpc.params.getInt("execution_generation"))

        // Authoritative form A multi-question: one clarify.respond per question id.
        val s3 = chatStore()
        s3.applyResume(
            JSONObject(
                """{"session_id":"s_4f1c8a2b","running":false,"prompts":[{"kind":"clarify","prompt_id":"p_two","execution_generation":3,"questions":[
                    {"qid":"q0","question":"选哪些？","choices":["a","b"],"multi_select":true,"required":true},
                    {"qid":"q1","question":"备注？","optional":true}
                ]}]}""",
            ),
        )
        val c3 = s3.state.pending.single()
        assertNull(s3.clarifyReplySelections(c3.key, mapOf("q0" to emptyList())))
        val replies = s3.clarifyReplySelections(c3.key, mapOf("q0" to listOf("a", "b"), "q1" to emptyList()))!!
        assertEquals(2, replies.size)
        val first = replies[0] as Reply.Rpc
        val second = replies[1] as Reply.Rpc
        assertEquals("q0", first.params.getString("qid"))
        assertEquals("a, b", first.params.getString("answer"))
        assertEquals("q1", second.params.getString("qid"))
        assertEquals("", second.params.getString("answer"))

        // Legacy clarifyReply(Map<String,String>) still validates required questions.
        val s4 = chatStore()
        event(s4, "clarify.request", """{"prompt_id":"p_old","kind":"clarify","question":"日期？","choices":["1"],"required":true}""")
        val c4 = s4.state.pending.single()
        assertNull(s4.clarifyReply(c4.key, mapOf("" to "")))
        val ok = s4.clarifyReply(c4.key, mapOf("" to "1"))!!.single() as Reply.Rpc
        assertEquals("1", ok.params.getString("answer"))
    }

    // ------------------------------------------------------------ sessions list parsing

    @Test
    fun parseSessionsReadsArchivedAndProfile() {
        val items = HubApi.parseSessions(
            """{"sessions":[{"id":"s1","title":"T","archived":true,"profile":"work","message_count":3,"running":true,"pinned":true,"last_active_at":1800000000}]}""",
        )
        val one = items.single()
        assertTrue(one.archived)
        assertEquals("work", one.profile)
        assertEquals(1_800_000_000_000L, one.lastActiveAt)
        assertEquals(3, one.messageCount)
        assertTrue(one.running)
        assertTrue(one.pinned)
    }
}
