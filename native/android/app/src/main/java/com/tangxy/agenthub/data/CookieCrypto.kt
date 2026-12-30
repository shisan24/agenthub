package com.tangxy.agenthub.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Versioned envelope helpers for persisted cookie JSON. */
object CookieEnvelope {
    const val PREFIX = "v1:"

    fun isEncrypted(stored: String?): Boolean = stored != null && stored.startsWith(PREFIX)
}

/** Encrypts/decrypts the cookie JSON blob before it reaches SharedPreferences. */
interface CookieProtector {
    /** Returns a versioned ciphertext envelope; throws when no usable key is available. */
    fun protect(plain: String): String

    /** Returns the plaintext, or null when the envelope is corrupt / from another key. */
    fun unprotect(stored: String): String?
}

/**
 * AES-256-GCM using a [SecretKey] from a provider function. The same class is used on Android
 * with an AndroidKeyStore key and in JVM tests with a fixed in-memory key.
 * Envelope: "v1:" + base64(12-byte IV || ciphertext || 16-byte GCM tag).
 */
class AesGcmCookieProtector(private val keyProvider: () -> SecretKey) : CookieProtector {

    override fun protect(plain: String): String {
        val key = keyProvider()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // No explicit IV: AndroidKeyStore keys with randomizedEncryptionRequired generate the
        // IV server-side (passing GCMParameterSpec would fail with CALLER_NONCE_PROHIBITED);
        // the JVM SunJCE provider also generates a random IV here and exposes it via cipher.iv.
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv ?: throw IllegalStateException("AES-GCM IV unavailable")
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val packed = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, packed, 0, iv.size)
        System.arraycopy(ciphertext, 0, packed, iv.size, ciphertext.size)
        return CookieEnvelope.PREFIX + B64.encode(packed)
    }

    override fun unprotect(stored: String): String? {
        if (!stored.startsWith(CookieEnvelope.PREFIX)) return null
        val packed = B64.decode(stored.removePrefix(CookieEnvelope.PREFIX)) ?: return null
        if (packed.size <= IV_LEN) return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            // Stored layout is IV(12) || ciphertext+tag; decrypt always takes the stored IV,
            // which AndroidKeyStore permits for decryption.
            cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(TAG_BITS, packed, 0, IV_LEN))
            val plain = cipher.doFinal(packed, IV_LEN, packed.size - IV_LEN)
            String(plain, Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LEN = 12
        const val TAG_BITS = 128

        fun rawKey(bytes: ByteArray): SecretKey = SecretKeySpec(bytes, "AES")

        fun randomKey(): SecretKey {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return rawKey(bytes)
        }
    }
}

/**
 * Android Keystore backed AES key (alias fixed, AES/GCM/NoPadding, non-exportable).
 * [create] returns null if the Keystore is unusable so callers can fall back cleanly.
 */
object CookieKeyStore {
    const val ALIAS = "agenthub_cookie_aes_v1"
    private const val PROVIDER = "AndroidKeyStore"

    fun create(): CookieProtector? = runCatching {
        AesGcmCookieProtector { key() }
    }.getOrNull()

    fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }
}

/** Small pure-Kotlin base64 (android.util.Base64 is unavailable in local JVM unit tests). */
internal object B64 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val REVERSE = IntArray(128) { -1 }.also {
        for (i in ALPHABET.indices) it[ALPHABET[i].code] = i
    }

    fun encode(input: ByteArray): String {
        val out = StringBuilder((input.size + 2) / 3 * 4)
        var i = 0
        while (i < input.size) {
            val b0 = input[i].toInt() and 0xFF
            val b1 = if (i + 1 < input.size) input[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < input.size) input[i + 2].toInt() and 0xFF else 0
            val n = (b0 shl 16) or (b1 shl 8) or b2
            out.append(ALPHABET[(n ushr 18) and 63])
            out.append(ALPHABET[(n ushr 12) and 63])
            out.append(if (i + 1 < input.size) ALPHABET[(n ushr 6) and 63] else '=')
            out.append(if (i + 2 < input.size) ALPHABET[n and 63] else '=')
            i += 3
        }
        return out.toString()
    }

    fun decode(text: String): ByteArray? {
        val s = text.trim()
        if (s.isEmpty()) return ByteArray(0)
        if (s.length % 4 != 0) return null
        val out = java.io.ByteArrayOutputStream(s.length / 4 * 3)
        var i = 0
        while (i < s.length) {
            val c0 = s[i]
            val c1 = s[i + 1]
            val c2 = s[i + 2]
            val c3 = s[i + 3]
            val v0 = value(c0) ?: return null
            val v1 = value(c1) ?: return null
            val v2 = if (c2 == '=') 0 else (value(c2) ?: return null)
            val v3 = if (c3 == '=') 0 else (value(c3) ?: return null)
            val n = (v0 shl 18) or (v1 shl 12) or (v2 shl 6) or v3
            out.write((n ushr 16) and 0xFF)
            if (c2 != '=') out.write((n ushr 8) and 0xFF)
            if (c3 != '=') out.write(n and 0xFF)
            i += 4
        }
        return out.toByteArray()
    }

    private fun value(c: Char): Int? {
        if (c.code >= 128) return null
        val v = REVERSE[c.code]
        return if (v >= 0) v else null
    }
}
