package com.microprime.app.floating

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.roundToInt

/**
 * Кастомный мини-плеер для плавающего окна.
 *
 * Всё рисуется вручную на Canvas — это надёжнее и легче, чем встраивать
 * ComposeView в окно WindowManager.
 *
 * Элементы:
 *  - заголовок трека и исполнитель;
 *  - полоса прогресса;
 *  - кнопки «предыдущий / play-pause / следующий»;
 *  - слайдер громкости 1..300%;
 *  - тумблеры «Басбуст» и «Микрофон»;
 *  - перетаскивание окна за заголовок;
 *  - кнопка закрытия.
 */
class PlayerView(
    context: Context,
    private val player: AudioPlayer,
    private val monitor: MicMonitor,
    private val onDrag: (dx: Float, dy: Float) -> Unit,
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

    private var volumePercent = 100
    private var bassEnabled = false
    private var monitorEnabled = false
    private var soundpadMode = true
    private var progress = 0f
    private var durationMs = 0
    private var positionMs = 0
    private var isPlaying = false

    // --- Хит-зоны ---
    private var closeRect = RectF()
    private var prevRect = RectF()
    private var playRect = RectF()
    private var nextRect = RectF()
    private var sliderRect = RectF()
    private var soundRect = RectF()
    private var bassRect = RectF()
    private var monitorRect = RectF()
    private var headerRect = RectF()

    // --- Драг ---
    private var draggingWindow = false
    private var draggingSlider = false
    private var downX = 0f
    private var downY = 0f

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
        val titleMaxW = w - titleX - dp(46f)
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
        val cy = dp(106f)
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

        // --- Громкость ---
        val volLabelY = dp(150f)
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

        // Слайдер
        val sliderY = dp(166f)
        sliderRect = RectF(pad, sliderY - dp(9f), w - pad, sliderY + dp(9f))
        trackPaint.color = ACCENT_DIM
        canvas.drawRoundRect(
            sliderRect.left, sliderY - dp(2f),
            sliderRect.right, sliderY + dp(2f),
            dp(2f), dp(2f), trackPaint
        )
        val thumbX = sliderRect.left + sliderRect.width() * (volumePercent / 300f)
        fillPaint.color = ACCENT
        canvas.drawRoundRect(
            sliderRect.left, sliderY - dp(2f),
            thumbX, sliderY + dp(2f),
            dp(2f), dp(2f), fillPaint
        )
        canvas.drawCircle(thumbX, sliderY, dp(7f), fillPaint)

        // --- Тумблеры ---
        val toggleY = dp(200f)
        val toggleH = dp(30f)
        val toggleGap = dp(6f)
        val cell = (w - pad * 2 - toggleGap * 2) / 3f
        soundRect = RectF(pad, toggleY - toggleH / 2f, pad + cell, toggleY + toggleH / 2f)
        bassRect = RectF(
            pad + cell + toggleGap, toggleY - toggleH / 2f,
            pad + cell * 2 + toggleGap, toggleY + toggleH / 2f
        )
        monitorRect = RectF(
            pad + cell * 2 + toggleGap * 2, toggleY - toggleH / 2f,
            w - pad, toggleY + toggleH / 2f
        )

        drawToggle(canvas, soundRect, "Саунд", soundpadMode)
        drawToggle(canvas, bassRect, "Бас", bassEnabled)
        drawToggle(canvas, monitorRect, "Мик", monitorEnabled)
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

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY

                return when {
                    closeRect.contains(event.x, event.y) -> {
                        performClick(); onClose(); true
                    }
                    prevRect.contains(event.x, event.y) -> {
                        player.previous(); true
                    }
                    playRect.contains(event.x, event.y) -> {
                        player.toggle(); invalidate(); true
                    }
                    nextRect.contains(event.x, event.y) -> {
                        player.next(); true
                    }
                    bassRect.contains(event.x, event.y) -> {
                        bassEnabled = !bassEnabled
                        player.setBassBoost(bassEnabled, 60)
                        invalidate()
                        true
                    }
                    soundRect.contains(event.x, event.y) -> {
                        soundpadMode = !soundpadMode
                        player.setMode(
                            if (soundpadMode) AudioPlayer.MODE_SOUND else AudioPlayer.MODE_NORMAL
                        )
                        invalidate()
                        true
                    }
                    monitorRect.contains(event.x, event.y) -> {
                        monitorEnabled = monitor.toggle()
                        invalidate()
                        true
                    }
                    sliderRect.contains(event.x, event.y) -> {
                        draggingSlider = true
                        updateVolumeFromTouch(event.x)
                        true
                    }
                    headerRect.contains(event.x, event.y) -> {
                        draggingWindow = true
                        true
                    }
                    else -> false
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (draggingSlider) {
                    updateVolumeFromTouch(event.x)
                    return true
                }
                if (draggingWindow) {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    onDrag(dx, dy)
                    downX = event.rawX
                    downY = event.rawY
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                draggingSlider = false
                draggingWindow = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun updateVolumeFromTouch(x: Float) {
        val ratio = ((x - sliderRect.left) / sliderRect.width()).coerceIn(0f, 1f)
        val pct = (ratio * 300f).roundToInt().coerceIn(1, 300)
        volumePercent = pct
        player.setVolumePercent(pct)
        invalidate()
    }

    /** Обновляет внешнее состояние (например, после смены трека). */
    fun syncState() {
        bassEnabled = player.isBassEnabled()
        volumePercent = player.volumePercent()
        invalidate()
    }

    private fun formatTime(ms: Int): String {
        if (ms <= 0) return "0:00"
        val total = ms / 1000
        val m = total / 60
        val s = total % 60
        return "%d:%02d".format(m, s)
    }
}
