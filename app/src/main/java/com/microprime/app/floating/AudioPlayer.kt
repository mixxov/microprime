package com.microprime.app.floating

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import com.microprime.app.rust.MicroPrimeNative

/**
 * Воспроизведение музыки через AudioTrack.
 *
 * PCM генерируется Rust-ядром (декодирование + DSP: громкость 1-300%,
 * басбуст, лимитер) и сюда приходит готовыми блоками.
 */
class AudioPlayer {

    companion object {
        private const val SAMPLE_RATE = 44100
        private const val CHANNEL_COUNT = 2
        private const val FRAMES_PER_CHUNK = 2048

        /** Максимальная громкость в процентах (500% = усиление в 5 раз). */
        const val MAX_VOLUME_PERCENT = 500

        /** Максимальный басбуст в дБ (при силе 100). */
        const val MAX_BASS_DB = 18

        /**
         * Режим звука для «саундпада».
         *
         * В этом режиме система переключает аудиоустройство на голосовой
         * профиль, и собеседник в звонке слышит то, что играет в динамик.
         */
        const val MODE_SOUND = 0
        /** Обычный режим — музыка только в динамик, для себя. */
        const val MODE_NORMAL = 1

        // --- Пресеты эквалайзера ---

        /** Плоский звук — без изменений. */
        val EQ_FLAT = EqPreset("Плоский", 0, 0, 0)

        /** Бас — для танцевальной музыки. */
        val EQ_BASS = EqPreset("Бас", 80, -20, 20)

        /** Вокал — подчёркивает середину, убирает «бух». */
        val EQ_VOCAL = EqPreset("Вокал", -30, 70, 40)

        /** «Воздух» — кристальный верх. */
        val EQ_AIR = EqPreset("Воздух", -20, 10, 90)

        /** Rock — ритм-секция вперёд. */
        val EQ_ROCK = EqPreset("Рок", 60, 20, 50)

        /** «Ночь» — тёплый, приглушённый верх для ночного прослушивания. */
        val EQ_NIGHT = EqPreset("Ночь", 40, 30, -50)

        /** Все доступные пресеты. */
        val EQ_PRESETS = listOf(EQ_FLAT, EQ_BASS, EQ_VOCAL, EQ_AIR, EQ_ROCK, EQ_NIGHT)
    }

    private var track: AudioTrack? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    /** Был ли AudioTrack уже переведён в состояние воспроизведения. */
    @Volatile
    private var playingStarted = false

    @Volatile
    var mode: Int = MODE_SOUND
        private set

    /** Индекс текущего трека. */
    @Volatile
    var currentIndex: Int = -1
        private set

    /** Количество треков в плейлисте. */
    @Volatile
    var trackCount: Int = 0
        private set

    /** Доступно ли Rust-ядро. */
    @Volatile
    var coreReady: Boolean = false
        private set

    /** Бесконечное воспроизведение: последний трек играет по кругу. */
    @Volatile
    var repeat: Boolean = true
        private set

    /**
     * Перемешивание: треки играют в случайном порядке.
     *
     * Порядок хранится в [shuffleOrder] — это перестановка индексов
     * плейлиста. Каждый трек проигрывается ровно один раз за круг, потом
     * порядок пересоздаётся.
     */
    @Volatile
    var shuffle: Boolean = false
        private set

    /** Перестановка индексов плейлиста для режима перемешивания. */
    private var shuffleOrder: List<Int> = emptyList()

    /** Позиция в [shuffleOrder]. */
    private var shufflePos: Int = 0

    init {
        coreReady = MicroPrimeNative.init()
    }

    /** Вызывается при смене трека (индекс нового трека). */
    var onTrackChanged: ((Int) -> Unit)? = null

    /** Вызывается при смене состояния play/pause. */
    var onPlayingChanged: ((Boolean) -> Unit)? = null

    /** Вызывается при изменении громкости/баса/режима — чтобы сохранить в Prefs. */
    var onSettingsChanged: (() -> Unit)? = null

    /**
     * Вызывается при смене режима звука (саундпад / обычный).
     *
     * Нужен, чтобы сервис мог поднять или вернуть системную громкость:
     * в саундпад-режиме Android ограничивает голосовой поток.
     */
    var onModeChanged: ((Int) -> Unit)? = null

