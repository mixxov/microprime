package com.microprime.app.floating

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.media.app.NotificationCompat.MediaStyle
import com.microprime.app.MainActivity
import com.microprime.app.R
import com.microprime.app.SetupActivity
import com.microprime.app.data.Prefs

/**
 * Foreground-сервис MicroPrime.
 *
 * Отвечает за:
 *  - поддержание плавающего окна (создаёт [FloatingWindow]);
 *  - воспроизведение музыки через AudioTrack;
 *  - отслеживание текущего приложения и автопоказ поверх выбранных приложений;
 *  - мониторинг микрофона.
 */
class FloatingService : Service() {

    private var window: FloatingWindow? = null
    private var player: AudioPlayer? = null
    private var monitor: MicMonitor? = null
    private var watcher: AppWatcher? = null

    /** Управление аудиофокусом — чтобы не перебивать другие приложения. */
    private var focus: AudioFocusController? = null

    /**
     * Медиа-сессия — системные кнопки (гарнитура, Bluetooth, блокировка).
     */
    private var mediaSession: MediaSessionController? = null

    /**
     * Регулятор системной громкости для саундпад-режима.
     *
     * Android ограничивает громкость голосового потока, поэтому без
     * подъёма системной громкости «500% в DSP» не слышно — ядро выдаёт
     * сигнал в 5 раз громче, но система срезает его.
     */
    private var systemVolume: SystemVolumeController? = null

    /** Была ли музыка запущена до потери фокуса (чтобы возобновить). */
    private var resumeAfterFocus = false

    /**
     * WakeLock, удерживающий CPU при выключенном экране.
     *
     * Без него Android усыпляет процесс, и поток рендеринга встаёт —
     * музыка «замирает» в наушниках, как только пользователь гасит экран.
     */
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs.get(this)

        val audioPlayer = AudioPlayer()
        val micMonitor = MicMonitor(this)
        player = audioPlayer
        monitor = micMonitor

        // Настройки DSP из сохранённых.
        audioPlayer.setVolumePercent(prefs.volumePercent)
        audioPlayer.setBassBoost(prefs.bassEnabled, prefs.bassStrength)
        audioPlayer.setEq(prefs.eqLow, prefs.eqMid, prefs.eqHigh)
        audioPlayer.setStereoWidth(prefs.stereoWidth)
        audioPlayer.setReverb(
            prefs.reverbEnabled,
            prefs.reverbRoomSize,
            prefs.reverbDamping,
            prefs.reverbWet
        )
        audioPlayer.setNormalize(prefs.normalize)

        // Бесконечное воспроизведение по умолчанию.
        audioPlayer.setRepeat(prefs.repeat)
        audioPlayer.setShuffle(prefs.shuffle)

        // Режим звука восстанавливаем из настроек.
        audioPlayer.setMode(
            if (prefs.soundpadMode) AudioPlayer.MODE_SOUND else AudioPlayer.MODE_NORMAL
        )

        // Системная громкость: в саундпад-режиме поднимаем её на максимум,
        // иначе усиление в DSP невозможно услышать.
        systemVolume = SystemVolumeController(this).also { controller ->
            controller.apply(audioPlayer.mode == AudioPlayer.MODE_SOUND)
        }

        // Плейлист из выбранных ранее треков.
        val tracks = prefs.tracks()
        audioPlayer.setPlaylist(tracks)

        // Реакция на смену трека — обновляем заголовок в окне.
        audioPlayer.onTrackChanged = { index ->
            updateTrackInfo(index)
            updateNotification()
        }

        // Реакция на play/pause — иконка в уведомлении и медиа-сессия.
        audioPlayer.onPlayingChanged = {
            updateNotification()
        }

        // Смена режима звука: в саундпад-режиме поднимаем системную
        // громкость, иначе усиление в DSP не слышно.
        audioPlayer.onModeChanged = { mode ->
            systemVolume?.apply(mode == AudioPlayer.MODE_SOUND)
        }

