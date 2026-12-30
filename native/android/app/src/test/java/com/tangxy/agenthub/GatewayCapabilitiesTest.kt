package com.tangxy.agenthub

import com.tangxy.agenthub.net.GatewayCapabilities
import com.tangxy.agenthub.net.GatewayRpcException
import com.tangxy.agenthub.net.GatewayWs
import com.tangxy.agenthub.net.dispatchResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

class GatewayCapabilitiesTest {

    @Test
    fun capabilitiesResponseConsumedWithoutPendingWaiter() {
        val caps = GatewayCapabilities()
        caps.begin("m1")
        val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
        val frame = JSONObject(
            """{"jsonrpc":"2.0","id":"m1","result":{"server_requests":["approval","clarify","device.exec"],"canonical_clarify_batch":true}}""",
        )
        val waiter = dispatchResponse(frame, caps, pending)
        assertNull(waiter)
        assertTrue(caps.canonicalClarifyBatch)
        assertEquals(setOf("approval", "clarify", "device.exec"), caps.serverRequests)
        assertTrue(pending.isEmpty())
    }

    @Test
    fun pendingWaiterCompletesAfterCapabilitiesAndErrorsSurface() {
        val caps = GatewayCapabilities()
        caps.begin("m1")
        val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
        val waiter = CompletableDeferred<JSONObject>()
        pending["m2"] = waiter
        val ok = JSONObject("""{"jsonrpc":"2.0","id":"m2","result":{"status":"streaming"}}""")
        dispatchResponse(ok, caps, pending)
        assertTrue(waiter.isCompleted)
        assertEquals("streaming", runBlocking { waiter.await() }.getString("status"))
        assertTrue(pending.isEmpty())

        val errWaiter = CompletableDeferred<JSONObject>()
        pending["m3"] = errWaiter
        val err = JSONObject("""{"jsonrpc":"2.0","id":"m3","error":{"code":-32601,"message":"method not found"}}""")
        dispatchResponse(err, caps, pending)
        assertTrue(errWaiter.isCompleted)
        val failure = runCatching { runBlocking { errWaiter.await() } }.exceptionOrNull()
        assertTrue(failure is GatewayRpcException)
        assertEquals(-32601, (failure as GatewayRpcException).code)
        assertTrue(pending.isEmpty())
        assertTrue(caps.serverRequests.isEmpty())
    }

    @Test
    fun capabilitiesResetPerSocketAndIgnoreStaleIds() {
        val caps = GatewayCapabilities()
        caps.begin("m1")
        caps.acceptResponse("m1", JSONObject("""{"server_requests":["clarify"],"canonical_clarify_batch":true}"""))
        assertTrue(caps.canonicalClarifyBatch)

        caps.begin("m5")
        assertFalse(caps.canonicalClarifyBatch)
        assertTrue(caps.serverRequests.isEmpty())
        caps.acceptResponse("m1", JSONObject("""{"canonical_clarify_batch":true}"""))
        assertFalse(caps.canonicalClarifyBatch)
        caps.acceptResponse("m5", JSONObject("""{"clarify_batch":true,"server_requests":["approval"]}"""))
        assertTrue(caps.canonicalClarifyBatch)
        assertEquals(setOf("approval"), caps.serverRequests)
    }

    @Test
    fun authFailureProbeReasons() {
        assertEquals("login_expired", GatewayWs.authFailureReason(null, 401))
        assertEquals("device_unpaired", GatewayWs.authFailureReason(false, null))
        assertEquals("unauthorized", GatewayWs.authFailureReason(true, null))
        assertEquals("unauthorized", GatewayWs.authFailureReason(null, 503))
    }
}