    /** Громкость в процентах, заданная пользователем (1..500). */
    @Volatile
    private var userVolumePercent: Int = 100

    /**
     * Текущая громкость с учётом приглушения (audio focus duck).
     *
     * 0 — приглушено системой, иначе — пользовательская.
     */
    @Volatile
    private var duckFactor: Float = 1f

    /** Задаёт плейлист (пути к файлам). */
    fun setPlaylist(paths: List<String>) {
        if (!coreReady) {
            trackCount = paths.size
            return
        }
        MicroPrimeNative.setPlaylist(paths.toTypedArray())
        trackCount = paths.size
        rebuildShuffleOrder()
    }

    /**
     * Пересоздаёт случайный порядок треков.
     *
     * Каждый индекс попадает в перестановку ровно один раз — значит, за
     * круг каждый трек прозвучит ровно один раз, а не «может повториться».
     */
    private fun rebuildShuffleOrder() {
        val order = (0 until trackCount).toMutableList()
        // Перемешиваем Фишером-Йетсом — равномерное распределение.
        for (i in order.size - 1 downTo 1) {
            val j = (0..i).random()
            val tmp = order[i]
            order[i] = order[j]
            order[j] = tmp
        }
        shuffleOrder = order
        shufflePos = 0
    }

    /**
     * Следующий индекс в порядке воспроизведения.
     *
     * Без перемешивания — простой цикл. С перемешиванием — по
     * [shuffleOrder], с пересозданием порядка на новом круге.
     */
    private fun nextIndexInOrder(from: Int): Int {
        if (trackCount <= 0) return -1
        if (!shuffle) {
            return if (from + 1 >= trackCount) 0 else from + 1
        }

        if (shuffleOrder.size != trackCount) {
            rebuildShuffleOrder()
        }
        if (shuffleOrder.isEmpty()) return 0

        // Ищем текущий трек в порядке.
        var pos = shuffleOrder.indexOf(from)
        if (pos < 0) pos = 0
        pos = (pos + 1) % shuffleOrder.size

        // Круг закончился — перемешиваем заново.
        if (pos == 0 && shufflePos != 0) {
            rebuildShuffleOrder()
            pos = 0
        }
        shufflePos = pos
        return shuffleOrder[pos]
    }

    /** Предыдущий индекс в порядке воспроизведения. */
    private fun prevIndexInOrder(from: Int): Int {
        if (trackCount <= 0) return -1
        if (!shuffle) {
            return if (from - 1 < 0) trackCount - 1 else from - 1
        }

        if (shuffleOrder.size != trackCount) {
            rebuildShuffleOrder()
        }
        if (shuffleOrder.isEmpty()) return 0

        var pos = shuffleOrder.indexOf(from)
        if (pos < 0) pos = 0
        pos = (pos - 1 + shuffleOrder.size) % shuffleOrder.size
        shufflePos = pos
        return shuffleOrder[pos]
    }

    /** Загружает трек по индексу. Возвращает true при успехе. */
    fun load(index: Int): Boolean {
        if (index < 0 || index >= trackCount) return false
        if (!coreReady) return false
        val ok = MicroPrimeNative.loadTrack(index)
        if (ok) {
            currentIndex = index
            // AudioTrack НЕ пересоздаём: пересоздание даёт щелчок и
            // ~200 мс провала звука на каждой смене трека. Новый трек
            // просто пишется в тот же буфер.
            ensureTrack()
            onTrackChanged?.invoke(index)
        }
        return ok
    }

    /**
     * Создаёт AudioTrack, только если его ещё нет или он сломан.
     *
     * Пересоздание нужно лишь при смене режима звука (обычный / саундпад),
     * потому что там меняются `AudioAttributes` — а это свойство трека.
     */
    private fun ensureTrack() {
        val existing = track
        if (existing != null && existing.state == AudioTrack.STATE_INITIALIZED) {
            return
        }
        buildTrack()
    }

