package com.microprime.app.rust

/**
 * Мост к Rust-ядру (libmicroprime.so).
 *
 * Все методы статические и реализованы в Rust через JNI:
 * `com.microprime.app.rust.MicroPrimeNative`.
 */
object MicroPrimeNative {

    @Volatile
    private var loaded = false

    /** Загружает нативную библиотеку. Возвращает true, если ядро доступно. */
    fun init(): Boolean {
        if (loaded) return true
        val ok = try {
            System.loadLibrary("microprime")
            true
        } catch (t: Throwable) {
            false
        }
        loaded = ok
        if (ok) {
            // Прогреваем Rust-ядро (создаём плеер заранее).
            nativeInit()
        }
        return ok
    }

    val isAvailable: Boolean
        get() = loaded && hasCore()

    // --- Декодирование и воспроизведение ---

    external fun setPlaylist(paths: Array<String>)

    external fun loadTrack(index: Int): Boolean

    external fun play()

    external fun pause()

    external fun isPlaying(): Boolean

    external fun seekSeconds(seconds: Float)

    external fun positionMs(): Int

    external fun durationMs(): Int

    external fun playlistLength(): Int

    external fun currentIndex(): Int

    /** Возвращает блок PCM (i16, стерео) для записи в AudioTrack. */
    external fun readPcm(frames: Int): ShortArray

    // --- DSP ---

    /** Громкость 1..300 (в процентах). */
    external fun setVolumePercent(percent: Int)

    external fun getVolumePercent(): Int

    /** Басбуст: включение и сила 0..100. */
    external fun setBassBoost(enabled: Boolean, strength: Int)

    external fun isBassEnabled(): Boolean

    /** Обрабатывает PCM с микрофона (для мониторинга). */
    external fun processMicPcm(input: ShortArray): ShortArray

    // --- Служебное ---

    external fun nativeVersion(): String

    external fun hasCore(): Boolean

    /** Инициализирует Rust-ядро (создаёт проигрыватель). */
    external fun nativeInit()
}
