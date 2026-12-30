package com.tangxy.agenthub

import com.tangxy.agenthub.data.GitFileChange
import com.tangxy.agenthub.data.GitReviewJson
import com.tangxy.agenthub.data.GitReviewListing
import com.tangxy.agenthub.data.GitWrite
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave14DataTest {

    // ------------------------------------------------------------ action / verb mapping

    @Test
    fun actionFor_togglesStageAndUnstage() {
        assertEquals("stage", GitWrite.actionFor(staged = false))
        assertEquals("unstage", GitWrite.actionFor(staged = true))
        // staged 切换：unstaged → stage → staged → unstage → unstaged
        var staged = false
        val first = GitWrite.actionFor(staged)
        staged = true
        val second = GitWrite.actionFor(staged)
        staged = false
        val third = GitWrite.actionFor(staged)
        assertEquals(listOf("stage", "unstage", "stage"), listOf(first, second, third))
    }

    @Test
    fun verbFor_mapsAllActionsToChinese() {
        assertEquals("暂存", GitWrite.verbFor("stage"))
        assertEquals("取消暂存", GitWrite.verbFor("unstage"))
        assertEquals("提交", GitWrite.verbFor("commit"))
        assertEquals("推送", GitWrite.verbFor("push"))
        assertEquals("操作", GitWrite.verbFor("revert"))
    }

    // ------------------------------------------------------------ request bodies

    @Test
    fun fileBody_hasPathAndFileOnly() {
        val body = GitWrite.fileBody("  D:/repo  ", "src/合同.txt")
        assertEquals(setOf("path", "file"), body.keys().asSequence().toSet())
        assertEquals("D:/repo", body.getString("path"))
        assertEquals("src/合同.txt", body.getString("file"))
    }

    @Test
    fun fileBody_keepsEmptyFileAsIs() {
        val body = GitWrite.fileBody("D:/repo", "")
        assertEquals("", body.getString("file"))
        assertEquals("D:/repo", body.getString("path"))
    }

    @Test
    fun commitBody_trimsPathAndMessageAndCarriesPushFlag() {
        val withPush = GitWrite.commitBody(" D:/repo ", "  修复登录超时\n第二行  ", push = true)
        assertEquals(setOf("path", "message", "push"), withPush.keys().asSequence().toSet())
        assertEquals("D:/repo", withPush.getString("path"))
        assertEquals("修复登录超时\n第二行", withPush.getString("message"))
        assertTrue(withPush.getBoolean("push"))

        val noPush = GitWrite.commitBody("D:/repo", "msg", push = false)
        assertFalse(noPush.getBoolean("push"))
    }

    @Test
    fun pathBody_hasOnlyPath() {
        val body = GitWrite.pathBody("  /tmp/demo.git ")
        assertEquals(setOf("path"), body.keys().asSequence().toSet())
        assertEquals("/tmp/demo.git", body.getString("path"))
        // serialized form stays a JSON object with a boolean push when used by commit
        val parsed = JSONObject(GitWrite.commitBody("D:/r", "m", true).toString())
        assertEquals(true, parsed.get("push"))
    }

    // ------------------------------------------------------------ commit validation

    @Test
    fun commitValidation_requiresMessageThenFiles() {
        val files = listOf(GitFileChange("a.txt"))
        assertEquals("请先填写提交说明", GitWrite.commitValidation("", files))
        assertEquals("请先填写提交说明", GitWrite.commitValidation("   \n\t ", files))
        assertEquals("请先填写提交说明", GitWrite.commitValidation("  ", emptyList()))
        assertEquals("没有可提交的改动", GitWrite.commitValidation("feat: x", emptyList()))
        assertNull(GitWrite.commitValidation("feat: x", files))
    }

    // ------------------------------------------------------------ success predicate (ok === true)

    @Test
    fun isOk_requiresStrictBooleanTrue() {
        assertTrue(GitWrite.isOk("""{"ok":true}"""))
        assertTrue(GitWrite.isOk("""{"ok":true,"path":"D:/r"}"""))
        assertFalse(GitWrite.isOk("""{"ok":false}"""))
        assertFalse(GitWrite.isOk("""{"ok":"true"}"""))
        assertFalse(GitWrite.isOk("""{"ok":1}"""))
        assertFalse(GitWrite.isOk("{}"))
        assertFalse(GitWrite.isOk("null"))
        assertFalse(GitWrite.isOk(""))
        assertFalse(GitWrite.isOk(null))
        assertFalse(GitWrite.isOk("not json"))
        assertFalse(GitWrite.isOk("""{"ok":true"""))
    }

    // ------------------------------------------------------------ error extraction

    @Test
    fun errorDetail_readsDetailStringDetailObjectAndError() {
        assertEquals("nothing to commit", GitWrite.errorDetail("""{"detail":"nothing to commit"}"""))
        assertEquals("spaced", GitWrite.errorDetail("""{"detail":"  spaced  "}"""))
        assertEquals("仓库路径不存在", GitWrite.errorDetail("""{"detail":{"message":"仓库路径不存在"}}"""))
        assertTrue(GitWrite.errorDetail("""{"detail":{"code":"route_not_allowed"}}""")!!.contains("route_not_allowed"))
        assertEquals("route_not_allowed", GitWrite.errorDetail("""{"error":"route_not_allowed"}"""))
        assertEquals("bad path", GitWrite.errorDetail("""{"error":"bad path"}"""))
        assertEquals("detail wins", GitWrite.errorDetail("""{"detail":"detail wins","error":"e"}"""))
        assertEquals("422", GitWrite.errorDetail("""{"detail":422}"""))
    }

    @Test
    fun errorDetail_returnsNullWhenMissingOrMalformed() {
        assertNull(GitWrite.errorDetail(null))
        assertNull(GitWrite.errorDetail(""))
        assertNull(GitWrite.errorDetail("{}{"))
        assertNull(GitWrite.errorDetail("""{"detail":null,"error":""}"""))
        assertNull(GitWrite.errorDetail("""{"detail":"   "}"""))
        assertNull(GitWrite.errorDetail("""["not","object"]"""))
        assertNull(GitWrite.errorDetail("plain text error"))
    }

    @Test
    fun errorCodeOf_extractsHubErrorCode() {
        assertEquals("route_not_allowed", GitWrite.errorCodeOf("""{"error":"route_not_allowed"}"""))
        assertEquals("bad_origin", GitWrite.errorCodeOf("""{"error":" bad_origin "}"""))
        assertNull(GitWrite.errorCodeOf("""{"error":""}"""))
        assertNull(GitWrite.errorCodeOf("""{"detail":"x"}"""))
        assertNull(GitWrite.errorCodeOf("not json"))
        assertNull(GitWrite.errorCodeOf(null))
    }

    // ------------------------------------------------------------ Chinese failure reasons

    @Test
    fun failureReason_mapsHttpCodesToChinese() {
        assertEquals("登录已失效，请重新登录", GitWrite.failureReason(401, """{"detail":"x"}"""))
        assertEquals("电脑端 Hub 未允许该操作（route_not_allowed）", GitWrite.failureReason(403, """{"error":"route_not_allowed"}"""))
        assertEquals("请求被电脑拒绝（来源校验失败），请确认客户端版本", GitWrite.failureReason(403, """{"error":"bad_origin"}"""))
        assertEquals("Access denied", GitWrite.failureReason(403, """{"detail":"Access denied"}"""))
        assertEquals("没有权限访问该仓库（403）", GitWrite.failureReason(403, null))
        assertEquals("接口不存在（404），电脑端 Hub 可能版本较旧", GitWrite.failureReason(404, """{"detail":"Not Found"}"""))
        assertEquals("接口不存在（404），电脑端 Hub 可能版本较旧", GitWrite.failureReason(404, null))
        assertEquals("仓库不存在", GitWrite.failureReason(404, """{"detail":"仓库不存在"}"""))
        assertEquals("nothing to commit", GitWrite.failureReason(422, """{"detail":"nothing to commit"}"""))
        assertEquals("仓库不存在", GitWrite.failureReason(400, """{"detail":"仓库不存在"}"""))
        assertEquals("请求失败（HTTP 500）", GitWrite.failureReason(500, "<html>boom</html>"))
        assertEquals("内部错误", GitWrite.failureReason(500, """{"error":"内部错误"}"""))
        assertEquals("操作太频繁，请稍后再试", GitWrite.failureReason(429, null))
        assertEquals("电脑上的 Hermes 服务没有运行，请先启动", GitWrite.failureReason(502, null))
        assertEquals("电脑上的 Hermes 服务暂时不可用，请稍后重试", GitWrite.failureReason(503, """{"detail":"down"}"""))
        assertEquals("连不上电脑", GitWrite.failureReason(null, null))
    }

    @Test
    fun failureMessage_includesVerbTargetAndReason() {
        val staged = GitWrite.failureMessage("stage", 400, """{"detail":"路径不在仓库内"}""", "src/a.txt")
        assertEquals("暂存「src/a.txt」失败：路径不在仓库内", staged)
        val unstaged = GitWrite.failureMessage("unstage", 401, null, "a.txt")
        assertEquals("取消暂存「a.txt」失败：登录已失效，请重新登录", unstaged)
        val commit = GitWrite.failureMessage("commit", 400, """{"detail":"nothing to commit"}""")
        assertEquals("提交失败：nothing to commit", commit)
        val push = GitWrite.failureMessage("push", 400, """{"detail":"no upstream"}""")
        assertEquals("推送失败：no upstream", push)
    }

    @Test
    fun failureMessage_2xxWithoutOkTrueIsExplicit() {
        assertEquals("提交失败：后端未返回 ok", GitWrite.failureMessage("commit", 200, "{}"))
        assertEquals("暂存「a.txt」失败：后端未返回 ok", GitWrite.failureMessage("stage", 200, """{"ok":false}""", "a.txt"))
        assertEquals("推送失败：后端未返回 ok", GitWrite.failureMessage("push", 204, ""))
    }

    @Test
    fun failureMessage_truncatesTo260Chars() {
        val long = "x".repeat(500)
        val msg = GitWrite.failureMessage("commit", 400, JSONObject().put("detail", long).toString())
        assertEquals(GitWrite.MAX_ERROR_CHARS, msg.length)
        assertTrue(msg.startsWith("提交失败：xxx"))
    }

    // ------------------------------------------------------------ optimistic staged toggle

    @Test
    fun applyStaged_flipsOnlyMatchingFileAndKeepsRest() {
        val listing = GitReviewListing(
            files = listOf(
                GitFileChange("a.txt", added = 3, removed = 1, status = "M", staged = false),
                GitFileChange("b.txt", added = 2, removed = 0, status = "A", staged = true),
            ),
            base = "main",
        )
        val staged = GitWrite.applyStaged(listing, "a.txt", true)
        assertTrue(staged.files[0].staged)
        assertEquals(3, staged.files[0].added)
        assertEquals("M", staged.files[0].status)
        assertTrue(staged.files[1].staged)
        assertEquals("main", staged.base)
        assertEquals(2, staged.files.size)

        val unstaged = GitWrite.applyStaged(staged, "b.txt", false)
        assertFalse(unstaged.files[1].staged)
        assertTrue(unstaged.files[0].staged)

        val missing = GitWrite.applyStaged(listing, "nope.txt", true)
        assertEquals(listing, missing)
    }

    @Test
    fun stagedToggle_roundTripsWithParsedListing() {
        val parsed = GitReviewJson.parseList(
            """{"files":[{"path":"a.txt","added":1,"removed":0,"status":"M","staged":false}],"base":"HEAD"}"""
        )!!
        assertEquals("stage", GitWrite.actionFor(parsed.files[0].staged))
        val afterStage = GitWrite.applyStaged(parsed, "a.txt", true)
        assertEquals("unstage", GitWrite.actionFor(afterStage.files[0].staged))
        val afterUnstage = GitWrite.applyStaged(afterStage, "a.txt", false)
        assertEquals("stage", GitWrite.actionFor(afterUnstage.files[0].staged))
        assertEquals(false, afterUnstage.files[0].staged)
    }
}
