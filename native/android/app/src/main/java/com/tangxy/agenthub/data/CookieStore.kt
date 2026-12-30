package com.tangxy.agenthub.data

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/** JSON serialization for OkHttp cookies (values stay on device; never logged). */
object CookieCodec {
    fun encode(cookies: List<Cookie>): String {
        val arr = JSONArray()
        for (c in cookies) {
            arr.put(
                JSONObject().apply {
                    put("name", c.name)
                    put("value", c.value)
                    put("expiresAt", c.expiresAt)
                    put("domain", c.domain)
                    put("path", c.path)
                    put("secure", c.secure)
                    put("httpOnly", c.httpOnly)
                    put("persistent", c.persistent)
                    put("hostOnly", c.hostOnly)
                }
            )
        }
        return arr.toString()
    }

    fun decode(json: String?): List<Cookie> {
        if (json.isNullOrBlank()) return emptyList()
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Cookie>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name", "")
            val domain = o.optString("domain", "")
            if (name.isEmpty() || domain.isEmpty()) continue
            val cookie = runCatching {
                val builder = Cookie.Builder()
                    .name(name)
                    .value(o.optString("value", ""))
                    .path(o.optString("path", "/").ifEmpty { "/" })
                if (o.optBoolean("hostOnly", true)) builder.hostOnlyDomain(domain) else builder.domain(".$domain")
                if (o.optBoolean("persistent", true)) builder.expiresAt(o.optLong("expiresAt", Long.MAX_VALUE))
                if (o.optBoolean("secure", false)) builder.secure()
                if (o.optBoolean("httpOnly", false)) builder.httpOnly()
                builder.build()
            }.getOrNull()
            if (cookie != null) out.add(cookie)
        }
        return out
    }
}

/**
 * OkHttp CookieJar persisted in a [StringStore] (SharedPreferences on Android).
 * Cookies are isolated per request origin (scheme://host:port); nothing is logged.
 *
 * When a [protector] is supplied the JSON blob is stored encrypted ("v1:" AES-GCM envelope);
 * legacy plaintext values are decrypted as-is, then rewritten encrypted once (migration).
 * A value that cannot be decrypted is treated as "no cookie" so the user can log in again.
 */
class CookieStore(
    private val store: StringStore,
    private val now: () -> Long = System::currentTimeMillis,
    private val protector: CookieProtector? = null,
) : CookieJar {

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        val key = keyForOrigin(originOf(url))
        val current = read(key).associateBy { identity(it) }.toMutableMap()
        val nowMs = now()
        for (cookie in cookies) {
            val id = identity(cookie)
            if (cookie.expiresAt <= nowMs) current.remove(id) else current[id] = cookie
        }
        write(key, CookieCodec.encode(current.values.toList()))
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val nowMs = now()
        return read(keyForOrigin(originOf(url)))
            .filter { it.expiresAt > nowMs && it.matches(url) }
    }

    /** True when any non-expired cookie is stored for the host origin (best-effort "logged in" probe). */
    fun hasCookiesFor(base: String): Boolean {
        val origin = HubApi.normalizeBase(base) ?: return false
        val url = origin.toHttpUrlOrNull() ?: return false
        val nowMs = now()
        return read(keyForOrigin(originOf(url))).any { it.expiresAt > nowMs }
    }

    /**
     * True when a non-expired upstream cookie (anything except the Hub device cookie) exists for
     * the origin — i.e. a previous account/password login may still be valid after pairing.
     */
    fun hasUpstreamCookiesFor(base: String): Boolean {
        val origin = HubApi.normalizeBase(base) ?: return false
        val url = origin.toHttpUrlOrNull() ?: return false
        val nowMs = now()
        return read(keyForOrigin(originOf(url))).any {
            it.expiresAt > nowMs && it.name != DeviceAdmin.HUB_DEVICE_COOKIE
        }
    }

    /** Removes all cookies stored for the given host origin (accepts bare IP:port too). */
    fun clearOrigin(origin: String) {
        val trimmed = origin.trim()
        if (trimmed.isEmpty()) return
        val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "http://$trimmed"
        val url = withScheme.toHttpUrlOrNull()
        if (url != null) {
            store.remove(keyForOrigin(originOf(url)))
        } else {
            store.remove(keyForOrigin(trimmed.trimEnd('/')))
        }
    }

    private fun read(key: String): List<Cookie> {
        val raw = store.get(key) ?: return emptyList()
        if (CookieEnvelope.isEncrypted(raw)) {
            val p = protector ?: return emptyList()
            val plain = p.unprotect(raw) ?: return emptyList()
            return CookieCodec.decode(plain)
        }
        // Legacy plaintext value: decode normally and migrate to the encrypted envelope once.
        val decoded = CookieCodec.decode(raw)
        val p = protector
        if (p != null && raw.isNotBlank()) {
            val migrated = runCatching { p.protect(raw) }.getOrNull()
            if (migrated != null) store.put(key, migrated)
        }
        return decoded
    }

    private fun write(key: String, plain: String) {
        val p = protector
        if (p == null) {
            store.put(key, plain)
            return
        }
        val encrypted = runCatching { p.protect(plain) }.getOrNull()
        // If the Keystore key is momentarily unavailable, keep the legacy plaintext write so
        // login still works instead of silently dropping the session.
        store.put(key, encrypted ?: plain)
    }

    private fun identity(cookie: Cookie): String =
        "${cookie.name}\u0000${cookie.domain}\u0000${cookie.path}"

    companion object {
        fun originOf(url: HttpUrl): String = "${url.scheme}://${url.host}:${url.port}"

        fun keyForOrigin(origin: String): String {
            val hex = StringBuilder(origin.length * 2 + 2).append("c_")
            for (b in origin.toByteArray(Charsets.UTF_8)) {
                val v = b.toInt() and 0xFF
                hex.append("0123456789abcdef"[v ushr 4])
                hex.append("0123456789abcdef"[v and 0x0F])
            }
            return hex.toString()
        }
    }
}
