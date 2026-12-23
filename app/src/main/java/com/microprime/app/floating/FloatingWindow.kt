package com.microprime.app.floating

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import com.microprime.app.data.Prefs

/**
 * Плавающее окно поверх других приложений.
 *
 * Два состояния:
 *  - свёрнутое — маленькая круглая иконка приложения (тап раскрывает меню);
 *  - раскрытое — полное меню плеера.
 *
 * Окно создаётся с типом `TYPE_APPLICATION_OVERLAY`.
 */
class FloatingWindow(
    private val context: Context,
    private val player: AudioPlayer,
    private val monitor: MicMonitor,
    private val onClose: () -> Unit,
    private val onOpenSettings: () -> Unit,
) {
    companion object {
        // Ширина раскрытого окна в dp.
        private const val WIDTH_DP = 320f
        // Высота раскрытого окна в dp.
        // Должна вмещать: вкладки (48..74) + плеер до 326 dp (пресеты
        // громкости заканчиваются на 326 dp).
        private const val HEIGHT_DP = 348f
        // Размер свёрнутой иконки в dp.
        private const val BUBBLE_DP = 56f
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

    /** Развёрнуто ли окно в полное меню. */
    private var expanded = false

    /** Заголовок и исполнитель текущего трека (переживают hide/show). */
    private var trackTitle: String = "Нет трека"
    private var trackArtist: String = ""

    init {
        val density = context.resources.displayMetrics.density
        // Если положение сохранено — восстанавливаем его, иначе ставим
        // окно по центру сверху.
        val savedX = prefs.windowX
        val savedY = prefs.windowY
        if (savedX >= 0 && savedY >= 0) {
            x = savedX
            y = savedY
        } else {
            x = ((context.resources.displayMetrics.widthPixels - (WIDTH_DP * density).toInt()) / 2)
                .coerceAtLeast(0)
            y = (60 * density).toInt()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildView(): FrameLayout {
        val frame = FrameLayout(context)

        val pv = PlayerView(
            context = context,
            player = player,
            monitor = monitor,
            onDrag = { dx, dy -> moveBy(dx, dy) },
            onToggleExpand = { toggleExpand() },
            onClose = { onClose() },
            onOpenSettings = { onOpenSettings() },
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

    private fun buildParams(expanded: Boolean): WindowManager.LayoutParams {
        val density = context.resources.displayMetrics.density
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val widthPx = if (expanded) {
            (WIDTH_DP * density).toInt()
        } else {
            (BUBBLE_DP * density).toInt()
        }
        val heightPx = if (expanded) {
            (HEIGHT_DP * density).toInt()
        } else {
            (BUBBLE_DP * density).toInt()
        }

        return WindowManager.LayoutParams(
            widthPx,
            heightPx,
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
        val params = buildParams(expanded)
        layoutParams = params
        root = view

        // Синхронизируем свежий PlayerView с текущим состоянием.
        playerView?.collapsed = !expanded
        playerView?.trackTitle = trackTitle
        playerView?.trackArtist = trackArtist
        playerView?.syncState()

        // Сохраняем положение окна, чтобы после перезапуска оно было там же.
        prefs.windowX = x
        prefs.windowY = y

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

    /** Переключает свёрнутое/раскрытое состояние. */
    fun toggleExpand() {
        setExpanded(!expanded)
    }

    /** Устанавливает состояние окна: свёрнуто (иконка) или раскрыто (меню). */
    fun setExpanded(value: Boolean) {
        if (expanded == value) return
        expanded = value
        playerView?.collapsed = !value

        val params = layoutParams ?: return
        val density = context.resources.displayMetrics.density
        val sizePx = if (value) {
            (WIDTH_DP * density).toInt()
        } else {
            (BUBBLE_DP * density).toInt()
        }
        params.width = sizePx
        params.height = sizePx

        try {
            root?.let { windowManager.updateViewLayout(it, params) }
        } catch (t: Throwable) {
            // Игнорируем.
        }
    }

    /** Перемещает окно на заданное смещение. */
    private fun moveBy(dx: Float, dy: Float) {
        val params = layoutParams ?: return
        params.x += dx.toInt()
        params.y += dy.toInt()

        // Держим окно в пределах экрана.
        val density = context.resources.displayMetrics.density
        val maxX = context.resources.displayMetrics.widthPixels - params.width
        val maxY = context.resources.displayMetrics.heightPixels - params.height
        params.x = params.x.coerceIn(0, maxOf(0, maxX))
        params.y = params.y.coerceIn(0, maxOf(0, maxY))

        x = params.x
        y = params.y

        // Сохраняем положение — окно вернётся туда же после перезапуска.
        prefs.windowX = x
        prefs.windowY = y

        try {
            root?.let { windowManager.updateViewLayout(it, params) }
        } catch (t: Throwable) {
            // Игнорируем.
        }
    }

    /** Обновляет данные в плеере (после смены трека). */
    fun updateTrackInfo(title: String, artist: String) {
        trackTitle = title
        trackArtist = artist
        playerView?.trackTitle = title
        playerView?.trackArtist = artist
    }
}
