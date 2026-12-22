package com.microprime.app.floating

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Process
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import com.microprime.app.data.Prefs
import com.microprime.app.rust.MicroPrimeNative

/**
 * Плавающее окно поверх других приложений.
 *
 * Создаёт [PlayerView] и добавляет его в WindowManager
 * с типом `TYPE_APPLICATION_OVERLAY`.
 */
class FloatingWindow(
    private val context: Context,
    private val player: AudioPlayer,
    private val monitor: MicMonitor,
    private val onClose: () -> Unit,
) {
    companion object {
        // Ширина окна в dp.
        private const val WIDTH_DP = 300f
        // Высота окна в dp.
        private const val HEIGHT_DP = 232f
    }

    private val windowManager: WindowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private val prefs = Prefs.get(context)

    private var root: FrameLayout? = null
    private var playerView: PlayerView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var added = false

    /** Позиция окна на экране (в пикселях). */
    private var x = 0
    private var y = 0

    init {
        val density = context.resources.displayMetrics.density
        x = (context.resources.displayMetrics.widthPixels - (WIDTH_DP * density).toInt()).toInt() / 2
        y = (60 * density).toInt()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildView(): FrameLayout {
        val frame = FrameLayout(context)

        val pv = PlayerView(
            context = context,
            player = player,
            monitor = monitor,
            onDrag = { dx, dy -> moveBy(dx, dy) },
            onClose = { onClose() },
        )
        playerView = pv
        frame.addView(
            pv,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        return frame
    }

    private fun buildParams(): WindowManager.LayoutParams {
        val density = context.resources.displayMetrics.density
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        return WindowManager.LayoutParams(
            (WIDTH_DP * density).toInt(),
            (HEIGHT_DP * density).toInt(),
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = this@FloatingWindow.x
            this.y = this@FloatingWindow.y
        }
    }

    /** Добавляет окно на экран. */
    fun show() {
        if (added) {
            // Просто поднимаем наверх.
            try {
                root?.let { windowManager.updateViewLayout(it, layoutParams) }
            } catch (t: Throwable) {
                added = false
            }
            return
        }

        val view = buildView()
        val params = buildParams()
        layoutParams = params
        root = view

        try {
            windowManager.addView(view, params)
            added = true
        } catch (t: Throwable) {
            // Нет разрешения на оверлей или нет доступа к WindowManager.
            added = false
        }
    }

    /** Убирает окно с экрана (но не уничтожает сервис). */
    fun hide() {
        if (!added) return
        try {
            root?.let { windowManager.removeView(it) }
        } catch (t: Throwable) {
            // Игнорируем.
        }
        added = false
        root = null
        playerView = null
    }

    /** Полностью уничтожает окно. */
    fun destroy() {
        hide()
    }

    /** Перемещает окно на заданное смещение. */
    private fun moveBy(dx: Float, dy: Float) {
        val params = layoutParams ?: return
        params.x += dx.toInt()
        params.y += dy.toInt()

        // Держим окно в пределах экрана.
        val density = context.resources.displayMetrics.density
        val maxX = context.resources.displayMetrics.widthPixels - (WIDTH_DP * density).toInt()
        val maxY = context.resources.displayMetrics.heightPixels - (HEIGHT_DP * density).toInt()
        params.x = params.x.coerceIn(0, maxOf(0, maxX))
        params.y = params.y.coerceIn(0, maxOf(0, maxY))

        x = params.x
        y = params.y

        try {
            root?.let { windowManager.updateViewLayout(it, params) }
        } catch (t: Throwable) {
            // Игнорируем.
        }
    }

    /** Обновляет данные в плеере (после смены трека). */
    fun updateTrackInfo(title: String, artist: String) {
        playerView?.trackTitle = title
        playerView?.trackArtist = artist
    }
}
