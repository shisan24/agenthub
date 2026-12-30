package com.tangxy.agenthub

import com.tangxy.agenthub.data.ChatMessage
import com.tangxy.agenthub.data.ChatStore
import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.data.HubException
import com.tangxy.agenthub.data.ModelChoice
import com.tangxy.agenthub.data.ModelOptions
import com.tangxy.agenthub.data.MutateOp
import com.tangxy.agenthub.data.MutationFence
import com.tangxy.agenthub.data.MutationSnapshot
import com.tangxy.agenthub.data.ReasoningChoice
import com.tangxy.agenthub.data.SessionExport
import com.tangxy.agenthub.data.SessionOps
import com.tangxy.agenthub.net.GatewayCapabilities
import com.tangxy.agenthub.net.GatewayRpcException
import com.tangxy.agenthub.net.dispatchResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class Wave11DataTest {

    private val noCookies = object : okhttp3.CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
        override fun loadForRequest(url: HttpUrl): List<Cookie> = emptyList()
    }

    // ------------------------------------------------------------ payload builders

    @Test
    fun compressPayload_emptyAndFocus() {
        assertEquals(0, SessionOps.compressPayload().length())
        assertEquals(0, SessionOps.compressPayload("   ").length())
        val p = SessionOps.compressPayload("  付款条款 ")
        assertEquals("付款条款", p.getString("focus"))
        assertEquals(1, p.length())
    }

    @Test
    fun branchPayload_isEmptyObject() {
        assertEquals(0, SessionOps.branchPayload().length())
    }

    @Test
    fun rewindPayload_usesPositiveIntegerRowId() {
        val p = SessionOps.rewindPayload(1842L)
        assertEquals(1, p.length())
        val v = p.get("target_message_id")
        assertTrue("expected integer JSON value, got $v", v is Number)
        assertEquals(1842L, (v as Number).toLong())
        assertTrue(runCatching { SessionOps.rewindPayload(0L) }.isFailure)
        assertTrue(runCatching { SessionOps.rewindPayload(-3L) }.isFailure)
    }

    @Test
    fun modelPayload_includesProviderOnlyWhenPresent() {
        val withProvider = SessionOps.modelPayload(" claude-sonnet-4.5 ", " anthropic ")
        assertEquals("claude-sonnet-4.5", withProvider.getString("model"))
        assertEquals("anthropic", withProvider.getString("provider"))
        val noProvider = SessionOps.modelPayload("gpt-5", "  ")
        assertEquals("gpt-5", noProvider.getString("model"))
        assertFalse(noProvider.has("provider"))
        assertTrue(runCatching { SessionOps.modelPayload("  ") }.isFailure)
    }

    @Test
    fun reasoningPayload_offMapsToNoneAndDefaultIsExplicitNull() {
        assertEquals("high", SessionOps.reasoningPayload("high").getString("effort"))
        assertEquals("none", SessionOps.reasoningPayload("off").getString("effort"))
        assertEquals("none", SessionOps.reasoningPayload("disabled").getString("effort"))
        val dflt = SessionOps.reasoningPayload("")
        assertTrue(dflt.has("effort"))
        assertTrue(dflt.isNull("effort"))
        val nullIn = SessionOps.reasoningPayload(null)
        assertTrue(nullIn.has("effort"))
        assertTrue(nullIn.isNull("effort"))
        assertEquals("medium", SessionOps.reasoningPayload(" MEDIUM ").getString("effort"))
    }

    @Test
    fun reasoningChoices_matchWebLevelsAndGatewayNames() {
        assertEquals(listOf("off（关）", "low", "medium", "high"), SessionOps.REASONING_CHOICES.map { it.label })
        assertEquals(listOf("none", "low", "medium", "high"), SessionOps.REASONING_CHOICES.map { it.wire })
        assertEquals("off（关）", SessionOps.reasoningLabel("none"))
        assertEquals("off（关）", SessionOps.reasoningLabel("off"))
        assertEquals("默认", SessionOps.reasoningLabel(""))
        assertEquals("high", SessionOps.reasoningLabel("high"))
    }

    @Test
    fun buildParams_matchesFixtureContract() {
        val fence = MutationFence(12, 7)
        val params = SessionOps.buildParams(
            sessionId = "s_4f1c8a2b",
            requestId = "r_7xk1",
            fence = fence,
            operation = MutateOp.MODEL,
            payload = SessionOps.modelPayload("claude-sonnet-4.5", "anthropic"),
        )
        assertEquals("s_4f1c8a2b", params.getString("session_id"))
        assertEquals("r_7xk1", params.getString("request_id"))
        assertEquals(12, params.getInt("expected_revision"))
        assertEquals(7, params.getInt("expected_generation"))
        assertEquals("model", params.getString("operation"))
        val p = params.getJSONObject("payload")
        assertEquals("claude-sonnet-4.5", p.getString("model"))
        assertEquals("anthropic", p.getString("provider"))
    }

    @Test
    fun mutOpTimeouts_matchContract() {
        assertEquals(180_000L, MutateOp.COMPRESS.timeoutMs)
        assertEquals(30_000L, MutateOp.BRANCH.timeoutMs)
        assertEquals(30_000L, MutateOp.REWIND.timeoutMs)
        assertEquals(20_000L, MutateOp.MODEL.timeoutMs)
        assertEquals(20_000L, MutateOp.REASONING.timeoutMs)
        assertEquals(
            listOf("compress", "branch", "rewind", "model", "reasoning"),
            MutateOp.values().map { it.wire },
        )
    }

    @Test
    fun requestIdsAreUniqueAndNonEmpty() {
        val a = SessionOps.newRequestId()
        val b = SessionOps.newRequestId()
        assertTrue(a.startsWith("r_"))
        assertTrue(a.length in 8..40)
        assertFalse(a == b)
    }

    // ------------------------------------------------------------ fences

    @Test
    fun fence_prefersSnapshotThenFallsBackThenZero() {
        assertEquals(MutationFence(12, 7), SessionOps.fence(MutationSnapshot(12, 7), 99, 88))
        assertEquals(MutationFence(5, 4), SessionOps.fence(null, 5, 4))
        assertEquals(MutationFence(12, 4), SessionOps.fence(MutationSnapshot(12, null), 5, 4))
        assertEquals(MutationFence(5, 7), SessionOps.fence(MutationSnapshot(null, 7), 5, 4))
        assertEquals(MutationFence(0, 0), SessionOps.fence(null, null, null))
        assertEquals(MutationFence(0, 0), SessionOps.fence(MutationSnapshot()))
        val parsed = HubApi.parseMutationSnapshot(
            """{"session_id":"s_1","exists":true,"runtime_revision":12,"runtime_generation":7,"project_id":null}""",
        )
        assertEquals(MutationFence(12, 7), SessionOps.fence(parsed, 1, 1))
    }

    // ------------------------------------------------------------ errors

    @Test
    fun error_409ConflictMapsToRetryPrompt() {
        val viaHttp = SessionOps.errorMessage(MutateOp.MODEL, "会话状态已变化（409），请刷新后重试", httpCode = 409)
        assertTrue(viaHttp.contains("会话状态已变化（409）"))
        assertTrue(viaHttp.contains("请重试"))
        assertTrue(viaHttp.startsWith("切换模型失败："))

        val viaRpc = SessionOps.errorMessage(MutateOp.COMPRESS, "revision_conflict", code = 4001)
        assertTrue(viaRpc.contains("409"))
        assertTrue(viaRpc.contains("请重试"))

        val viaReason = SessionOps.errorMessage(MutateOp.MODEL, "stale_generation", code = 4001, reason = "stale_generation")
        assertTrue(viaReason.contains("409"))
        assertTrue(viaReason.contains("请重试"))
    }

    @Test
    fun error_timeoutIncludesOperationTimeout() {
        val compress = SessionOps.errorMessage(MutateOp.COMPRESS, "请求超时")
        assertTrue(compress.contains("180 秒"))
        assertTrue(compress.contains("后台"))
        val rewind = SessionOps.errorMessage(MutateOp.REWIND, "请求超时")
        assertTrue(rewind.contains("30 秒"))
        assertTrue(rewind.contains("请稍后重试"))
        val model = SessionOps.errorMessage(MutateOp.MODEL, "timeout")
        assertTrue(model.contains("20 秒"))
    }

    @Test
    fun error_notAllowedMapsToRpcNotAllowed() {
        val local = SessionOps.errorMessage(MutateOp.BRANCH, "rpc_not_allowed", code = -32601)
        assertTrue(local.contains("电脑端未允许此操作"))
        assertTrue(local.contains("rpc_not_allowed"))
        val reason = SessionOps.errorMessage(MutateOp.MODEL, "拒绝", reason = "rpc_not_allowed")
        assertTrue(reason.contains("未允许"))
        val forbidden = SessionOps.errorMessage(MutateOp.COMPRESS, "拒", httpCode = 403)
        assertTrue(forbidden.contains("未允许"))
        assertTrue(forbidden.contains("403"))
    }

    @Test
    fun error_busyAuthInvalidParamsAndDefault() {
        assertTrue(SessionOps.errorMessage(MutateOp.REWIND, "session_busy").contains("稍后重试"))
        assertTrue(SessionOps.errorMessage(MutateOp.MODEL, "x", reason = "session_busy").contains("忙"))
        assertTrue(SessionOps.errorMessage(MutateOp.MODEL, "x", httpCode = 401).contains("登录已失效"))
        assertTrue(SessionOps.errorMessage(MutateOp.MODEL, "invalid_params").contains("invalid_params"))
        assertTrue(SessionOps.errorMessage(MutateOp.MODEL, "x", httpCode = 404).contains("不存在"))
        assertTrue(SessionOps.errorMessage(MutateOp.MODEL, "连接已断开").contains("连接已断开"))
        val long = "x".repeat(120)
        val clipped = SessionOps.errorMessage(MutateOp.COMPRESS, long)
        assertTrue(clipped.startsWith("压缩上下文失败："))
        assertTrue(clipped.length < 120)
        assertEquals("分叉为新会话失败，请稍后重试", SessionOps.errorMessage(MutateOp.BRANCH, ""))
    }

    // ------------------------------------------------------------ model options

    @Test
    fun modelOptions_parsesProvidersStringsObjectsAndDedupes() {
        val json = JSONObject(
            """
            {"providers":[
              {"slug":"anthropic","name":"Anthropic","models":["claude-sonnet-4.5",{"id":"claude-opus-4"},{"model":"claude-haiku-4"}]},
              {"slug":"openai","name":"OpenAI","models":["gpt-5",{"id":"gpt-5"},{"name":"  "}]},
              {"name":"OnlyName","models":["m1"]},
              {"slug":"broken"}
            ]}
            """.trimIndent(),
        )
        val choices = ModelOptions.parse(json)
        assertEquals(
            listOf(
                "anthropic|claude-sonnet-4.5",
                "anthropic|claude-opus-4",
                "anthropic|claude-haiku-4",
                "openai|gpt-5",
                "OnlyName|m1",
            ),
            choices.map { it.key },
        )
        assertEquals("Anthropic · claude-sonnet-4.5", choices.first().label)
        assertEquals("OnlyName", choices.last().provider)
    }

    @Test
    fun modelOptions_toleratesEmptyMalformedAndCaps() {
        assertTrue(ModelOptions.parse(null).isEmpty())
        assertTrue(ModelOptions.parse(JSONObject()).isEmpty())
        assertTrue(ModelOptions.parse(JSONObject("""{"providers":"nope"}""")).isEmpty())
        val models = (1..250).joinToString(",") { "\"m$it\"" }
        val big = ModelOptions.parse(JSONObject("""{"providers":[{"slug":"p","models":[$models]}]}"""))
        assertEquals(ModelOptions.MAX_CHOICES, big.size)
    }

    @Test
    fun modelChoice_labelAndKey() {
        assertEquals("anthropic|claude", ModelChoice("anthropic", "Anthropic", "claude").key)
        assertEquals("Anthropic · claude", ModelChoice("anthropic", "Anthropic", "claude").label)
        assertEquals("orphan", ModelChoice("", "", "orphan").label)
    }

    // ------------------------------------------------------------ results

    @Test
    fun branchChildId_chainMatchesWeb() {
        val top = JSONObject("""{"session_id":"s1","branched_session_id":"s2"}""")
        assertEquals("s2", SessionOps.branchChildId(top, "s1"))
        val nested = JSONObject("""{"session_id":"s1","result":{"branched_session_id":"s3"}}""")
        assertEquals("s3", SessionOps.branchChildId(nested, "s1"))
        val fallback = JSONObject("""{"session_id":"s4"}""")
        assertEquals("s4", SessionOps.branchChildId(fallback, "s1"))
        assertNull(SessionOps.branchChildId(JSONObject("""{"session_id":"s1"}"""), "s1"))
        assertNull(SessionOps.branchChildId(null, "s1"))
        assertNull(SessionOps.branchChildId(JSONObject(), "s1"))
    }

    @Test
    fun compressNotice_pendingHeadlineTokenLineDefaultAndTruncate() {
        assertEquals(
            "压缩还在后台跑，完成后刷新会话",
            SessionOps.compressNotice(JSONObject("""{"status":"pending"}""")),
        )
        assertEquals(
            "压缩了 12 条消息",
            SessionOps.compressNotice(JSONObject("""{"status":"completed","summary":{"headline":"压缩了 12 条消息","token_line":"tokens 80%"}}""")),
        )
        assertEquals(
            "tokens 80%",
            SessionOps.compressNotice(JSONObject("""{"summary":{"token_line":"tokens 80%"}}""")),
        )
        assertEquals("已请求压缩上下文", SessionOps.compressNotice(JSONObject()))
        assertEquals("已请求压缩上下文", SessionOps.compressNotice(null))
        val long = "长".repeat(100)
        val clipped = SessionOps.compressNotice(JSONObject().put("summary", JSONObject().put("headline", long)))
        assertEquals(80, clipped.length)
        assertEquals(
            "压缩还在后台跑，完成后刷新会话",
            SessionOps.compressNotice(JSONObject("""{"result":{"status":"pending"}}""")),
        )
    }

    @Test
    fun rewindCount_topNestedAndDefault() {
        assertEquals(4, SessionOps.rewindCount(JSONObject("""{"rewound_count":4}""")))
        assertEquals(2, SessionOps.rewindCount(JSONObject("""{"result":{"rewound_count":2}}""")))
        assertEquals(0, SessionOps.rewindCount(JSONObject()))
        assertEquals(0, SessionOps.rewindCount(null))
    }

    // ------------------------------------------------------------ export

    @Test
    fun exportText_formatsRolesAttachmentsAndSkipsReasoning() {
        val msgs = listOf(
            ChatMessage(id = "r1", role = "user", text = "你好\n", attachments = listOf("a.pdf", "b.png"), rowId = 1),
            ChatMessage(id = "r2", role = "assistant", text = "好的，见下：\n1. 付款", reasoning = "内部思考", rowId = 2),
            ChatMessage(id = "r3", role = "assistant", text = "  ", rowId = 3),
        )
        val text = SessionExport.toText("合同审查", msgs)
        val expected = buildString {
            append("会话：合同审查\n")
            append("\n[用户]\n")
            append("[附件] a.pdf、b.png\n")
            append("你好\n")
            append("\n[助手]\n")
            append("好的，见下：\n1. 付款\n")
            append("\n[助手]\n")
        }.trimEnd() + "\n"
        assertEquals(expected, text)
        assertFalse(text.contains("内部思考"))
        assertEquals(text, SessionExport.toText("合同审查", msgs))
    }

    @Test
    fun exportText_emptyMessagesAndBlankTitle() {
        assertEquals("会话：会话\n\n（没有消息）", SessionExport.toText(null, emptyList()))
        assertEquals("会话：会话\n\n（没有消息）", SessionExport.toText("   ", emptyList()))
    }

    // ------------------------------------------------------------ store / ws glue

    @Test
    fun chatStoreResumeParsesModelProviderAndReasoningInfo() {
        val store = ChatStore("s1")
        store.applyResume(
            JSONObject(
                """
                {"session_id":"s1","revision":12,"execution_generation":7,"messages":[],
                 "info":{"title":"合同审查","model":"claude-sonnet-4.5","provider":"anthropic","reasoning_effort":"high"}}
                """.trimIndent(),
            ),
        )
        assertEquals("claude-sonnet-4.5", store.state.model)
        assertEquals("anthropic", store.state.modelProvider)
        assertEquals("high", store.state.reasoningEffort)
        assertEquals("合同审查", store.state.title)
    }

    @Test
    fun dispatchResponse_carriesErrorDataReason() {
        val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
        val waiter = CompletableDeferred<JSONObject>()
        pending["m1"] = waiter
        val frame = JSONObject(
            """{"jsonrpc":"2.0","id":"m1","error":{"code":4001,"message":"revision_conflict","data":{"reason":"revision_conflict","revision":13}}}""",
        )
        dispatchResponse(frame, GatewayCapabilities(), pending)
        val e = runCatching { runBlocking { waiter.await() } }.exceptionOrNull()
        assertNotNull(e)
        assertTrue(e is GatewayRpcException)
        assertEquals(4001, (e as GatewayRpcException).code)
        assertEquals("revision_conflict", e.reason)
    }

    // ------------------------------------------------------------ HubApi HTTP

    @Test
    fun hubApiModelOptions_callsEndpointWithProfileAndParsesProviders() {
        val stub = Stub { line, _, _ ->
            if (line.startsWith("GET /api/model/options?profile=default ")) {
                StubReply(200, """{"providers":[{"slug":"anthropic","name":"Anthropic","models":["claude-sonnet-4.5"]}]}""")
            } else {
                StubReply(404, """{"detail":"not found"}""")
            }
        }
        val api = HubApi(HubApi.buildClient(noCookies))
        try {
            val json = runBlocking { api.modelOptions("http://127.0.0.1:${stub.port}", "default") }
            val choices = ModelOptions.parse(json)
            assertEquals(1, choices.size)
            assertEquals("anthropic", choices[0].provider)
            assertEquals("claude-sonnet-4.5", choices[0].model)
            val req = stub.requests.last()
            assertTrue(req.line.startsWith("GET /api/model/options?"))
            assertTrue(req.line.contains("profile=default"))
            assertEquals("1", req.headers["x-hub-client"])
        } finally {
            stub.close()
        }
    }

    @Test
    fun hubApiMutationSnapshot_returnsRuntimeFence() {
        val stub = Stub { line, _, _ ->
            if (line.startsWith("GET /api/sessions/s_9/mutation-snapshot?profile=default ")) {
                StubReply(200, """{"session_id":"s_9","exists":true,"runtime_revision":12,"runtime_generation":7}""")
            } else {
                StubReply(404, """{"detail":"not found"}""")
            }
        }
        val api = HubApi(HubApi.buildClient(noCookies))
        try {
            val snap = runBlocking { api.mutationSnapshot("http://127.0.0.1:${stub.port}", "default", "s_9") }
            assertEquals(12, snap.revision)
            assertEquals(7, snap.generation)
            assertTrue(stub.requests.last().line.contains("/api/sessions/s_9/mutation-snapshot"))
        } finally {
            stub.close()
        }
    }

    @Test
    fun hubApiModelOptions_surfaces401() {
        val stub = Stub { _, _, _ -> StubReply(401, """{"detail":"unauthorized"}""") }
        val api = HubApi(HubApi.buildClient(noCookies))
        try {
            val e = runCatching {
                runBlocking { api.modelOptions("http://127.0.0.1:${stub.port}", "default") }
            }.exceptionOrNull()
            assertTrue(e is HubException)
            assertEquals(401, (e as HubException).httpCode)
        } finally {
            stub.close()
        }
    }

    // ------------------------------------------------------------ tiny HTTP stub

    private class StubReply(val code: Int, val body: String)

    private class Captured(val line: String, val headers: Map<String, String>, val body: String)

    private class Stub(private val responder: (String, Map<String, String>, String) -> StubReply) {
        private val server = ServerSocket(0)
        val port: Int get() = server.localPort
        val requests = CopyOnWriteArrayList<Captured>()
        private val acceptor = thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = try {
                    server.accept()
                } catch (e: Exception) {
                    break
                }
                thread(isDaemon = true) {
                    sock.use { s ->
                        s.soTimeout = 5000
                        val input = s.getInputStream()
                        val head = readHead(input)
                        val lines = head.split("\r\n")
                        val line = lines.firstOrNull().orEmpty()
                        val headers = lines.drop(1).mapNotNull { l ->
                            val i = l.indexOf(':')
                            if (i <= 0) null else l.substring(0, i).trim().lowercase() to l.substring(i + 1).trim()
                        }.toMap()
                        val body = readN(input, headers["content-length"]?.toIntOrNull() ?: 0)
                        requests.add(Captured(line, headers, body))
                        val reply = responder(line, headers, body)
                        val bytes = reply.body.toByteArray(Charsets.UTF_8)
                        val out = s.getOutputStream()
                        out.write(("HTTP/1.1 ${reply.code} STUB\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.UTF_8))
                        out.write(bytes)
                        out.flush()
                    }
                }
            }
        }

        fun close() {
            runCatching { server.close() }
            acceptor.join(500)
        }

        private fun readHead(input: InputStream): String {
            val buf = ByteArrayOutputStream()
            var state = 0
            while (true) {
                val b = input.read()
                if (b < 0) break
                buf.write(b)
                state = when {
                    state == 0 && b == '\r'.code -> 1
                    state == 1 && b == '\n'.code -> 2
                    state == 2 && b == '\r'.code -> 3
                    state == 3 && b == '\n'.code -> 4
                    b == '\r'.code -> 1
                    else -> 0
                }
                if (state == 4) break
            }
            return buf.toString("UTF-8")
        }

        private fun readN(input: InputStream, n: Int): String {
            val buf = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = input.read(buf, off, n - off)
                if (r < 0) break
                off += r
            }
            return String(buf, 0, off, Charsets.UTF_8)
        }
    }
}
