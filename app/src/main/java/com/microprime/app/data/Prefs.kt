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
        const val KEY_EQ_LOW = "eq_low"
        const val KEY_EQ_MID = "eq_mid"
        const val KEY_EQ_HIGH = "eq_high"
        const val KEY_STEREO_WIDTH = "stereo_width"
        const val KEY_WINDOW_X = "window_x"
        const val KEY_WINDOW_Y = "window_y"
        const val KEY_SOUNDPAD_MODE = "soundpad_mode"
        const val KEY_SHUFFLE = "shuffle"
        const val KEY_REPEAT = "repeat"
        const val KEY_REVERB_ENABLED = "reverb_enabled"
        const val KEY_REVERB_ROOM = "reverb_room"
        const val KEY_REVERB_DAMPING = "reverb_damping"
        const val KEY_REVERB_WET = "reverb_wet"
        const val KEY_NORMALIZE = "normalize"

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

    // --- 3-полосный EQ (десятые доли дБ) ---

    var eqLow: Int
        get() = prefs.getInt(KEY_EQ_LOW, 0).coerceIn(-120, 120)
        set(value) = prefs.edit().putInt(KEY_EQ_LOW, value.coerceIn(-120, 120)).apply()

    var eqMid: Int
        get() = prefs.getInt(KEY_EQ_MID, 0).coerceIn(-120, 120)
        set(value) = prefs.edit().putInt(KEY_EQ_MID, value.coerceIn(-120, 120)).apply()

    var eqHigh: Int
        get() = prefs.getInt(KEY_EQ_HIGH, 0).coerceIn(-120, 120)
        set(value) = prefs.edit().putInt(KEY_EQ_HIGH, value.coerceIn(-120, 120)).apply()

    // --- Размах стерео (0 — моно, 100 — исходный, 200 — вдвое шире) ---

    var stereoWidth: Int
        get() = prefs.getInt(KEY_STEREO_WIDTH, 100).coerceIn(0, 200)
        set(value) = prefs.edit().putInt(KEY_STEREO_WIDTH, value.coerceIn(0, 200)).apply()

    // --- Положение плавающего окна ---

    /**
     * X плавающего окна в пикселях.
     *
     * -1 — положение ещё не задано (первый запуск).
     */
    var windowX: Int
        get() = prefs.getInt(KEY_WINDOW_X, -1)
        set(value) = prefs.edit().putInt(KEY_WINDOW_X, value).apply()

    /** Y плавающего окна в пикселях. */
    var windowY: Int
        get() = prefs.getInt(KEY_WINDOW_Y, -1)
        set(value) = prefs.edit().putInt(KEY_WINDOW_Y, value).apply()

    // --- Режим звука ---

    /**
     * Саундпад-режим (звук уходит в микрофон) включён?
     *
     * По умолчанию включён — это основной сценарий приложения.
     */
    var soundpadMode: Boolean
        get() = prefs.getBoolean(KEY_SOUNDPAD_MODE, true)
        set(value) = prefs.edit().putBoolean(KEY_SOUNDPAD_MODE, value).apply()

    /** Перемешивание плейлиста. */
    var shuffle: Boolean
        get() = prefs.getBoolean(KEY_SHUFFLE, false)
        set(value) = prefs.edit().putBoolean(KEY_SHUFFLE, value).apply()

    /** Бесконечное воспроизведение. */
    var repeat: Boolean
        get() = prefs.getBoolean(KEY_REPEAT, true)
        set(value) = prefs.edit().putBoolean(KEY_REPEAT, value).apply()

    // --- Реверберация («эффект зала») ---

    /** Реверберация включена. */
    var reverbEnabled: Boolean
        get() = prefs.getBoolean(KEY_REVERB_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_REVERB_ENABLED, value).apply()

    /** Размер «комнаты» (0..100). */
    var reverbRoomSize: Int
        get() = prefs.getInt(KEY_REVERB_ROOM, 70).coerceIn(0, 100)
        set(value) = prefs.edit().putInt(KEY_REVERB_ROOM, value.coerceIn(0, 100)).apply()

    /** Затухание верхов в хвосте (0..100). */
    var reverbDamping: Int
        get() = prefs.getInt(KEY_REVERB_DAMPING, 40).coerceIn(0, 100)
        set(value) = prefs.edit().putInt(KEY_REVERB_DAMPING, value.coerceIn(0, 100)).apply()

    /** Доля реверберации в выходе (0..100). */
    var reverbWet: Int
        get() = prefs.getInt(KEY_REVERB_WET, 25).coerceIn(0, 100)
        set(value) = prefs.edit().putInt(KEY_REVERB_WET, value.coerceIn(0, 100)).apply()

    /** Выравнивание громкости между треками. */
    var normalize: Boolean
        get() = prefs.getBoolean(KEY_NORMALIZE, true)
        set(value) = prefs.edit().putBoolean(KEY_NORMALIZE, value).apply()

    // --- Онбординг ---

    var onboardingDone: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_DONE, false)
        set(value) = prefs.edit().putBoolean(KEY_ONBOARDING_DONE, value).apply()
}
