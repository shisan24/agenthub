package com.tangxy.agenthub

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationManagerCompat
import com.tangxy.agenthub.data.AhThemeMode
import com.tangxy.agenthub.data.NotificationTargets
import com.tangxy.agenthub.data.PendingShare
import com.tangxy.agenthub.data.ShareIds
import com.tangxy.agenthub.data.useDark
import com.tangxy.agenthub.notify.AgentNotifications
import com.tangxy.agenthub.ui.AgentHubRoot
import com.tangxy.agenthub.ui.AppGraph
import com.tangxy.agenthub.ui.theme.AgentHubTheme

class MainActivity : ComponentActivity() {

    private val deepLinkTick = mutableStateOf(0)
    private val shareTick = mutableStateOf(0)
    private var handledShareIntent: Intent? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val graph = (application as AgentHubApp).graph
        if (savedInstanceState == null) {
            // Cold start: notification deep link or ACTION_SEND share.
            handleIncomingIntent(graph, intent)
        } else {
            // Recreated (rotation / process restore): pending targets/shares are already persisted,
            // so the same Intent is never processed twice.
            handledShareIntent = intent
        }
        setContent {
            var themeMode by remember { mutableStateOf(graph.themeStore.load()) }
            AgentHubTheme(darkTheme = themeMode.useDark(isSystemInDarkTheme())) {
                AgentHubRoot(
                    graph = graph,
                    themeMode = themeMode,
                    onThemeChange = { mode ->
                        themeMode = mode
                        graph.themeStore.save(mode)
                    },
                    deepLinkTick = deepLinkTick.value,
                    shareTick = shareTick.value,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent((application as AgentHubApp).graph, intent)
    }

    override fun onStart() {
        super.onStart()
        // Foreground activity: safe place to (re)start the keep-alive FGS once logged in.
        val graph = (application as AgentHubApp).graph
        graph.syncGatewayService(this)
        graph.onForeground()
    }

    private fun handleIncomingIntent(graph: AppGraph, intent: Intent?) {
        if (intent == null) return
        when {
            intent.action == Intent.ACTION_SEND -> handleShareIntent(graph, intent)
            intent.getBooleanExtra(AgentNotifications.EXTRA_NOTIFICATION, false) -> handleNotificationIntent(graph, intent)
        }
    }

    private fun handleShareIntent(graph: AppGraph, intent: Intent) {
        if (intent.getBooleanExtra(EXTRA_SHARE_HANDLED, false)) return
        if (intent === handledShareIntent) return
        val type = intent.type.orEmpty()
        if (type.isNotEmpty() && type != "text/plain") return
        val raw = intent.getStringExtra(Intent.EXTRA_TEXT)
        // Mark on the Intent itself so a re-delivered copy of the same Intent is ignored.
        intent.putExtra(EXTRA_SHARE_HANDLED, true)
        setIntent(intent)
        handledShareIntent = intent
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) {
            Toast.makeText(this, "分享内容为空，已忽略", Toast.LENGTH_SHORT).show()
            return
        }
        val share = PendingShare(ShareIds.newId(), text, System.currentTimeMillis())
        graph.shareStore.enqueue(share)
        shareTick.value++
    }

    private fun handleNotificationIntent(graph: AppGraph, intent: Intent) {
        // Clear the tapped notification ourselves; auto-cancel is not reliable on every OEM/system build.
        val notificationId = intent.getIntExtra(AgentNotifications.EXTRA_NOTIFICATION_ID, Int.MIN_VALUE)
        if (notificationId != Int.MIN_VALUE) {
            runCatching { NotificationManagerCompat.from(this).cancel(notificationId) }
        }
        val target = NotificationTargets.fromValues(
            eventId = intent.getStringExtra(AgentNotifications.EXTRA_EVENT_ID),
            serverId = intent.getStringExtra(AgentNotifications.EXTRA_SERVER_ID),
            origin = intent.getStringExtra(AgentNotifications.EXTRA_ORIGIN),
            profile = intent.getStringExtra(AgentNotifications.EXTRA_PROFILE),
            sessionId = intent.getStringExtra(AgentNotifications.EXTRA_SESSION_ID),
            requestId = intent.getStringExtra(AgentNotifications.EXTRA_REQUEST_ID),
            kind = intent.getStringExtra(AgentNotifications.EXTRA_KIND),
            createdAt = intent.getLongExtra(AgentNotifications.EXTRA_CREATED_AT, 0L),
        )
        if (target == null) {
            Toast.makeText(this, "通知目标无效，已忽略", Toast.LENGTH_SHORT).show()
            return
        }
        graph.pendingNav.save(target)
        deepLinkTick.value++
    }

    companion object {
        const val EXTRA_SHARE_HANDLED = "hermes.share.handled"
    }
}

/** Kept for callers that only need the default (system) theme mode. */
val DefaultThemeMode: AhThemeMode = AhThemeMode.SYSTEM
