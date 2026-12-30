package com.tangxy.agenthub.notify

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.tangxy.agenthub.data.StringStore

/**
 * Minimal keep-alive foreground service (connectedDevice type). It only keeps the process alive
 * and shows a low-priority ongoing notification; the WebSocket itself stays owned by ChatScreen.
 * Started from the foreground activity after login, stopped on logout or when the user turns the
 * "后台保持连接" switch off. Best-effort: any start failure stops the service cleanly.
 */
class GatewayService : Service() {

    override fun onCreate() {
        super.onCreate()
        AgentNotifications.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = AgentNotifications.serviceNotification(this)
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    AgentNotifications.SERVICE_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            } else {
                startForeground(AgentNotifications.SERVICE_NOTIFICATION_ID, notification)
            }
            true
        }.getOrDefault(false)
        if (!ok) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val KEY_KEEPALIVE = "hermes.keepalive.enabled"

        fun isKeepAliveEnabled(prefs: StringStore): Boolean = prefs.get(KEY_KEEPALIVE)?.trim() != "0"

        /** Best-effort start; call only while the app is in the foreground (Android 12+ rule). */
        fun start(context: Context): Boolean = runCatching {
            ContextCompat.startForegroundService(context, Intent(context, GatewayService::class.java))
            true
        }.getOrDefault(false)

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, GatewayService::class.java)) }
        }
    }
}