        // Сохраняем настройки DSP, чтобы они пережили перезапуск.
        audioPlayer.onSettingsChanged = {
            prefs.volumePercent = audioPlayer.volumePercent()
            prefs.bassStrength = audioPlayer.bassStrength
            prefs.bassEnabled = audioPlayer.bassStrength > 0
            prefs.eqLow = audioPlayer.eqLow
            prefs.eqMid = audioPlayer.eqMid
            prefs.eqHigh = audioPlayer.eqHigh
            prefs.stereoWidth = audioPlayer.stereoWidth
            prefs.soundpadMode = audioPlayer.mode == AudioPlayer.MODE_SOUND
            prefs.shuffle = audioPlayer.isShuffleEnabled()
            prefs.repeat = audioPlayer.isRepeatEnabled()
            prefs.reverbEnabled = audioPlayer.reverbEnabled
            prefs.reverbRoomSize = audioPlayer.reverbRoomSize
            prefs.reverbDamping = audioPlayer.reverbDamping
            prefs.reverbWet = audioPlayer.reverbWet
            prefs.normalize = audioPlayer.normalizeEnabled
        }

        // Уведомление запускаем после создания плеера — в нём уже есть
        // контролы и название текущего трека.
        startForegroundCompat()

        // Держим CPU включённой, пока сервис жив.
        acquireWakeLock()

        // Забираем аудиофокус: при входящем звонке музыка приглушится,
        // а не будет ломать разговор.
        val fc = AudioFocusController(this)
        fc.onFocusLost = { action ->
            when (action) {
                AudioFocusController.LossAction.PAUSE -> {
                    resumeAfterFocus = player?.isPlaying() == true
                    player?.pause()
                }
                AudioFocusController.LossAction.DUCK -> {
                    player?.setDuck(0.2f)
                }
            }
            updateNotification()
        }
        fc.onFocusGained = {
            player?.setDuck(1f)
            if (resumeAfterFocus) {
                resumeAfterFocus = false
                player?.play()
            }
        }
        focus = fc
        fc.request()

        // Медиа-сессия: кнопки гарнитуры, Bluetooth и экрана блокировки.
        mediaSession = MediaSessionController(this, object : MediaSessionController.Callbacks {
            override fun onPlay() {
                player?.play()
                updateNotification()
            }

            override fun onPause() {
                player?.pause()
                updateNotification()
            }

            override fun onNext() {
                player?.next()
                updateNotification()
            }

            override fun onPrevious() {
                player?.previous()
                updateNotification()
            }

            override fun onStop() {
                stopSelf()
            }

            override fun onSeekTo(positionMs: Long) {
                player?.seekTo(positionMs / 1000f)
            }
        })
        updateMediaSession()
        handler.postDelayed(sessionUpdater, 1000L)

        val w = FloatingWindow(this, audioPlayer, micMonitor, {
            // Пользователь закрыл окно — останавливаем сервис.
            stopSelf()
        }, {
            // Кнопка «настройки» — открываем экран выбора приложений и музыки.
            openSettings()
        })
        window = w
        // По умолчанию показываем свёрнутую плавающую иконку.
        w.show()

        // Загружаем первый трек и сразу запускаем — музыка играет бесконечно,
        // даже если приложение закрыть (сервис foreground продолжает работу).
        if (tracks.isNotEmpty()) {
            audioPlayer.load(0)
            updateTrackInfo(0)
            audioPlayer.play()
        }

