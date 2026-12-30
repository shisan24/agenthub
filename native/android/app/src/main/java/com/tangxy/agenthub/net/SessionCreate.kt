package com.tangxy.agenthub.net

import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.HostRepository
import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.data.HubException
import com.tangxy.agenthub.data.Wave5Json
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Opens a short-lived WS gateway connection just to call `session.create` (protocol-v2 §4.3). */
object SessionCreate {
    /**
     * Params follow fixtures/ws/4-session-create.request.json: {source:"tool", profile}.
     * Returns the new session_id (or stored_session_id) from the RPC result.
     */
    suspend fun create(
        api: HubApi,
        host: HostEntry,
        connectTimeoutMs: Long = 15_000L,
        rpcTimeoutMs: Long = 25_000L,
    ): String {
        val profile = HostRepository.sanitizeProfile(host.profile)
        val ws = GatewayWs(api, host.url, profile)
        ws.start()
        try {
            val state = withTimeoutOrNull(connectTimeoutMs) {
                ws.state.first {
                    it == GatewayState.Ready || it is GatewayState.Unauthorized || it is GatewayState.Offline
                }
            }
            when (state) {
                GatewayState.Ready -> Unit
                is GatewayState.Unauthorized -> throw HubException("登录已失效，请重新登录。", 401)
                is GatewayState.Offline -> throw HubException(
                    state.message.ifBlank { "无法连接网关" }
                )
                else -> throw HubException("连接网关超时，请稍后重试")
            }
            val result = try {
                ws.rpc(
                    "session.create",
                    JSONObject().put("source", "tool").put("profile", profile),
                    rpcTimeoutMs,
                )
            } catch (e: GatewayRpcException) {
                throw HubException(e.message?.takeIf { it.isNotBlank() } ?: "创建会话失败")
            }
            return parseSessionId(result) ?: throw HubException("服务器没有返回会话 ID")
        } finally {
            ws.close()
        }
    }

    fun parseSessionId(result: JSONObject): String? {
        val id = Wave5Json.str(result, "session_id").ifEmpty { Wave5Json.str(result, "stored_session_id") }
        return id.ifEmpty { null }
    }
}
