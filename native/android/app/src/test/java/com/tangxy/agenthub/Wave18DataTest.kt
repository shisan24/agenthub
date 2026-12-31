package com.tangxy.agenthub

import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.data.HubException
import com.tangxy.agenthub.data.SessionSearch
import com.tangxy.agenthub.data.SessionSearchHit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave18DataTest {

    // ------------------------------------------------------------ parse

    @Test
    fun parse_resultsObject_readsAllFields() {
        val body = """{"results":[{"session_id":"s1","title":"周报","snippet":"提到了关键词","extra":1}]}"""
        val hits = SessionSearch.parse(body)
        assertEquals(1, hits.size)
        assertEquals("s1", hits[0].sessionId)
        assertEquals("周报", hits[0].title)
        assertEquals("提到了关键词", hits[0].snippet)
    }

    @Test
    fun parse_topLevelArray() {
        val body = """[{"id":"s2","title":"A","text":"正文匹配"}]"""
        val hits = SessionSearch.parse(body)
        assertEquals(1, hits.size)
        assertEquals("s2", hits[0].sessionId)
        assertEquals("A", hits[0].title)
        assertEquals("正文匹配", hits[0].snippet)
    }

    @Test
    fun parse_sessionIdPreferredOverId() {
        val hits = SessionSearch.parse("""[{"session_id":"sid","id":"other","title":"T","snippet":"x"}]""")
        assertEquals("sid", hits[0].sessionId)
    }

    @Test
    fun parse_idFallbackWhenSessionIdMissingOrBlank() {
        val hits = SessionSearch.parse("""[{"id":"only-id","snippet":"x"},{"session_id":"  ","id":"blank-sid","snippet":"y"}]""")
        assertEquals(listOf("only-id", "blank-sid"), hits.map { it.sessionId })
    }

    @Test
    fun parse_snippetFieldFallbackOrder() {
        val body = """[
            {"session_id":"a","snippet":"S","text":"T","preview":"P","content":"C"},
            {"session_id":"b","snippet":"","text":"T","preview":"P","content":"C"},
            {"session_id":"c","preview":"P","content":"C"},
            {"session_id":"d","content":"C"},
            {"session_id":"e"}
        ]"""
        val hits = SessionSearch.parse(body)
        assertEquals(listOf("S", "T", "P", "C", ""), hits.map { it.snippet })
    }

    @Test
    fun parse_whitespaceCollapsedInSnippetAndTitle() {
        val body = """[{"session_id":"s","title":"  周报\n  草稿  ","snippet":"第一行\n\n第二行\t  结尾  "}]"""
        val hits = SessionSearch.parse(body)
        assertEquals("周报 草稿", hits[0].title)
        assertEquals("第一行 第二行 结尾", hits[0].snippet)
    }

    @Test
    fun parse_dedupesBySessionIdKeepsFirst() {
        val body = """[{"session_id":"s1","snippet":"first"},{"session_id":"s1","snippet":"second"},{"id":"s2","snippet":"other"},{"session_id":"s2","snippet":"dup"}]"""
        val hits = SessionSearch.parse(body)
        assertEquals(listOf("s1", "s2"), hits.map { it.sessionId })
        assertEquals(listOf("first", "other"), hits.map { it.snippet })
    }

    @Test
    fun parse_skipsRowsWithoutIdOrNonObjects() {
        val body = """[{"title":"no id"},null,"str",42,{"id":"ok","snippet":"x"}]"""
        val hits = SessionSearch.parse(body)
        assertEquals(1, hits.size)
        assertEquals("ok", hits[0].sessionId)
    }

    @Test
    fun parse_toleratesNullAndNonStringFields() {
        val body = """[{"session_id":"s","title":null,"snippet":null,"text":123,"preview":{"a":1}}]"""
        val hits = SessionSearch.parse(body)
        assertEquals(1, hits.size)
        assertEquals("", hits[0].title)
        assertEquals("123", hits[0].snippet)
    }

    @Test
    fun parse_malformedOrEmptyBodyReturnsEmpty() {
        assertTrue(SessionSearch.parse("").isEmpty())
        assertTrue(SessionSearch.parse("   ").isEmpty())
        assertTrue(SessionSearch.parse("not json").isEmpty())
        assertTrue(SessionSearch.parse("<html>404</html>").isEmpty())
        assertTrue(SessionSearch.parse("{}").isEmpty())
        assertTrue(SessionSearch.parse("""{"results":"nope"}""").isEmpty())
        assertTrue(SessionSearch.parse("""{"sessions":[{"id":"x"}]}""").isEmpty())
    }

    @Test
    fun parse_emptyResultsAndEmptyArray() {
        assertTrue(SessionSearch.parse("""{"results":[]}""").isEmpty())
        assertTrue(SessionSearch.parse("[]").isEmpty())
    }

    @Test
    fun displayTitle_fallsBackToIdPrefix() {
        val hit = SessionSearchHit("0123456789abcdefghijklmnop", "", "x")
        assertEquals("0123456789abcdefgh", hit.displayTitle)
        assertEquals("有标题", SessionSearchHit("s", "有标题").displayTitle)
        assertEquals("short", SessionSearchHit("short").displayTitle)
    }

    // ------------------------------------------------------------ visible / collapse

    @Test
    fun visible_filtersLocalIdsAndKeepsOrder() {
        val hits = listOf(
            SessionSearchHit("a", "A", "x"),
            SessionSearchHit("b", "B", "y"),
            SessionSearchHit("c", "C", "z"),
        )
        assertEquals(listOf("b", "c"), SessionSearch.visible(hits, setOf("a")).map { it.sessionId })
        assertEquals(hits, SessionSearch.visible(hits, emptySet()))
        assertTrue(SessionSearch.visible(hits, setOf("a", "b", "c")).isEmpty())
    }

    @Test
    fun collapse_handlesAllWhitespace() {
        assertEquals("a b c", SessionSearch.collapse("  a\n\t b   c \r\n"))
        assertEquals("", SessionSearch.collapse(" \n\t "))
        assertEquals("中文 空格", SessionSearch.collapse("中文\n空格"))
    }

    // ------------------------------------------------------------ url / limit

    @Test
    fun searchUrl_defaultsToLimit20AndEncodesQuery() {
        val url = HubApi.searchSessionsUrl("http://10.0.2.2:9119/", "default", "  会话 搜索  ")
        assertTrue(url.startsWith("http://10.0.2.2:9119/api/sessions/search?"))
        assertTrue(url.contains("limit=20"))
        assertTrue(url.contains("profile=default"))
        assertTrue(url.contains("q="))
        assertTrue(url.contains("%E4%BC%9A%E8%AF%9D"))
        assertFalse(url.contains(" "))
        assertEquals(20, SessionSearch.LIMIT)
    }

    @Test
    fun searchUrl_blankProfileBecomesDefaultAndBaseWithoutScheme() {
        val url = HubApi.searchSessionsUrl("192.168.1.10:9119", "  ", "abc")
        assertTrue(url.startsWith("http://192.168.1.10:9119/api/sessions/search?"))
        assertTrue(url.contains("profile=default"))
        assertTrue(url.contains("q=abc"))
        assertTrue(url.contains("limit=20"))
    }

    @Test
    fun searchUrl_explicitLimitIsClamped() {
        assertTrue(HubApi.searchSessionsUrl("http://h:9119", "default", "x", 0).contains("limit=1"))
        assertTrue(HubApi.searchSessionsUrl("http://h:9119", "default", "x", 999).contains("limit=50"))
        assertTrue(HubApi.searchSessionsUrl("http://h:9119", "default", "x", 5).contains("limit=5"))
    }

    @Test
    fun searchUrl_invalidBaseThrowsHubException() {
        val e = runCatching { HubApi.searchSessionsUrl("", "default", "x") }.exceptionOrNull()
        assertTrue(e is HubException)
    }
}