        watcher = AppWatcher(this) { packageName ->
            onForegroundAppChanged(packageName)
        }
        watcher!!.start()
    }

    /**
     * Обновляет заголовок трека в плавающем окне.
     *
     * Приоритет — у теги из файла (название/исполнитель), если декодер их
     * прочитал. Иначе берём имя файла.
     */
    private fun updateTrackInfo(index: Int) {
        val tracks = prefs.tracks()
        if (index !in tracks.indices) return
        val path = tracks[index]
        val fallback = path.substringAfterLast('/').substringBeforeLast('.')

        val metaTitle = player?.trackTitle().orEmpty()
        val metaArtist = player?.trackArtist().orEmpty()
        val metaAlbum = player?.trackAlbum().orEmpty()

        val title = if (metaTitle.isNotBlank()) metaTitle else fallback
        val artist = when {
            metaArtist.isNotBlank() && metaAlbum.isNotBlank() -> "$metaArtist · $metaAlbum"
            metaArtist.isNotBlank() -> metaArtist
            metaAlbum.isNotBlank() -> metaAlbum
            else -> "MicroPrime"
        }

        window?.updateTrackInfo(title, artist)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PLAY_PAUSE -> {
                player?.toggle()
                updateNotification()
                return START_STICKY
            }
            ACTION_NEXT -> {
                player?.next()
                return START_STICKY
            }
            ACTION_PREV -> {
                player?.previous()
                return START_STICKY
            }
        }
        return START_STICKY
    }

    /**
     * Периодическое обновление медиа-сессии.
     *
     * Позиция на экране блокировки должна двигаться, иначе там висит
     * «00:00» и выглядит, что плеер сломан. Обновляем раз в секунду —
     * этого хватает, чтобы ползунок полз, но не грузило систему.
     */
    private val sessionUpdater = object : Runnable {
        override fun run() {
            updateMediaSession()
            handler.postDelayed(this, 1000L)
        }
    }

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Приложение на переднем плане изменилось. */
    private fun onForegroundAppChanged(packageName: String?) {
        val w = window ?: return

        if (packageName == null) {
            // Не удалось определить текущее приложение (нет usage-stats) —
            // не прячем окно, чтобы пользователь не потерял плеер.
            w.show()
            return
        }

        val targets = prefs.targetApps()
        val shouldShow = targets.isEmpty() || prefs.isTargetApp(packageName)

        if (shouldShow) {
            w.show()
            // При уходе в другое приложение меню сворачивается в иконку.
            w.setExpanded(false)
        } else {
            w.hide()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(sessionUpdater)
        releaseWakeLock()
        focus?.abandon()
        mediaSession?.release()
        watcher?.stop()
        window?.destroy()
        monitor?.stop()
        player?.release()
        // Возвращаем системную громкость как было — не оставляем телефон
        // на максимуме после выхода из приложения.
        systemVolume?.restore()
        super.onDestroy()
    }

    /** Открывает экран настроек (приложения / музыка / звук). */
    private fun openSettings() {
        try {
            val intent = Intent(this, SetupActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            startActivity(intent)
        } catch (t: Throwable) {
            // Игнорируем.
        }
    }

    /** Захватывает WakeLock (без таймаута — освобождаем вручную). */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val lock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "MicroPrime:AudioPlayback"
            )
            // Таймаут на 3 часа — страховка от утечки, если onDestroy не вызвать.
            lock.setReferenceCounted(false)
            lock.acquire(3 * 60 * 60 * 1000L)
            wakeLock = lock
        } catch (t: Throwable) {
            // На некоторых прошивках WakeLock запрещён — не критично.
            wakeLock = null
        }
    }

    /** Освобождает WakeLock. */
    private fun releaseWakeLock() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (t: Throwable) {
            // Игнорируем.
        }
        wakeLock = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private lateinit var prefs: Prefs

    private fun startForegroundCompat() {
        val channelId = "microprime_service"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                getString(R.string.service_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.service_channel_desc)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }

        notificationManager = nm
        notification = buildNotification()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                1001,
                notification!!,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(1001, notification!!)
        }
    }

    private lateinit var notificationManager: NotificationManager
    private var notification: Notification? = null

    /** Кнопки в уведомлении: назад / play-pause / вперёд / стоп. */
    private fun buildNotification(): Notification {
        val channelId = "microprime_service"

        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val playing = player?.isPlaying() ?: false

        val builder = NotificationCompat.Builder(this, channelId)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(currentTrackLabel())
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)

        // Кнопка play/pause.
        builder.addAction(
            if (playing) R.drawable.ic_pause else R.drawable.ic_play,
            if (playing) "Пауза" else "Играть",
            servicePendingIntent(ACTION_PLAY_PAUSE, 1)
        )
        // Кнопка «вперёд».
        builder.addAction(
            R.drawable.ic_next,
            "Далее",
            servicePendingIntent(ACTION_NEXT, 2)
        )
        // Кнопка «назад».
        builder.addAction(
            R.drawable.ic_prev,
            "Назад",
            servicePendingIntent(ACTION_PREV, 3)
        )
        // Кнопка «стоп».
        builder.addAction(
            R.drawable.ic_stop,
            "Стоп",
            servicePendingIntent(ACTION_STOP, 4)
        )
        // Кнопка «настройки» — открыть экран выбора приложений и музыки.
        builder.addAction(
            R.drawable.ic_settings,
            "Настройки",
            settingsPendingIntent()
        )

        // MediaStyle: системная панель медиа показывает превью трека
        // и работает с аппаратными кнопками гарнитуры.
        mediaSession?.let { session ->
            builder.setStyle(
                MediaStyle()
                    .setMediaSession(session.token)
                    .setShowActionsInCompactView(0, 1, 2)
            )
        }

        val built = builder.build()
        notificationManager.notify(1001, built)
        return built
    }

    /** Обновляет уведомление (после смены трека или состояния play/pause). */
    private fun updateNotification() {
        notification = buildNotification()
        updateMediaSession()
    }

    /** Синхронизирует медиа-сессию с состоянием плеера. */
    private fun updateMediaSession() {
        val session = mediaSession ?: return
        val p = player ?: return
        val title = p.trackTitle().ifBlank { getString(R.string.app_name) }
        val artist = p.trackArtist()
        val artwork = currentArtwork()
        session.updateTrack(title, artist, p.durationMs(), artwork)
        session.updateState(
            playing = p.isPlaying(),
            positionMs = p.positionMs(),
            durationMs = p.durationMs(),
            speed = if (p.isPlaying()) 1f else 0f,
        )
    }

    /**
     * Обложка текущего трека.
     *
     * Читаем в фоне — иначе MediaMetadataRetriever на медленном хранилище
     * задержит главный поток и подвигает интерфейс.
     */
    private fun currentArtwork(): android.graphics.Bitmap? {
        val index = player?.currentIndex ?: return null
        val tracks = prefs.tracks()
        val path = tracks.getOrNull(index) ?: return null
        return artworkCache.getOrPut(path) {
            AlbumArtLoader.load(this, path)
        }
    }

    /** Кэш обложек (путь -> обложка). */
    private val artworkCache = LinkedHashMap<String, android.graphics.Bitmap?>(8, 0.75f, true)

    /** Текст для уведомления: «Исполнитель — Название» или «MicroPrime». */
    private fun currentTrackLabel(): String {
        val p = player ?: return getString(R.string.service_notification)
        val title = p.trackTitle()
        val artist = p.trackArtist()
        return when {
            title.isNotBlank() && artist.isNotBlank() -> "$artist — $title"
            title.isNotBlank() -> title
            else -> getString(R.string.service_notification)
        }
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, FloatingService::class.java).setAction(action)
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    /** PendingIntent на экран настроек. */
    private fun settingsPendingIntent(): PendingIntent {
        val intent = Intent(this, SetupActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(
            this,
            5,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    companion object {
        const val ACTION_STOP = "com.microprime.app.STOP"
        const val ACTION_PLAY_PAUSE = "com.microprime.app.PLAY_PAUSE"
        const val ACTION_NEXT = "com.microprime.app.NEXT"
        const val ACTION_PREV = "com.microprime.app.PREV"

        fun start(context: Context) {
            val intent = Intent(context, FloatingService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingService::class.java))
        }
    }
}
