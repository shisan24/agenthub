package com.tangxy.agenthub.data

import android.content.Context
import android.content.SharedPreferences

/** Minimal key/value abstraction so repositories and cookie storage are JVM-testable. */
interface StringStore {
    fun get(key: String): String?
    /** Returns true when the value is durably persisted. */
    fun put(key: String, value: String): Boolean
    /** Returns true when the removal is durably persisted. */
    fun remove(key: String): Boolean
}

class SharedPrefsStore(context: Context, name: String) : StringStore {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)

    override fun get(key: String): String? = prefs.getString(key, null)

    override fun put(key: String, value: String): Boolean =
        // commit() keeps "persist before send" durable even if the process dies right after.
        prefs.edit().putString(key, value).commit()

    override fun remove(key: String): Boolean =
        prefs.edit().remove(key).commit()
}
