package com.microprime.app.floating

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build

/**
 * Управление аудиофокусом.
 *
 * Без него MicroPrime перебивает другие приложения: музыка из плеера
 * глушит уведомления, навигатор или даже чужой разговор.
 *
 * С правильным фокусом поведение становится штатным:
 *  - при входящем звонке музыка приглушается, а не ломает разговор;
 *  - другое приложение с музыкой может перехватить фокус;
 *  - при потере фокуса мы либо паузим, либо слегка приглушаем.
 */
class AudioFocusController(private val context: Context) {

    /** Что делать, когда фокус потерян (временно). */
    enum class LossAction {
        /** Полная пауза (звонок, другой аудиоплеер). */
        PAUSE,

        /** Приглушение до 20% (уведомления, навигатор). */
        DUCK,
    }

    private var focusRequest: AudioFocusRequest? = null
    private var hasFocus = false

    /** Вызывается, когда фокус получен. */
    var onFocusGained: (() -> Unit)? = null

    /** Вызывается, когда фокус потерян (с указанием, что делать). */
    var onFocusLost: ((LossAction) -> Unit)? = null

    /**
     * Запрашивает аудиофокус.
     *
     * @param willPauseIfDuckable true — если система предложит «приглушить»,
     *   мы приглушим; false — просто потеряем фокус.
     * @return true, если фокус получен.
     */
    fun request(willPauseIfDuckable: Boolean = false): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false

        return try {
            val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()

                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setWillPauseWhenDucked(willPauseIfDuckable)
                    .setOnAudioFocusChangeListener { change ->
                        onFocusChange(change)
                    }
                    .build()

                focusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    { change -> onFocusChange(change) },
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN
                )
            }

            hasFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (hasFocus) {
                onFocusGained?.invoke()
            }
            hasFocus
        } catch (t: Throwable) {
            false
        }
    }

    /** Освобождает аудиофокус. */
    fun abandon() {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(
                    { change -> onFocusChange(change) }
                )
            }
        } catch (t: Throwable) {
            // Игнорируем.
        }
        hasFocus = false
    }

    /** Есть ли сейчас фокус. */
    fun hasFocus(): Boolean = hasFocus

    private fun onFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true
                onFocusGained?.invoke()
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasFocus = false
                onFocusLost?.invoke(LossAction.PAUSE)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasFocus = false
                onFocusLost?.invoke(LossAction.PAUSE)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // Система предлагает приглушить — так и делаем.
                onFocusLost?.invoke(LossAction.DUCK)
            }
        }
    }
}
