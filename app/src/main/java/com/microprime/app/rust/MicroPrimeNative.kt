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

    /** Декодер дочитал текущий файл — пора брать следующий трек. */
    external fun isEof(): Boolean

    /** Уровень сигнала (RMS) последнего блока, 0..100. */
    external fun getLevel(): Int

    // --- DSP ---

    /** Громкость 1..500 (в процентах). */
    external fun setVolumePercent(percent: Int)

    external fun getVolumePercent(): Int

    /** Басбуст: включение и сила 0..100. */
    external fun setBassBoost(enabled: Boolean, strength: Int)

    external fun isBassEnabled(): Boolean

    external fun getBassStrength(): Int

    external fun setBassStrength(strength: Int)

    /** 3-полосный EQ: значения в десятых долях дБ (-120..120). */
    external fun setEq(low: Int, mid: Int, high: Int)

    /** Применяет встроенный пресет EQ по индексу (0..5). */
    external fun setEqPreset(index: Int): Boolean

    external fun getEqLow(): Int

    external fun getEqMid(): Int

    external fun getEqHigh(): Int

    /** Размах стерео: 0 — моно, 100 — исходный, 200 — вдвое шире. */
    external fun setStereoWidth(percent: Int)

    external fun getStereoWidth(): Int

    // --- Реверберация («эффект зала») ---

    /**
     * Настройки реверберации одним вызовом:
     *  * [enabled] — включён ли эффект;
     *  * [roomSize] — размер «комнаты» (0..100);
     *  * [damping] — затухание верхов (0..100);
     *  * [wet] — доля реверберации в выходе (0..100).
     */
    external fun setReverb(enabled: Boolean, roomSize: Int, damping: Int, wet: Int)

    external fun isReverbEnabled(): Boolean

    external fun getReverbRoomSize(): Int

    external fun getReverbDamping(): Int

    external fun getReverbWet(): Int

    // --- Нормализация громкости между треками ---

    /**
     * Выравнивание громкости между треками: тихий трек поднимается,
     * громкий — приглушается.
     */
    external fun setNormalize(enabled: Boolean)

    external fun isNormalizeEnabled(): Boolean

    /** Обрабатывает PCM с микрофона (для мониторинга). */
    external fun processMicPcm(input: ShortArray): ShortArray

    // --- Метаданные ---

    external fun getTrackTitle(): String

    external fun getTrackArtist(): String

    external fun getTrackAlbum(): String

    // --- Служебное ---

    external fun nativeVersion(): String

    external fun hasCore(): Boolean

    /** Инициализирует Rust-ядро (создаёт проигрыватель). */
    external fun nativeInit()
}
