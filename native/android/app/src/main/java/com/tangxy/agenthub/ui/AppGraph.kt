package com.tangxy.agenthub.ui

import android.content.Context
import com.tangxy.agenthub.data.AppPresence
import com.tangxy.agenthub.data.CookieKeyStore
import com.tangxy.agenthub.data.CookieStore
import com.tangxy.agenthub.data.DraftStore
import com.tangxy.agenthub.data.HostRepository
import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.data.NotificationGate
import com.tangxy.agenthub.data.OutboxStore
import com.tangxy.agenthub.data.PendingCenter
import com.tangxy.agenthub.data.PendingNavStore
import com.tangxy.agenthub.data.PendingShareStore
import com.tangxy.agenthub.data.ShareApplier
import com.tangxy.agenthub.data.ShareLedger
import com.tangxy.agenthub.data.SharedPrefsStore
import com.tangxy.agenthub.data.SessionCacheStore
import com.tangxy.agenthub.data.ThemeStore
import com.tangxy.agenthub.net.GatewayHub
import com.tangxy.agenthub.net.LanScanner
import com.tangxy.agenthub.net.NetworkUtils
import com.tangxy.agenthub.notify.GatewayService
import com.tangxy.agenthub.notify.NotificationCenter

class AppGraph(context: Context) {
    private val appContext = context.applicationContext

    val hostRepository: HostRepository = HostRepository(SharedPrefsStore(appContext, "agenthub_hosts"))
    val cookieStore: CookieStore = CookieStore(
        SharedPrefsStore(appContext, "agenthub_cookies"),
        protector = CookieKeyStore.create(),
    )
    val hubApi: HubApi = HubApi(HubApi.buildClient(cookieStore))
    val lanScanner: LanScanner = LanScanner(networkAvailable = { NetworkUtils.hasNetwork(appContext) })

    /** Drafts / outbox / theme / share ledger live in the same private prefs as the rest of the app. */
    val localStore = SharedPrefsStore(appContext, "agenthub_local")
    val draftStore: DraftStore = DraftStore(localStore)
    val outboxStore: OutboxStore = OutboxStore(localStore)
    val sessionCacheStore: SessionCacheStore = SessionCacheStore(localStore)
    val themeStore: ThemeStore = ThemeStore(localStore)
    val pendingCenter: PendingCenter = PendingCenter()

    // M4: notification deep links, share inbound ledger and app-level foreground/session presence.
    val pendingNav = PendingNavStore(localStore)
    val shareStore = PendingShareStore(localStore)
    val shareLedger = ShareLedger(localStore)
    val shareApplier = ShareApplier(shareStore, shareLedger, draftStore)
    val presence = AppPresence()
    val notifyGate = NotificationGate()
    val notifications = NotificationCenter(appContext, localStore, presence, notifyGate)

    /** App-level WebSocket for notifications/pending tasks; reused by ChatScreen. */
    val gatewayHub = GatewayHub(hubApi, cookieStore, notifications, pendingCenter, presence)

    val keepAliveEnabled: Boolean
        get() = GatewayService.isKeepAliveEnabled(localStore)

    /** Starts the keep-alive FGS + global WS when a current host is logged in; stops otherwise. */
    fun syncGatewayService(context: Context = appContext) {
        val host = hostRepository.currentHost()
        val loggedIn = host != null && cookieStore.hasCookiesFor(host.url)
        gatewayHub.sync(host, loggedIn)
        if (loggedIn && keepAliveEnabled) {
            GatewayService.start(context)
        } else {
            GatewayService.stop(appContext)
        }
    }

    fun setKeepAlive(enabled: Boolean, context: Context) {
        localStore.put(GatewayService.KEY_KEEPALIVE, if (enabled) "1" else "0")
        syncGatewayService(context)
    }
}
