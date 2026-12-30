package com.tangxy.agenthub.net

import com.tangxy.agenthub.data.AppPresence
import com.tangxy.agenthub.data.CookieStore
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.data.InboxNotifiedStore
import com.tangxy.agenthub.data.InboxPollThrottle
import com.tangxy.agenthub.data.PendingCards
import com.tangxy.agenthub.data.PendingCenter
import com.tangxy.agenthub.data.PendingInbox
import com.tangxy.agenthub.data.PendingInboxCenter
import com.tangxy.agenthub.data.PendingInboxItem
import com.tangxy.agenthub.notify.NotificationCenter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * Application-level gateway WebSocket owner.
 *
 * Owns one [GatewayWs] for the current (host, url, profile) for the whole process lifetime; it is
 * not tied to ChatScreen composition. Inbound events feed notifications and the global pending
 * center for sessions that are not currently open, while an open ChatScreen reuses the same
 * connection (subscribe-only, never closes it). Switching host/profile rebuilds the connection.
 *
 * M13: while the connection is Ready it also polls the cross-session inbox: immediately on
 * (re)connect, every 30s, on foreground and on manual refresh — `session.active_list` followed by
 * up to 4 concurrent `session.events.since(last_seen=2147483647)` calls for `waiting` sessions.
 * Results are merged with locally known pending cards, persisted per host+profile and new items
 * (other than the currently open session) trigger one local notification each.
 */
