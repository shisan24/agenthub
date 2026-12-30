package com.tangxy.agenthub

import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.net.GatewayState
import com.tangxy.agenthub.net.GatewayWs
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class GatewayWsReadyTimeoutTest {

    private object NoCookies : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
        override fun loadForRequest(url: HttpUrl): List<Cookie> = emptyList()
    }

    @Test
    fun missingGatewayReadyTimesOutAndRetries() {
        val tickets = AtomicInteger(0)
        val server = ServerSocket(0)
        val acceptor = thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = try { server.accept() } catch (e: Exception) { break }
                thread(isDaemon = true) { serve(sock, tickets) }
            }
        }
        val api = HubApi(HubApi.buildClient(NoCookies))
        val ws = GatewayWs(api, "http://127.0.0.1:${server.localPort}", "default", readyTimeoutMs = 350L)
        try {
            ws.start()
            val deadline = System.currentTimeMillis() + 5_000
            var timedOut: GatewayState? = null
            while (System.currentTimeMillis() < deadline) {
                val st = ws.state.value
                if (st is GatewayState.Offline && st.message.contains("就绪超时")) {
                    timedOut = st
                    break
                }
                Thread.sleep(20)
            }
            assertTrue("expected Offline ready-timeout, got ${ws.state.value}", timedOut != null)

            val retryDeadline = System.currentTimeMillis() + 4_000
            while (System.currentTimeMillis() < retryDeadline && tickets.get() < 2) Thread.sleep(20)
            assertTrue("expected ws ticket retry, tickets=${tickets.get()}", tickets.get() >= 2)
        } finally {
            ws.close()
            runCatching { server.close() }
            acceptor.join(500)
        }
    }

    private fun serve(sock: Socket, tickets: AtomicInteger) {
        sock.use { s ->
            try {
                s.soTimeout = 3000
                val input = s.getInputStream()
                val head = readHeaders(input)
                val requestLine = head.lineSequence().firstOrNull().orEmpty()
                val headers = head.lineSequence().drop(1)
                    .mapNotNull { line ->
                        val idx = line.indexOf(':')
                        if (idx <= 0) null
                        else line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim()
                    }
                    .toMap()
                val out = s.getOutputStream()
                if (requestLine.contains("/api/auth/ws-ticket")) {
                    tickets.incrementAndGet()
                    val body = """{"ticket":"test-ticket"}""".toByteArray()
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    out.write(resp.toByteArray())
                    out.write(body)
                    out.flush()
                } else if (requestLine.contains("/api/ws")) {
                    val key = headers["sec-websocket-key"].orEmpty()
                    val accept = Base64.getEncoder().encodeToString(
                        MessageDigest.getInstance("SHA-1")
                            .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
                    )
                    val resp = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n"
                    out.write(resp.toByteArray())
                    out.flush()
                    // Never send gateway.ready; discard client frames until it closes.
                    val buf = ByteArray(256)
                    while (true) {
                        val n = try { input.read(buf) } catch (e: Exception) { -1 }
                        if (n <= 0) break
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun readHeaders(input: InputStream): String {
        val sb = StringBuilder()
        var matched = 0
        while (sb.length < 16_384) {
            val b = input.read()
            if (b < 0) break
            sb.append(b.toChar())
            matched = when {
                b == '\r'.code && (matched == 0 || matched == 2) -> matched + 1
                b == '\n'.code && (matched == 1 || matched == 3) -> matched + 1
                else -> 0
            }
            if (matched == 4) break
        }
        return sb.toString()
    }
}
