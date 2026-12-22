package com.microprime.app.floating

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack

/**
 * Вывод обработанного PCM с микрофона в динамик.
 *
 * Отдельный статический AudioTrack, чтобы не мешать воспроизведению музыки.
 */
object MonitorOutput {

    private const val SAMPLE_RATE = 44100
    private const val CHANNEL_COUNT = 1

    private var track: AudioTrack? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    /** Воспроизводит блок PCM (моно, i16). */
    fun play(pcm: ShortArray) {
        if (pcm.isEmpty()) return
        val t = track ?: return
        try {
            t.write(pcm, 0, pcm.size)
        } catch (e: Throwable) {
            // Игнорируем.
        }
    }

    /** Создаёт AudioTrack и запускает поток. */
    fun start() {
        if (running) return

        val minBuffer = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = maxOf(minBuffer, 4096)

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val t = try {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Throwable) {
            return
        }

        if (t.state != AudioTrack.STATE_INITIALIZED) {
            try {
                t.release()
            } catch (e2: Throwable) {
            }
            return
        }

        track = t
        running = true

        try {
            t.play()
        } catch (e: Throwable) {
            running = false
            return
        }

        // Держим поток, чтобы AudioTrack не собирался GC.
        thread = Thread({
            while (running) {
                try {
                    Thread.sleep(200)
                } catch (e: InterruptedException) {
                    break
                }
            }
        }, "MicroPrime-MonitorOut").apply { start() }
    }

    fun stop() {
        running = false
        try {
            track?.stop()
        } catch (e: Throwable) {
        }
        try {
            track?.release()
        } catch (e: Throwable) {
        }
        track = null
        thread?.interrupt()
        thread = null
    }
}
