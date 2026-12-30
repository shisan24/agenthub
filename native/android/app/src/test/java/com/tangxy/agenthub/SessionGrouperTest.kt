package com.tangxy.agenthub

import com.tangxy.agenthub.data.SessionGrouper
import com.tangxy.agenthub.data.SessionItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class SessionGrouperTest {

    private val utc = TimeZone.getTimeZone("UTC")

    private fun millisOf(y: Int, m: Int, d: Int, h: Int, min: Int = 0): Long =
        Calendar.getInstance(utc).apply {
            clear()
            set(y, m - 1, d, h, min, 0)
        }.timeInMillis

    private fun session(id: String, at: Long, pinned: Boolean = false) =
        SessionItem(id = id, title = id, lastActiveAt = at, pinned = pinned)

    @Test
    fun groupsPinnedTodayYesterdayEarlier() {
        val now = millisOf(2026, 12, 29, 12)
        val items = listOf(
            session("earlier", millisOf(2026, 12, 20, 9)),
            session("today_old", millisOf(2026, 12, 29, 0, 5)),
            session("yesterday", millisOf(2026, 12, 28, 23, 59)),
            session("today_new", millisOf(2026, 12, 29, 11)),
            session("pinned_old", millisOf(2026, 11, 1, 8), pinned = true),
            session("unknown_time", 0L),
        )

        val groups = SessionGrouper.group(items, now, utc)
        assertEquals(listOf("置顶", "今天", "昨天", "更早"), groups.map { it.title })
        assertEquals(listOf("pinned_old"), groups[0].items.map { it.id })
        assertEquals(listOf("today_new", "today_old"), groups[1].items.map { it.id })
        assertEquals(listOf("yesterday"), groups[2].items.map { it.id })
        assertEquals(listOf("earlier", "unknown_time"), groups[3].items.map { it.id })
    }

    @Test
    fun pinnedSessionsDoNotAppearInDayGroups() {
        val now = millisOf(2026, 12, 29, 12)
        val items = listOf(
            session("pinned_today", millisOf(2026, 12, 29, 10), pinned = true),
            session("today", millisOf(2026, 12, 29, 9)),
        )
        val groups = SessionGrouper.group(items, now, utc)
        assertEquals(listOf("置顶", "今天"), groups.map { it.title })
        assertEquals(listOf("pinned_today"), groups[0].items.map { it.id })
        assertEquals(listOf("today"), groups[1].items.map { it.id })
    }

    @Test
    fun emptyGroupsAreOmittedAndEmptyListReturnsEmpty() {
        val now = millisOf(2026, 12, 29, 12)
        val groups = SessionGrouper.group(
            listOf(session("only_today", now - 1000)),
            now,
            utc,
        )
        assertEquals(1, groups.size)
        assertEquals("今天", groups[0].title)
        assertTrue(SessionGrouper.group(emptyList(), now, utc).isEmpty())
    }
}
