package com.microprime.app.floating

import android.content.Context
import android.graphics.Bitmap
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat

/**
 * Медиа-сессия MicroPrime.
 *
 * Даёт системе знать, что приложение играет музыку. Благодаря этому
 * работают:
 *
 *  * аппаратные кнопки гарнитуры и Bluetooth-наушников;
 *  * кнопки на экране блокировки;
 *  * панель управления медиа в шторке;
 *  * Android Auto / Android Automotive.
 *
 * Без медиа-сессии кнопка «play» на гарнитуре уходит в никуда, пока
 * MicroPrime играет в фоне.
 */
class MediaSessionController(
    private val context: Context,
    /** Обработчики команд от системы. */
    private val callbacks: Callbacks,
) {

    /** Команды, которые система может прислать. */
    interface Callbacks {
        fun onPlay()
        fun onPause()
        fun onNext()
        fun onPrevious()
        fun onStop()
        fun onSeekTo(positionMs: Long)
    }

    private val session: MediaSessionCompat = MediaSessionCompat(context, TAG).apply {
        setCallback(object : MediaSessionCompat.Callback() {
            override fun onPlay() = callbacks.onPlay()
            override fun onPause() = callbacks.onPause()
            override fun onSkipToNext() = callbacks.onNext()
            override fun onSkipToPrevious() = callbacks.onPrevious()
            override fun onStop() = callbacks.onStop()
            override fun onSeekTo(pos: Long) = callbacks.onSeekTo(pos)
        })
        isActive = true
    }

    /** Токен сессии — нужен для MediaStyle-уведомления. */
    val token: MediaSessionCompat.Token
        get() = session.sessionToken

    /**
     * Обновляет метаданные трека (название, исполнитель, обложка).
     *
     * Эти данные показываются на экране блокировки.
     *
     * @param artwork обложка трека (может быть null)
     */
    fun updateTrack(
        title: String,
        artist: String,
        durationMs: Int,
        artwork: Bitmap? = null,
    ) {
        val builder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist)
            .putString(
                MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE,
                title
            )
        if (durationMs > 0) {
            builder.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durationMs.toLong())
        }
        if (artwork != null) {
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, artwork)
        }
        session.setMetadata(builder.build())
    }

    /**
     * Обновляет состояние воспроизведения.
     *
     * @param playing играет ли сейчас музыка
     * @param positionMs текущая позиция
     * @param durationMs длительность трека (0 — неизвестно)
     * @param speed скорость (1.0 — обычная, 0.0 — пауза)
     */
    fun updateState(playing: Boolean, positionMs: Int, durationMs: Int, speed: Float) {
        val state = if (playing) {
            PlaybackStateCompat.STATE_PLAYING
        } else {
            PlaybackStateCompat.STATE_PAUSED
        }
        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_STOP or
            PlaybackStateCompat.ACTION_SEEK_TO

        val builder = PlaybackStateCompat.Builder()
            .setActions(actions)
            .setState(state, positionMs.toLong(), speed)
        if (durationMs > 0) {
            builder.setState(state, positionMs.toLong(), speed, durationMs.toLong())
        }
        session.setPlaybackState(builder.build())
    }

    /** Освобождает сессию. */
    fun release() {
        try {
            session.isActive = false
            session.release()
        } catch (t: Throwable) {
            // Игнорируем.
        }
    }

    companion object {
        private const val TAG = "MicroPrimeSession"
    }
}
