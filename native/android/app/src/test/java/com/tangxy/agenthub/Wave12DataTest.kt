package com.tangxy.agenthub

import com.tangxy.agenthub.data.ChatStore
import com.tangxy.agenthub.data.SlashCatalogCache
import com.tangxy.agenthub.data.SlashCommand
import com.tangxy.agenthub.data.SlashCommands
import com.tangxy.agenthub.data.SlashParse
import com.tangxy.agenthub.data.SlashResult
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave12DataTest {

    private fun commands(vararg names: String): List<SlashCommand> =
        names.mapIndexed { i, n -> SlashCommand(n, "desc$i") }

    // ------------------------------------------------------------ catalog parsing

    @Test
    fun parseCatalog_readsCategoriesPairsArrays() {
        val res = JSONObject(
            """{"categories":[{"name":"Session","pairs":[["/new","Start new"],["/stop","Stop"]]},""" +
                """{"name":"Info","pairs":[["/status","Gateway status"]]}],""" +
                """"pairs":[["/ignored","top-level only when categories empty"]]}"""
        )
        val list = SlashCommands.parseCatalog(res)
        assertEquals(listOf("/new", "/stop", "/status"), list.map { it.name })
        assertEquals(listOf("Start new", "Stop", "Gateway status"), list.map { it.desc })
    }

    @Test
    fun parseCatalog_readsObjectPairsWithDescAndDescription() {
        val res = JSONObject(
            """{"categories":[{"pairs":[{"name":"/a","desc":"Alpha"},{"name":"/b","description":"Beta"},{"name":"/c","summary":"Gamma"}]}]}"""
        )
        val list = SlashCommands.parseCatalog(res)
        assertEquals(listOf("/a", "/b", "/c"), list.map { it.name })
        assertEquals(listOf("Alpha", "Beta", "Gamma"), list.map { it.desc })
    }

    @Test
    fun parseCatalog_fallsBackToTopPairsOnlyWhenCategoriesEmpty() {
        val onlyTop = JSONObject("""{"categories":[],"pairs":[["/x","X"]]}""")
        assertEquals(listOf("/x"), SlashCommands.parseCatalog(onlyTop).map { it.name })
        val emptyCats = JSONObject("""{"categories":[{"pairs":[]}],"pairs":[["/y","Y"]]}""")
        assertEquals(listOf("/y"), SlashCommands.parseCatalog(emptyCats).map { it.name })
        val noTop = JSONObject("""{"categories":[{"pairs":[["/z","Z"]]}]}""")
        assertEquals(listOf("/z"), SlashCommands.parseCatalog(noTop).map { it.name })
    }

    @Test
    fun parseCatalog_dedupesKeepsFirstAndNormalizesNames() {
        val res = JSONObject(
            """{"categories":[{"pairs":[["/help","First"],["help","Dup without slash"],["","blank"],[null,"bad"],["/","root"],["whoami","No slash"]]}]}"""
        )
        val list = SlashCommands.parseCatalog(res)
        assertEquals(listOf("/help", "/whoami"), list.map { it.name })
        assertEquals("First", list[0].desc)
    }

    @Test
    fun parseCatalog_collapsesWhitespaceAndCapsDescAt60() {
        val long = "  one\n\t two   three " + "x".repeat(80)
        val res = JSONObject().put(
            "categories",
            JSONArray().put(JSONObject().put("pairs", JSONArray().put(JSONArray().put("/long").put(long)))),
        )
        val list = SlashCommands.parseCatalog(res)
        assertEquals(1, list.size)
        assertEquals(60, list[0].desc.length)
        assertTrue(list[0].desc.startsWith("one two three xxx"))
        assertFalse(list[0].desc.contains("\n"))
        assertFalse(list[0].desc.contains("  "))
    }

    @Test
    fun parseCatalog_handlesNullAndMalformed() {
        assertTrue(SlashCommands.parseCatalog(null).isEmpty())
        assertTrue(SlashCommands.parseCatalog(JSONObject()).isEmpty())
        assertTrue(SlashCommands.parseCatalog(JSONObject("""{"categories":"bad","pairs":123}""")).isEmpty())
        assertTrue(SlashCommands.parseCatalog(JSONObject("""{"categories":[null,{"pairs":[null,[]]} ]}""")).isEmpty())
    }

    // ------------------------------------------------------------ completion

    @Test
    fun suggestions_filtersByPrefixCaseInsensitive() {
        val all = commands("/new", "/stop", "/status", "/compress", "/compact", "/skill")
        assertEquals(
            listOf("/stop", "/status"),
            SlashCommands.suggestions(all, "/st").map { it.name },
        )
        assertEquals(
            listOf("/compress", "/compact"),
            SlashCommands.suggestions(all, "/COM").map { it.name },
        )
        assertEquals(all.size, SlashCommands.suggestions(all, "/").size)
    }

    @Test
    fun suggestions_capsAtEight() {
        val all = commands("/a1", "/a2", "/a3", "/a4", "/a5", "/a6", "/a7", "/a8", "/a9", "/a10")
        val rows = SlashCommands.suggestions(all, "/a")
        assertEquals(8, rows.size)
        assertEquals("/a8", rows.last().name)
    }

    @Test
    fun suggestions_noneWhenInputIsNotSlashOrHasWhitespace() {
        val all = commands("/new", "/stop")
        assertTrue(SlashCommands.suggestions(all, "hello").isEmpty())
        assertTrue(SlashCommands.suggestions(all, "").isEmpty())
        assertTrue(SlashCommands.suggestions(all, "/new ").isEmpty())
        assertTrue(SlashCommands.suggestions(all, "/ne w").isEmpty())
        assertTrue(SlashCommands.suggestions(all, " /new").isEmpty())
        assertTrue(SlashCommands.suggestions(emptyList(), "/").isEmpty())
    }

    @Test
    fun completionQuery_matchesWebRule() {
        assertEquals("new", SlashCommands.completionQuery("/new"))
        assertEquals("", SlashCommands.completionQuery("/"))
        assertEquals("a", SlashCommands.completionQuery("/A"))
        assertNull(SlashCommands.completionQuery("/new "))
        assertNull(SlashCommands.completionQuery("new"))
        assertNull(SlashCommands.completionQuery(""))
    }

    @Test
    fun pickFill_putsNameWithTrailingSpaceAndSlash() {
        assertEquals("/new ", SlashCommands.pickFill(SlashCommand("/new", "x")))
        assertEquals("/help ", SlashCommands.pickFill(SlashCommand("help", "x")))
    }

    // ------------------------------------------------------------ slash parsing

    @Test
    fun parse_localCommands() {
        assertEquals(SlashParse.New, SlashCommands.parse("/new"))
        assertEquals(SlashParse.New, SlashCommands.parse("  /new  "))
        assertEquals(SlashParse.New, SlashCommands.parse("/new my project"))
        assertEquals(SlashParse.Stop, SlashCommands.parse("/stop"))
        assertEquals(SlashParse.Compress(null), SlashCommands.parse("/compress"))
        assertEquals(SlashParse.Compress(null), SlashCommands.parse("/compact   "))
        assertEquals(SlashParse.Compress("付款条款 与 违约金"), SlashCommands.parse("/compress 付款条款 与 违约金"))
        assertEquals(SlashParse.Compress("focus"), SlashCommands.parse("/compact focus"))
    }

    @Test
    fun parse_remoteCommandKeepsSlashAndArg() {
        assertEquals(SlashParse.Dispatch("/whoami", null), SlashCommands.parse("/whoami"))
        assertEquals(SlashParse.Dispatch("/title", "new title"), SlashCommands.parse("/title new title"))
        assertEquals(SlashParse.Dispatch("/skill", "a b"), SlashCommands.parse(" /skill   a b "))
        assertEquals(SlashParse.Dispatch("/x", "line1\nline2"), SlashCommands.parse("/x line1\nline2"))
    }

    @Test
    fun parse_notSlashCases() {
        assertEquals(SlashParse.NotSlash, SlashCommands.parse("/"))
        assertEquals(SlashParse.NotSlash, SlashCommands.parse("/   "))
        assertEquals(SlashParse.NotSlash, SlashCommands.parse("hello /new"))
        assertEquals(SlashParse.NotSlash, SlashCommands.parse(""))
        // parse() itself only splits `/name [arg]`; isSlashSubmission() rejects newlines before use.
        assertEquals(SlashParse.Dispatch("/x", "more"), SlashCommands.parse("/x\nmore"))
        assertFalse(SlashCommands.isSlashSubmission("/x\nmore", 0))
    }

    @Test
    fun isSlashSubmission_rejectsMultilineAndAttachments() {
        assertTrue(SlashCommands.isSlashSubmission("/new", 0))
        assertTrue(SlashCommands.isSlashSubmission("  /whoami ", 0))
        assertFalse(SlashCommands.isSlashSubmission("/cmd\nmore", 0))
        assertFalse(SlashCommands.isSlashSubmission("/cmd", 1))
        assertFalse(SlashCommands.isSlashSubmission("hello", 0))
    }

    // ------------------------------------------------------------ params

    @Test
    fun catalogParams_includesPresentFieldsOnly() {
        val p = SlashCommands.catalogParams("s_1", "default")
        assertEquals("s_1", p.getString("session_id"))
        assertEquals("default", p.getString("profile"))
        val p2 = SlashCommands.catalogParams("  ", "")
        assertEquals(0, p2.length())
        val p3 = SlashCommands.catalogParams(null, "default")
        assertFalse(p3.has("session_id"))
        assertEquals("default", p3.getString("profile"))
    }

    @Test
    fun dispatchParams_omitsBlankArgAndNormalizesName() {
        val p = SlashCommands.dispatchParams("status", null, "s_1", "default")
        assertEquals("/status", p.getString("name"))
        assertEquals("s_1", p.getString("session_id"))
        assertEquals("default", p.getString("profile"))
        assertFalse(p.has("arg"))
        val p2 = SlashCommands.dispatchParams("/title", "  my title ", "s_1", "default")
        assertEquals("/title", p2.getString("name"))
        assertEquals("my title", p2.getString("arg"))
        val p3 = SlashCommands.dispatchParams("/x", "   ", null, null)
        assertFalse(p3.has("arg"))
        assertFalse(p3.has("session_id"))
        assertFalse(p3.has("profile"))
    }

    // ------------------------------------------------------------ dispatch classification

    @Test
    fun classify_aliasNormalizesTarget() {
        assertEquals(
            SlashResult.Alias("/compact"),
            SlashCommands.classifyDispatch(JSONObject("""{"type":"alias","target":"compact"}""")),
        )
        assertEquals(
            SlashResult.Alias("/compact"),
            SlashCommands.classifyDispatch(JSONObject("""{"type":"alias","target":"/compact"}""")),
        )
        // Alias without a target is not an alias result.
        assertEquals(SlashResult.Empty, SlashCommands.classifyDispatch(JSONObject("""{"type":"alias"}""")))
    }

    @Test
    fun classify_prefillReturnsMessage() {
        assertEquals(
            SlashResult.Prefill("/skill draft text"),
            SlashCommands.classifyDispatch(JSONObject("""{"type":"prefill","message":"/skill draft text"}""")),
        )
        assertEquals(SlashResult.Empty, SlashCommands.classifyDispatch(JSONObject("""{"type":"prefill"}""")))
    }

    @Test
    fun classify_sendSkillAndOtherMessageLocal() {
        assertEquals(
            SlashResult.Send("run this"),
            SlashCommands.classifyDispatch(JSONObject("""{"type":"send","message":"run this"}""")),
        )
        assertEquals(
            SlashResult.Send("skill body"),
            SlashCommands.classifyDispatch(JSONObject("""{"type":"skill","message":"skill body"}""")),
        )
        // Notice / other message types are shown locally and never sent.
        assertEquals(
            SlashResult.Local("local notice"),
            SlashCommands.classifyDispatch(JSONObject("""{"type":"notice","message":"local notice"}""")),
        )
        assertEquals(
            SlashResult.Local("other message"),
            SlashCommands.classifyDispatch(JSONObject("""{"type":"custom","message":"other message"}""")),
        )
        assertEquals(
            SlashResult.Local("bare message"),
            SlashCommands.classifyDispatch(JSONObject("""{"message":"bare message"}""")),
        )
    }

    @Test
    fun classify_execOutputIsLocalAssistantNotSend() {
        val res = JSONObject("""{"type":"exec","output":"**你**——local（私聊）\n级别：不受限"}""")
        assertEquals(SlashResult.Local("**你**——local（私聊）\n级别：不受限"), SlashCommands.classifyDispatch(res))
        val msgOnly = JSONObject("""{"type":"exec","message":"local text"}""")
        assertEquals(SlashResult.Local("local text"), SlashCommands.classifyDispatch(msgOnly))
        val plugin = JSONObject("""{"type":"plugin","message":"plugin text"}""")
        assertEquals(SlashResult.Local("plugin text"), SlashCommands.classifyDispatch(plugin))
    }

    @Test
    fun classify_outputNoticePrecedence() {
        val all = JSONObject("""{"type":"exec","output":"OUT","notice":"NOTICE","message":"MSG"}""")
        assertEquals(SlashResult.Local("OUT"), SlashCommands.classifyDispatch(all))
        val notice = JSONObject("""{"type":"exec","notice":"NOTICE","message":"MSG"}""")
        assertEquals(SlashResult.Local("NOTICE"), SlashCommands.classifyDispatch(notice))
        val noticeOnly = JSONObject("""{"type":"output","notice":"only notice"}""")
        assertEquals(SlashResult.Local("only notice"), SlashCommands.classifyDispatch(noticeOnly))
        val outputOnly = JSONObject("""{"output":"raw output"}""")
        assertEquals(SlashResult.Local("raw output"), SlashCommands.classifyDispatch(outputOnly))
    }

    @Test
    fun classify_emptyAndNull() {
        assertEquals(SlashResult.Empty, SlashCommands.classifyDispatch(null))
        assertEquals(SlashResult.Empty, SlashCommands.classifyDispatch(JSONObject()))
        assertEquals(SlashResult.Empty, SlashCommands.classifyDispatch(JSONObject("""{"type":"send"}""")))
        assertEquals(SlashResult.Empty, SlashCommands.classifyDispatch(JSONObject("""{"output":"  "}""")))
    }

    @Test
    fun isUnsupported_matchesGatewayHubAndUnknownShapes() {
        assertTrue(SlashCommands.isUnsupported(-32601, null, "rpc_not_allowed"))
        assertTrue(SlashCommands.isUnsupported(-32601, null, null))
        assertTrue(SlashCommands.isUnsupported(4001, "unsupported_command", "unsupported_command"))
        assertTrue(SlashCommands.isUnsupported(4001, null, "unknown command"))
        assertTrue(SlashCommands.isUnsupported(null, "not_found", "not_found"))
        assertTrue(SlashCommands.isUnsupported(4001, null, "invalid method"))
        assertTrue(SlashCommands.isUnsupported(4001, null, "未知命令"))
        assertFalse(SlashCommands.isUnsupported(null, null, "请求超时"))
        assertFalse(SlashCommands.isUnsupported(4001, "invalid_params", "invalid_params"))
        assertFalse(SlashCommands.isUnsupported(4001, "revision_conflict", "revision_conflict"))
        assertFalse(SlashCommands.isUnsupported(4001, "session_busy", "session_busy"))
    }

    // ------------------------------------------------------------ cache + local assistant

    @Test
    fun catalogCache_keepsNonEmptyListsOnly() {
        val cache = SlashCatalogCache()
        val key = SlashCommands.cacheKey("h1", "default", "s1")
        assertNull(cache.get(key))
        cache.put(key, emptyList())
        assertNull(cache.get(key))
        val list = listOf(SlashCommand("/new", "Start new"))
        cache.put(key, list)
        assertEquals(list, cache.get(key))
        assertEquals(list, cache.get(SlashCommands.cacheKey("h1", "default", "s1")))
        assertNull(cache.get(SlashCommands.cacheKey("h1", "default", "s2")))
        cache.clear()
        assertNull(cache.get(key))
    }

    @Test
    fun chatStore_addLocalAssistantAppendsCompletedBubbleWithoutSending() {
        val store = ChatStore("s_1", clockMs = { 1234L })
        store.addLocalAssistant("first output")
        store.addLocalAssistant("   ")
        store.addLocalAssistant("second")
        assertEquals(2, store.state.messages.size)
        assertEquals("assistant", store.state.messages[0].role)
        assertEquals("first output", store.state.messages[0].text)
        assertEquals("complete", store.state.messages[0].status)
        assertEquals(1234L, store.state.messages[0].atMs)
        assertFalse(store.state.messages[0].streaming)
        assertEquals("second", store.state.messages[1].text)
        assertTrue(store.state.messages[0].id != store.state.messages[1].id)
        // Local output never creates a user bubble, pending card or busy state.
        assertTrue(store.state.messages.none { it.role == "user" })
        assertTrue(store.state.pending.isEmpty())
        assertFalse(store.state.busy)
        assertFalse(store.state.running)
    }
}