class GatewayHub(
    private val api: HubApi,
    private val cookieStore: CookieStore,
    private val notifications: NotificationCenter,
    private val pendingCenter: PendingCenter,
    private val presence: AppPresence,
    private val inbox: PendingInboxCenter,
    private val notified: InboxNotifiedStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private class Connection(
        val host: HostEntry,
        val ws: GatewayWs,
        val job: Job,
        val pollJob: Job,
        val throttle: InboxPollThrottle,
    )

    @Volatile
    private var current: Connection? = null

    private fun matches(conn: Connection, host: HostEntry): Boolean =
        conn.host.id == host.id && conn.host.url == host.url && conn.host.profile == host.profile

    /** Called when login state / current host / profile may have changed. */
    @Synchronized
    fun sync(host: HostEntry?, loggedIn: Boolean) {
        if (host == null || !loggedIn) {
            disconnectLocked()
            return
        }
        val cur = current
        if (cur != null && matches(cur, host)) {
            cur.ws.start()
            return
        }
        disconnectLocked()
        connectLocked(host)
    }

    /** Returns the shared connection for [host], (re)building it when host/profile changed. */
    @Synchronized
    fun ensure(host: HostEntry): GatewayWs {
        val cur = current
        if (cur != null && matches(cur, host)) {
            cur.ws.start()
            return cur.ws
        }
        disconnectLocked()
        return connectLocked(host).ws
    }

    @Synchronized
    fun disconnect() {
        disconnectLocked()
    }

    @Synchronized
    fun currentHost(): HostEntry? = current?.host

    /** Foreground / manual refresh: force an inbox poll if the shared connection is already Ready. */
    fun onForeground() {
        val conn = current ?: return
        if (conn.ws.state.value != GatewayState.Ready) return
        scope.launch { pollOnce(conn.host, conn.ws, conn.throttle, force = true) }
    }

    /** Logout / host deletion: stop polling and close the connection when it belongs to [hostId]. */
    @Synchronized
    fun dropHostInbox(hostId: String) {
        val cur = current ?: return
        if (cur.host.id != hostId) return
        current = null
        cur.pollJob.cancel()
        cur.job.cancel()
        cur.ws.close()
    }

    private fun disconnectLocked() {
        val cur = current ?: return
        current = null
        cur.pollJob.cancel()
        cur.job.cancel()
        cur.ws.close()
    }

    private fun connectLocked(host: HostEntry): Connection {
        val ws = GatewayWs(api, host.url, host.profile)
        val throttle = InboxPollThrottle(clock = clock)
        val job = scope.launch {
            ws.inbound.collect { frame -> handle(host, frame) }
        }
        val pollJob = scope.launch { observeAndPoll(host, ws, throttle) }
        val conn = Connection(host, ws, job, pollJob, throttle)
        current = conn
        ws.start()
        return conn
    }

    private fun isCurrent(host: HostEntry): Boolean {
        val conn = current ?: return false
        return matches(conn, host)
    }

    private fun activeSessionId(host: HostEntry): String =
        if (presence.activeHostId == host.id && presence.activeProfile == host.profile) {
            presence.activeSessionId.orEmpty()
        } else ""

    private fun isActive(host: HostEntry, sessionId: String): Boolean =
        presence.activeHostId == host.id &&
            presence.activeProfile == host.profile &&
            presence.activeSessionId == sessionId

    // ------------------------------------------------------------ inbox polling

    private suspend fun observeAndPoll(host: HostEntry, ws: GatewayWs, throttle: InboxPollThrottle) {
        ws.state.collectLatest { st ->
            if (st is GatewayState.Ready) {
                // Immediate poll on first connect and on every reconnect.
                pollOnce(host, ws, throttle, force = true)
                while (currentCoroutineContext().isActive && ws.state.value is GatewayState.Ready) {
                    delay(PendingInbox.POLL_INTERVAL_MS)
                    pollOnce(host, ws, throttle, force = false)
                }
            }
        }
    }

    private suspend fun pollOnce(host: HostEntry, ws: GatewayWs, throttle: InboxPollThrottle, force: Boolean) {
        if (!throttle.tryStart(force)) return
        try {
            doPollInbox(host, ws)
        } finally {
            throttle.finish()
        }
    }

    private suspend fun doPollInbox(host: HostEntry, ws: GatewayWs) {
        if (!isCurrent(host)) return
        inbox.setLoading(host.id, host.profile, true)
        val activeSid = activeSessionId(host)
        val params = if (activeSid.isNotBlank()) {
            JSONObject().put("current_session_id", activeSid)
        } else JSONObject()
        val activeResult = try {
            ws.rpc("session.active_list", params, PendingInbox.POLL_TIMEOUT_MS)
        } catch (e: CancellationException) {
            inbox.setLoading(host.id, host.profile, false)
            throw e
        } catch (e: Exception) {
            inbox.fail(host.id, host.profile, PendingInbox.MSG_ACTIVE_LIST_FAILED_PREFIX + errText(e))
            return
        }
        if (!isCurrent(host)) return
        val sessions = PendingInbox.parseActiveList(activeResult)
        if (sessions == null) {
            inbox.fail(host.id, host.profile, PendingInbox.MSG_BAD_ACTIVE_LIST)
            return
        }
        val titles = PendingInbox.titlesOf(sessions)
        val work = ArrayDeque(PendingInbox.pollableSessions(sessions))
        val polled = Collections.synchronizedMap(LinkedHashMap<String, List<JSONObject>>())
        val failedNames = Collections.synchronizedList(ArrayList<String>())
        val attempts = AtomicInteger(0)
        val failures = AtomicInteger(0)

        if (work.isNotEmpty()) {
            coroutineScope {
                repeat(PendingInbox.MAX_CONCURRENCY) {
                    launch {
                        while (true) {
                            val row = synchronized(work) {
                                if (work.isEmpty()) null else work.removeFirst()
                            } ?: break
                            attempts.incrementAndGet()
                            val label = row.title.ifBlank { row.sid }
                            try {
                                val res = ws.rpc(
                                    "session.events.since",
                                    JSONObject()
                                        .put("session_id", row.sid)
                                        .put("last_seen", PendingInbox.LAST_SEEN),
                                    PendingInbox.POLL_TIMEOUT_MS,
                                )
                                val reqs = PendingInbox.parseOpenRequests(res)
                                if (reqs == null) {
                                    failures.incrementAndGet()
                                    failedNames.add(label)
                                } else {
                                    polled[row.sid] = reqs
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                failures.incrementAndGet()
                                failedNames.add(label)
                            }
                        }
                    }
                }
            }
        }
        if (!isCurrent(host)) return

        if (attempts.get() > 0 && failures.get() == attempts.get()) {
            // Every session failed: likely an old gateway without open_requests. Keep old data.
            inbox.fail(host.id, host.profile, PendingInbox.MSG_UNAVAILABLE)
            return
        }

        val polledItems = ArrayList<PendingInboxItem>()
        var fetchedIds: Set<String> = emptySet()
        synchronized(polled) {
            fetchedIds = polled.keys.toSet()
            for ((sid, reqs) in polled) {
                val title = titles[sid].orEmpty()
                for (r in reqs) {
                    val item = PendingInbox.itemFromOpenRequest(sid, title, r) ?: continue
                    polledItems.add(item)
                }
            }
        }
        val localItems = pendingCenter.all()
            .filter { it.hostId == host.id && it.profile == host.profile }
            .mapNotNull { t -> PendingInbox.itemFromCard(t.sessionId, t.sessionTitle, t.card) }
        val merged = PendingInbox.merge(polledItems, localItems, fetchedIds, titles)

        val failed = synchronized(failedNames) { failedNames.toList() }
        val partialError = if (failed.isNotEmpty()) {
            "部分会话未刷新（${failed.take(3).joinToString("、")}${if (failed.size > 3) " 等" else ""}）"
        } else ""
        inbox.publish(host.id, host.profile, merged, partialError, clock())
        notifyNewItems(host, merged, activeSessionId(host))
    }

    /** Notifies each newly discovered non-active-session item once; persisted ids prevent repeats. */
    private fun notifyNewItems(host: HostEntry, items: List<PendingInboxItem>, activeSid: String) {
        runCatching {
            if (items.isEmpty()) return
            val seen = runCatching { notified.load(host.id, host.profile) }.getOrDefault(emptySet())
            val newly = ArrayList<String>()
            for (it in items) {
                if (it.id.isBlank() || it.sessionId.isBlank()) continue
                if (it.sessionId == activeSid) continue
                val key = it.sessionId + "|" + it.id
                if (key in seen) continue
                runCatching { notifications.postInboxRequest(host, it) }
                newly.add(key)
            }
            if (newly.isNotEmpty()) {
                runCatching { notified.add(host.id, host.profile, newly) }
            }
        }
    }

    private fun errText(e: Exception): String {
        val m = e.message?.trim().orEmpty()
        return (if (m.isEmpty()) "这台电脑可能还不支持" else m).take(120)
    }

    // ------------------------------------------------------------ inbound events

    private fun handle(host: HostEntry, frame: GatewayInbound) {
        val active = activeSessionId(host)
        when (frame) {
            is GatewayInbound.Event -> {
                notifications.onGatewayEvent(
                    host = host,
                    activeSessionId = active,
                    title = null,
                    type = frame.type,
                    payload = frame.payload,
                    eventSessionId = frame.sessionId,
                )
                handlePendingEvent(host, frame)
            }
            is GatewayInbound.ServerRequest -> {
                notifications.onServerRequest(
                    host = host,
                    activeSessionId = active,
                    frameId = frame.id,
                    method = frame.method,
                    params = frame.params,
                    title = null,
                )
                handlePendingRequest(host, frame)
            }
        }
    }

    private fun handlePendingEvent(host: HostEntry, frame: GatewayInbound.Event) {
        val p = frame.payload
        val payloadSid = firstNonBlank(p.optString("session_id"), p.optString("gateway_session_id"))
        when (frame.type) {
            "approval.request", "clarify.request" -> {
                val kind = if (frame.type == "clarify.request") "clarify" else "approval"
                val card = PendingCards.parse(kind, p, frameId = null, fallbackSession = frame.sessionId) ?: return
                val sid = firstNonBlank(card.sessionId, frame.sessionId, payloadSid)
                if (sid.isBlank() || isActive(host, sid)) return
                pendingCenter.addCard(host.id, host.profile, sid, "会话", card.copy(sessionId = sid))
            }
            "approval.settled", "clarify.settled", "approval.cancelled", "approval.resolved",
            "approval.timeout", "request.cancel" -> {
                val sid = firstNonBlank(payloadSid, frame.sessionId)
                if (sid.isBlank() || isActive(host, sid)) return
                pendingCenter.settle(host.id, host.profile, sid, PendingCards.settleIds(p))
            }
            else -> Unit
        }
    }

    private fun handlePendingRequest(host: HostEntry, frame: GatewayInbound.ServerRequest) {
        if (frame.method != "approval" && frame.method != "clarify") return
        val p = frame.params
        val sid = firstNonBlank(p.optString("session_id"), p.optString("gateway_session_id"))
        val card = PendingCards.parse(
            frame.method,
            p,
            frameId = frame.id,
            fallbackSession = sid.takeIf { it.isNotBlank() },
        ) ?: return
        val cardSid = firstNonBlank(card.sessionId, sid)
        if (cardSid.isBlank() || isActive(host, cardSid)) return
        pendingCenter.addCard(host.id, host.profile, cardSid, "会话", card.copy(sessionId = cardSid))
    }

    private fun firstNonBlank(vararg values: String?): String {
        for (v in values) {
            val t = v?.trim()
            if (!t.isNullOrEmpty()) return t
        }
        return ""
    }
}
