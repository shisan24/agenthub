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
) {
    val statusLabel: String get() = CronActions.runStatusLabel(status)
}

/**
 * 5- or 6-field cron validation, parity with Web TasksScreen.tsx isValidCron:
 * fields are 分 时 日 月 周 (5) or 秒 分 时 日 月 周 (6); `*`, values/ranges with `/step`,
 * month/weekday names, and day-of-month L/LW/L-n/nW plus weekday L/nL.
 */
object CronSchedule {
    private data class Field(
        val min: Int,
        val max: Int,
        val names: Map<String, Int>? = null,
        val allowLast: Boolean = false,
        val allowWeekday: Boolean = false,
    )

    private val MONTHS = mapOf(
        "JAN" to 1, "FEB" to 2, "MAR" to 3, "APR" to 4, "MAY" to 5, "JUN" to 6,
        "JUL" to 7, "AUG" to 8, "SEP" to 9, "OCT" to 10, "NOV" to 11, "DEC" to 12,
    )
    private val WEEKDAYS = mapOf(
        "SUN" to 0, "MON" to 1, "TUE" to 2, "WED" to 3, "THU" to 4, "FRI" to 5, "SAT" to 6,
    )

    // 后端 parse_schedule 先做 ^[A-Za-z\d\*\-,\/]+$ 预筛再交 croniter，因此 #、? 等一律不接受。
    private val FIELD_RE = Regex("^[A-Za-z\\d*,/-]+$")
    private val SEC = Field(0, 59)
    private val MIN = Field(0, 59)
    private val HOUR = Field(0, 23)
    private val DOM = Field(1, 31, allowLast = true, allowWeekday = true)
    private val MONTH = Field(1, 12, names = MONTHS)
    private val DOW = Field(0, 7, names = WEEKDAYS, allowLast = true)

    /** 常用日程 chips，与 Web TasksScreen PRESETS 一致。 */
    val presets: List<Pair<String, String>> = listOf(
        "每天 9:00" to "0 9 * * *",
        "每天 18:00" to "0 18 * * *",
        "每周一 9:00" to "0 9 * * 1",
        "每小时" to "0 * * * *",
    )

    fun normalize(raw: String): String = raw.trim().replace(Regex("\\s+"), " ")

    fun isValid(raw: String): Boolean {
        val s = normalize(raw)
        if (s.isEmpty()) return false
        val parts = s.split(" ")
        if (parts.size != 5 && parts.size != 6) return false
        if (parts.any { !FIELD_RE.matches(it) }) return false
        // croniter 语义：6 段一律按「秒 分 时 日 月 周」解释，末段不当年份。
        return if (parts.size == 6) {
            fieldOk(parts[0], SEC) &&
                fieldOk(parts[1], MIN) &&
                fieldOk(parts[2], HOUR) &&
                fieldOk(parts[3], DOM) &&
                fieldOk(parts[4], MONTH) &&
                fieldOk(parts[5], DOW)
        } else {
            fieldOk(parts[0], MIN) &&
                fieldOk(parts[1], HOUR) &&
                fieldOk(parts[2], DOM) &&
                fieldOk(parts[3], MONTH) &&
                fieldOk(parts[4], DOW)
        }
    }

    /** Inline error for the form; null when valid. */
    fun errorMessage(raw: String): String? = when {
        normalize(raw).isEmpty() -> "请填写日程（cron 表达式）"
        !isValid(raw) -> INVALID_SCHEDULE
        else -> null
    }

    const val INVALID_SCHEDULE = "日程要填 5 段或 6 段 cron 表达式，例如 0 9 * * *"

    private fun plainItemOk(item: String, spec: Field, span: Int): Boolean {
        if (item.isEmpty()) return false
        val slash = item.split("/")
        if (slash.size > 2) return false
        val base = slash[0]
        if (base.isEmpty()) return false
        if (slash.size == 2) {
            val st = slash[1]
            if (!Regex("^\\d+$").matches(st)) return false
            val step = st.toIntOrNull() ?: return false
            if (step < 1 || step > span) return false
        }
        if (base == "*") return true
        val range = base.split("-")
        if (range.size == 2) {
            if (range[0].isEmpty() || range[1].isEmpty()) return false
            val a = valueOf(range[0], spec)
            val b = valueOf(range[1], spec)
            return a != null && b != null && a <= b
        }
        if (range.size > 2) return false
        return valueOf(base, spec) != null
    }

