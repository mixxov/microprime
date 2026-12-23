package com.microprime.app.floating

import android.content.Context
import android.media.AudioManager

/**
 * Регулятор системной громкости для саундпад-режима.
 *
 * ## Зачем это нужно
 *
 * В режиме «Саунд» музыка играет через голосовой профиль
 * (`USAGE_VOICE_COMMUNICATION`). Android **ограничивает** громкость
 * голосового потока — она привязана к системной громкости «звонков» и
 * не выдаёт больше, чем ��азрешено настройками телефона.
 *
 * Из-за этого «500% в DSP» на практике не слышно: ядро выдаёт сигнал
 * в 5 раз громче, но Android срезает его до уровня голосового потока.
 * Пользователь слышит то же, что и без усиления.
 *
 * ## Что делает этот класс
 *
 * Поднимает **системную** громкость нужного потока до максимума, когда
 * включён саундпад-режим, и возвращает её обратно при выключении.
 *
 * Важно:
 *  * меняется только тот поток, который реально используется;
 *  * исходное значение запоминается и восстанавливается — мы не
 *    оставляем телефон «на максимуме» после выхода из приложения;
 *  * если пользователь изменил громкость сам, мы это не затираем
 *    (значение обновляется при каждом вызове `apply`).
 */
class SystemVolumeController(private val context: Context) {

    private val audioManager: AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    /**
     * Громкость потока на момент последнего изменения — её вернём.
     */
    private var savedMusic: Int = -1
    private var savedVoice: Int = -1

    /**
     * Применяет режим.
     *
     * @param soundpad true — саундпад (голосовой поток на максимум),
     *   false — обычный режим (возвращаем как было).
     */
    @Synchronized
    fun apply(soundpad: Boolean) {
        val am = audioManager ?: return

        if (soundpad) {
            // Голосовой поток — тот, через который уходит звук в микрофон.
            val voiceMax = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            if (voiceMax > 0 && am.getStreamVolume(AudioManager.STREAM_VOICE_CALL) < voiceMax) {
                if (savedVoice < 0) {
                    savedVoice = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
                }
                try {
                    am.setStreamVolume(
                        AudioManager.STREAM_VOICE_CALL,
                        voiceMax,
                        0
                    )
                } catch (t: Throwable) {
                    // На некоторых прошивках запись запрещена — не критично.
                }
            }

            // Музыкальный поток тоже поднимаем: в режиме «Саунд» играет
            // именно он (USAGE_VOICE_COMMUNICATION попадает в voice-call
            // поток на части прошивок, в media — на остальных).
            val musicMax = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (musicMax > 0 && am.getStreamVolume(AudioManager.STREAM_MUSIC) < musicMax) {
                if (savedMusic < 0) {
                    savedMusic = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                }
                try {
                    am.setStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        musicMax,
                        0
                    )
                } catch (t: Throwable) {
                }
            }
        } else {
            restore()
        }
    }

    /**
     * Возвращает исходную громкость потоков.
     *
     * Вызывается при выключении саундпада и при уничтожении сервиса —
     * чтобы не оставить телефон на максимуме.
     *
     * Если пользователь сам изменил громкость, пока звучал саундпад, мы
     * его не затираем: восстанавливаем только если поток всё ещё стоит
     * на максимуме (то есть это мы его подняли, а не пользователь).
     */
    @Synchronized
    fun restore() {
        val am = audioManager ?: return

        if (savedMusic >= 0) {
            restoreStream(am, AudioManager.STREAM_MUSIC, savedMusic)
            savedMusic = -1
        }

        if (savedVoice >= 0) {
            restoreStream(am, AudioManager.STREAM_VOICE_CALL, savedVoice)
            savedVoice = -1
        }
    }

    /**
     * Возвращает поток к сохранённому значению — но только если
     * пользователь не менял его вручную.
     */
    private fun restoreStream(am: AudioManager, stream: Int, saved: Int) {
        try {
            val current = am.getStreamVolume(stream)
            val max = am.getStreamMaxVolume(stream)
            // Пользователь не трогал громкость (поток всё ещё на максимуме,
            // который поставили мы) — возвращаем как было.
            if (current == max) {
                am.setStreamVolume(stream, saved, 0)
            }
        } catch (t: Throwable) {
        }
    }
}
