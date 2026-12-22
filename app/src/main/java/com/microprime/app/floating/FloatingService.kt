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
import androidx.core.app.NotificationCompat
import com.microprime.app.MainActivity
import com.microprime.app.R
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

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs.get(this)
        startForegroundCompat()

        val audioPlayer = AudioPlayer()
        val micMonitor = MicMonitor(this)
        player = audioPlayer
        monitor = micMonitor

        // Настройки DSP из сохранённых.
        audioPlayer.setVolumePercent(prefs.volumePercent)
        audioPlayer.setBassBoost(prefs.bassEnabled, prefs.bassStrength)

        // Бесконечное воспроизведение по умолчанию.
        audioPlayer.setRepeat(true)

        // Плейлист из выбранных ранее треков.
        val tracks = prefs.tracks()
        audioPlayer.setPlaylist(tracks)

        // Реакция на смену трека — обновляем заголовок в окне.
        audioPlayer.onTrackChanged = { index -> updateTrackInfo(index) }

        // Сохраняем настройки DSP, чтобы они пережили перезапуск.
        audioPlayer.onSettingsChanged = {
            prefs.volumePercent = audioPlayer.volumePercent()
            prefs.bassStrength = audioPlayer.bassStrength
            prefs.bassEnabled = audioPlayer.bassStrength > 0
        }

        val w = FloatingWindow(this, audioPlayer, micMonitor) {
            // Пользователь закрыл окно — останавливаем сервис.
            stopSelf()
        }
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

    /** Обновляет заголовок трека в плавающем окне. */
    private fun updateTrackInfo(index: Int) {
        val tracks = prefs.tracks()
        if (index !in tracks.indices) return
        val path = tracks[index]
        val name = path.substringAfterLast('/').substringBeforeLast('.')
        window?.updateTrackInfo(name, "MicroPrime")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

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
        watcher?.stop()
        window?.destroy()
        monitor?.stop()
        player?.release()
        super.onDestroy()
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

        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.service_notification))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                1001,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(1001, notification)
        }
    }

    companion object {
        const val ACTION_STOP = "com.microprime.app.STOP"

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