    private fun itemOk(item: String, spec: Field): Boolean {
        if (item.isEmpty()) return false
        val up = item.uppercase()
        val span = spec.max - spec.min + 1
        if (plainItemOk(item, spec, span)) return true
        if (up.contains("/")) return false
        // 日字段：L、LW、L-n（n 1-31）、nW（n 1-31）。
        if (spec.allowWeekday) {
            if (up == "LW") return true
            if (Regex("^L-\\d+$").matches(up)) {
                val n = up.substring(2).toIntOrNull() ?: return false
                return n >= spec.min && n <= spec.max
            }
            if (Regex("^\\d+W$").matches(up)) {
                val n = up.dropLast(1).toIntOrNull() ?: return false
                return n >= spec.min && n <= spec.max
            }
            return up == "L"
        }
        // 周字段：L、nL（n 0-7 或周名后跟 L，如 5L / FRIL）。
        if (spec.allowLast) {
            if (up == "L") return true
            if (Regex("^(\\d+|[A-Z]{3})L$").matches(up)) {
                return valueOf(up.dropLast(1), spec) != null
            }
            return false
        }
        return false
    }

    private fun fieldOk(part: String, spec: Field): Boolean {
        if (part.isEmpty() || !FIELD_RE.matches(part)) return false
        val items = part.split(",")
        if (items.any { it.isEmpty() }) return false
        return items.all { itemOk(it, spec) }
    }

    private fun valueOf(tok: String, spec: Field): Int? {
        if (tok.isEmpty()) return null
        val up = tok.uppercase()
        spec.names?.get(up)?.let { return it }
        if (!Regex("^\\d+$").matches(tok)) return null
        val n = tok.toIntOrNull() ?: return null
        return if (n in spec.min..spec.max) n else null
    }
}

/** Create/update payload construction and form validation (pure logic, parity with Web TasksScreen.tsx). */
object CronWrite {
    /** POST /api/cron/jobs body: {name, schedule, prompt}; name is optional (Web sends trimmed, empty allowed). */
    fun createBody(name: String, schedule: String, prompt: String): JSONObject = JSONObject()
        .put("name", name.trim())
        .put("schedule", CronSchedule.normalize(schedule))
        .put("prompt", prompt.trim())

    /**
     * PUT /api/cron/jobs/{id} changed fields only: name / prompt / schedule.
     * Returns null when nothing changed (only changed fields are ever submitted).
     */
    fun updateChanges(
        origName: String,
        origSchedule: String,
        origPrompt: String,
        name: String,
        schedule: String,
        prompt: String,
    ): JSONObject? {
        val on = origName.trim()
        val os = origSchedule.trim()
        val op = origPrompt.trim()
        val nn = name.trim()
        val ns = schedule.trim()
        val np = prompt.trim()
        val updates = JSONObject()
        if (nn != on) updates.put("name", nn)
        if (np != op) updates.put("prompt", np)
        // 只改名称/提示词时绝不改动 schedule。
        if (ns != os) updates.put("schedule", CronSchedule.normalize(ns))
        if (updates.length() == 0) return null
        return updates
    }

    /** Wraps changed fields as {updates:{...}} for PUT /api/cron/jobs/{id}. */
    fun updateBody(changes: JSONObject): JSONObject = JSONObject().put("updates", changes)

    /** Web saveJob validation for create: prompt first, then schedule required/format; name optional. */
    fun validateCreate(schedule: String, prompt: String): String? = when {
        prompt.trim().isEmpty() -> "提示词不能为空"
        schedule.trim().isEmpty() -> "日程和提示词都要填"
        !CronSchedule.isValid(schedule) -> CronSchedule.INVALID_SCHEDULE
        else -> null
    }

    /** Edit validation: prompt required; schedule only validated when the user actually changed it. */
    fun validateEdit(origSchedule: String, schedule: String, prompt: String): String? = when {
        prompt.trim().isEmpty() -> "提示词不能为空"
        schedule.trim() != origSchedule.trim() && !CronSchedule.isValid(schedule) -> CronSchedule.INVALID_SCHEDULE
        else -> null
    }
}

