package com.microprime.app.floating

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import androidx.core.content.ContextCompat
import com.microprime.app.rust.MicroPrimeNative
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Мониторинг микрофона.
 *
 * Записывает звук с микрофона и сразу же выводит его в динамик —
 * так пользователь слышит себя «так, как слышат другие».
 *
 * DSP (гейн + басбуст + лимитер) применяется в Rust-ядре.
 */
class MicMonitor(private val context: Context) {

    companion object {
        private const val SAMPLE_RATE = 44100
        private const val CHANNEL_COUNT = 1
        private const val FRAMES = 1024
    }

    private var recorder: AudioRecord? = null
    private var thread: Thread? = null
    private val running = AtomicBoolean(false)

    /** Доступно ли Rust-ядро (для DSP обработки). */
    private val coreReady: Boolean = MicroPrimeNative.init()

    @Volatile
    var isActive: Boolean = false
        private set

    private fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /** Запускает мониторинг. Возвращает true при успешном старте. */
    fun start(): Boolean {
        if (isActive) return true
        if (!hasPermission()) return false

        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return false

        val bufferSize = maxOf(minBuffer, FRAMES * 2 * 4)

        val rec = try {
            @Suppress("DEPRECATION")
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (t: Throwable) {
            return false
        }

        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            try {
                rec.release()
            } catch (t2: Throwable) {
            }
            return false
        }

        recorder = rec

        // Отключаем авто-усиление и шумоподавление — нам нужен «сырой» сигнал,
        // чтобы мониторинг звучал как у собеседника.
        @Suppress("DEPRECATION")
        val agc = try {
            AutomaticGainControl.create(rec.audioSessionId)?.also { it.enabled = false }
        } catch (t: Throwable) {
            null
        }
        @Suppress("DEPRECATION")
        val ns = try {
            NoiseSuppressor.create(rec.audioSessionId)?.also { it.enabled = false }
        } catch (t: Throwable) {
            null
        }
        // Акустическое эхоподавление, наоборот, ВКЛЮЧАЕМ: без него звук из
        // динамика попадает обратно в микрофон и пользователь слышит «вой».
        val aec = try {
            AcousticEchoCanceler.create(rec.audioSessionId)?.also { it.enabled = true }
        } catch (t: Throwable) {
            null
        }

        try {
            rec.startRecording()
        } catch (t: Throwable) {
            try {
                rec.release()
            } catch (t2: Throwable) {
            }
            recorder = null
            return false
        }

        isActive = true
        running.set(true)

        // Запускаем вывод в динамик до чтения с микрофона.
        MonitorOutput.start()

        thread = Thread({
            val buf = ShortArray(FRAMES)
            var errorCount = 0
            while (running.get()) {
                val read = try {
                    rec.read(buf, 0, FRAMES)
                } catch (t: Throwable) {
                    -1
                }

                if (read > 0) {
                    errorCount = 0
                    val input = buf.copyOf(read)
                    // Обработка в Rust: гейн + басбуст + лимитер.
                    val processed = if (coreReady) {
                        MicroPrimeNative.processMicPcm(input)
                    } else {
                        input
                    }
                    MonitorOutput.play(processed)
                } else if (read < 0) {
                    // Ошибка чтения (микрофон занят другим приложением).
                    // Несколько ошибок подряд — прекращаем мониторинг,
                    // иначе получим бесконечный цикл логов.
                    errorCount++
                    if (errorCount >= 5) {
                        break
                    }
                    try {
                        Thread.sleep(50)
                    } catch (e: InterruptedException) {
                        break
                    }
                }
            }
        }, "MicroPrime-Mic").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }

        // Держим ссылки на эффекты, чтобы GC их не собрал.
        agc?.let { }
        ns?.let { }
        aec?.let { }

        return true
    }

    /** Останавливает мониторинг. */
    fun stop() {
        if (!isActive) return
        running.set(false)
        isActive = false

        try {
            recorder?.stop()
        } catch (t: Throwable) {
        }
        try {
            recorder?.release()
        } catch (t: Throwable) {
        }
        recorder = null

        thread?.interrupt()
        thread = null

        MonitorOutput.stop()
    }

    fun toggle(): Boolean {
        if (isActive) {
            stop()
            return false
        }
        return start()
    }
}