    /** Создаёт AudioTrack с нужным режимом. */
    private fun buildTrack() {
        releaseTrack()
        playingStarted = false

        val minBuffer = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = maxOf(minBuffer, FRAMES_PER_CHUNK * CHANNEL_COUNT * 2 * 4)

        val attributes = if (mode == MODE_SOUND) {
            // Голосовой профиль — музыку слышно собеседнику в звонке.
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        } else {
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        }

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()

        track = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } else {
            @Suppress("DEPRECATION")
            AudioTrack(
                attributes, format, bufferSize, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE
            )
        }
    }

    /** Переключает режим звука (soundpad / обычный). Пересоздаёт AudioTrack. */
    fun setMode(newMode: Int) {
        if (mode == newMode) return
        mode = newMode
        if (currentIndex >= 0) {
            buildTrack()
        }
        onModeChanged?.invoke(newMode)
        onSettingsChanged?.invoke()
    }

    /** Запускает воспроизведение в фоновом потоке. */
    fun play() {
        if (running) return
        if (currentIndex < 0) return
        if (!coreReady) return
        running = true
        MicroPrimeNative.play()

        thread = Thread({ renderLoop() }, "MicroPrime-Audio").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        onPlayingChanged?.invoke(true)
    }

    fun pause() {
        val wasPlaying = running
        running = false
        if (coreReady) {
            MicroPrimeNative.pause()
        }
        thread?.interrupt()
        thread = null
        if (wasPlaying) {
            onPlayingChanged?.invoke(false)
        }
    }

    fun isPlaying(): Boolean = running && coreReady && MicroPrimeNative.isPlaying()

    /** Переключить play/pause. */
    fun toggle() {
        if (isPlaying()) pause() else play()
    }

    /** Следующий трек. */
    fun next() {
        if (trackCount <= 0) return
        val nextIndex = nextIndexInOrder(currentIndex)
        if (nextIndex < 0) return
        if (load(nextIndex)) {
            if (running && coreReady) {
                // Поток сам подхватит новый трек.
                MicroPrimeNative.play()
                onPlayingChanged?.invoke(true)
            }
        }
    }

    /** Предыдущий трек. */
    fun previous() {
        if (trackCount <= 0) return
        val prevIndex = prevIndexInOrder(currentIndex)
        if (prevIndex < 0) return
        if (load(prevIndex)) {
            if (running && coreReady) {
                MicroPrimeNative.play()
                onPlayingChanged?.invoke(true)
            }
        }
    }

    /** Включает/выключает бесконечное воспроизведение. */
    fun setRepeat(enabled: Boolean) {
        repeat = enabled
    }

    /** Включает/выключает перемешивание. */
    fun setShuffle(enabled: Boolean) {
        shuffle = enabled
        if (enabled) {
            rebuildShuffleOrder()
        }
    }

    fun isShuffleEnabled(): Boolean = shuffle

    fun isRepeatEnabled(): Boolean = repeat

    /** Перемотка. */
    fun seekTo(seconds: Float) {
        if (coreReady) MicroPrimeNative.seekSeconds(seconds)
    }

    fun positionMs(): Int = if (coreReady) MicroPrimeNative.positionMs() else 0

    /** Уровень сигнала (0..100) — для визуального индикатора. */
    fun level(): Int = if (coreReady) MicroPrimeNative.getLevel().coerceIn(0, 100) else 0

    fun durationMs(): Int = if (coreReady) MicroPrimeNative.durationMs() else 0

    fun setVolumePercent(percent: Int) {
        userVolumePercent = percent.coerceIn(1, MAX_VOLUME_PERCENT)
        applyVolume()
        onSettingsChanged?.invoke()
    }

    /**
     * Громкость, которую видит пользователь (без учёта приглушения).
     */
    fun volumePercent(): Int = userVolumePercent

    /**
     * Приглушает звук (audio focus duck) или возвращает полную громкость.
     *
     * @param factor 1.0 — полная громкость, 0.2 — приглушение до 20%.
     */
    fun setDuck(factor: Float) {
        duckFactor = factor.coerceIn(0f, 1f)
        applyVolume()
    }

    /** Применяет пользовательскую громкость с учётом приглушения. */
    private fun applyVolume() {
        if (!coreReady) return
        val effective = (userVolumePercent * duckFactor)
            .toInt()
            .coerceIn(1, MAX_VOLUME_PERCENT)
        MicroPrimeNative.setVolumePercent(effective)
    }

    fun setBassBoost(enabled: Boolean, strength: Int) {
        bassStrength = strength.coerceIn(0, 100)
        if (coreReady) MicroPrimeNative.setBassBoost(enabled, bassStrength)
        onSettingsChanged?.invoke()
    }

    fun isBassEnabled(): Boolean = coreReady && MicroPrimeNative.isBassEnabled()

    /** Текущая сила басбуста (0..100). */
    @Volatile
    var bassStrength: Int = 0
        private set

    // --- 3-полосный EQ (значения в десятых долях дБ) ---

    @Volatile
    var eqLow: Int = 0
        private set

    @Volatile
    var eqMid: Int = 0
        private set

    @Volatile
    var eqHigh: Int = 0
        private set

    /** Размах стерео (0 — моно, 100 — исходный, 200 — вдвое шире). */
    @Volatile
    var stereoWidth: Int = 100
        private set

    /**
     * Устанавливает 3-полосный эквалайзер.
     *
     * Значения — в десятых долях дБ (диапазон -120..120, т.е. ±12 дБ).
     */
    fun setEq(low: Int, mid: Int, high: Int) {
        eqLow = low.coerceIn(-120, 120)
        eqMid = mid.coerceIn(-120, 120)
        eqHigh = high.coerceIn(-120, 120)
        if (coreReady) MicroPrimeNative.setEq(eqLow, eqMid, eqHigh)
        onSettingsChanged?.invoke()
    }

    /**
     * Применяет встроенный пресет эквалайзера (значения хранятся в Rust).
     *
     * Если ядро недоступно — применяем локальную копию пресета.
     */
    fun applyEqPreset(index: Int) {
        val preset = EQ_PRESETS.getOrNull(index) ?: return
        if (coreReady && MicroPrimeNative.setEqPreset(index)) {
            eqLow = preset.low
            eqMid = preset.mid
            eqHigh = preset.high
        } else {
            setEq(preset.low, preset.mid, preset.high)
        }
        onSettingsChanged?.invoke()
    }

    /** Размах стерео: 0 — моно, 100 — исходный, 200 — вдвое шире. */
    fun setStereoWidth(percent: Int) {
        stereoWidth = percent.coerceIn(0, 200)
        if (coreReady) MicroPrimeNative.setStereoWidth(stereoWidth)
        onSettingsChanged?.invoke()
    }

    // --- Реверберация («эффект зала») ---

    /** Включена ли реверберация. */
    @Volatile
    var reverbEnabled: Boolean = false
        private set

    /** Размер «комнаты» (0..100). */
    @Volatile
    var reverbRoomSize: Int = 70
        private set

    /** Затухание верхов в хвосте (0..100). */
    @Volatile
    var reverbDamping: Int = 40
        private set

    /** Доля реверберации в выходе (0..100). */
    @Volatile
    var reverbWet: Int = 25
        private set

    /**
     * Настройки реверберации.
     *
     * В ядро уходит одним вызовом — так параметры не разъезжаются
     * между слоями (аналог пресетов EQ).
     */
    fun setReverb(enabled: Boolean, roomSize: Int, damping: Int, wet: Int) {
        reverbEnabled = enabled
        reverbRoomSize = roomSize.coerceIn(0, 100)
        reverbDamping = damping.coerceIn(0, 100)
        reverbWet = wet.coerceIn(0, 100)
        if (coreReady) {
            MicroPrimeNative.setReverb(
                reverbEnabled,
                reverbRoomSize,
                reverbDamping,
                reverbWet
            )
        }
        onSettingsChanged?.invoke()
    }

    // --- Нормализация громкости между треками ---

    /**
     * Выравнивание громкости между треками.
     *
     * Разные записи сделаны с разной громкостью: без этого при
     * переключении громкость прыгает, а «500%» не вытягивает тихий трек.
     */
    @Volatile
    var normalizeEnabled: Boolean = true
        private set

    /** Включает/выключает нормализацию громкости. */
    fun setNormalize(enabled: Boolean) {
        normalizeEnabled = enabled
        if (coreReady) MicroPrimeNative.setNormalize(enabled)
        onSettingsChanged?.invoke()
    }

    fun isNormalizeEnabled(): Boolean = normalizeEnabled

    /** Название трека из тегов (если декодер его прочитал). */
    fun trackTitle(): String = if (coreReady) {
        MicroPrimeNative.getTrackTitle().trim()
    } else {
        ""
    }

    /** Исполнитель из тегов. */
    fun trackArtist(): String = if (coreReady) {
        MicroPrimeNative.getTrackArtist().trim()
    } else {
        ""
    }

    /** Альбом из тегов. */
    fun trackAlbum(): String = if (coreReady) {
        MicroPrimeNative.getTrackAlbum().trim()
    } else {
        ""
    }

    /** Готовые пресеты эквалайзера (названия и значения в десятых долях дБ). */
    data class EqPreset(
        val name: String,
        val low: Int,
        val mid: Int,
        val high: Int,
    )

    /** Главный цикл: читает PCM из Rust и пишет в AudioTrack. */
    private fun renderLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

        // Счётчик пустых чтений — отличает «конец трека» от «данные не подъехали».
        var emptyReads = 0

        while (running) {
            // AudioTrack может быть пересоздан (смена режима, следующий трек) —
            // поэтому берём его каждый раз, а не захватываем один раз.
            val t = track

            if (t == null || t.state != AudioTrack.STATE_INITIALIZED) {
                try {
                    Thread.sleep(50)
                } catch (e: InterruptedException) {
                    break
                }
                continue
            }

            if (!playingStarted) {
                try {
                    t.play()
                    playingStarted = true
                } catch (t2: Throwable) {
                    running = false
                    return
                }
            }

            val pcm = if (coreReady) {
                MicroPrimeNative.readPcm(FRAMES_PER_CHUNK)
            } else {
                Thread.sleep(100)
                continue
            }
            if (pcm.isEmpty()) {
                // Пустой блок. Ядро ждёт данные до 500 мс, поэтому пустой
                // результат означает: декодер дочитал файл (isEof) либо
                // трек не загружен.
                if (!MicroPrimeNative.isEof()) {
                    // Данные ещё не подъехали (редко) — ждём и пробуем снова.
                    emptyReads++
                    if (emptyReads < 5) {
                        try {
                            Thread.sleep(80)
                        } catch (e: InterruptedException) {
                            break
                        }
                        continue
                    }
                    emptyReads = 0
                    continue
                }

                // Трек действительно закончился. Если включён повтор — крутим
                // по кругу, иначе — останавливаемся.
                if (!repeat || trackCount <= 0) {
                    running = false
                    onPlayingChanged?.invoke(false)
                    break
                }
                if (trackCount == 1) {
                    // Один трек — перезагружаем его с начала.
                    if (currentIndex >= 0) {
                        MicroPrimeNative.seekSeconds(0f)
                        MicroPrimeNative.play()
                    }
                } else {
                    next()
                }
                // Даём новому треку время на подготовку.
                try {
                    Thread.sleep(80)
                } catch (e: InterruptedException) {
                    break
                }
                continue
            }
            emptyReads = 0

            try {
                t.write(pcm, 0, pcm.size)
            } catch (t2: Throwable) {
                // Трек был пересоздан — перезапустим запись.
                playingStarted = false
                Thread.sleep(30)
            }
        }

        try {
            track?.pause()
        } catch (t3: Throwable) {
            // Игнорируем.
        }
        playingStarted = false
    }

    /**
     * Освобождает AudioTrack.
     *
     * Освобождение отложенное: render-поток мог писать в этот трек в момент
     * вызова (смена трека, смена режима), и мгновенный `release()` привёл бы
     * к use-after-free и падению в нативном коде.
     */
    private fun releaseTrack() {
        playingStarted = false
        // Сначала отпускаем ссылку — render-поток увидит null и не будет писать
        // в освобождаемый трек.
        val old = track
        track = null
        if (old == null) return

        Thread({
            // Даём render-потоку гарантированно закончить текущую запись.
            try {
                Thread.sleep(600)
            } catch (e: InterruptedException) {
            }
            try {
                old.stop()
            } catch (t: Throwable) {
                // Игнорируем.
            }
            try {
                old.release()
            } catch (t: Throwable) {
                // Игнорируем.
            }
        }, "MicroPrime-TrackCleanup").apply {
            isDaemon = true
            start()
        }
    }

    fun release() {
        pause()
        releaseTrack()
        // Даём cleanup-потоку освободить трек, чтобы приложение не оставляло
        // «висящий» AudioTrack в системе.
        try {
            Thread.sleep(700)
        } catch (e: InterruptedException) {
        }
    }
}
