package com.tangxy.agenthub.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Multi-computer store. Mirrors Web ServerEntry fields: id/name/url/username/profile/lastUsed.
 * Persisted through [StringStore] (SharedPreferences) under hosts_v1 / current_v1.
 */
class HostRepository(private val store: StringStore) {

    fun load(): List<HostEntry> {
        val raw = store.get(KEY_HOSTS) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<HostEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "")
            if (id.isEmpty()) continue
            val url = HubApi.normalizeBase(o.optString("url", "")) ?: continue
            out.add(
                HostEntry(
                    id = id,
                    name = sanitizeName(o.optString("name", ""), url),
                    url = url,
                    username = o.optString("username", "").trim(),
                    profile = sanitizeProfile(o.optString("profile", "")),
                    lastUsed = o.optLong("lastUsed", 0L),
                )
            )
        }
        return out
    }

    fun save(hosts: List<HostEntry>) {
        val arr = JSONArray()
        for (h in hosts) {
            arr.put(
                JSONObject().apply {
                    put("id", h.id)
                    put("name", h.name)
                    put("url", h.url)
                    put("username", h.username)
                    put("profile", h.profile)
                    put("lastUsed", h.lastUsed)
                }
            )
        }
        store.put(KEY_HOSTS, arr.toString())
    }

    fun currentId(): String? = store.get(KEY_CURRENT)?.trim()?.takeIf { it.isNotEmpty() }

    fun currentHost(): HostEntry? {
        val id = currentId() ?: return null
        return load().firstOrNull { it.id == id }
    }

    /** Marks [id] as the current host and updates lastUsed. Returns the touched entry. */
    fun setCurrent(id: String): HostEntry? {
        val list = load()
        val target = list.firstOrNull { it.id == id } ?: return null
        val touched = target.copy(lastUsed = System.currentTimeMillis())
        save(list.map { if (it.id == id) touched else it })
        store.put(KEY_CURRENT, id)
        return touched
    }

    /**
     * Persists the active profile for [id] (local-only profile switch; protocol §3.4).
     * Blank profiles fall back to "default". Returns the updated entry, or null if unknown.
     */
    fun setProfile(id: String, profile: String): HostEntry? {
        val list = load()
        val index = list.indexOfFirst { it.id == id }
        if (index < 0) return null
        val updated = list[index].copy(profile = sanitizeProfile(profile), lastUsed = System.currentTimeMillis())
        save(list.mapIndexed { i, h -> if (i == index) updated else h })
        return updated
    }

    /** Adds or updates a host after normalization. Returns null when the URL is invalid. */
    fun addOrUpdate(entry: HostEntry): HostEntry? {
        val url = HubApi.normalizeBase(entry.url) ?: return null
        val normalized = entry.copy(
            id = entry.id.trim().ifEmpty { newId() },
            name = sanitizeName(entry.name, url),
            url = url,
            username = entry.username.trim(),
            profile = sanitizeProfile(entry.profile),
        )
        val list = load().toMutableList()
        val index = list.indexOfFirst { it.id == normalized.id }
        if (index >= 0) list[index] = normalized else list.add(normalized)
        save(list)
        return normalized
    }

    fun delete(id: String): HostEntry? {
        val list = load()
        val removed = list.firstOrNull { it.id == id } ?: return null
        save(list.filterNot { it.id == id })
        if (currentId() == id) store.remove(KEY_CURRENT)
        return removed
    }

    companion object {
        private const val KEY_HOSTS = "hosts_v1"
        private const val KEY_CURRENT = "current_v1"

        fun newId(): String = "srv_" + UUID.randomUUID().toString().replace("-", "").take(4)

        fun sanitizeName(name: String, url: String): String =
            name.trim().take(80).ifEmpty { hostOf(url) }

        fun hostOf(url: String): String {
            val s = url.trim()
            val withScheme = if (s.startsWith("http://") || s.startsWith("https://")) s else "http://$s"
            return withScheme.toHttpUrlOrNull()?.host ?: s
        }

        fun sanitizeProfile(profile: String): String = profile.trim().ifEmpty { "default" }
    }
}
