package com.tangxy.agenthub.data

/** App-wide foreground / open-session state, updated by the Activity lifecycle and navigation. */
class AppPresence {
    @Volatile var foreground: Boolean = false
    @Volatile var activeHostId: String? = null
    @Volatile var activeProfile: String? = null
    @Volatile var activeSessionId: String? = null

    fun enterSession(hostId: String, profile: String, sessionId: String) {
        activeHostId = hostId
        activeProfile = profile
        activeSessionId = sessionId
    }

    fun leaveSession(hostId: String, sessionId: String) {
        if (activeHostId == hostId && activeSessionId == sessionId) {
            activeHostId = null
            activeProfile = null
            activeSessionId = null
        }
    }
}

/** Notification payload built from rules only — never carries command / message / tool text. */
data class NotifyItem(
    val kind: String,
    val hostId: String,
    val origin: String,
    val profile: String,
    val sessionId: String,
    val title: String,
    val body: String,
    val channelId: String,
    val dedupeKey: String,
    val requestId: String?,
    val notificationId: Int,
)

object NotificationRules {
    const val KIND_APPROVAL = "approval"
    const val KIND_CLARIFY = "clarify"
    const val KIND_DONE = "done"
    /** Protocol V2 notification kind: done (turn finished) or ask (waiting approval/clarify). */
    const val KIND_ASK = "ask"

    fun targetKind(kind: String): String = if (kind == KIND_DONE) KIND_DONE else KIND_ASK

    const val CHANNEL_APPROVAL = "approval"
    const val CHANNEL_GENERAL = "general"

    const val TITLE_APPROVAL = "需要你审批"
    const val TITLE_CLARIFY = "请你回答"
    const val TITLE_DONE = "回复已完成"
    const val UNKNOWN_TITLE = "会话"

    fun sanitizeTitle(title: String?): String {
        val t = title?.replace(Regex("[\\r\\n\\t]+"), " ")?.trim().orEmpty()
        return t.take(80).ifBlank { UNKNOWN_TITLE }
    }

    /** Approval / clarify notification: title is fixed copy, body is only the session title. */
    fun forPrompt(
        kind: String,
        host: HostEntry,
        sessionId: String,
        requestId: String?,
        sessionTitle: String?,
    ): NotifyItem? {
        val req = requestId?.trim().orEmpty()
        if (req.isEmpty() || sessionId.isBlank()) return null
        val origin = HubApi.normalizeBase(host.url) ?: return null
        val profile = HostRepository.sanitizeProfile(host.profile)
        val k = if (kind == KIND_CLARIFY) KIND_CLARIFY else KIND_APPROVAL
        val key = "$k|${host.id}|$profile|$sessionId|$req"
        return NotifyItem(
            kind = k,
            hostId = host.id,
            origin = origin,
            profile = profile,
            sessionId = sessionId,
            title = if (k == KIND_CLARIFY) TITLE_CLARIFY else TITLE_APPROVAL,
            body = sanitizeTitle(sessionTitle),
            channelId = CHANNEL_APPROVAL,
            dedupeKey = key,
            requestId = req,
            notificationId = key.hashCode(),
        )
    }

    fun forDone(host: HostEntry, sessionId: String, dedupeId: String, sessionTitle: String?): NotifyItem? {
        if (sessionId.isBlank() || dedupeId.isBlank()) return null
        val origin = HubApi.normalizeBase(host.url) ?: return null
        val profile = HostRepository.sanitizeProfile(host.profile)
        val key = "done|${host.id}|$profile|$sessionId|$dedupeId"
        return NotifyItem(
            kind = KIND_DONE,
            hostId = host.id,
            origin = origin,
            profile = profile,
            sessionId = sessionId,
            title = TITLE_DONE,
            body = sanitizeTitle(sessionTitle),
            channelId = CHANNEL_GENERAL,
            dedupeKey = key,
            requestId = null,
            notificationId = key.hashCode(),
        )
    }
}

/**
 * Dedupes notifications by prompt_id / request_id / completion key and suppresses them when the
 * app is in the foreground with that exact session open.
 */
class NotificationGate(private val maxSeen: Int = 200) {
    private val seen = LinkedHashSet<String>()

    @Synchronized
    fun allow(item: NotifyItem, presence: AppPresence): Boolean =
        allow(item, presence.foreground, presence.activeHostId, presence.activeProfile, presence.activeSessionId)

    @Synchronized
    fun allow(
        item: NotifyItem,
        foreground: Boolean,
        activeHostId: String?,
        activeProfile: String?,
        activeSessionId: String?,
    ): Boolean {
        val sameOpen = foreground &&
            activeHostId == item.hostId &&
            activeProfile == item.profile &&
            activeSessionId == item.sessionId
        if (sameOpen) return false
        if (!seen.add(item.dedupeKey)) return false
        while (seen.size > maxSeen) seen.remove(seen.first())
        return true
    }

    @Synchronized
    fun clear() {
        seen.clear()
    }
}
