package com.microprime.app.floating

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Кастомный мини-плеер для плавающего окна.
 *
 * Всё рисуется вручную на Canvas — это надёжнее и легче, чем встраивать
 * ComposeView в окно WindowManager.
 *
 * Два состояния:
 *  - [collapsed] — маленькая плавающая иконка приложения; тап по ней
 *    раскрывает основное меню;
 *  - раскрытое меню — название трека, прогресс, кнопки управления,
 *    слайдер громкости 1..500%, слайдер басбуста, тумблеры
 *    «Саунд / Мик / Повтор» и кнопка закрытия.
 *
 * Окно перетаскивается за заголовок (или за саму иконку в свёрнутом виде).
 */
class PlayerView(
    context: Context,
    private val player: AudioPlayer,
    private val monitor: MicMonitor,
    private val onDrag: (dx: Float, dy: Float) -> Unit,
    private val onToggleExpand: () -> Unit,
    private val onClose: () -> Unit,
) : View(context) {

    companion object {
        private const val BG_TOP = 0xFF232A52.toInt()
        private const val BG_BOTTOM = 0xFF161A33.toInt()
        private const val ACCENT = 0xFF6E8BF5.toInt()
        private const val ACCENT_DIM = 0xFF3A4380.toInt()
        private val TEXT = 0xFFE6E8F5.toInt()
        private val TEXT_DIM = 0xFF9AA3CC.toInt()
        private val GREEN = 0xFF4ADE80.toInt()
        private val RED = 0xFFFF6B6B.toInt()

        /** Максимальная громкость (в процентах). */
        const val MAX_VOLUME = AudioPlayer.MAX_VOLUME_PERCENT

        /** Максимальная сила басбуста (0..100 -> 0..18 дБ). */
        const val MAX_BASS_STRENGTH = 100

        // Зоны нажатия.
        private const val ZONE_NONE = 0
        private const val ZONE_BUBBLE = 1
        private const val ZONE_HEADER = 2
        private const val ZONE_CLOSE = 3
        private const val ZONE_COLLAPSE = 4
        private const val ZONE_PREV = 5
        private const val ZONE_PLAY = 6
        private const val ZONE_NEXT = 7
        private const val ZONE_SOUND = 8
        private const val ZONE_MONITOR = 9
        private const val ZONE_LOOP = 10
        private const val ZONE_VOL_SLIDER = 11
        private const val ZONE_BASS_SLIDER = 12
    }

    private val density = resources.displayMetrics.density

    private fun dp(v: Float): Float = v * density

    // --- Paint ---
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = TEXT
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val textSmallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = TEXT_DIM
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = TEXT
        style = Paint.Style.FILL
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    // --- Состояние ---
    var trackTitle: String = "Нет трека"
        set(value) {
            field = value
            invalidate()
        }
    var trackArtist: String = ""
        set(value) {
            field = value
            invalidate()
        }

    /** Свёрнуто ли окно (плавающая иконка) или раскрыто (полное меню). */
    var collapsed: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private var volumePercent = 100
    private var bassStrength = 0
    private var monitorEnabled = false
    private var soundpadMode = true
    private var repeatEnabled = true
    private var progress = 0f
    private var durationMs = 0
    private var positionMs = 0
    private var isPlaying = false

    // --- Хит-зоны ---
    private var closeRect = RectF()
    private var collapseRect = RectF()
    private var prevRect = RectF()
    private var playRect = RectF()
    private var nextRect = RectF()
    private var sliderRect = RectF()
    private var bassSliderRect = RectF()
    private var soundRect = RectF()
    private var monitorRect = RectF()
    private var repeatRect = RectF()
    private var headerRect = RectF()

    // --- Драг / тап ---
    private var pressedZone = ZONE_NONE
    private var moved = false
    private var downX = 0f
    private var downY = 0f

    /** Иконка приложения для плавающей «пузырька». */
    private val bubbleIcon: Bitmap? = loadAppIcon(context)

    private val updater = object : Runnable {
        override fun run() {
            positionMs = player.positionMs()
            durationMs = player.durationMs()
            isPlaying = player.isPlaying()
            progress = if (durationMs > 0) {
                (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)
            } else {
                0f
            }
            invalidate()
            postDelayed(this, 500)
        }
    }

    init {
        post(updater)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(updater)
    }

    override fun onDraw(canvas: Canvas) {
        if (collapsed) {
            drawBubble(canvas)
            return
        }

        val w = width.toFloat()
        val h = height.toFloat()
        val pad = dp(14f)

        // --- Фон ---
        bgPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            BG_TOP, BG_BOTTOM,
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(RectF(0f, 0f, w, h), dp(20f), dp(20f), bgPaint)
        bgPaint.shader = null

        // --- Заголовок ---
        headerRect = RectF(pad, dp(8f), w - pad, dp(46f))

        // Иконка приложения (кружок с эквалайзером)
        fillPaint.color = ACCENT
        canvas.drawCircle(pad + dp(11f), dp(20f), dp(11f), fillPaint)
        iconPaint.color = Color.WHITE
        drawEqualizer(canvas, pad + dp(11f), dp(20f), dp(6f))

        // Название трека
        textPaint.textSize = dp(14f)
        textPaint.color = TEXT
        val titleX = pad + dp(30f)
        val titleMaxW = w - titleX - dp(78f)
        canvas.save()
        canvas.clipRect(titleX, dp(6f), titleX + titleMaxW, dp(24f))
        canvas.drawText(trackTitle, titleX, dp(19f), textPaint)
        canvas.restore()

        // Исполнитель
        textSmallPaint.textSize = dp(11f)
        canvas.save()
        canvas.clipRect(titleX, dp(24f), titleX + titleMaxW, dp(40f))
        canvas.drawText(trackArtist, titleX, dp(36f), textSmallPaint)
        canvas.restore()

        // Кнопка «свернуть»
        collapseRect = RectF(w - pad - dp(58f), dp(8f), w - pad - dp(32f), dp(36f))
        drawCollapseIcon(canvas, collapseRect.centerX(), collapseRect.centerY())

        // Кнопка закрытия
        closeRect = RectF(w - pad - dp(28f), dp(8f), w - pad, dp(36f))
        iconPaint.color = TEXT_DIM
        iconPaint.strokeWidth = dp(2f)
        canvas.drawCircle(closeRect.centerX(), closeRect.centerY(), dp(10f), iconPaint)
        iconPaint.color = TEXT
        canvas.drawLine(
            closeRect.centerX() - dp(4f), closeRect.centerY() - dp(4f),
            closeRect.centerX() + dp(4f), closeRect.centerY() + dp(4f), iconPaint
        )
        canvas.drawLine(
            closeRect.centerX() + dp(4f), closeRect.centerY() - dp(4f),
            closeRect.centerX() - dp(4f), closeRect.centerY() + dp(4f), iconPaint
        )

        // --- Полоса прогресса ---
        val progressTop = dp(56f)
        val progressH = dp(4f)
        trackPaint.color = ACCENT_DIM
        canvas.drawRoundRect(
            RectF(pad, progressTop, w - pad, progressTop + progressH),
            progressH / 2f, progressH / 2f, trackPaint
        )
        fillPaint.color = ACCENT
        canvas.drawRoundRect(
            RectF(pad, progressTop, pad + (w - pad * 2) * progress, progressTop + progressH),
            progressH / 2f, progressH / 2f, fillPaint
        )

        // Времена
        textSmallPaint.textSize = dp(10f)
        canvas.drawText(formatTime(positionMs), pad, dp(74f), textSmallPaint)
        val durText = formatTime(durationMs)
        canvas.drawText(
            durText,
            w - pad - textSmallPaint.measureText(durText),
            dp(74f),
            textSmallPaint
        )

        // --- Кнопки управления ---
        val cy = dp(104f)
        val btnR = dp(15f)
        val playR = dp(21f)
        val btnGap = dp(56f)

        prevRect = RectF(
            w / 2f - btnGap - btnR, cy - btnR,
            w / 2f - btnGap + btnR, cy + btnR
        )
        playRect = RectF(
            w / 2f - playR, cy - playR,
            w / 2f + playR, cy + playR
        )
        nextRect = RectF(
            w / 2f + btnGap - btnR, cy - btnR,
            w / 2f + btnGap + btnR, cy + btnR
        )

        drawPrev(canvas, prevRect.centerX(), prevRect.centerY())
        drawNext(canvas, nextRect.centerX(), nextRect.centerY())

        // Play/Pause
        fillPaint.color = ACCENT
        canvas.drawCircle(playRect.centerX(), playRect.centerY(), playR, fillPaint)
        iconPaint.color = Color.WHITE
        if (isPlaying) {
            // Пауза: два прямоугольника
            val bw = dp(4f)
            val bh = dp(12f)
            canvas.drawRect(
                playRect.centerX() - dp(5f), playRect.centerY() - bh / 2f,
                playRect.centerX() - dp(5f) + bw, playRect.centerY() + bh / 2f, iconPaint
            )
            canvas.drawRect(
                playRect.centerX() + dp(1f), playRect.centerY() - bh / 2f,
                playRect.centerX() + dp(1f) + bw, playRect.centerY() + bh / 2f, iconPaint
            )
        } else {
            // Треугольник
            val path = Path()
            val cx = playRect.centerX() + dp(1.5f)
            val cyy = playRect.centerY()
            path.moveTo(cx - dp(5f), cyy - dp(8f))
            path.lineTo(cx + dp(7f), cyy)
            path.lineTo(cx - dp(5f), cyy + dp(8f))
            path.close()
            canvas.drawPath(path, iconPaint)
        }

        // --- Громкость (1..500%) ---
        val volLabelY = dp(138f)
        textSmallPaint.textSize = dp(11f)
        textSmallPaint.color = TEXT_DIM
        canvas.drawText("Громкость", pad, volLabelY, textSmallPaint)

        val volText = "$volumePercent%"
        textPaint.textSize = dp(13f)
        textPaint.color = if (volumePercent > 100) ACCENT else TEXT
        canvas.drawText(
            volText,
            w - pad - textPaint.measureText(volText),
            volLabelY,
            textPaint
        )

        val sliderY = dp(154f)
        sliderRect = RectF(pad, sliderY - dp(9f), w - pad, sliderY + dp(9f))
        drawSlider(canvas, sliderRect, sliderY, percentToRatio(volumePercent))

        // --- Басбуст (0..100 -> 0..18 дБ) ---
        val bassLabelY = dp(178f)
        textSmallPaint.textSize = dp(11f)
        textSmallPaint.color = TEXT_DIM
        canvas.drawText("Бас", pad, bassLabelY, textSmallPaint)

        val dbValue = bassStrength * AudioPlayer.MAX_BASS_DB / 100f
        val bassText = String.format("+%.1f дБ", dbValue)
        textPaint.textSize = dp(13f)
        textPaint.color = if (bassStrength > 0) ACCENT else TEXT_DIM
        canvas.drawText(
            bassText,
            w - pad - textPaint.measureText(bassText),
            bassLabelY,
            textPaint
        )

        val bassSliderY = dp(194f)
        bassSliderRect = RectF(pad, bassSliderY - dp(9f), w - pad, bassSliderY + dp(9f))
        drawSlider(canvas, bassSliderRect, bassSliderY, bassStrength / 100f)

        // --- Тумблеры ---
        val toggleCy = dp(224f)
        val toggleH = dp(30f)
        val toggleGap = dp(6f)
        val cell = (w - pad * 2 - toggleGap * 2) / 3f
        soundRect = RectF(pad, toggleCy - toggleH / 2f, pad + cell, toggleCy + toggleH / 2f)
        monitorRect = RectF(
            pad + cell + toggleGap, toggleCy - toggleH / 2f,
            pad + cell * 2 + toggleGap, toggleCy + toggleH / 2f
        )
        repeatRect = RectF(
            pad + cell * 2 + toggleGap * 2, toggleCy - toggleH / 2f,
            w - pad, toggleCy + toggleH / 2f
        )

        drawToggle(canvas, soundRect, "Саунд", soundpadMode)
        drawToggle(canvas, monitorRect, "Мик", monitorEnabled)
        drawToggle(canvas, repeatRect, "Повтор", repeatEnabled)
    }

    /** Рисует свёрнутое состояние — маленькая плавающая иконка. */
    private fun drawBubble(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val r = minOf(w, h) / 2f - dp(2f)

        // Тень/подложка
        fillPaint.color = 0x66000000.toInt()
        canvas.drawCircle(cx, cy + dp(1f), r, fillPaint)

        // Кружок
        bgPaint.shader = LinearGradient(
            cx - r, cy - r, cx + r, cy + r,
            BG_TOP, BG_BOTTOM,
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r, bgPaint)
        bgPaint.shader = null

        // Иконка приложения
        val icon = bubbleIcon
        if (icon != null) {
            val iconSize = r * 1.15f
            val left = cx - iconSize / 2f
            val top = cy - iconSize / 2f
            canvas.drawBitmap(
                icon,
                null,
                RectF(left, top, left + iconSize, top + iconSize),
                bitmapPaint
            )
        } else {
            iconPaint.color = Color.WHITE
            drawEqualizer(canvas, cx, cy, r * 0.55f)
        }

        // Кольцо-индикатор, когда играет музыка
        if (isPlaying) {
            strokePaint.color = ACCENT
            strokePaint.strokeWidth = dp(2f)
            canvas.drawCircle(cx, cy, r - dp(1f), strokePaint)
        }
    }

    private fun drawCollapseIcon(canvas: Canvas, cx: Float, cy: Float) {
        iconPaint.color = TEXT_DIM
        iconPaint.strokeWidth = dp(2f)
        val d = dp(4.5f)
        val path = Path()
        path.moveTo(cx - d, cy - d / 2f)
        path.lineTo(cx, cy + d / 2f)
        path.lineTo(cx + d, cy - d / 2f)
        canvas.drawPath(path, iconPaint)
    }

    /** Универсальный слайдер: трек, заполнение и ползунок. */
    private fun drawSlider(canvas: Canvas, rect: RectF, y: Float, ratio: Float) {
        trackPaint.color = ACCENT_DIM
        canvas.drawRoundRect(
            rect.left, y - dp(2f),
            rect.right, y + dp(2f),
            dp(2f), dp(2f), trackPaint
        )
        val thumbX = rect.left + rect.width() * ratio.coerceIn(0f, 1f)
        fillPaint.color = ACCENT
        canvas.drawRoundRect(
            rect.left, y - dp(2f),
            thumbX, y + dp(2f),
            dp(2f), dp(2f), fillPaint
        )
        canvas.drawCircle(thumbX, y, dp(7f), fillPaint)
    }

    private fun drawEqualizer(canvas: Canvas, cx: Float, cy: Float, h: Float) {
        val w = dp(2.2f)
        val heights = floatArrayOf(h * 0.45f, h * 0.9f, h * 0.65f)
        val offsets = floatArrayOf(-w * 1.6f, 0f, w * 1.6f)
        iconPaint.color = Color.WHITE
        for (i in heights.indices) {
            val hh = heights[i]
            canvas.drawRoundRect(
                cx + offsets[i] - w / 2f, cy - hh / 2f,
                cx + offsets[i] + w / 2f, cy + hh / 2f,
                w / 2f, w / 2f, iconPaint
            )
        }
    }

    private fun drawPrev(canvas: Canvas, cx: Float, cy: Float) {
        iconPaint.color = TEXT
        iconPaint.strokeWidth = dp(2.4f)
        val r = dp(9f)
        // Две стрелки влево + вертикальная черта
        val path = Path()
        path.moveTo(cx + r * 0.35f, cy - r)
        path.lineTo(cx - r * 0.15f, cy)
        path.lineTo(cx + r * 0.35f, cy + r)
        path.close()
        canvas.drawPath(path, iconPaint)

        val path2 = Path()
        path2.moveTo(cx - r * 0.55f, cy - r)
        path2.lineTo(cx - r * 1.05f, cy)
        path2.lineTo(cx - r * 0.55f, cy + r)
        path2.close()
        canvas.drawPath(path2, iconPaint)

        canvas.drawLine(cx + r * 0.75f, cy - r, cx + r * 0.75f, cy + r, iconPaint)
    }

    private fun drawNext(canvas: Canvas, cx: Float, cy: Float) {
        iconPaint.color = TEXT
        iconPaint.strokeWidth = dp(2.4f)
        val r = dp(9f)
        val path = Path()
        path.moveTo(cx - r * 0.35f, cy - r)
        path.lineTo(cx + r * 0.15f, cy)
        path.lineTo(cx - r * 0.35f, cy + r)
        path.close()
        canvas.drawPath(path, iconPaint)

        val path2 = Path()
        path2.moveTo(cx + r * 0.55f, cy - r)
        path2.lineTo(cx + r * 1.05f, cy)
        path2.lineTo(cx + r * 0.55f, cy + r)
        path2.close()
        canvas.drawPath(path2, iconPaint)

        canvas.drawLine(cx - r * 0.75f, cy - r, cx - r * 0.75f, cy + r, iconPaint)
    }

    private fun drawToggle(canvas: Canvas, rect: RectF, label: String, active: Boolean) {
        if (active) {
            fillPaint.color = ACCENT
            canvas.drawRoundRect(rect, rect.height() / 2f, rect.height() / 2f, fillPaint)
            textPaint.color = Color.WHITE
        } else {
            fillPaint.color = 0xFF2A3055.toInt()
            canvas.drawRoundRect(rect, rect.height() / 2f, rect.height() / 2f, fillPaint)
            strokePaint.color = ACCENT_DIM
            strokePaint.strokeWidth = dp(1.2f)
            canvas.drawRoundRect(rect, rect.height() / 2f, rect.height() / 2f, strokePaint)
            textPaint.color = TEXT_DIM
        }
        textPaint.textSize = dp(12f)
        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        val tw = textPaint.measureText(label)
        canvas.drawText(
            label,
            rect.centerX() - tw / 2f,
            rect.centerY() - (textPaint.ascent() + textPaint.descent()) / 2f,
            textPaint
        )
    }

    // --- Обработка касаний ---

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                moved = false
                pressedZone = zoneAt(event.x, event.y)
                if (pressedZone == ZONE_VOL_SLIDER || pressedZone == ZONE_BASS_SLIDER) {
                    applySlider(pressedZone, event.x)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                when (pressedZone) {
                    ZONE_VOL_SLIDER, ZONE_BASS_SLIDER -> {
                        applySlider(pressedZone, event.x)
                        return true
                    }
                    ZONE_HEADER, ZONE_BUBBLE -> {
                        val dx = event.rawX - downX
                        val dy = event.rawY - downY
                        if (!moved && (abs(dx) > dp(6f) || abs(dy) > dp(6f))) {
                            moved = true
                        }
                        if (moved) {
                            onDrag(dx, dy)
                            downX = event.rawX
                            downY = event.rawY
                        }
                        return true
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val zone = pressedZone
                pressedZone = ZONE_NONE
                if (!moved && zone != ZONE_NONE) {
                    performClick()
                    handleTap(zone)
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                pressedZone = ZONE_NONE
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /** Определяет зону нажатия по координатам. */
    private fun zoneAt(x: Float, y: Float): Int {
        if (collapsed) return ZONE_BUBBLE
        return when {
            closeRect.contains(x, y) -> ZONE_CLOSE
            collapseRect.contains(x, y) -> ZONE_COLLAPSE
            prevRect.contains(x, y) -> ZONE_PREV
            playRect.contains(x, y) -> ZONE_PLAY
            nextRect.contains(x, y) -> ZONE_NEXT
            soundRect.contains(x, y) -> ZONE_SOUND
            monitorRect.contains(x, y) -> ZONE_MONITOR
            repeatRect.contains(x, y) -> ZONE_LOOP
            sliderRect.contains(x, y) -> ZONE_VOL_SLIDER
            bassSliderRect.contains(x, y) -> ZONE_BASS_SLIDER
            headerRect.contains(x, y) -> ZONE_HEADER
            else -> ZONE_NONE
        }
    }

    /** Действие по тапу. */
    private fun handleTap(zone: Int) {
        when (zone) {
            ZONE_BUBBLE -> onToggleExpand()
            ZONE_COLLAPSE -> onToggleExpand()
            ZONE_CLOSE -> onClose()
            ZONE_PREV -> player.previous()
            ZONE_PLAY -> {
                player.toggle()
                invalidate()
            }
            ZONE_NEXT -> player.next()
            ZONE_SOUND -> {
                soundpadMode = !soundpadMode
                player.setMode(
                    if (soundpadMode) AudioPlayer.MODE_SOUND else AudioPlayer.MODE_NORMAL
                )
                invalidate()
            }
            ZONE_MONITOR -> {
                monitorEnabled = monitor.toggle()
                invalidate()
            }
            ZONE_LOOP -> {
                repeatEnabled = !repeatEnabled
                player.setRepeat(repeatEnabled)
                invalidate()
            }
        }
    }

    /** Применяет значение слайдера. */
    private fun applySlider(zone: Int, x: Float) {
        if (zone == ZONE_VOL_SLIDER) {
            val ratio = ((x - sliderRect.left) / sliderRect.width()).coerceIn(0f, 1f)
            val pct = ratioToPercent(ratio)
            if (pct != volumePercent) {
                volumePercent = pct
                player.setVolumePercent(pct)
                invalidate()
            }
        } else if (zone == ZONE_BASS_SLIDER) {
            val ratio = ((x - bassSliderRect.left) / bassSliderRect.width()).coerceIn(0f, 1f)
            val strength = (ratio * MAX_BASS_STRENGTH).roundToInt().coerceIn(0, MAX_BASS_STRENGTH)
            if (strength != bassStrength) {
                bassStrength = strength
                player.setBassBoost(strength > 0, strength)
                invalidate()
            }
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    /**
     * Нелинейное преобразование «позиция слайдера -> проценты».
     *
     * Центр слайдера = 100%, правый край = 500%, левый = 1%.
     */
    private fun ratioToPercent(ratio: Float): Int {
        val r = ratio.coerceIn(0f, 1f)
        val pct = if (r <= 0.5f) {
            1f + (r / 0.5f) * 99f
        } else {
            100f + ((r - 0.5f) / 0.5f) * 400f
        }
        return pct.roundToInt().coerceIn(1, MAX_VOLUME)
    }

    /** Обратное преобразование «проценты -> позиция слайдера». */
    private fun percentToRatio(percent: Int): Float {
        val p = percent.coerceIn(1, MAX_VOLUME).toFloat()
        return if (p <= 100f) {
            ((p - 1f) / 99f) * 0.5f
        } else {
            0.5f + ((p - 100f) / 400f) * 0.5f
        }
    }

    /** Обновляет внешнее состояние (например, после смены трека). */
    fun syncState() {
        bassStrength = player.bassStrength
        volumePercent = player.volumePercent()
        soundpadMode = player.mode == AudioPlayer.MODE_SOUND
        repeatEnabled = player.isRepeatEnabled()
        invalidate()
    }

    private fun formatTime(ms: Int): String {
        if (ms <= 0) return "0:00"
        val total = ms / 1000
        val m = total / 60
        val s = total % 60
        return "%d:%02d".format(m, s)
    }

    /** Загружает иконку приложения (для плавающей иконки). */
    private fun loadAppIcon(context: Context): Bitmap? {
        return try {
            val drawable = context.packageManager.getApplicationIcon(context.packageName)
            drawableToBitmap(drawable, 128)
        } catch (t: Throwable) {
            null
        }
    }

    private fun drawableToBitmap(drawable: Drawable, size: Int): Bitmap? {
        if (drawable is BitmapDrawable) {
            drawable.bitmap?.let { return it }
        }
        return try {
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
            bmp
        } catch (t: Throwable) {
            null
        }
    }
}
