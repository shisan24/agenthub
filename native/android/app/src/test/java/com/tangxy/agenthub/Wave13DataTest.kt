package com.tangxy.agenthub

import com.tangxy.agenthub.data.ClarifyQuestion
import com.tangxy.agenthub.data.InboxNotifiedStore
import com.tangxy.agenthub.data.InboxPollThrottle
import com.tangxy.agenthub.data.InboxUiState
import com.tangxy.agenthub.data.PendingCard
import com.tangxy.agenthub.data.PendingCenter
import com.tangxy.agenthub.data.PendingInbox
import com.tangxy.agenthub.data.PendingInboxCenter
import com.tangxy.agenthub.data.PendingInboxItem
import com.tangxy.agenthub.data.PendingInboxStore
import com.tangxy.agenthub.data.PendingTask
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave13DataTest {

    private fun activeJson(vararg rows: String): JSONObject =
        JSONObject("""{"sessions":[${rows.joinToString(",")}]}""")

    // ------------------------------------------------------------ active_list parsing / filtering

    @Test
    fun parseActiveList_nullOnMissingOrInvalidSessions() {
        assertNull(PendingInbox.parseActiveList(null))
        assertNull(PendingInbox.parseActiveList(JSONObject()))
        assertNull(PendingInbox.parseActiveList(JSONObject("""{"sessions":null}""")))
        assertNull(PendingInbox.parseActiveList(JSONObject("""{"sessions":"bad"}""")))
    }

    @Test
    fun parseActiveList_readsIdSessionKeyTitleAndStatus() {
        val res = activeJson(
            """{"id":"s1","session_key":"s1","title":"  Alpha  ","status":"waiting","current":false}""",
            """{"session_key":"s2","title":"Beta","status":"idle"}""",
            """{"id":"","session_key":"s3","title":"Gamma"}""",
            """{"id":"s4"}""",
            "null",
        )
        val list = PendingInbox.parseActiveList(res)!!
        assertEquals(listOf("s1", "s2", "s3", "s4"), list.map { it.sid })
        assertEquals("Alpha", list[0].title)
        assertEquals("waiting", list[0].status)
        assertEquals("Beta", list[1].title)
        assertEquals("idle", list[1].status)
        assertEquals("", list[2].status)
        assertEquals("", list[3].title)
    }

    @Test
    fun pollableSessions_keepsOnlyBlankOrWaitingAndDedupes() {
        val input = listOf(
            PendingInbox.parseActiveList(activeJson(
                """{"id":"wait","title":"W","status":"waiting"}""",
                """{"id":"blank","title":"B"}""",
                """{"id":"idle","title":"I","status":"idle"}""",
                """{"id":"run","title":"R","status":"running"}""",
                """{"id":"wait","title":"W2","status":"waiting"}""",
                """{"id":"","title":"none"}""",
            ))!!
        ).flatten()
        val out = PendingInbox.pollableSessions(input)
        assertEquals(listOf("wait", "blank"), out.map { it.sid })
        assertEquals("W", out[0].title)
        assertTrue(PendingInbox.titlesOf(input).containsKey("idle"))
        assertFalse(PendingInbox.titlesOf(input).containsKey(""))
        assertEquals("waiting", out[0].status)
        assertEquals("", out[1].status)
    }

    @Test
    fun titlesOf_skipsBlankTitlesAndKeepsFirst() {
        val list = listOf(
            com.tangxy.agenthub.data.InboxActiveSession("a", "First", "waiting"),
            com.tangxy.agenthub.data.InboxActiveSession("a", "Second", "waiting"),
            com.tangxy.agenthub.data.InboxActiveSession("b", "  ", "waiting"),
            com.tangxy.agenthub.data.InboxActiveSession("c", "Gamma", "idle"),
        )
        val m = PendingInbox.titlesOf(list)
        assertEquals(mapOf("a" to "First", "c" to "Gamma"), m)
    }

    // ------------------------------------------------------------ open_requests parsing

    @Test
    fun parseOpenRequests_nullWhenAbsentOrNotArray() {
        assertNull(PendingInbox.parseOpenRequests(null))
        assertNull(PendingInbox.parseOpenRequests(JSONObject("""{"events":[]}""")))
        assertNull(PendingInbox.parseOpenRequests(JSONObject("""{"open_requests":null}""")))
        assertNull(PendingInbox.parseOpenRequests(JSONObject("""{"open_requests":{"id":"x"}}""")))
    }

    @Test
    fun parseOpenRequests_emptyArrayIsValidAndFiltersEntriesWithoutId() {
        assertEquals(0, PendingInbox.parseOpenRequests(JSONObject("""{"open_requests":[]}"""))!!.size)
        val res = JSONObject(
            """{"open_requests":[{"id":"r1","method":"approval"},{"method":"clarify"},"bad",{"id":null},{"id":7,"method":"clarify"}]}"""
        )
        val reqs = PendingInbox.parseOpenRequests(res)!!
        assertEquals(listOf("r1", "7"), reqs.map { it.get("id").toString() })
    }

    // ------------------------------------------------------------ summary generation

    @Test
    fun methodOf_classifiesApprovalClarifyAndOther() {
        assertEquals("approval", PendingInbox.methodOf("approval"))
        assertEquals("approval", PendingInbox.methodOf("approval.pending"))
        assertEquals("approval", PendingInbox.methodOf("Approval.Request"))
        assertEquals("clarify", PendingInbox.methodOf("clarify"))
        assertEquals("clarify", PendingInbox.methodOf("clarify.request"))
        assertEquals("other", PendingInbox.methodOf("tool.call"))
        assertEquals("other", PendingInbox.methodOf(""))
    }

    @Test
    fun summarizeApproval_descriptionAndCommandAndDefault() {
        val both = PendingInbox.summarize(
            "approval",
            JSONObject("""{"description":"Run tests","command":"pytest -q"}"""),
        )
        assertEquals("approval", both.method)
        assertEquals("Run tests · \$ pytest -q", both.summary)

        val reason = PendingInbox.summarize(
            "approval.request",
            JSONObject("""{"reason":"Write outside workspace","cmd":"rm -rf x"}"""),
        )
        assertEquals("approval", reason.method)
        assertEquals("Write outside workspace · \$ rm -rf x", reason.summary)

        val tool = PendingInbox.summarize("approval", JSONObject("""{"tool_name":"shell_exec"}"""))
        assertEquals("工具：shell_exec", tool.summary)

        val none = PendingInbox.summarize("approval", JSONObject())
        assertEquals("请求批准一个操作", none.summary)
    }

    @Test
    fun summarizeApproval_clipsDescriptionAndCommand() {
        val longDesc = "d".repeat(200)
        val longCmd = "c".repeat(200)
        val s = PendingInbox.summarize(
            "approval",
            JSONObject().put("description", longDesc).put("command", longCmd),
        ).summary
        // desc 120 + " · " + "$ " + cmd 120
        assertEquals(120 + 3 + 2 + 120, s.length)
        assertTrue(s.startsWith("dddd"))
        assertTrue(s.contains(" · \$ ccc"))
    }

    @Test
    fun summarizeClarify_usesUpToTwoQuestionsAndMoreSuffix() {
        val p = JSONObject("""{"questions":[{"question":"Q1"},{"question":"Q2"},{"text":"Q3"}]}""")
        val s = PendingInbox.summarize("clarify.request", p)
        assertEquals("clarify", s.method)
        assertEquals("Q1 / Q2 等 3 个问题", s.summary)

        val two = JSONObject("""{"questions":[{"question":"Only one"},"Second  string"]}""")
        assertEquals("Only one / Second string", PendingInbox.summarize("clarify", two).summary)
    }

    @Test
    fun summarizeClarify_singleQuestionFallbackAndDefault() {
        assertEquals(
            "Continue?",
            PendingInbox.summarize("clarify", JSONObject("""{"question":"Continue?"}""")).summary,
        )
        assertEquals(
            "Describe it",
            PendingInbox.summarize("clarify", JSONObject("""{"prompt":"Describe it"}""")).summary,
        )
        assertEquals(
            "需要你回答一个问题",
            PendingInbox.summarize("clarify", JSONObject()).summary,
        )
    }

    @Test
    fun summarizeOther_usesFirstTextAndFallsBackToMethod() {
        assertEquals(
            "Some prompt",
            PendingInbox.summarize("tool.call", JSONObject("""{"prompt":"Some prompt"}""")).summary,
        )
        assertEquals("other", PendingInbox.summarize("tool.call", JSONObject()).method)
        assertEquals("tool.call · 需要你处理", PendingInbox.summarize("tool.call", JSONObject()).summary)
        assertEquals("请求 · 需要你处理", PendingInbox.summarize("", JSONObject()).summary)
    }

    @Test
    fun clip_collapsesWhitespaceAndTruncates() {
        assertEquals("a b c", PendingInbox.clip("  a\n\t b   c ", 100))
        assertEquals(5, PendingInbox.clip("abcdefgh", 5).length)
    }

    // ------------------------------------------------------------ open request → item

    @Test
    fun itemFromOpenRequest_parsesFieldsAndKeepsBoundedPayload() {
        val raw = JSONObject(
            """{"id":"srq-abc","method":"approval","session_id":"s9","title":"ignored","created_at":1700000001.5,""" +
                """"params":{"description":"Deploy","command":"kubectl apply","session_id":"s9","created_at":1700000000,"big":"x"}}"""
        )
        val item = PendingInbox.itemFromOpenRequest("s9", "  Release  ", raw)!!
        assertEquals("srq-abc", item.id)
        assertEquals("s9", item.sessionId)
        assertEquals("Release", item.sessionTitle)
        assertEquals("approval", item.method)
        assertEquals("approval", item.kind)
        assertEquals("Deploy · \$ kubectl apply", item.summary)
        assertEquals(1700000001L, item.createdAt)
        assertTrue(item.paramsJson.contains("kubectl apply"))
        assertTrue(item.paramsJson.length <= 4096)
    }

    @Test
    fun itemFromOpenRequest_usesParamsSessionAndCreatedAtAndClarifyKind() {
        val raw = JSONObject(
            """{"id":"srq-1","method":"clarify.request","params":{"session_id":"real","created_at":1700000123,"questions":[{"question":"Pick one"}]}}"""
        )
        val item = PendingInbox.itemFromOpenRequest("fallback", "", raw)!!
        assertEquals("real", item.sessionId)
        assertEquals("clarify", item.method)
        assertEquals("clarify.request", item.kind)
        assertEquals("Pick one", item.summary)
        assertEquals(1700000123L, item.createdAt)
    }

    @Test
    fun itemFromOpenRequest_rejectsMissingOrBlankId() {
        assertNull(PendingInbox.itemFromOpenRequest("s", "t", JSONObject("""{"method":"approval"}""")))
        assertNull(PendingInbox.itemFromOpenRequest("s", "t", JSONObject("""{"id":null}""")))
        assertNull(PendingInbox.itemFromOpenRequest("s", "t", JSONObject("""{"id":"  "}""")))
    }

    @Test
    fun compactRaw_boundsStringsArraysKeysAndFallsBackToMinimal() {
        val raw = JSONObject()
            .put("id", "r1")
            .put("method", "approval")
            .put("session_id", "s1")
            .put("params", JSONObject().put("description", "x".repeat(1000)).put("command", "ls"))
        val text = PendingInbox.compactRaw(raw)
        val parsed = JSONObject(text)
        assertEquals(300, parsed.getJSONObject("params").getString("description").length)
        assertEquals("ls", parsed.getJSONObject("params").getString("command"))

        val arr = JSONArray()
        for (i in 0 until 50) arr.put(i)
        val many = JSONObject().put("id", "r2").put("method", "clarify").put("session_id", "s2").put("list", arr)
        assertEquals(20, JSONObject(PendingInbox.compactRaw(many)).getJSONArray("list").length())

        // Huge payload (many keys) falls back to a compact valid JSON object with core keys.
        val huge = JSONObject().put("id", "r3").put("method", "approval").put("session_id", "s3")
        val inner = JSONObject()
        for (i in 0 until 60) inner.put("k$i", "v".repeat(300))
        huge.put("params", inner)
        huge.put("other", "y".repeat(3000))
        val fallback = PendingInbox.compactRaw(huge)
        assertTrue(fallback.length <= 4096)
        val fo = JSONObject(fallback)
        assertEquals("r3", fo.getString("id"))
    }

    // ------------------------------------------------------------ local card → item

    private fun approvalCard(
        key: String = "srq-1",
        requestId: String? = "srq-1",
        promptId: String? = null,
        description: String? = "Apply patch",
        command: String? = "git apply",
        sessionId: String = "s1",
    ) = PendingCard(
        key = key,
        kind = "approval",
        form = "FRAME",
        sessionId = sessionId,
        promptId = promptId,
        requestId = requestId,
        command = command,
        description = description,
        toolName = "shell",
    )

    @Test
    fun itemFromCard_approvalUsesRequestIdAndSummary() {
        val item = PendingInbox.itemFromCard("s1", "Chat", approvalCard())!!
        assertEquals("srq-1", item.id)
        assertEquals("s1", item.sessionId)
        assertEquals("approval", item.method)
        assertEquals("Apply patch · \$ git apply", item.summary)
        assertTrue(item.paramsJson.contains("Apply patch"))
    }

    @Test
    fun itemFromCard_idPrecedenceAndClarifyQuestions() {
        val c = PendingCard(
            key = "prompt-1",
            kind = "clarify",
            form = "A",
            sessionId = "s2",
            promptId = "prompt-1",
            questions = listOf(
                ClarifyQuestion(qid = "q1", question = "Which env?"),
                ClarifyQuestion(qid = "q2", question = "Which region?"),
            ),
        )
        val item = PendingInbox.itemFromCard("s2", "Clarify chat", c)!!
        assertEquals("prompt-1", item.id)
        assertEquals("clarify", item.method)
        assertEquals("Which env? / Which region?", item.summary)

        val withFrame = c.copy(requestId = "frame-9")
        assertEquals("frame-9", PendingInbox.itemFromCard("s2", "", withFrame)!!.id)

        val noDesc = approvalCard(description = null, command = null)
        val empty = PendingInbox.itemFromCard("s1", "", noDesc)
        assertNotNull(empty)
        assertEquals("工具：shell", empty!!.summary)
    }

    // ------------------------------------------------------------ merge / dedupe / settled removal

    private fun item(
        id: String,
        sid: String = "s1",
        title: String = "",
        method: String = "approval",
        summary: String = "sum-$id",
        created: Long = 0L,
    ) = PendingInboxItem(id = id, sessionId = sid, sessionTitle = title, method = method, kind = method, summary = summary, createdAt = created)

    @Test
    fun merge_dedupesByIdKeepingPolledItemFirst() {
        val polled = listOf(item("same", title = "Server", summary = "from-server", created = 100))
        val local = listOf(item("same", title = "Local", summary = "from-local"), item("local-2", sid = "s2"))
        val merged = PendingInbox.merge(polled, local, fetchedSessionIds = setOf("s1"), titles = mapOf("s2" to "Title2"))
        assertEquals(setOf("same", "local-2"), merged.map { it.id }.toSet())
        val same = merged.first { it.id == "same" }
        assertEquals("from-server", same.summary)
        assertEquals("Server", same.sessionTitle)
        val other = merged.first { it.id == "local-2" }
        assertEquals("Title2", other.sessionTitle)
    }

    @Test
    fun merge_removesLocalSrqForFetchedSessionOnly() {
        val local = listOf(
            item("srq-gone", sid = "s1"),
            item("srq-failed-session", sid = "s2"),
            item("prompt-keep", sid = "s1"),
            item("SRQ-upper", sid = "s1"),
        )
        val merged = PendingInbox.merge(
            polled = emptyList(),
            local = local,
            fetchedSessionIds = setOf("s1"),
        )
        assertEquals(setOf("srq-failed-session", "prompt-keep"), merged.map { it.id }.toSet())
    }

    @Test
    fun merge_keepsOldWhenNoSessionsFetchedAndSortsCreatedDesc() {
        val local = listOf(
            item("a", created = 5),
            item("b", created = 20),
            item("c", created = 10),
        )
        val merged = PendingInbox.merge(emptyList(), local, fetchedSessionIds = emptySet())
        assertEquals(listOf("b", "c", "a"), merged.map { it.id })
    }

    // ------------------------------------------------------------ todoEntries (UI + badge)

    @Test
    fun todoEntries_mergesInboxAndCurrentSessionCardsDeduped() {
        val inbox = listOf(
            item("srq-1", sid = "s-other", title = "Other chat", method = "approval", summary = "deploy", created = 30),
            item("prompt-9", sid = "s-current", title = "Current", method = "clarify", summary = "answer", created = 10),
        )
        val local = listOf(
            PendingTask("h1", "default", "s-current", "Current chat", approvalCard(key = "prompt-9", requestId = "prompt-9")),
            PendingTask("h1", "default", "s-bg", "Background", approvalCard(key = "srq-2", requestId = "srq-2")),
        )
        val entries = PendingInbox.todoEntries(inbox, "h1", "default", local)
        assertEquals(3, entries.size)
        assertEquals(setOf("srq-1", "prompt-9", "srq-2"), entries.map { it.id }.toSet())
        // Inbox item wins over the local card with the same id.
        val current = entries.first { it.id == "prompt-9" }
        assertTrue(current.fromInbox)
        assertEquals("answer", current.summary)
        // Scope of inbox entries comes from the inbox host/profile; local rows keep theirs.
        assertEquals("h1", entries.first { it.id == "srq-1" }.hostId)
        assertEquals("default", entries.first { it.id == "srq-2" }.profile)
        assertEquals("s-bg", entries.first { it.id == "srq-2" }.sessionId)
    }

    @Test
    fun badgeCount_equalsMergedEntriesAndDedupesCurrentSessionCard() {
        val inbox = listOf(item("cur", sid = "s-cur", created = 5))
        val local = listOf(
            PendingTask("h", "p", "s-cur", "Cur", approvalCard(key = "cur", requestId = "cur")),
            PendingTask("h", "p", "s-other", "Other", approvalCard(key = "local-only", requestId = "local-only")),
        )
        val entries = PendingInbox.todoEntries(inbox, "h", "p", local)
        assertEquals(2, entries.size)
    }

    // ------------------------------------------------------------ persistence

    private fun sampleItem(i: Int) = PendingInboxItem(
        id = "srq-$i",
        sessionId = "s" + (i % 3),
        sessionTitle = "Title $i",
        method = if (i % 2 == 0) "approval" else "clarify",
        kind = if (i % 2 == 0) "approval" else "clarify.request",
        summary = "Summary $i",
        createdAt = 1000L + i,
        paramsJson = JSONObject().put("id", "srq-$i").put("method", "approval").toString(),
    )

    @Test
    fun store_roundTripIncludesTimestampAndFields() {
        val store = PendingInboxStore(MemoryStringStore())
        val items = listOf(sampleItem(1), sampleItem(2))
        assertTrue(store.save("h1", "default", items, savedAt = 123456789L))
        val snap = store.load("h1", "default")!!
        assertEquals(123456789L, snap.savedAt)
        assertEquals(items.map { it.id }, snap.items.map { it.id })
        assertEquals(items[0].summary, snap.items[0].summary)
        assertEquals(items[0].method, snap.items[0].method)
        assertEquals(items[0].kind, snap.items[0].kind)
        assertEquals(items[0].createdAt, snap.items[0].createdAt)
        assertEquals(items[0].paramsJson, snap.items[0].paramsJson)
    }

    @Test
    fun store_perHostProfileIsolationAndClear() {
        val backing = MemoryStringStore()
        val store = PendingInboxStore(backing)
        store.save("h1", "default", listOf(sampleItem(1)))
        store.save("h1", "work", listOf(sampleItem(2)))
        store.save("h2", "default", listOf(sampleItem(3)))
        assertEquals(listOf("srq-1"), store.load("h1", "default")!!.items.map { it.id })
        assertEquals(listOf("srq-2"), store.load("h1", "work")!!.items.map { it.id })
        assertTrue(store.clear("h1", "work"))
        assertNull(store.load("h1", "work"))
        assertEquals(1, store.clearHost("h1"))
        assertNull(store.load("h1", "default"))
        assertEquals(listOf("srq-3"), store.load("h2", "default")!!.items.map { it.id })
        assertFalse(backing.keys().contains("hermes.pending_inbox.v1|h1|work"))
    }

    @Test
    fun store_capsAt100ItemsAndTruncatesLongFields() {
        val store = PendingInboxStore(MemoryStringStore())
        val many = (1..150).map { sampleItem(it) }
        assertTrue(store.save("h", "p", many))
        val snap = store.load("h", "p")!!
        assertEquals(100, snap.items.size)
        assertEquals("srq-1", snap.items.first().id)

        val long = PendingInboxItem(
            id = "big",
            sessionId = "s",
            sessionTitle = "t".repeat(200),
            method = "approval",
            kind = "approval",
            summary = "s".repeat(500),
            createdAt = 1L,
            paramsJson = "p".repeat(10000),
        )
        store.save("h", "p2", listOf(long))
        val got = store.load("h", "p2")!!.items.single()
        assertEquals(80, got.sessionTitle.length)
        assertEquals(160, got.summary.length)
        assertEquals(4096, got.paramsJson.length)
    }

    @Test
    fun store_malformedCacheReturnsNullAndWriteFailureDoesNotThrow() {
        val backing = MemoryStringStore()
        backing.put("hermes.pending_inbox.v1|h|default", "{not json")
        assertNull(PendingInboxStore(backing).load("h", "default"))

        val failing = FailingStringStore()
        failing.failPuts = true
        val store = PendingInboxStore(failing)
        assertFalse(store.save("h", "default", listOf(sampleItem(1))))
        assertNull(failing.raw("hermes.pending_inbox.v1|h|default"))
        assertFalse(store.load("h", "default") != null)
        store.save("h", "default", listOf(sampleItem(2))) // still no throw
    }

    @Test
    fun notifiedStore_persistsDedupesAndCaps() {
        val backing = MemoryStringStore()
        val store = InboxNotifiedStore(backing)
        assertTrue(store.load("h", "p").isEmpty())
        assertTrue(store.add("h", "p", listOf("s1|a", "s1|b")))
        assertTrue(store.add("h", "p", listOf("s1|b", "s2|c")))
        assertEquals(setOf("s1|a", "s1|b", "s2|c"), store.load("h", "p"))
        store.add("h", "p", (1..600).map { "x|$it" })
        val all = store.load("h", "p")
        assertEquals(500, all.size)
        assertTrue(all.contains("x|600"))
        assertFalse(all.contains("s1|a"))

        store.add("h2", "p", listOf("k"))
        assertEquals(1, store.clearHost("h"))
        assertTrue(store.load("h", "p").isEmpty())
        assertEquals(setOf("k"), store.load("h2", "p"))
    }

    @Test
    fun notifiedStore_writeFailureDoesNotThrow() {
        val failing = FailingStringStore()
        failing.failPuts = true
        val store = InboxNotifiedStore(failing)
        assertFalse(store.add("h", "p", listOf("k")))
        assertTrue(store.load("h", "p").isEmpty())
    }

    // ------------------------------------------------------------ polling throttle

    @Test
    fun throttle_enforcesIntervalAndForceBypassesIt() {
        var now = 1_000L
        val t = InboxPollThrottle(minIntervalMs = 30_000L, clock = { now })
        assertTrue(t.tryStart())
        t.finish()
        now += 10_000
        assertFalse(t.tryStart())
        now += 20_000 // exactly 30s from last start
        assertTrue(t.tryStart())
        t.finish()
        now += 1_000
        assertTrue(t.tryStart(force = true))
        t.finish()
        now += 1_000
        assertFalse(t.tryStart(force = false))
    }

    @Test
    fun throttle_blocksOverlapEvenWithForceAndResets() {
        var now = 5_000L
        val t = InboxPollThrottle(minIntervalMs = 30_000L, clock = { now })
        assertTrue(t.tryStart(force = true))
        assertTrue(t.isInFlight())
        now += 100_000
        assertFalse(t.tryStart(force = true))
        assertFalse(t.tryStart())
        t.finish()
        assertFalse(t.isInFlight())
        assertTrue(t.tryStart())
        t.finish()
        t.reset()
        assertTrue(t.tryStart())
    }

    // ------------------------------------------------------------ inbox center / persistence wiring

    @Test
    fun center_loadsCacheFirstPublishesAndKeepsCacheOnFailure() {
        val backing = MemoryStringStore()
        val store = PendingInboxStore(backing)
        store.save("h", "default", listOf(sampleItem(1)), savedAt = 777L)
        val center = PendingInboxCenter(store)

        center.loadCache("h", "default")
        var st = center.state.value
        assertTrue(st.loaded)
        assertEquals(listOf("srq-1"), st.items.map { it.id })
        assertEquals(777L, st.lastAt)
        assertEquals("", st.error)

        center.publish("h", "default", listOf(sampleItem(2)), "partial", 900L)
        st = center.state.value
        assertEquals(listOf("srq-2"), st.items.map { it.id })
        assertEquals("partial", st.error)
        assertEquals(900L, st.lastAt)
        assertFalse(st.loading)
        assertEquals(listOf("srq-2"), store.load("h", "default")!!.items.map { it.id })

        center.setLoading("h", "default", true)
        assertTrue(center.state.value.loading)
        center.fail("h", "default", PendingInbox.MSG_UNAVAILABLE)
        st = center.state.value
        assertEquals(listOf("srq-2"), st.items.map { it.id }) // old items preserved
        assertEquals(PendingInbox.MSG_UNAVAILABLE, st.error)
        assertFalse(st.loading)
    }

    @Test
    fun center_scopeSwitchClearsOnlyMatchingHostAndIgnoresStalePublish() {
        val store = PendingInboxStore(MemoryStringStore())
        val center = PendingInboxCenter(store)
        center.loadCache("h1", "p")
        center.publish("h1", "p", listOf(sampleItem(1)), "", 10L)
        // Switch scope before a stale poll from h1 arrives.
        center.loadCache("h2", "p")
        center.publish("h1", "p", listOf(sampleItem(9)), "", 20L)
        assertEquals("h2", center.state.value.hostId)
        assertTrue(center.state.value.items.isEmpty())

        center.publish("h2", "p", listOf(sampleItem(2)), "", 30L)
        assertEquals(listOf("srq-2"), center.state.value.items.map { it.id })
        center.clear("h2", "p")
        assertTrue(center.state.value.items.isEmpty())
        assertNull(store.load("h2", "p"))

        center.publish("h2", "p", listOf(sampleItem(3)), "", 40L)
        center.clearHost("h2")
        assertEquals("", center.state.value.hostId)
        assertFalse(center.state.value.loaded)
        assertNull(store.load("h2", "p"))
    }

    @Test
    fun pendingCenter_snapshotIsCompatibleWithInboxMerge() {
        val pc = PendingCenter()
        pc.addCard("h", "p", "s-bg", "会话", approvalCard(key = "srq-bg", requestId = "srq-bg"))
        val local = pc.all()
        assertEquals(1, local.size)
        val entry = PendingInbox.todoEntries(emptyList(), "h", "p", local).single()
        assertEquals("srq-bg", entry.id)
        assertEquals("approval", entry.method)
        assertEquals("h", entry.hostId)
        assertEquals("p", entry.profile)
    }

    @Test
    fun inboxUiState_defaultsAreConsistent() {
        val s = InboxUiState()
        assertEquals("", s.hostId)
        assertTrue(s.items.isEmpty())
        assertFalse(s.loading)
        assertFalse(s.loaded)
        assertEquals(2147483647L, PendingInbox.LAST_SEEN)
        assertEquals(4, PendingInbox.MAX_CONCURRENCY)
        assertEquals(100, PendingInbox.MAX_ITEMS)
    }
}
