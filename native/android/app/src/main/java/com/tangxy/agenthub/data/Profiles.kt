package com.tangxy.agenthub.data

import org.json.JSONArray
import org.json.JSONObject

/** One row of GET /api/profiles (protocol-v2 §3.4). */
data class ProfileInfo(
    val name: String,
    val displayName: String = "",
    val isDefault: Boolean = false,
    val gatewayRunning: Boolean = false,
) {
    /** Display name when the server provides one, otherwise the profile id. */
    val title: String get() = displayName.ifBlank { name }
}

/** Small JSON helpers shared by the M5 list parsers (tolerates null fields). */
internal object Wave5Json {
    fun str(o: JSONObject, key: String): String {
        if (!o.has(key) || o.isNull(key)) return ""
        return o.optString(key, "").trim()
    }

    /** Finds the array either at the root or under one of [keys]. */
    fun arrayOf(body: String, vararg keys: String): JSONArray? {
        if (body.isBlank()) return null
        runCatching { JSONArray(body) }.getOrNull()?.let { return it }
        val o = runCatching { JSONObject(body) }.getOrNull() ?: return null
        for (k in keys) {
            if (!o.has(k) || o.isNull(k)) continue
            o.optJSONArray(k)?.let { return it }
        }
        return null
    }
}

object Profiles {
    /** Parses `{profiles:[...]}` (or a bare array); skips blank/duplicate names. */
    fun parse(body: String): List<ProfileInfo> {
        val arr = Wave5Json.arrayOf(body, "profiles") ?: return emptyList()
        val out = ArrayList<ProfileInfo>(arr.length())
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = Wave5Json.str(o, "name")
            if (name.isEmpty() || !seen.add(name)) continue
            out.add(
                ProfileInfo(
                    name = name,
                    displayName = Wave5Json.str(o, "display_name"),
                    isDefault = o.optBoolean("is_default", false),
                    gatewayRunning = o.optBoolean("gateway_running", false),
                )
            )
        }
        return out
    }
}

/** Persistence helper for switching the active profile of one host (local only). */
object ActiveProfile {
    /**
     * Updates [hostId]'s profile in [HostRepository] and returns the updated entry.
     * Never calls the global POST /api/profiles/active; this is a client-side switch.
     */
    fun switchTo(repo: HostRepository, hostId: String, profile: String): HostEntry? {
        if (hostId.isBlank()) return null
        return repo.setProfile(hostId, profile)
    }
}
