package com.tangxy.agenthub

import com.tangxy.agenthub.data.ActiveProfile
import com.tangxy.agenthub.data.CronJson
import com.tangxy.agenthub.data.CronRun
import com.tangxy.agenthub.data.CronSchedule
import com.tangxy.agenthub.data.DraftMigration
import com.tangxy.agenthub.data.DraftMigrator
import com.tangxy.agenthub.data.DraftStore
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.HostRepository
import com.tangxy.agenthub.data.Profiles
import com.tangxy.agenthub.data.Skills
import com.tangxy.agenthub.data.StringStore
import com.tangxy.agenthub.net.SessionCreate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave5DataTest {

    // ------------------------------------------------------------ cron schedule validation

    @Test
    fun cronSchedule_acceptsFiveAndSixFieldExpressions() {
        assertTrue(CronSchedule.isValid("0 9 * * *"))
        assertTrue(CronSchedule.isValid("*/15 8-18 * * 1-5"))
        assertTrue(CronSchedule.isValid("0 0 9 * * *"))
        assertTrue(CronSchedule.isValid("  0   9 * * *  ")) // normalized whitespace
        assertEquals("0 9 * * *", CronSchedule.normalize("0   9\t*\n* *"))
    }

    @Test
    fun cronSchedule_rejectsWrongSegmentCountOrCharacters() {
        assertFalse(CronSchedule.isValid(""))
        assertFalse(CronSchedule.isValid("   "))
        assertFalse(CronSchedule.isValid("0 9 * *")) // 4 fields
        assertFalse(CronSchedule.isValid("0 0 9 * * * *")) // 7 fields
        assertFalse(CronSchedule.isValid("0 9 * * * && rm -rf /"))
        assertFalse(CronSchedule.isValid("0 9 * * 星期")) // non-ASCII letters
        assertNotNull(CronSchedule.errorMessage(""))
        assertNotNull(CronSchedule.errorMessage("0 9 * *"))
        assertNull(CronSchedule.errorMessage("0 9 * * *"))
    }

    // ------------------------------------------------------------ cron parsing

    @Test
    fun cronJobs_parsesRealGatewayShapeWithObjectSchedule() {
        val body = """
            [
              {
                "id": "c84682d8c34b",
                "name": "每日技能备份",
                "prompt": "运行备份脚本",
                "schedule": {"kind": "cron", "expr": "0 18 * * *", "display": "0 18 * * *"},
                "schedule_display": "0 18 * * *",
                "enabled": true,
                "state": "scheduled",
                "paused_at": null,
                "next_run_at": "2026-12-30T18:00:00+08:00",
                "last_run_at": "2026-12-29T20:02:10.218781+08:00",
                "last_status": "ok",
                "last_error": null,
                "profile": "default"
              },
              {
                "job_id": "job_paused",
                "name": "被暂停的任务",
                "schedule": "0 8 * * *",
                "enabled": true,
                "state": "paused",
                "paused_at": "2026-12-01T00:00:00+08:00"
              }
            ]
        """.trimIndent()
        val jobs = CronJson.parseJobs(body)
        assertEquals(2, jobs.size)
        val first = jobs[0]
        assertEquals("c84682d8c34b", first.id)
        assertEquals("每日技能备份", first.name)
        assertEquals("0 18 * * *", first.schedule)
        assertTrue(first.enabled)
        assertFalse(first.isPaused)
        assertEquals("已启用", first.statusLabel)
        assertTrue(first.canPause)
        assertEquals("2026-12-30 18:00", CronJson.displayTime(first.nextRunAt))
        assertEquals("ok", first.lastStatus)

        val paused = jobs[1]
        assertEquals("job_paused", paused.id) // job_id fallback
        assertEquals("0 8 * * *", paused.schedule) // string schedule
        assertTrue(paused.isPaused)
        assertEquals("已暂停", paused.statusLabel)
        assertFalse(paused.canPause)
        assertTrue(paused.canResume)
    }

    @Test
    fun cronJobs_parsesWrappedObjectAndEmptyFallbacks() {
        val body = """{"jobs":[{"id":"j1","name":"","schedule":{"expr":"0 0 * * *"},"enabled":false,"state":"disabled"}]}"""
        val jobs = CronJson.parseJobs(body)
        assertEquals(1, jobs.size)
        assertEquals("未命名任务", jobs[0].name)
        assertEquals("0 0 * * *", jobs[0].schedule)
        assertEquals("已停用", jobs[0].statusLabel)
        assertTrue(jobs[0].canResume)
        assertTrue(CronJson.parseJobs("").isEmpty())
        assertTrue(CronJson.parseJobs("{\"jobs\":[]}").isEmpty())
    }

    @Test
    fun cronRuns_acceptsBareArrayAndRunsObject() {
        val bare = """
            [
              {"job_id":"job_1","started_at":1800000000.0,"status":"ok"},
              {"id":"r2","title":"COMPLETED · 生成日报","preview":"完成了日报","source":"cron_output","started_at":1798545730.0,"message_count":3}
            ]
        """.trimIndent()
        val runs = CronJson.parseRuns(bare)
        assertEquals(2, runs.size)
        assertEquals("ok", runs[0].status)
        assertEquals(1800000000_000L, runs[0].startedAt)
        assertEquals("COMPLETED", runs[1].status) // derived from title since status missing
        assertEquals("完成了日报", runs[1].preview)
        assertEquals(3, runs[1].messageCount)
        assertEquals(1798545730_000L, runs[1].startedAt)

        val wrapped = """{"runs":[{"id":"x","title":"FAILED · 出错","preview":"boom","started_at":1798545730.0}]}"""
        val wrappedRuns = CronJson.parseRuns(wrapped)
        assertEquals(1, wrappedRuns.size)
        assertEquals("FAILED", wrappedRuns[0].status)
        assertTrue(CronJson.parseRuns("[]").isEmpty())
        assertEquals(emptyList<CronRun>(), CronJson.parseRuns("{\"runs\":[]}"))
    }

    // ------------------------------------------------------------ profiles + persistence

    @Test
    fun profiles_parsesRealPayloadAndToleratesNulls() {
        val body = """
            {"profiles":[
              {"name":"default","display_name":"内容创作","is_default":true,"gateway_running":true,"skill_count":377},
              {"name":"dsh-bridge","display_name":"","is_default":false,"gateway_running":false},
              {"name":"","display_name":"bad"},
              {"name":"default","display_name":"重复"}
            ]}
        """.trimIndent()
        val list = Profiles.parse(body)
        assertEquals(2, list.size)
        assertEquals("default", list[0].name)
        assertEquals("内容创作", list[0].title)
        assertTrue(list[0].isDefault)
        assertTrue(list[0].gatewayRunning)
        assertEquals("dsh-bridge", list[1].name)
        assertEquals("dsh-bridge", list[1].title) // blank display_name falls back to name
        assertFalse(list[1].gatewayRunning)

        // Bare array is also accepted.
        assertEquals(1, Profiles.parse("""[{"name":"work"}]""").size)
        assertTrue(Profiles.parse("{}").isEmpty())
    }

    @Test
    fun profileSwitch_persistsActiveProfileForCurrentHostOnly() {
        val backing = MemoryStringStore()
        val repo = HostRepository(backing)
        repo.addOrUpdate(HostEntry(id = "srv_a", name = "A", url = "http://10.0.2.2:9119", profile = "default"))
        repo.addOrUpdate(HostEntry(id = "srv_b", name = "B", url = "http://10.0.2.3:9119", profile = "default"))
        repo.setCurrent("srv_a")

        val updated = ActiveProfile.switchTo(repo, "srv_a", "dsh-bridge")
        assertNotNull(updated)
        assertEquals("dsh-bridge", updated?.profile)

        // New repository instance over the same backing store (simulates app restart).
        val fresh = HostRepository(backing)
        assertEquals("dsh-bridge", fresh.currentHost()?.profile)
        assertEquals("default", fresh.load().first { it.id == "srv_b" }.profile)
        assertEquals("srv_a", fresh.currentId())

        // Blank profile falls back to default; unknown host is a no-op.
        assertEquals("default", repo.setProfile("srv_b", "   ")?.profile)
        assertNull(repo.setProfile("missing", "work"))
        assertNull(ActiveProfile.switchTo(repo, "", "work"))
    }

    // ------------------------------------------------------------ skills

    @Test
    fun skills_parsesListWithNullCategoryAndSorts() {
        val body = """
            [
              {"name":"zeta","description":"写合同","category":null,"locked":false,"enabled":true,"usage":2,"provenance":"agent"},
              {"name":"alpha","description":"检索判例","category":"legal","locked":true,"enabled":true,"usage":9},
              {"name":"disabled-one","description":"旧技能","category":"legal","locked":false,"enabled":false,"usage":50},
              {"name":"","description":"skip me"},
              {"name":"beta","description":"PPT 汇报","category":"creative","enabled":true,"usage":2}
            ]
        """.trimIndent()
        val list = Skills.parseList(body)
        assertEquals(4, list.size)
        val zeta = list.first { it.name == "zeta" }
        assertEquals("", zeta.category)
        assertTrue(zeta.enabled)
        assertFalse(zeta.locked)
        assertEquals(2, zeta.usage)

        val sorted = Skills.sort(list)
        assertEquals(listOf("alpha", "beta", "zeta", "disabled-one"), sorted.map { it.name })
        assertTrue(Skills.parseList("[]").isEmpty())
        assertTrue(Skills.parseList("not json").isEmpty())
    }

    @Test
    fun skills_searchMatchesNameDescriptionAndCategoryLocally() {
        val list = Skills.parseList(
            """
            [
              {"name":"academic-pptx","description":"学术汇报","category":"slides","enabled":true,"usage":1},
              {"name":"codex","description":"Delegate coding","category":"autonomous","enabled":true,"usage":6},
              {"name":"diagram","description":"架构图","category":"creative","enabled":false,"usage":0}
            ]
            """.trimIndent()
        )
        assertEquals(listOf("academic-pptx"), Skills.search(list, "ACADEMIC").map { it.name })
        assertEquals(listOf("codex"), Skills.search(list, "coding").map { it.name })
        assertEquals(listOf("codex"), Skills.search(list, "autonomous").map { it.name })
        assertEquals(listOf("diagram"), Skills.search(list, "架构").map { it.name })
        assertEquals(3, Skills.search(list, "  ").size)
        assertTrue(Skills.search(list, "不存在的词").isEmpty())
    }

    @Test
    fun skills_contentParsesAndTruncates() {
        val body = JSONObject().put("name", "demo").put("content", "# 标题\n正文").toString()
        assertEquals("# 标题\n正文", Skills.parseContent(body))
        assertEquals("plain text", Skills.parseContent("plain text"))
        assertEquals("", Skills.parseContent("{\"name\":\"demo\"}"))

        val long = "x".repeat(Skills.MAX_CONTENT_CHARS + 5)
        val (shown, truncated) = Skills.truncate(long)
        assertTrue(truncated)
        assertEquals(Skills.MAX_CONTENT_CHARS, shown.length)
        val (short, truncatedShort) = Skills.truncate("hello")
        assertFalse(truncatedShort)
        assertEquals("hello", short)
    }

    // ------------------------------------------------------------ draft migration + session.create parsing

    @Test
    fun draftMigration_movesNewDraftToSessionAndClearsIt() {
        val store = DraftStore(MemoryStringStore())
        store.save("srv_a", "default", DraftMigrator.NEW_DRAFT, "分享来的草稿")
        val result = DraftMigrator.migrateNewDraft(store, "srv_a", "default", "s_new")
        assertEquals(DraftMigration.Migrated("分享来的草稿"), result)
        assertEquals("分享来的草稿", store.load("srv_a", "default", "s_new"))
        assertEquals("", store.load("srv_a", "default", DraftMigrator.NEW_DRAFT))
        // Nothing to migrate on the next new session.
        assertEquals(DraftMigration.None, DraftMigrator.migrateNewDraft(store, "srv_a", "default", "s_new2"))
    }

    @Test
    fun draftMigration_appendsToExistingTargetDraft() {
        val store = DraftStore(MemoryStringStore())
        store.save("srv_a", "default", "s_1", "已有内容")
        store.save("srv_a", "default", DraftMigrator.NEW_DRAFT, "新内容")
        val result = DraftMigrator.migrateNewDraft(store, "srv_a", "default", "s_1")
        assertEquals(DraftMigration.Migrated("已有内容\n\n新内容"), result)
        assertEquals("", store.load("srv_a", "default", DraftMigrator.NEW_DRAFT))
    }

    @Test
    fun draftMigration_keepsNewDraftWhenWriteFails() {
        val backing = object : StringStore {
            val inner = MemoryStringStore()
            override fun get(key: String): String? = inner.get(key)
            override fun put(key: String, value: String): Boolean {
                if (key.endsWith("|s_bad")) throw IllegalStateException("storage full")
                return inner.put(key, value)
            }
            override fun remove(key: String): Boolean {
                return inner.remove(key)
            }
        }
        val store = DraftStore(backing)
        store.save("srv_a", "default", DraftMigrator.NEW_DRAFT, "不能丢")
        val result = DraftMigrator.migrateNewDraft(store, "srv_a", "default", "s_bad")
        assertEquals(DraftMigration.Failed, result)
        // Original __new__ draft is retained; no auto-send or loss.
        assertEquals("不能丢", store.load("srv_a", "default", DraftMigrator.NEW_DRAFT))
    }

    @Test
    fun sessionCreate_parsesSessionIdWithStoredFallback() {
        assertEquals(
            "s_4f1c8a2b",
            SessionCreate.parseSessionId(JSONObject().put("session_id", "s_4f1c8a2b")),
        )
        assertEquals(
            "local-123",
            SessionCreate.parseSessionId(JSONObject().put("session_id", "").put("stored_session_id", "local-123")),
        )
        assertNull(SessionCreate.parseSessionId(JSONObject()))
        assertNull(SessionCreate.parseSessionId(JSONObject().put("session_id", "   ")))
    }

    @Test
    fun parseSessions_nullTitleFallsBackToUnnamed() {
        val body = """{"sessions":[{"id":"s_new","title":null,"preview":null,"last_active_at":1798558500.0}]}"""
        val items = com.tangxy.agenthub.data.HubApi.parseSessions(body)
        assertEquals(1, items.size)
        assertEquals("未命名会话", items[0].title)
        assertEquals("", items[0].preview)
    }
}
