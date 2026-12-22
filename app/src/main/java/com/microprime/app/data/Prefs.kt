package com.microprime.app.data

import android.content.Context
import android.content.SharedPreferences

/**
 * Хранилище пользовательских настроек MicroPrime.
 *
 * Хранит:
 *  - список приложений, над которыми должно показываться плавающее окно;
 *  - выбранные аудиофайлы (пути);
 *  - громкость (1..300%) и параметры басбуста;
 *  - флаг завершения онбординга.
 */
class Prefs private constructor(private val prefs: SharedPreferences) {

    companion object {
        private const val FILE = "microprime_prefs"

        /** Максимальная громкость в процентах. */
        const val MAX_VOLUME = 500

        const val KEY_TARGET_APPS = "target_apps"
        const val KEY_TRACKS = "tracks"
        const val KEY_VOLUME = "volume_percent"
        const val KEY_BASS_ENABLED = "bass_enabled"
        const val KEY_BASS_STRENGTH = "bass_strength"
        const val KEY_ONBOARDING_DONE = "onboarding_done"
        const val KEY_MONITOR_ENABLED = "monitor_enabled"

        @Volatile
        private var instance: Prefs? = null

        fun get(context: Context): Prefs =
            instance ?: synchronized(this) {
                instance ?: Prefs(
                    context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
                ).also { instance = it }
            }
    }

    // --- Приложения для плавающего окна ---

    /** Возвращает набор packageName выбранных приложений. */
    fun targetApps(): Set<String> =
        prefs.getStringSet(KEY_TARGET_APPS, emptySet()) ?: emptySet()

    fun setTargetApps(apps: Set<String>) {
        prefs.edit().putStringSet(KEY_TARGET_APPS, apps).apply()
    }

    fun isTargetApp(packageName: String): Boolean = targetApps().contains(packageName)

    // --- Плейлист ---

    /** Список выбранных треков (пути к файлам). */
    fun tracks(): List<String> {
        val raw = prefs.getString(KEY_TRACKS, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split('\n').filter { it.isNotBlank() }
    }

    fun setTracks(paths: List<String>) {
        prefs.edit().putString(KEY_TRACKS, paths.joinToString("\n")).apply()
    }

    // --- DSP ---

    var volumePercent: Int
        get() = prefs.getInt(KEY_VOLUME, 100).coerceIn(1, MAX_VOLUME)
        set(value) = prefs.edit().putInt(KEY_VOLUME, value.coerceIn(1, MAX_VOLUME)).apply()

    var bassEnabled: Boolean
        get() = prefs.getBoolean(KEY_BASS_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_BASS_ENABLED, value).apply()

    var bassStrength: Int
        get() = prefs.getInt(KEY_BASS_STRENGTH, 60).coerceIn(0, 100)
        set(value) = prefs.edit().putInt(KEY_BASS_STRENGTH, value.coerceIn(0, 100)).apply()

    var monitorEnabled: Boolean
        get() = prefs.getBoolean(KEY_MONITOR_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_MONITOR_ENABLED, value).apply()

    // --- Онбординг ---

    var onboardingDone: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_DONE, false)
        set(value) = prefs.edit().putBoolean(KEY_ONBOARDING_DONE, value).apply()
}
