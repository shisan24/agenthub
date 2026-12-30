package com.tangxy.agenthub.data

/** Result of evaluating one pending notification target. */
sealed interface DeepLinkAction {
    data object None : DeepLinkAction
    data object Invalid : DeepLinkAction
    data class NeedLogin(val hostId: String) : DeepLinkAction
    data class Open(val hostId: String, val profile: String, val sessionId: String) : DeepLinkAction
}

/**
 * One-shot deep-link state machine.
 *
 * - [decide] is called at most once per delivered notification target (the caller clears the
 *   persisted pending target before applying the action), so a route change or pressing back can
 *   never re-trigger an automatic login redirect.
 * - When the target host has no cookies the target is kept only in memory ([deferred]) and the UI
 *   opens the login page once. [onLoginSuccess] consumes it exactly once for the matching host;
 *   logging in as another host or leaving the login page leaves nothing pending on disk.
 */
class DeepLinkCoordinator {
    private var deferred: NotificationTarget? = null

    fun decide(
        target: NotificationTarget?,
        hosts: List<HostEntry>,
        hasCookies: (HostEntry) -> Boolean,
    ): DeepLinkAction {
        if (target == null) return DeepLinkAction.None
        val host = NotificationTargets.resolve(target, hosts)
        if (host == null) {
            deferred = null
            return DeepLinkAction.Invalid
        }
        if (!hasCookies(host)) {
            deferred = target
            return DeepLinkAction.NeedLogin(host.id)
        }
        deferred = null
        return DeepLinkAction.Open(host.id, HostRepository.sanitizeProfile(target.profile), target.sid)
    }

    /** Returns the deferred target when the just-logged-in host matches; consumed at most once. */
    fun onLoginSuccess(hostId: String, hosts: List<HostEntry>): NotificationTarget? {
        val target = deferred ?: return null
        val host = NotificationTargets.resolve(target, hosts) ?: run {
            deferred = null
            return null
        }
        if (host.id != hostId) return null
        deferred = null
        return target
    }

    fun hasDeferred(): Boolean = deferred != null

    fun clear() {
        deferred = null
    }
}

/** Resolves which host/profile a SessionDetail route should open. */
object SessionRouting {
    /**
     * Explicit hostId must match a saved host (no fallback to currentHost when it is missing).
     * A non-blank profile overrides the host's current profile for scoping drafts/WS/REST.
     */
    fun resolveHost(
        hosts: List<HostEntry>,
        current: HostEntry?,
        hostId: String?,
        profile: String?,
    ): HostEntry? {
        val p = profile?.trim()?.takeIf { it.isNotEmpty() }
        if (!hostId.isNullOrBlank()) {
            val host = hosts.firstOrNull { it.id == hostId } ?: return null
            return if (p != null) host.copy(profile = HostRepository.sanitizeProfile(p)) else host
        }
        val host = current ?: return null
        return if (p != null) host.copy(profile = HostRepository.sanitizeProfile(p)) else host
    }
}
