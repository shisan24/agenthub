package com.tangxy.agenthub.data

import java.util.Calendar
import java.util.TimeZone

data class SessionGroup(val title: String, val items: List<SessionItem>)

/**
 * Groups sessions as 置顶 / 今天 / 昨天 / 更早 using last_active_at (falling back to
 * started_at, already folded into lastActiveAt by HubApi.parseSessions).
 * Pinned sessions form their own top group; the rest are bucketed by local day.
 */
object SessionGrouper {
    const val PINNED = "置顶"
    const val TODAY = "今天"
    const val YESTERDAY = "昨天"
    const val EARLIER = "更早"

    fun group(
        items: List<SessionItem>,
        nowMillis: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): List<SessionGroup> {
        if (items.isEmpty()) return emptyList()
        val sorted = items.sortedByDescending { it.lastActiveAt }
        val pinned = sorted.filter { it.pinned }
        val rest = sorted.filterNot { it.pinned }

        val todayStart = startOfDay(nowMillis, timeZone)
        val yesterdayStart = startOfDay(previousDay(nowMillis, timeZone), timeZone)

        val today = rest.filter { it.lastActiveAt >= todayStart }
        val yesterday = rest.filter { it.lastActiveAt in yesterdayStart until todayStart }
        val earlier = rest.filter { it.lastActiveAt < yesterdayStart }

        val out = ArrayList<SessionGroup>(4)
        if (pinned.isNotEmpty()) out.add(SessionGroup(PINNED, pinned))
        if (today.isNotEmpty()) out.add(SessionGroup(TODAY, today))
        if (yesterday.isNotEmpty()) out.add(SessionGroup(YESTERDAY, yesterday))
        if (earlier.isNotEmpty()) out.add(SessionGroup(EARLIER, earlier))
        return out
    }

    fun startOfDay(millis: Long, timeZone: TimeZone): Long {
        val cal = Calendar.getInstance(timeZone)
        cal.timeInMillis = millis
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun previousDay(millis: Long, timeZone: TimeZone): Long {
        val cal = Calendar.getInstance(timeZone)
        cal.timeInMillis = millis
        cal.add(Calendar.DAY_OF_YEAR, -1)
        return cal.timeInMillis
    }
}
