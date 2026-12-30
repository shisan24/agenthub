package com.tangxy.agenthub

import com.tangxy.agenthub.data.CronActions
import com.tangxy.agenthub.data.CronJson
import com.tangxy.agenthub.data.CronSchedule
import com.tangxy.agenthub.data.CronWrite
import com.tangxy.agenthub.data.HubApi
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave15DataTest {

    // ------------------------------------------------------------ cron validation (Web parity)

    @Test
    fun cronValidation_acceptsWebPresetsAndCommonForms() {
        for ((_, expr) in CronSchedule.presets) {
            assertTrue("preset $expr", CronSchedule.isValid(expr))
        }
        assertTrue(CronSchedule.isValid("0 9 * * *"))
        assertTrue(CronSchedule.isValid("  0   9 * * *  "))
        assertTrue(CronSchedule.isValid("*/15 8-18 * * 1-5"))
        assertTrue(CronSchedule.isValid("0 0 9 * * *"))
        assertTrue(CronSchedule.isValid("0 9 * * MON-FRI"))
        assertTrue(CronSchedule.isValid("0 0 12 1,15 JAN,JUL *"))
        assertTrue(CronSchedule.isValid("0 9 L * *"))
        assertTrue(CronSchedule.isValid("0 9 LW * *"))
        assertTrue(CronSchedule.isValid("0 9 15W * *"))
        assertTrue(CronSchedule.isValid("0 9 L-3 * *"))
        assertTrue(CronSchedule.isValid("30 9 * * 5L"))
        assertTrue(CronSchedule.isValid("30 9 * * FRIL"))
        assertTrue(CronSchedule.isValid("0 9 * * 7"))
        assertEquals("0 9 * * *", CronSchedule.normalize("0   9\t*\n* *"))
    }

    @Test
    fun cronValidation_rejectsOutOfRangeAndUnsupportedChars() {
        val bad = listOf(
            "", "   ", "0 9 * *", "0 0 9 * * * *",
            "0 9 * * * && rm -rf /", "0 9 * * 星期", "0 9 * * ?",
            "60 9 * * *", "0 24 * * *", "0 9 0 * *", "0 9 32 * *",
            "0 9 * 13 *", "0 9 * * 8", "0 9 * * 0-8",
            "5-1 9 * * *", "*/0 9 * * *", "*/61 9 * * *",
            "0 9 32W * *", "0 9 L-32 * *", "0 9 * * 8L",
            "0 9 * FOO *", "0 9 * * MON#2", "0 9 * * 5L-1",
            "*/1/2 9 * * *", "0 9 1,,2 * *", "0 9 -1 * *",
        )
        for (expr in bad) {
            assertFalse("should reject: $expr", CronSchedule.isValid(expr))
        }
    }

    @Test
    fun cronErrorMessages_areChineseAndSpecific() {
        assertEquals("请填写日程（cron 表达式）", CronSchedule.errorMessage("  "))
        assertEquals(CronSchedule.INVALID_SCHEDULE, CronSchedule.errorMessage("0 9 * *"))
        assertNull(CronSchedule.errorMessage("0 9 * * *"))
        assertEquals(4, CronSchedule.presets.size)
        assertEquals("每天 9:00" to "0 9 * * *", CronSchedule.presets[0])
        assertEquals("每小时" to "0 * * * *", CronSchedule.presets[3])
    }

    // ------------------------------------------------------------ create / update payloads

    @Test
    fun createBody_hasNameSchedulePromptAndTrims() {
        val body = CronWrite.createBody("  早报  ", "  0   9 * * * ", " 说早安 ")
        assertEquals(setOf("name", "schedule", "prompt"), body.keys().asSequence().toSet())
        assertEquals("早报", body.getString("name"))
        assertEquals("0 9 * * *", body.getString("schedule"))
        assertEquals("说早安", body.getString("prompt"))
    }

    @Test
    fun createBody_allowsBlankNameLikeWeb() {
        val body = CronWrite.createBody("  ", "0 9 * * *", "做点事")
        assertEquals("", body.getString("name"))
        assertEquals("0 9 * * *", body.getString("schedule"))
    }

    @Test
    fun updateChanges_onlySubmitsChangedFields() {
        // only name changed -> no schedule / prompt keys
        val nameOnly = CronWrite.updateChanges("旧名", "0 9 * * *", "旧提示", " 新名 ", "0 9 * * *", "旧提示")!!
        assertEquals(setOf("name"), nameOnly.keys().asSequence().toSet())
        assertEquals("新名", nameOnly.getString("name"))

        val promptOnly = CronWrite.updateChanges("旧名", "0 9 * * *", "旧提示", "旧名", "0 9 * * *", " 新提示 ")!!
        assertEquals(setOf("prompt"), promptOnly.keys().asSequence().toSet())
        assertEquals("新提示", promptOnly.getString("prompt"))

        val scheduleOnly = CronWrite.updateChanges("旧名", "0 9 * * *", "旧提示", "旧名", " 0   18 * * * ", "旧提示")!!
        assertEquals(setOf("schedule"), scheduleOnly.keys().asSequence().toSet())
        assertEquals("0 18 * * *", scheduleOnly.getString("schedule"))
    }

    @Test
    fun updateChanges_returnsNullWhenNothingChangedAndHandlesWhitespace() {
        assertNull(CronWrite.updateChanges("名", "0 9 * * *", "提示", " 名 ", " 0 9 * * * ", " 提示 "))
        val all = CronWrite.updateChanges("a", "0 9 * * *", "p", "b", "0 18 * * *", "q")!!
        assertEquals(setOf("name", "prompt", "schedule"), all.keys().asSequence().toSet())
        assertEquals("b", all.getString("name"))
        assertEquals("q", all.getString("prompt"))
        assertEquals("0 18 * * *", all.getString("schedule"))
    }

    @Test
    fun updateBody_wrapsChangesUnderUpdates() {
        val changes = JSONObject().put("name", "新名")
        val body = CronWrite.updateBody(changes)
        assertEquals(setOf("updates"), body.keys().asSequence().toSet())
        assertEquals("新名", body.getJSONObject("updates").getString("name"))
        assertEquals(1, body.getJSONObject("updates").length())
    }

    // ------------------------------------------------------------ form validation

    @Test
    fun validateCreate_matchesWebRules() {
        assertEquals("提示词不能为空", CronWrite.validateCreate("0 9 * * *", "  "))
        assertEquals("日程和提示词都要填", CronWrite.validateCreate("  ", "做事"))
        assertEquals(CronSchedule.INVALID_SCHEDULE, CronWrite.validateCreate("0 9 * *", "做事"))
        assertNull(CronWrite.validateCreate("0 9 * * *", "做事"))
    }

    @Test
    fun validateEdit_skipsScheduleCheckWhenUnchangedDisplayText() {
        // 旧接口只有显示文本：不改日程就不校验
        assertNull(CronWrite.validateEdit("每天 09:00", "每天 09:00", "提示"))
        assertEquals(CronSchedule.INVALID_SCHEDULE, CronWrite.validateEdit("每天 09:00", "0 9 * *", "提示"))
        assertNull(CronWrite.validateEdit("每天 09:00", "0 9 * * *", "提示"))
        assertEquals("提示词不能为空", CronWrite.validateEdit("0 9 * * *", "0 9 * * *", ""))
    }

    // ------------------------------------------------------------ actions / labels

    @Test
    fun cronActions_pathsAndKinds() {
        assertEquals(setOf("pause", "resume", "trigger", "cancel"), CronActions.KINDS)
        assertTrue(CronActions.ALL.contains("delete"))
        assertEquals("/api/cron/jobs/j1/pause", CronActions.path(" j1 ", "pause"))
        assertEquals("/api/cron/jobs/j1/resume", CronActions.path("j1", "resume"))
        assertEquals("/api/cron/jobs/j1/trigger", CronActions.path("j1", "trigger"))
        assertEquals("/api/cron/jobs/j1/cancel", CronActions.path("j1", "cancel"))
        assertEquals("/api/cron/jobs/j1", CronActions.path("j1", "delete"))
        assertTrue(HubApi.CRON_ACTIONS.contains("cancel"))
        assertTrue(HubApi.CRON_ACTIONS.contains("trigger"))
    }

    @Test
    fun cronActions_labelsAndConfirmTexts() {
        assertEquals("暂停任务", CronActions.label("pause"))
        assertEquals("恢复任务", CronActions.label("resume"))
        assertEquals("立即触发", CronActions.label("trigger"))
        assertEquals("取消运行", CronActions.label("cancel"))
        assertEquals("删除任务", CronActions.label("delete"))
        assertEquals("确认取消运行", CronActions.confirmLabel("cancel"))
        assertEquals("确认删除", CronActions.confirmLabel("delete"))
        assertTrue(CronActions.confirmMessage("cancel", "早报").contains("早报"))
        assertTrue(CronActions.confirmMessage("cancel", "早报").contains("取消"))
        assertTrue(CronActions.confirmMessage("delete", "早报").contains("不可恢复"))
        assertEquals("已暂停定时任务", CronActions.doneMessage("pause"))
        assertEquals("已恢复定时任务", CronActions.doneMessage("resume"))
        assertEquals("已触发定时任务", CronActions.doneMessage("trigger"))
        assertEquals("已删除定时任务", CronActions.doneMessage("delete"))
    }

    @Test
    fun cancelToast_readsCancelledFlag() {
        assertEquals("已取消正在进行的运行", CronActions.cancelToast(JSONObject().put("cancelled", true)))
        assertEquals("当前没有正在运行的任务", CronActions.cancelToast(JSONObject().put("cancelled", false)))
        assertEquals("当前没有正在运行的任务", CronActions.cancelToast(JSONObject()))
    }

    @Test
    fun runStatusLabel_mapsGatewayStates() {
        assertEquals("已完成", CronActions.runStatusLabel("COMPLETED"))
        assertEquals("已完成", CronActions.runStatusLabel("success"))
        assertEquals("失败", CronActions.runStatusLabel("FAILED"))
        assertEquals("失败", CronActions.runStatusLabel("TIMEOUT"))
        assertEquals("已取消", CronActions.runStatusLabel("CANCELLED"))
        assertEquals("运行中", CronActions.runStatusLabel("RUNNING"))
        assertEquals("运行中", CronActions.runStatusLabel("in_progress"))
        assertEquals("记录", CronActions.runStatusLabel(""))
        assertEquals("QUEUED", CronActions.runStatusLabel("QUEUED"))
    }

    // ------------------------------------------------------------ runs parsing

    @Test
    fun parseRuns_readsSummaryAndOutputFallbacks() {
        val body = """
            {"runs":[
              {"summary":"早报已发送","output":"输出内容","timestamp":1800000100.0,"status":"COMPLETED","message_count":3},
              {"title":"FAILED · 网络错误","error":"连接超时","started_at":1798624800.0,"job_id":"j1"},
              {"id":"r3","is_active":true,"created_at":1800000200000,"preview":"正在执行"}
            ]}
        """.trimIndent()
        val runs = CronJson.parseRuns(body)
        assertEquals(3, runs.size)
        assertEquals("早报已发送", runs[0].title)
        assertEquals("输出内容", runs[0].preview)
        assertEquals("已完成", runs[0].statusLabel)
        assertEquals(1_800_000_100_000L, runs[0].startedAt)
        assertEquals(3, runs[0].messageCount)

        assertEquals("FAILED · 网络错误", runs[1].title)
        assertEquals("连接超时", runs[1].preview)
        assertEquals("失败", runs[1].statusLabel)
        assertEquals(1_798_624_800_000L, runs[1].startedAt)

        assertEquals("r3", runs[2].id)
        assertEquals("RUNNING", runs[2].status)
        assertEquals("运行中", runs[2].statusLabel)
        assertEquals(1_800_000_200_000L, runs[2].startedAt)
    }

    @Test
    fun parseRuns_statusDerivedFromTitleWhenMissing() {
        val runs = CronJson.parseRuns("""[{"title":"COMPLETED · 早报","preview":"摘要"}]""")
        assertEquals(1, runs.size)
        assertEquals("COMPLETED", runs[0].status)
        assertEquals("已完成", runs[0].statusLabel)
        assertEquals("摘要", runs[0].preview)
        assertNotNull(CronJson.parseRuns("""{"runs":[]}"""))
        assertTrue(CronJson.parseRuns("bad json").isEmpty())
    }
}
