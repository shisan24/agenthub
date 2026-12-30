package com.tangxy.agenthub.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.tangxy.agenthub.MainActivity
import com.tangxy.agenthub.R
import com.tangxy.agenthub.data.AppPresence
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.NotificationGate
import com.tangxy.agenthub.data.NotificationRules
import com.tangxy.agenthub.data.NotificationTarget
import com.tangxy.agenthub.data.NotifyItem
import com.tangxy.agenthub.data.PendingInboxItem
import com.tangxy.agenthub.data.StringStore
import org.json.JSONObject
import java.util.UUID

/**
 * Channels + notification posting (protocol-v2 §5.2):
 * - approval: HIGH importance, content hidden on the lock screen (VISIBILITY_PRIVATE)
 * - general: DEFAULT importance for "reply finished"
 * - gateway_service: LOW importance for the foreground-service keep-alive notice
 */
object AgentNotifications {
    const val CHANNEL_APPROVAL = NotificationRules.CHANNEL_APPROVAL
    const val CHANNEL_GENERAL = NotificationRules.CHANNEL_GENERAL
    const val CHANNEL_SERVICE = "gateway_service"

    const val ACTION_OPEN_NOTIFICATION = "com.tangxy.agenthub.action.OPEN_NOTIFICATION"
    const val EXTRA_NOTIFICATION = "hermes.notification"
    const val EXTRA_EVENT_ID = "eventId"
    const val EXTRA_SERVER_ID = "serverId"
    const val EXTRA_ORIGIN = "origin"
    const val EXTRA_PROFILE = "profile"
    const val EXTRA_SESSION_ID = "sessionId"
    const val EXTRA_REQUEST_ID = "requestId"
    const val EXTRA_KIND = "kind"
    const val EXTRA_CREATED_AT = "createdAt"
    const val EXTRA_NOTIFICATION_ID = "notificationId"

