package com.tangxy.agenthub.data

import org.json.JSONObject

/** One cron job row from GET /api/cron/jobs (shape normalized across server versions). */
data class CronJob(
    val id: String,
    val name: String,
    val schedule: String,
    val prompt: String = "",
    val enabled: Boolean = true,
    val paused: Boolean = false,
    val state: String = "",
    val nextRunAt: String = "",
    val lastRunAt: String = "",
    val lastStatus: String = "",
    val lastError: String = "",
) {
    val isPaused: Boolean get() = paused || state.equals("paused", true)

    /** Human status for list badges. */
    val statusLabel: String get() = when {
        isPaused -> "已暂停"
        !enabled -> "已停用"
        else -> "已启用"
    }

    val canPause: Boolean get() = enabled && !isPaused
    val canResume: Boolean get() = isPaused || !enabled
}

/** One run record from GET /api/cron/jobs/{id}/runs. */
data class CronRun(
    val id: String,
    val title: String,
    val preview: String,
    val status: String,
    val source: String = "",
    val startedAt: Long = 0L,
    val endedAt: Long = 0L,
    val messageCount: Int = 0,
)

/** 5- or 6-field cron validation (parity CRON-2 / TasksScreen.tsx:408-411). */
object CronSchedule {
    fun normalize(raw: String): String = raw.trim().replace(Regex("\\s+"), " ")

    fun isValid(raw: String): Boolean {
        val s = normalize(raw)
        if (s.isEmpty()) return false
        val parts = s.split(" ")
        if (parts.size != 5 && parts.size != 6) return false
        if (!parts.all { p ->
                p.isNotEmpty() && p.all { ch ->
                    ch in '0'..'9' || ch in 'a'..'z' || ch in 'A'..'Z' || ch in "*/,-?"
                }
            }
        ) return false
        // Every cron expression has at least one wildcard or numeric field.
        return parts.any { p -> p.any { it in '0'..'9' || it == '*' || it == '?' } }
    }

    /** Inline error for the create form; null when valid. */
    fun errorMessage(raw: String): String? = when {
        normalize(raw).isEmpty() -> "请填写日程（cron 表达式）"
        !isValid(raw) -> "日程需为 5 或 6 段 cron，例如 0 9 * * *"
        else -> null
    }
}

object CronJson {
    fun parseJobs(body: String): List<CronJob> {
        val arr = Wave5Json.arrayOf(body, "jobs", "items") ?: return emptyList()
        val out = ArrayList<CronJob>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = Wave5Json.str(o, "id").ifEmpty { Wave5Json.str(o, "job_id") }
            if (id.isEmpty()) continue
            val state = Wave5Json.str(o, "state")
            val schedule = scheduleOf(o)
            val pausedFlag = o.optBoolean("paused", false) ||
                (o.has("paused_at") && !o.isNull("paused_at")) ||
                state.equals("paused", true)
            val enabled = if (o.has("enabled")) o.optBoolean("enabled", true)
            else !state.equals("paused", true) && !state.equals("disabled", true)
            out.add(
                CronJob(
                    id = id,
                    name = Wave5Json.str(o, "name").ifEmpty { "未命名任务" },
                    schedule = schedule.ifEmpty { "未设置" },
                    prompt = Wave5Json.str(o, "prompt"),
                    enabled = enabled,
                    paused = pausedFlag,
                    state = state,
                    nextRunAt = Wave5Json.str(o, "next_run_at"),
                    lastRunAt = Wave5Json.str(o, "last_run_at"),
                    lastStatus = Wave5Json.str(o, "last_status"),
                    lastError = Wave5Json.str(o, "last_error"),
                )
            )
        }
        return out
    }

    fun parseRuns(body: String): List<CronRun> {
        val arr = Wave5Json.arrayOf(body, "runs", "items") ?: return emptyList()
        val out = ArrayList<CronRun>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val title = Wave5Json.str(o, "title")
            val preview = Wave5Json.str(o, "preview").ifEmpty { title }
            val status = deriveRunStatus(title, Wave5Json.str(o, "status"))
            val startedAt = HubApi.parseEpochMillis(o.opt("started_at"))
            val endedAt = HubApi.parseEpochMillis(o.opt("ended_at"))
            val id = Wave5Json.str(o, "id").ifEmpty {
                Wave5Json.str(o, "job_id") + "@" + startedAt.toString()
            }
            out.add(
                CronRun(
                    id = id,
                    title = title.ifEmpty { preview },
                    preview = preview,
                    status = status,
                    source = Wave5Json.str(o, "source"),
                    startedAt = startedAt,
                    endedAt = endedAt,
                    messageCount = o.optInt("message_count", 0),
                )
            )
        }
        return out
    }

    /** Status may be missing in the real gateway; derive it from "COMPLETED · ..." titles. */
    fun deriveRunStatus(title: String, status: String): String {
        if (status.isNotBlank()) return status
        val head = title.substringBefore(" ·").substringBefore(" - ").trim()
        return if (head.isNotEmpty() && head.length <= 24 && head.none { it.isWhitespace() }) head else ""
    }

    /** Formats ISO timestamps ("2026-12-30T18:00:00+08:00" -> "2026-12-30 18:00") and epoch strings. */
    fun displayTime(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty()) return ""
        if (s.length >= 16 && s[4] == '-' && s[7] == '-' && s[10] == 'T') {
            return s.substring(0, 16).replace('T', ' ')
        }
        val epoch = s.toDoubleOrNull()
        if (epoch != null) {
            val millis = HubApi.parseEpochMillis(epoch)
            if (millis > 0L) {
                return java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date(millis))
            }
        }
        return s
    }

    private fun scheduleOf(o: JSONObject): String {
        val val_ = o.opt("schedule")
        if (val_ is JSONObject) {
            val fromObj = Wave5Json.str(val_, "display")
                .ifEmpty { Wave5Json.str(val_, "expr") }
                .ifEmpty { Wave5Json.str(val_, "cron") }
            if (fromObj.isNotEmpty()) return fromObj
        } else if (val_ is String) {
            if (val_.isNotBlank()) return val_.trim()
        }
        return Wave5Json.str(o, "schedule_display").ifEmpty { Wave5Json.str(o, "expr") }
    }
}
