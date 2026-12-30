package com.tangxy.agenthub.data

enum class AhThemeMode(val storageValue: String, val label: String) {
    SYSTEM("system", "跟随系统"),
    LIGHT("light", "浅色"),
    DARK("dark", "深色");

    companion object {
        fun parse(raw: String?): AhThemeMode =
            entries.firstOrNull { it.storageValue == raw?.trim() } ?: SYSTEM
    }
}

fun AhThemeMode.useDark(systemDark: Boolean): Boolean = when (this) {
    AhThemeMode.SYSTEM -> systemDark
    AhThemeMode.LIGHT -> false
    AhThemeMode.DARK -> true
}

/** Persists the appearance choice under hermes.theme (system/light/dark). */
class ThemeStore(private val store: StringStore) {
    fun load(): AhThemeMode = AhThemeMode.parse(store.get(KEY))

    fun save(mode: AhThemeMode) {
        store.put(KEY, mode.storageValue)
    }

    companion object {
        const val KEY = "hermes.theme"
    }
}