/** Cron action route/label helpers shared by HubApi and the UI. */
object CronActions {
    /** Valid non-delete node kinds accepted by POST /api/cron/jobs/{id}/{kind}. */
    val KINDS: Set<String> = setOf("pause", "resume", "trigger", "cancel")
    val ALL: Set<String> = KINDS + "delete"

    fun path(jobId: String, kind: String): String {
        val id = jobId.trim()
        return if (kind == "delete") "/api/cron/jobs/$id" else "/api/cron/jobs/$id/$kind"
    }

    fun label(kind: String): String = when (kind) {
        "pause" -> "暂停任务"
        "resume" -> "恢复任务"
        "trigger" -> "立即触发"
        "cancel" -> "取消运行"
        "delete" -> "删除任务"
        else -> "操作"
    }

    fun confirmMessage(kind: String, jobName: String): String = when (kind) {
        "pause" -> "暂停后到下次恢复前不会自动运行「$jobName」。确定暂停吗？"
        "resume" -> "恢复后任务会按日程继续运行「$jobName」。确定恢复吗？"
        "trigger" -> "立即触发会马上执行「$jobName」，可能产生消息或操作。确定立即触发吗？"
        "cancel" -> "取消会中止「$jobName」正在进行的这次运行，日程保持不变。确定取消运行吗？"
        "delete" -> "删除后不可恢复：确定删除「$jobName」吗？"
        else -> "确定执行该操作吗？"
    }

    fun confirmLabel(kind: String): String = when (kind) {
        "pause" -> "确认暂停"
        "resume" -> "确认恢复"
        "trigger" -> "确认触发"
        "cancel" -> "确认取消运行"
        "delete" -> "确认删除"
        else -> "确认"
    }

    fun doneMessage(kind: String): String = when (kind) {
        "pause" -> "已暂停定时任务"
        "resume" -> "已恢复定时任务"
        "trigger" -> "已触发定时任务"
        "delete" -> "已删除定时任务"
        else -> "操作完成"
    }

    /** POST cancel returns {cancelled: bool}; false means nothing was in flight. */
    fun cancelToast(body: JSONObject): String =
        if (body.optBoolean("cancelled", false)) "已取消正在进行的运行" else "当前没有正在运行的任务"

    /** Run status badge text: normalize common English gateway states to Chinese. */
    fun runStatusLabel(status: String): String {
        val s = status.trim()
        if (s.isEmpty()) return "记录"
        val k = s.lowercase()
        return when {
            k.contains("cancel") || k.contains("abort") -> "已取消"
            k.contains("fail") || k.contains("error") || k.contains("timeout") ||
                k.contains("exception") -> "失败"
            k.contains("running") || k.contains("progress") || k == "active" -> "运行中"
            k.contains("complete") || k.contains("success") || k.contains("done") ||
                k == "ok" -> "已完成"
            else -> s
        }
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
                .ifEmpty { Wave5Json.str(o, "summary") }
                .ifEmpty { Wave5Json.str(o, "name") }
            val preview = Wave5Json.str(o, "preview")
                .ifEmpty { Wave5Json.str(o, "output") }
                .ifEmpty { Wave5Json.str(o, "result") }
                .ifEmpty { Wave5Json.str(o, "error") }
                .ifEmpty { title }
            val rawStatus = Wave5Json.str(o, "status").ifEmpty {
                if (o.optBoolean("is_active", false)) "RUNNING" else ""
            }
            val status = deriveRunStatus(title, rawStatus)
            val startedAt = HubApi.parseEpochMillis(
                o.opt("started_at") ?: o.opt("timestamp") ?: o.opt("created_at")
            )
            val endedAt = HubApi.parseEpochMillis(o.opt("ended_at") ?: o.opt("finished_at"))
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
                .ifEmpty { Wave5Json.str(val_, "expression") }
                .ifEmpty { Wave5Json.str(val_, "cron") }
            if (fromObj.isNotEmpty()) return fromObj
        } else if (val_ is String) {
            if (val_.isNotBlank()) return val_.trim()
        }
        return Wave5Json.str(o, "schedule_display").ifEmpty { Wave5Json.str(o, "expr") }
    }
}
