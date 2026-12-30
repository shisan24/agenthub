package com.tangxy.agenthub.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Draft storage scoped by (hostId, profile, sessionId).
 *
 * Text is persisted locally only through [StringStore] (SharedPreferences in the app)
 * and must never be written to logs. Saving blank text removes the entry.
 *
 * Every successful write bumps a per-key version and the global [revision] flow so an open
 * ChatScreen can pick up drafts written by other paths (share panel, draft migration).
 */
class DraftStore(private val store: StringStore) {

    private val versions = ConcurrentHashMap<String, Long>()
    private val counter = AtomicLong(0L)
    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision

    fun load(hostId: String, profile: String, sessionId: String): String =
        store.get(key(hostId, profile, sessionId)).orEmpty()

    fun save(hostId: String, profile: String, sessionId: String, text: String): Boolean {
        val k = key(hostId, profile, sessionId)
        val ok = if (text.isEmpty()) store.remove(k) else store.put(k, text)
        if (ok) bump(k)
        return ok
    }

    fun clear(hostId: String, profile: String, sessionId: String): Boolean {
        val k = key(hostId, profile, sessionId)
        val ok = store.remove(k)
        if (ok) bump(k)
        return ok
    }

    /** Monotonic version of the draft at (hostId, profile, sessionId); 0 when never written here. */
    fun version(hostId: String, profile: String, sessionId: String): Long =
        versions[key(hostId, profile, sessionId)] ?: 0L

    private fun bump(k: String) {
        val v = counter.incrementAndGet()
        versions[k] = v
        _revision.value = v
    }

    fun key(hostId: String, profile: String, sessionId: String): String =
        "hermes.ndraft.v2|" + enc(hostId) + "|" + enc(profile) + "|" + enc(sessionId)

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
}

/**
 * Keeps one ChatScreen input in sync with its persisted draft.
 *
 * Own keystrokes record the resulting version so their own revision event is ignored; any
 * other writer (share apply, migration, another screen) produces a newer version and is
 * returned from [onExternalChange] for the UI to display.
 */
class DraftSync(
    private val drafts: DraftStore,
    private val hostId: String,
    private val profile: String,
    private val sessionId: String,
) {
    var version: Long = drafts.version(hostId, profile, sessionId)
        private set

    fun initial(): String = drafts.load(hostId, profile, sessionId).also {
        version = drafts.version(hostId, profile, sessionId)
    }

    /** Returns the new draft text when another writer changed this draft, else null. */
    fun onExternalChange(): String? {
        val v = drafts.version(hostId, profile, sessionId)
        if (v == version) return null
        version = v
        return drafts.load(hostId, profile, sessionId)
    }

    fun onUserInput(text: String) {
        drafts.save(hostId, profile, sessionId, text)
        version = drafts.version(hostId, profile, sessionId)
    }
}
