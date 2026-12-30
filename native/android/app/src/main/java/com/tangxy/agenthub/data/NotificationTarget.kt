package com.tangxy.agenthub.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/**
 * Notification target V2 (protocol-v2 §5.2, fixtures/native/02-notification-target-v2.json).
 * Pure data + validation so both the notification builder and the deep-link parser share one contract.
 */
data class NotificationTarget(
    val v: Int = 2,
    val eventId: String,
    val serverId: String,
    val origin: String,
    val profile: String,
    val sid: String,
    val kind: String,
    val requestId: String? = null,
    val createdAt: Long,
)

object NotificationTargets {
    const val MAX_EVENT_ID = 160
    const val MAX_SERVER_ID = 160
    const val MAX_ORIGIN = 512
    const val MAX_PROFILE = 160
    const val MAX_SID = 512
    const val MAX_KIND = 64
    const val MAX_REQUEST_ID = 512

    private fun hasControl(s: String): Boolean = s.any { it.code < 0x20 || it.code == 0x7f }

    private fun cleanRequired(raw: String?, max: Int): String? {
        if (raw == null || hasControl(raw)) return null
        val t = raw.trim()
        return if (t.isEmpty() || t.length > max) null else t
    }

    /** Strict http(s) origin: no path beyond "/", no query/fragment/userinfo. */
    fun isHttpOrigin(raw: String): Boolean {
        val s = raw.trim()
        if (!s.startsWith("http://") && !s.startsWith("https://")) return false
        val u = s.toHttpUrlOrNull() ?: return false
        if (u.username.isNotEmpty() || u.password.isNotEmpty()) return false
        if (u.encodedPath != "/" && u.encodedPath.isNotEmpty()) return false
        if (u.query != null || u.fragment != null) return false
        return true
    }

    fun validate(input: NotificationTarget): NotificationTarget? {
        if (input.v != 2) return null
        val eventId = cleanRequired(input.eventId, MAX_EVENT_ID) ?: return null
        val serverId = cleanRequired(input.serverId, MAX_SERVER_ID) ?: return null
        val profile = cleanRequired(input.profile, MAX_PROFILE) ?: return null
        val sid = cleanRequired(input.sid, MAX_SID) ?: return null
        val kind = cleanRequired(input.kind, MAX_KIND) ?: return null
        if (input.origin.length > MAX_ORIGIN || hasControl(input.origin)) return null
        val origin = input.origin.trim()
        if (origin.isEmpty() || !isHttpOrigin(origin)) return null
        val requestRaw = input.requestId
        val requestId: String?
        if (requestRaw == null) {
            requestId = null
        } else {
            if (requestRaw.length > MAX_REQUEST_ID || hasControl(requestRaw)) return null
            requestId = requestRaw.trim().ifEmpty { null }
        }
        if (input.createdAt <= 0L) return null
        return NotificationTarget(
            v = 2,
            eventId = eventId,
            serverId = serverId,
            origin = origin,
            profile = profile,
            sid = sid,
            kind = kind,
            requestId = requestId,
            createdAt = input.createdAt,
        )
    }

    /** Accepts only string fields (numbers where strings are required are rejected). */
    fun parse(json: JSONObject?): NotificationTarget? {
        if (json == null) return null
        val v = when (val raw = json.opt("v")) {
            is Number -> raw.toInt()
            else -> return null
        }
        fun str(key: String): String? = json.opt(key) as? String
        val eventId = str("eventId") ?: return null
        val serverId = str("serverId") ?: return null
        val origin = str("origin") ?: return null
        val profile = str("profile") ?: return null
        val sid = (str("sid") ?: str("sessionId")) ?: return null
        val kind = str("kind") ?: return null
        val requestId = when (val raw = json.opt("requestId")) {
            null, JSONObject.NULL -> null
            is String -> raw
            else -> return null
        }
        val createdAt = when (val raw = json.opt("createdAt")) {
            is Number -> raw.toLong()
            else -> return null
        }
        return validate(NotificationTarget(v, eventId, serverId, origin, profile, sid, kind, requestId, createdAt))
    }

    /** Builds a target from PendingIntent extras; any missing required extra rejects the target. */
    fun fromValues(
        eventId: String?,
        serverId: String?,
        origin: String?,
        profile: String?,
        sessionId: String?,
        requestId: String?,
        kind: String?,
        createdAt: Long,
    ): NotificationTarget? {
        if (eventId == null || serverId == null || origin == null || profile == null ||
            sessionId == null || kind == null
        ) return null
        return validate(
            NotificationTarget(
                v = 2,
                eventId = eventId,
                serverId = serverId,
                origin = origin,
                profile = profile,
                sid = sessionId,
                kind = kind,
                requestId = requestId,
                createdAt = createdAt,
            )
        )
    }

    fun toJson(target: NotificationTarget): JSONObject = JSONObject().apply {
        put("v", target.v)
        put("eventId", target.eventId)
        put("serverId", target.serverId)
        put("origin", target.origin)
        put("profile", target.profile)
        put("sid", target.sid)
        put("kind", target.kind)
        if (target.requestId != null) put("requestId", target.requestId) else put("requestId", JSONObject.NULL)
        put("createdAt", target.createdAt)
    }

    /**
     * Matches a local saved host. Prefer serverId; when present the origin and profile must match.
     * When serverId is unknown, fall back to an exact origin + profile match. Anything else is rejected.
     */
    fun resolve(target: NotificationTarget, hosts: List<HostEntry>): HostEntry? {
        val origin = HubApi.normalizeBase(target.origin) ?: return null
        val byId = hosts.firstOrNull { it.id == target.serverId }
        if (byId != null) {
            if (HubApi.normalizeBase(byId.url) != origin) return null
            if (HostRepository.sanitizeProfile(byId.profile) != target.profile) return null
            return byId
        }
        return hosts.firstOrNull {
            HubApi.normalizeBase(it.url) == origin &&
                HostRepository.sanitizeProfile(it.profile) == target.profile
        }
    }
}

/** Persists a validated deep-link target until the app can consume it (login / list ready). */
class PendingNavStore(private val store: StringStore) {
    fun save(target: NotificationTarget) {
        store.put(KEY, NotificationTargets.toJson(target).toString())
    }

    fun load(): NotificationTarget? {
        val raw = store.get(KEY) ?: return null
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        return NotificationTargets.parse(json)
    }

    fun clear() {
        store.remove(KEY)
    }

    companion object {
        const val KEY = "hermes.notificationTarget.v2"
    }
}
