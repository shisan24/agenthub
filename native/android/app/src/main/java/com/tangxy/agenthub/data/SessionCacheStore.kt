package com.tangxy.agenthub.data

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Offline cache of the last successful session list, scoped by (hostId, profile).
 *
 * Stored as JSON in SharedPreferences via [StringStore]:
 * `[{id, title, running, last_active_at, pinned, archived, message_count, profile}]`
 * — metadata only, never message bodies/previews. Capped at [MAX_ITEMS].
 * An index key lets [clearHost] remove every profile belonging to a deleted/logged-out host.
 */
class SessionCacheStore(private val store: StringStore) {

    /** Returns null when there is no readable cache for this host+profile. */
    fun load(hostId: String, profile: String): List<SessionItem>? {
        val raw = store.get(key(hostId, profile)) ?: return null
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return null
        val out = ArrayList<SessionItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "")
            if (id.isBlank()) continue
            out.add(
                SessionItem(
                    id = id,
                    title = o.optString("title", "").ifBlank { "未命名会话" },
                    lastActiveAt = o.optLong("last_active_at", 0L),
                    messageCount = o.optInt("message_count", 0),
                    running = o.optBoolean("running", false),
                    pinned = o.optBoolean("pinned", false),
                    archived = o.optBoolean("archived", false),
                    profile = o.optString("profile", "").ifBlank { HostRepository.sanitizeProfile(profile) },
                )
            )
        }
        return out
    }

    /** Persists at most [MAX_ITEMS] rows. Returns false when the write failed. */
    fun save(hostId: String, profile: String, items: List<SessionItem>): Boolean {
        val arr = JSONArray()
        for (it in items.take(MAX_ITEMS)) {
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("title", it.title)
                    .put("running", it.running)
                    .put("last_active_at", it.lastActiveAt)
                    .put("pinned", it.pinned)
                    .put("archived", it.archived)
                    .put("message_count", it.messageCount)
                    .put("profile", it.profile.ifBlank { HostRepository.sanitizeProfile(profile) })
            )
        }
        val ok = store.put(key(hostId, profile), arr.toString())
        if (ok) rememberIndex(hostId, profile, present = true)
        return ok
    }

    fun clear(hostId: String, profile: String): Boolean {
        val ok = store.remove(key(hostId, profile))
        rememberIndex(hostId, profile, present = false)
        return ok
    }

    /** Removes every cached profile for [hostId]; returns how many keys were removed. */
    fun clearHost(hostId: String): Int {
        val prefix = enc(hostId) + "|"
        var removed = 0
        val kept = JSONArray()
        for (entry in indexEntries()) {
            if (entry.startsWith(prefix)) {
                if (store.remove(KEY_PREFIX + entry)) removed++
            } else {
                kept.put(entry)
            }
        }
        store.put(INDEX_KEY, kept.toString())
        return removed
    }

    private fun rememberIndex(hostId: String, profile: String, present: Boolean) {
        val entry = enc(hostId) + "|" + enc(HostRepository.sanitizeProfile(profile))
        val entries = indexEntries().toMutableSet()
        val changed = if (present) entries.add(entry) else entries.remove(entry)
        if (!changed && store.get(INDEX_KEY) != null) return
        val arr = JSONArray()
        for (e in entries) arr.put(e)
        store.put(INDEX_KEY, arr.toString())
    }

    private fun indexEntries(): List<String> {
        val raw = store.get(INDEX_KEY) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optString(i, "")
            if (v.isNotBlank()) out.add(v)
        }
        return out
    }

    private fun key(hostId: String, profile: String): String =
        KEY_PREFIX + enc(hostId) + "|" + enc(HostRepository.sanitizeProfile(profile))

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        const val MAX_ITEMS = 200
        const val KEY_PREFIX = "hermes.sessions_cache.v1|"
        const val INDEX_KEY = "hermes.sessions_cache.index.v1"
    }
}