    const val SERVICE_NOTIFICATION_ID = 7319

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val approval = NotificationChannel(CHANNEL_APPROVAL, "审批与澄清", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "需要你审批或回答时的提醒（锁屏隐藏内容）"
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        val general = NotificationChannel(CHANNEL_GENERAL, "会话通知", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "回复完成等一般提醒"
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        val service = NotificationChannel(CHANNEL_SERVICE, "后台保持连接", NotificationManager.IMPORTANCE_LOW).apply {
            description = "保持与电脑的连接（可在设置中关闭）"
            setShowBadge(false)
        }
        nm.createNotificationChannels(listOf(approval, general, service))
    }

    fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    fun serviceNotification(context: Context): Notification {
        val launch = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            0,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("AgentHub 正在保持连接")
            .setContentText("点按返回应用；可在设置中关闭后台保持")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(pi)
            .build()
    }
}

/**
 * Turns gateway events into local notifications. Only fixed copy + session title are used;
 * command / description / message text / tool content never enter a notification.
 */
class NotificationCenter(
    private val context: Context,
    private val prefs: StringStore,
    private val presence: AppPresence,
    private val gate: NotificationGate = NotificationGate(),
    private val clock: () -> Long = System::currentTimeMillis,
) {

    fun onGatewayEvent(
        host: HostEntry,
        activeSessionId: String,
        title: String?,
        type: String,
        payload: JSONObject,
        eventSessionId: String? = null,
    ) {
        when (type) {
            "approval.request", "clarify.request" -> {
                val kind = if (type == "clarify.request") NotificationRules.KIND_CLARIFY else NotificationRules.KIND_APPROVAL
                val sid = firstNonBlank(payload.optString("session_id"), eventSessionId, activeSessionId)
                val rid = firstNonBlank(payload.optString("prompt_id"), payload.optString("request_id"))
                postPrompt(host, kind, sid, rid, if (sid == activeSessionId) title else null)
            }
            "message.complete" -> {
                if (payload.optBoolean("paused", false)) return
                val sid = firstNonBlank(payload.optString("session_id"), eventSessionId, activeSessionId)
                val row = payload.optJSONObject("persisted_turn")?.optLong("final_assistant_row_id", 0L)
                    ?.takeIf { it > 0L }
                val dedupeId = firstNonBlank(
                    payload.optString("turn_id"),
                    payload.optString("message_id"),
                    row?.let { "row$it" },
                ).ifEmpty { "at${clock()}" }
                postDone(host, sid, dedupeId, if (sid == activeSessionId) title else null)
            }
        }
    }

    fun onServerRequest(
        host: HostEntry,
        activeSessionId: String,
        frameId: String,
        method: String,
        params: JSONObject,
        title: String?,
    ) {
        val kind = when (method) {
            "approval" -> NotificationRules.KIND_APPROVAL
            "clarify" -> NotificationRules.KIND_CLARIFY
            else -> return
        }
        val sid = firstNonBlank(
            params.optString("session_id"),
            params.optString("gateway_session_id"),
            activeSessionId,
        )
        val rid = firstNonBlank(params.optString("prompt_id"), params.optString("request_id"), frameId)
        postPrompt(host, kind, sid, rid, if (sid == activeSessionId) title else null)
    }

    private fun postPrompt(host: HostEntry, kind: String, sessionId: String, requestId: String, title: String?) {
        if (prefOff(KEY_PROMPT)) return
        val item = NotificationRules.forPrompt(kind, host, sessionId, requestId, title) ?: return
        post(item)
    }

    /** M13: cross-session inbox item found by polling; same channel / gate / deep link as live prompts. */
    fun postInboxRequest(host: HostEntry, item: PendingInboxItem) {
        if (prefOff(KEY_PROMPT)) return
        val kind = if (item.method == "clarify") NotificationRules.KIND_CLARIFY else NotificationRules.KIND_APPROVAL
        val title = item.sessionTitle.takeIf { it.isNotBlank() }
        val notify = NotificationRules.forPrompt(kind, host, item.sessionId, item.id, title) ?: return
        post(notify)
    }

    private fun postDone(host: HostEntry, sessionId: String, dedupeId: String, title: String?) {
        if (prefOff(KEY_DONE)) return
        val item = NotificationRules.forDone(host, sessionId, dedupeId, title) ?: return
        post(item)
    }

    private fun prefOff(key: String): Boolean = prefs.get(key)?.trim() == "0"

    /** Returns true when the item was accepted by the gate (posted only if permission allows). */
    fun post(item: NotifyItem): Boolean {
        if (!gate.allow(item, presence)) return false
        if (!AgentNotifications.canPost(context)) return true
        val target = NotificationTarget(
            v = 2,
            eventId = "ev_" + UUID.randomUUID().toString().replace("-", "").take(10),
            serverId = item.hostId,
            origin = item.origin,
            profile = item.profile,
            sid = item.sessionId,
            kind = NotificationRules.targetKind(item.kind),
            requestId = item.requestId,
            createdAt = clock(),
        )
        val intent = Intent(context, MainActivity::class.java).apply {
            action = AgentNotifications.ACTION_OPEN_NOTIFICATION
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(AgentNotifications.EXTRA_NOTIFICATION, true)
            putExtra(AgentNotifications.EXTRA_EVENT_ID, target.eventId)
            putExtra(AgentNotifications.EXTRA_SERVER_ID, target.serverId)
            putExtra(AgentNotifications.EXTRA_ORIGIN, target.origin)
            putExtra(AgentNotifications.EXTRA_PROFILE, target.profile)
            putExtra(AgentNotifications.EXTRA_SESSION_ID, target.sid)
            putExtra(AgentNotifications.EXTRA_REQUEST_ID, target.requestId ?: "")
            putExtra(AgentNotifications.EXTRA_KIND, target.kind)
            putExtra(AgentNotifications.EXTRA_CREATED_AT, target.createdAt)
            putExtra(AgentNotifications.EXTRA_NOTIFICATION_ID, item.notificationId)
        }
        val pending = PendingIntent.getActivity(
            context,
            item.notificationId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val approval = item.channelId == AgentNotifications.CHANNEL_APPROVAL
        val notification = NotificationCompat.Builder(context, item.channelId)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(item.title)
            .setContentText(item.body)
            .setPriority(if (approval) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(if (approval) NotificationCompat.CATEGORY_REMINDER else NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        return runCatching {
            NotificationManagerCompat.from(context).notify(item.notificationId, notification)
            true
        }.getOrDefault(false)
    }

    private fun firstNonBlank(vararg values: String?): String {
        for (v in values) {
            val t = v?.trim()
            if (!t.isNullOrEmpty()) return t
        }
        return ""
    }

    companion object {
        const val KEY_PROMPT = "hermes.notify.prompt"
        const val KEY_DONE = "hermes.notify.done"
    }
}
