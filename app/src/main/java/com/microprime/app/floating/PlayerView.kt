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
 *    вкладки «Плеер / Эквалайзер», слайдеры громкости/баса/EQ, тумблеры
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
    private val onOpenSettings: () -> Unit,
) : View(context) {

    companion object {
        private const val BG_TOP = 0xFF232A52.toInt()
        private const val BG_BOTTOM = 0xFF161A33.toInt()
        private const val ACCENT = 0xFF6E8BF5.toInt()
        private const val ACCENT_DIM = 0xFF3A4380.toInt()
        private val TEXT = 0xFFE6E8F5.toInt()
        private val TEXT_DIM = 0xFF9AA3CC.toInt()
        private val GREEN = 0xFF4ADE80.toInt()

        /** Максимальная громкость (в процентах). */
        const val MAX_VOLUME = AudioPlayer.MAX_VOLUME_PERCENT

        /** Максимальная сила басбуста (0..100 -> 0..18 дБ). */
        const val MAX_BASS_STRENGTH = 100

        /** Максимальный размах EQ в десятых долях дБ. */
        const val MAX_EQ = 120

        // Вкладки.
        private const val TAB_PLAYER = 0
        private const val TAB_EQ = 1
        private const val TAB_FX = 2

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
        private const val ZONE_PROGRESS = 13
        private const val ZONE_TAB_PLAYER = 14
        private const val ZONE_TAB_EQ = 15
        private const val ZONE_EQ_LOW = 16
        private const val ZONE_EQ_MID = 17
        private const val ZONE_EQ_HIGH = 18
        private const val ZONE_EQ_PRESET = 19
        private const val ZONE_STEREO = 20
        private const val ZONE_EQ_LOW_SLIDER = 21
        private const val ZONE_EQ_MID_SLIDER = 22
        private const val ZONE_EQ_HIGH_SLIDER = 23
        private const val ZONE_SETTINGS = 24
        private const val ZONE_VOL_PRESET = 25
        private const val ZONE_SHUFFLE = 26
        private const val ZONE_TAB_FX = 27
        private const val ZONE_REVERB_TOGGLE = 28
        private const val ZONE_REVERB_ROOM = 29
        private const val ZONE_REVERB_DAMPING = 30
        private const val ZONE_REVERB_WET = 31
        private const val ZONE_NORMALIZE = 32

        /** Быстрые пресеты громкости (в процентах). */
        private val VOL_PRESETS = intArrayOf(100, 200, 300, 500)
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

    /** Активная вкладка: плеер или эквалайзер. */
    private var tab = TAB_PLAYER

    private var volumePercent = 100
    private var bassStrength = 0
    private var eqLow = 0
    private var eqMid = 0
    private var eqHigh = 0
    private var stereoWidth = 100
    private var monitorEnabled = false
    private var soundpadMode = true
    private var repeatEnabled = true
    private var shuffleEnabled = false
    private var reverbEnabled = false
    private var reverbRoomSize = 70
    private var reverbDamping = 40
    private var reverbWet = 25
    private var normalizeEnabled = true
    private var progress = 0f
    private var durationMs = 0
    private var positionMs = 0
    private var isPlaying = false
    private var level = 0

    // --- Хит-зоны ---
    private var closeRect = RectF()
    private var collapseRect = RectF()
    private var settingsRect = RectF()
    private var prevRect = RectF()
    private var playRect = RectF()
    private var nextRect = RectF()
    private var sliderRect = RectF()
    private var bassSliderRect = RectF()
    private var soundRect = RectF()
    private var monitorRect = RectF()
    private var repeatRect = RectF()
    private var shuffleRect = RectF()
    private var tabFxRect = RectF()
    private var reverbToggleRect = RectF()
    private var normalizeToggleRect = RectF()

    /** Прямоугольники ползунков реверберации (по названию параметра). */
    private val reverbSliderRects = mutableMapOf<String, RectF>()
    private var headerRect = RectF()
    private var progressRect = RectF()
    private var tabPlayerRect = RectF()
    private var tabEqRect = RectF()
    private var eqLowSliderRect = RectF()
    private var eqMidSliderRect = RectF()
    private var eqHighSliderRect = RectF()
    private var stereoRect = RectF()

    /** Прямоугольники быстрых пресетов громкости. */
    private val volPresetRects = Array(4) { RectF() }

    /** Индекс нажатого пресета громкости (-1 — не нажат). */
    private var pressedVolPreset = -1

    /** Прямоугольники чипов пресетов (индекс = номер пресета). */
    private var presetHitRects: Array<RectF> = arrayOf(
        RectF(), RectF(), RectF(), RectF(), RectF(), RectF()
    )

    // --- Драг / тап ---
    private var pressedZone = ZONE_NONE
    private var moved = false
    private var downX = 0f
    private var downY = 0f

    /** Индекс нажатого пресета (вкладка EQ). */
    private var pressedPreset = -1

    /** Иконка приложения для плавающей «пузырька». */
    private val bubbleIcon: Bitmap? = loadAppIcon(context)

    private val updater = object : Runnable {
        override fun run() {
            positionMs = player.positionMs()
            durationMs = player.durationMs()
            isPlaying = player.isPlaying()
            level = player.level()
            progress = if (durationMs > 0) {
                (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)
            } else {
                0f
            }
            invalidate()
            // Обновляем чаще, чтобы индикатор уровня был живым.
            postDelayed(this, if (isPlaying) 100 else 500)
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
        // Заголовок не должен заезжать под кнопки справа (свернуть/настройки/закрыть).
        val titleMaxW = w - titleX - dp(104f)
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

        // Кнопка «настройки» — открыть экран выбора приложений и музыки.
        settingsRect = RectF(w - pad - dp(84f), dp(8f), w - pad - dp(58f), dp(36f))
        drawSettingsIcon(canvas, settingsRect.centerX(), settingsRect.centerY())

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

        // --- Вкладки ---
        val tabY = dp(48f)
        val tabH = dp(26f)
        val tabGap = dp(6f)
        val tabW = (w - pad * 2 - tabGap * 2) / 3f
        tabPlayerRect = RectF(pad, tabY, pad + tabW, tabY + tabH)
        tabEqRect = RectF(pad + tabW + tabGap, tabY, pad + tabW * 2 + tabGap, tabY + tabH)
        tabFxRect = RectF(
            pad + tabW * 2 + tabGap * 2, tabY, w - pad, tabY + tabH
        )
        drawTab(canvas, tabPlayerRect, "Плеер", tab == TAB_PLAYER)
        drawTab(canvas, tabEqRect, "Эквалайзер", tab == TAB_EQ)
        drawTab(canvas, tabFxRect, "Эффекты", tab == TAB_FX)

        when (tab) {
            TAB_EQ -> drawEqTab(canvas, w, pad)
            TAB_FX -> drawFxTab(canvas, w, pad)
            else -> drawPlayerTab(canvas, w, pad)
        }
    }

    // --- Вкладка «Эффекты» ---

    private fun drawFxTab(canvas: Canvas, w: Float, pad: Float) {
        textSmallPaint.textSize = dp(11f)
        textSmallPaint.color = TEXT_DIM
        canvas.drawText("Эффекты", pad, dp(86f), textSmallPaint)

        // --- Реверберация: переключатель ---
        val revH = dp(28f)
        val revTop = dp(94f)
        reverbToggleRect = RectF(pad, revTop, w - pad, revTop + revH)
        drawToggle(canvas, reverbToggleRect, "Эффект зала", reverbEnabled)

        // --- Ползунки реверберации ---
        val sliders = listOf(
            Triple("Комната", reverbRoomSize, dp(140f)),
            Triple("Темнота", reverbDamping, dp(184f)),
            Triple("Микс", reverbWet, dp(228f))
        )

        reverbSliderRects.clear()
        for ((label, value, labelY) in sliders) {
            canvas.drawText(label, pad, labelY, textSmallPaint)
            val vText = "$value%"
            textPaint.textSize = dp(13f)
            textPaint.color = if (value != 0) ACCENT else TEXT_DIM
            canvas.drawText(vText, w - pad - textPaint.measureText(vText), labelY, textPaint)

            val sliderY = labelY + dp(16f)
            val rect = RectF(pad, sliderY - dp(9f), w - pad, sliderY + dp(9f))
            reverbSliderRects[label] = rect
            drawSlider(canvas, rect, sliderY, value / 100f)
        }

        // --- Нормализация громкости ---
        val normTop = dp(272f)
        normalizeToggleRect = RectF(pad, normTop, w - pad, normTop + revH)
        drawToggle(canvas, normalizeToggleRect, "Ровная громкость", normalizeEnabled)

        // --- Подсказка ---
        textSmallPaint.textSize = dp(10f)
        textSmallPaint.color = TEXT_DIM
        canvas.drawText(
            "Реверберация добавляет объём — как звук в комнате",
            pad, dp(320f), textSmallPaint
        )
    }

    // --- Вкладка «Плеер» ---

    private fun drawPlayerTab(canvas: Canvas, w: Float, pad: Float) {
        // --- Полоса прогресса (с перемоткой тапом) ---
        val progressTop = dp(86f)
        val progressH = dp(5f)
        progressRect = RectF(pad, progressTop, w - pad, progressTop + progressH)
        trackPaint.color = ACCENT_DIM
        canvas.drawRoundRect(progressRect, progressH / 2f, progressH / 2f, trackPaint)
        fillPaint.color = ACCENT
        canvas.drawRoundRect(
            RectF(
                progressRect.left, progressTop,
                progressRect.left + progressRect.width() * progress, progressTop + progressH
            ),
            progressH / 2f, progressH / 2f, fillPaint
        )
        // Ползунок прогресса
        val thumbX = progressRect.left + progressRect.width() * progress
        canvas.drawCircle(thumbX, progressTop + progressH / 2f, dp(7f), fillPaint)

        // Времена
        textSmallPaint.textSize = dp(10f)
        canvas.drawText(formatTime(positionMs), pad, dp(104f), textSmallPaint)
        val durText = formatTime(durationMs)
        canvas.drawText(
            durText,
            w - pad - textSmallPaint.measureText(durText),
            dp(104f),
            textSmallPaint
        )

        // --- Индикатор уровня сигнала ---
        drawLevelMeter(canvas, pad, w - pad, dp(112f))

        // --- Кнопки управления ---
        val cy = dp(140f)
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
        val volLabelY = dp(174f)
        textSmallPaint.textSize = dp(11f)
        textSmallPaint.color = TEXT_DIM
        canvas.drawText("Громкость", pad, volLabelY, textSmallPaint)

        val volText = "$volumePercent%"
        textPaint.textSize = dp(13f)
        textPaint.color = if (volumePercent > 100) ACCENT else TEXT
        canvas.drawText(volText, w - pad - textPaint.measureText(volText), volLabelY, textPaint)

        val volSliderY = dp(190f)
        sliderRect = RectF(pad, volSliderY - dp(9f), w - pad, volSliderY + dp(9f))
        drawSlider(canvas, sliderRect, volSliderY, percentToRatio(volumePercent))

        // --- Басбуст (0..100 -> 0..18 дБ) ---
        val bassLabelY = dp(212f)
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

        val bassSliderY = dp(228f)
        bassSliderRect = RectF(pad, bassSliderY - dp(9f), w - pad, bassSliderY + dp(9f))
        drawSlider(canvas, bassSliderRect, bassSliderY, bassStrength / 100f)

        // --- Тумблеры (2×2) ---
        // Четыре переключателя: Саунд, Мик, Повтор, Микс.
        // Раскладываем в две строки по два — в одну строку не влезает,
        // а места под пресеты громкости нужно.
        val toggleH = dp(28f)
        val toggleGap = dp(6f)
        val cell = (w - pad * 2 - toggleGap) / 2f

        val row1Cy = dp(248f)
        soundRect = RectF(pad, row1Cy - toggleH / 2f, pad + cell, row1Cy + toggleH / 2f)
        monitorRect = RectF(
            pad + cell + toggleGap, row1Cy - toggleH / 2f,
            w - pad, row1Cy + toggleH / 2f
        )

        val row2Cy = dp(280f)
        repeatRect = RectF(pad, row2Cy - toggleH / 2f, pad + cell, row2Cy + toggleH / 2f)
        shuffleRect = RectF(
            pad + cell + toggleGap, row2Cy - toggleH / 2f,
            w - pad, row2Cy + toggleH / 2f
        )

        drawToggle(canvas, soundRect, "Саунд", soundpadMode)
        drawToggle(canvas, monitorRect, "Мик", monitorEnabled)
        drawToggle(canvas, repeatRect, "Повтор", repeatEnabled)
        drawToggle(canvas, shuffleRect, "Микс", shuffleEnabled)

        // --- Быстрые пресеты громкости ---
        // Чаще всего нужно одно из четырёх значений — не тянуть ползунок.
        val presetH = dp(24f)
        val presetGap = dp(5f)
        val presetW = (w - pad * 2 - presetGap * 3) / 4f
        val presetTop = dp(302f)

        VOL_PRESETS.forEachIndexed { index, value ->
            val x = pad + index * (presetW + presetGap)
            val rect = RectF(x, presetTop, x + presetW, presetTop + presetH)
            volPresetRects[index] = rect
            drawChip(canvas, rect, "$value%", volumePercent == value)
        }
    }

    // --- Вкладка «Эквалайзер» ---

    private fun drawEqTab(canvas: Canvas, w: Float, pad: Float) {
        // --- Пресеты (2 ряда по 3) ---
        textSmallPaint.textSize = dp(11f)
        textSmallPaint.color = TEXT_DIM
        canvas.drawText("Пресеты", pad, dp(86f), textSmallPaint)

        val chipH = dp(26f)
        val chipGap = dp(5f)
        val chipW = (w - pad * 2 - chipGap * 2) / 3f
        val presetTop = dp(94f)

        // Прямоугольники пресетов — сохраняем для hit-test.
        val presetRects = arrayOf(
            RectF(), RectF(), RectF(), RectF(), RectF(), RectF()
        )

        AudioPlayer.EQ_PRESETS.forEachIndexed { index, preset ->
            val row = index / 3
            val col = index % 3
            val cx = pad + col * (chipW + chipGap)
            val cy = presetTop + row * (chipH + chipGap)
            val rect = RectF(cx, cy, cx + chipW, cy + chipH)
            presetRects[index] = rect
            val active = preset.low == eqLow && preset.mid == eqMid && preset.high == eqHigh
            drawChip(canvas, rect, preset.name, active)
        }
        presetHitRects = presetRects

        // --- Ползунки EQ ---
        val lowLabelY = dp(168f)
        textSmallPaint.textSize = dp(11f)
        textSmallPaint.color = TEXT_DIM
        canvas.drawText("Низ", pad, lowLabelY, textSmallPaint)

        val lowText = formatDb(eqLow)
        textPaint.textSize = dp(13f)
        textPaint.color = if (eqLow != 0) ACCENT else TEXT_DIM
        canvas.drawText(lowText, w - pad - textPaint.measureText(lowText), lowLabelY, textPaint)

        val lowSliderY = dp(184f)
        eqLowSliderRect = RectF(pad, lowSliderY - dp(9f), w - pad, lowSliderY + dp(9f))
        drawCenteredSlider(canvas, eqLowSliderRect, lowSliderY, eqLow / MAX_EQ.toFloat())

        val midLabelY = dp(208f)
        canvas.drawText("Середина", pad, midLabelY, textSmallPaint)
        val midText = formatDb(eqMid)
        textPaint.color = if (eqMid != 0) ACCENT else TEXT_DIM
        canvas.drawText(midText, w - pad - textPaint.measureText(midText), midLabelY, textPaint)

        val midSliderY = dp(224f)
        eqMidSliderRect = RectF(pad, midSliderY - dp(9f), w - pad, midSliderY + dp(9f))
        drawCenteredSlider(canvas, eqMidSliderRect, midSliderY, eqMid / MAX_EQ.toFloat())

        val highLabelY = dp(248f)
        canvas.drawText("Верх", pad, highLabelY, textSmallPaint)
        val highText = formatDb(eqHigh)
        textPaint.color = if (eqHigh != 0) ACCENT else TEXT_DIM
        canvas.drawText(highText, w - pad - textPaint.measureText(highText), highLabelY, textPaint)

        val highSliderY = dp(264f)
        eqHighSliderRect = RectF(pad, highSliderY - dp(9f), w - pad, highSliderY + dp(9f))
        drawCenteredSlider(canvas, eqHighSliderRect, highSliderY, eqHigh / MAX_EQ.toFloat())

        // --- Размах стерео ---
        val stLabelY = dp(288f)
        canvas.drawText("Стерео", pad, stLabelY, textSmallPaint)
        val stText = "$stereoWidth%"
        textPaint.color = if (stereoWidth != 100) ACCENT else TEXT_DIM
        canvas.drawText(stText, w - pad - textPaint.measureText(stText), stLabelY, textPaint)

        val stSliderY = dp(304f)
        stereoRect = RectF(pad, stSliderY - dp(9f), w - pad, stSliderY + dp(9f))
        drawSlider(canvas, stereoRect, stSliderY, stereoWidth / 200f)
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

    private fun drawTab(canvas: Canvas, rect: RectF, label: String, active: Boolean) {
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

    /** Чип с названием пресета. */
    private fun drawChip(canvas: Canvas, rect: RectF, label: String, active: Boolean) {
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
        textPaint.textSize = dp(11f)
        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        val tw = textPaint.measureText(label)
        canvas.drawText(
            label,
            rect.centerX() - tw / 2f,
            rect.centerY() - (textPaint.ascent() + textPaint.descent()) / 2f,
            textPaint
        )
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

    /** Иконка «шестерёнка» — открыть настройки. */
    private fun drawSettingsIcon(canvas: Canvas, cx: Float, cy: Float) {
        iconPaint.color = TEXT_DIM
        iconPaint.strokeWidth = dp(1.8f)
        // Внешнее кольцо.
        canvas.drawCircle(cx, cy, dp(6f), iconPaint)
        // Внутренний кружок.
        iconPaint.style = Paint.Style.STROKE
        canvas.drawCircle(cx, cy, dp(2f), iconPaint)
        // «Зубцы» — восемь коротких линий по кругу.
        for (i in 0 until 8) {
            val a = i * Math.PI / 4.0
            val cos = kotlin.math.cos(a).toFloat()
            val sin = kotlin.math.sin(a).toFloat()
            canvas.drawLine(
                cx + cos * dp(7f), cy + sin * dp(7f),
                cx + cos * dp(9f), cy + sin * dp(9f),
                iconPaint
            )
        }
        iconPaint.style = Paint.Style.FILL
    }

    /**
     * Рисует «VU-метр» — 5 полосок, заполняющихся по уровню сигнала.
     *
     * Полоски затухают постепенно: пик держится чуть дольше, остальные
     * быстро гаснут — так видно динамику, а не просто «есть звук / нет».
     */
    private fun drawLevelMeter(canvas: Canvas, left: Float, right: Float, y: Float) {
        val bars = 5
        val gap = dp(3f)
        val barW = (right - left - gap * (bars - 1)) / bars
        val barH = dp(3f)
        val levelRatio = (level / 100f).coerceIn(0f, 1f)

        for (i in 0 until bars) {
            // Порог включения полоски: чем правее, тем выше порог.
            val threshold = (i + 1).toFloat() / bars
            val on = levelRatio >= threshold * 0.9f

            fillPaint.color = when {
                !on -> ACCENT_DIM
                i >= bars - 2 -> GREEN
                else -> ACCENT
            }

            val x = left + i * (barW + gap)
            canvas.drawRoundRect(x, y - barH / 2f, x + barW, y + barH / 2f, barH / 2f, barH / 2f, fillPaint)
        }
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

    /**
     * Слайдер с центром в 0 (для EQ): заливка от центра в обе стороны.
     */
    private fun drawCenteredSlider(canvas: Canvas, rect: RectF, y: Float, ratio: Float) {
        val r = ratio.coerceIn(-1f, 1f)
        val cx = rect.centerX()
        trackPaint.color = ACCENT_DIM
        canvas.drawRoundRect(
            rect.left, y - dp(2f),
            rect.right, y + dp(2f),
            dp(2f), dp(2f), trackPaint
        )

        val half = rect.width() / 2f
        fillPaint.color = ACCENT
        if (r >= 0f) {
            canvas.drawRoundRect(
                cx, y - dp(2f),
                cx + half * r, y + dp(2f),
                dp(2f), dp(2f), fillPaint
            )
        } else {
            canvas.drawRoundRect(
                cx + half * r, y - dp(2f),
                cx, y + dp(2f),
                dp(2f), dp(2f), fillPaint
            )
        }
        canvas.drawCircle(cx + half * r, y, dp(7f), fillPaint)

        // Нулевая отметка
        strokePaint.color = TEXT_DIM
        strokePaint.strokeWidth = dp(1f)
        canvas.drawLine(cx, y - dp(6f), cx, y + dp(6f), strokePaint)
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
                when (pressedZone) {
                    ZONE_VOL_SLIDER, ZONE_BASS_SLIDER,
                    ZONE_EQ_LOW_SLIDER, ZONE_EQ_MID_SLIDER,
                    ZONE_EQ_HIGH_SLIDER, ZONE_STEREO,
                    ZONE_REVERB_ROOM, ZONE_REVERB_DAMPING,
                    ZONE_REVERB_WET -> applySlider(pressedZone, event.x)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                when (pressedZone) {
                    ZONE_VOL_SLIDER, ZONE_BASS_SLIDER,
                    ZONE_EQ_LOW_SLIDER, ZONE_EQ_MID_SLIDER,
                    ZONE_EQ_HIGH_SLIDER, ZONE_STEREO,
                    ZONE_REVERB_ROOM, ZONE_REVERB_DAMPING,
                    ZONE_REVERB_WET -> {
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
                    handleTap(zone, event.x)
                }
                pressedPreset = -1
                pressedVolPreset = -1
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                pressedZone = ZONE_NONE
                pressedVolPreset = -1
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /** Определяет зону нажатия по координатам. */
    private fun zoneAt(x: Float, y: Float): Int {
        if (collapsed) return ZONE_BUBBLE
        if (closeRect.contains(x, y)) return ZONE_CLOSE
        if (collapseRect.contains(x, y)) return ZONE_COLLAPSE
        if (settingsRect.contains(x, y)) return ZONE_SETTINGS
        if (tabPlayerRect.contains(x, y)) return ZONE_TAB_PLAYER
        if (tabEqRect.contains(x, y)) return ZONE_TAB_EQ
        if (tabFxRect.contains(x, y)) return ZONE_TAB_FX
        if (tab == TAB_EQ) {
            if (eqLowSliderRect.contains(x, y)) return ZONE_EQ_LOW_SLIDER
            if (eqMidSliderRect.contains(x, y)) return ZONE_EQ_MID_SLIDER
            if (eqHighSliderRect.contains(x, y)) return ZONE_EQ_HIGH_SLIDER
            if (stereoRect.contains(x, y)) return ZONE_STEREO
            presetHitRects.forEachIndexed { index, rect ->
                if (rect.contains(x, y)) {
                    pressedPreset = index
                    return ZONE_EQ_PRESET
                }
            }
            return ZONE_NONE
        }
        if (tab == TAB_FX) {
            if (reverbToggleRect.contains(x, y)) return ZONE_REVERB_TOGGLE
            if (normalizeToggleRect.contains(x, y)) return ZONE_NORMALIZE
            if (reverbSliderRects["Комната"]?.contains(x, y) == true) return ZONE_REVERB_ROOM
            if (reverbSliderRects["Темнота"]?.contains(x, y) == true) return ZONE_REVERB_DAMPING
            if (reverbSliderRects["Микс"]?.contains(x, y) == true) return ZONE_REVERB_WET
            return ZONE_NONE
        }
        if (prevRect.contains(x, y)) return ZONE_PREV
        if (playRect.contains(x, y)) return ZONE_PLAY
        if (nextRect.contains(x, y)) return ZONE_NEXT
        if (soundRect.contains(x, y)) return ZONE_SOUND
        if (monitorRect.contains(x, y)) return ZONE_MONITOR
        if (repeatRect.contains(x, y)) return ZONE_LOOP
        if (shuffleRect.contains(x, y)) return ZONE_SHUFFLE
        volPresetRects.forEachIndexed { index, rect ->
            if (rect.contains(x, y)) {
                pressedVolPreset = index
                return ZONE_VOL_PRESET
            }
        }
        if (sliderRect.contains(x, y)) return ZONE_VOL_SLIDER
        if (bassSliderRect.contains(x, y)) return ZONE_BASS_SLIDER
        if (progressRect.contains(x, y)) return ZONE_PROGRESS
        if (headerRect.contains(x, y)) return ZONE_HEADER
        return ZONE_NONE
    }

    /** Действие по тапу. */
    private fun handleTap(zone: Int, x: Float) {
        when (zone) {
            ZONE_BUBBLE -> onToggleExpand()
            ZONE_COLLAPSE -> onToggleExpand()
            ZONE_CLOSE -> onClose()
            ZONE_SETTINGS -> onOpenSettings()
            ZONE_TAB_PLAYER -> {
                tab = TAB_PLAYER
                invalidate()
            }
            ZONE_TAB_EQ -> {
                tab = TAB_EQ
                invalidate()
            }
            ZONE_TAB_FX -> {
                tab = TAB_FX
                invalidate()
            }
            ZONE_REVERB_TOGGLE -> {
                reverbEnabled = !reverbEnabled
                pushReverb()
                invalidate()
            }
            ZONE_NORMALIZE -> {
                normalizeEnabled = !normalizeEnabled
                player.setNormalize(normalizeEnabled)
                invalidate()
            }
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
            ZONE_SHUFFLE -> {
                shuffleEnabled = !shuffleEnabled
                player.setShuffle(shuffleEnabled)
                invalidate()
            }
            ZONE_PROGRESS -> {
                // Перемотка тапом по полосе прогресса.
                val r = progressRect
                if (r.width() > 0 && durationMs > 0) {
                    val ratio = ((x - r.left) / r.width()).coerceIn(0f, 1f)
                    player.seekTo(ratio * durationMs / 1000f)
                }
            }
            ZONE_EQ_PRESET -> {
                val preset = AudioPlayer.EQ_PRESETS.getOrNull(pressedPreset) ?: return
                player.applyEqPreset(pressedPreset)
                eqLow = preset.low
                eqMid = preset.mid
                eqHigh = preset.high
                invalidate()
            }
            ZONE_VOL_PRESET -> {
                val value = VOL_PRESETS.getOrNull(pressedVolPreset) ?: return
                if (value != volumePercent) {
                    volumePercent = value
                    player.setVolumePercent(value)
                    invalidate()
                }
            }
            ZONE_STEREO -> {
                invalidate()
            }
        }
    }

    /** Применяет значение слайдера. */
    private fun applySlider(zone: Int, x: Float) {
        when (zone) {
            ZONE_VOL_SLIDER -> {
                val ratio = ((x - sliderRect.left) / sliderRect.width()).coerceIn(0f, 1f)
                val pct = ratioToPercent(ratio)
                if (pct != volumePercent) {
                    volumePercent = pct
                    player.setVolumePercent(pct)
                    invalidate()
                }
            }
            ZONE_BASS_SLIDER -> {
                val ratio = ((x - bassSliderRect.left) / bassSliderRect.width()).coerceIn(0f, 1f)
                val strength = (ratio * MAX_BASS_STRENGTH).roundToInt().coerceIn(0, MAX_BASS_STRENGTH)
                if (strength != bassStrength) {
                    bassStrength = strength
                    player.setBassBoost(strength > 0, strength)
                    invalidate()
                }
            }
            ZONE_EQ_LOW_SLIDER -> {
                val v = centeredRatioToEq(x, eqLowSliderRect)
                if (v != eqLow) {
                    eqLow = v
                    pushEq()
                }
            }
            ZONE_EQ_MID_SLIDER -> {
                val v = centeredRatioToEq(x, eqMidSliderRect)
                if (v != eqMid) {
                    eqMid = v
                    pushEq()
                }
            }
            ZONE_EQ_HIGH_SLIDER -> {
                val v = centeredRatioToEq(x, eqHighSliderRect)
                if (v != eqHigh) {
                    eqHigh = v
                    pushEq()
                }
            }
            ZONE_STEREO -> {
                val ratio = ((x - stereoRect.left) / stereoRect.width()).coerceIn(0f, 1f)
                val v = (ratio * 200f).roundToInt().coerceIn(0, 200)
                if (v != stereoWidth) {
                    stereoWidth = v
                    player.setStereoWidth(v)
                    invalidate()
                }
            }
            ZONE_REVERB_ROOM -> {
                val rect = reverbSliderRects["Комната"] ?: return
                val ratio = ((x - rect.left) / rect.width()).coerceIn(0f, 1f)
                val v = (ratio * 100f).roundToInt().coerceIn(0, 100)
                if (v != reverbRoomSize) {
                    reverbRoomSize = v
                    pushReverb()
                }
            }
            ZONE_REVERB_DAMPING -> {
                val rect = reverbSliderRects["Темнота"] ?: return
                val ratio = ((x - rect.left) / rect.width()).coerceIn(0f, 1f)
                val v = (ratio * 100f).roundToInt().coerceIn(0, 100)
                if (v != reverbDamping) {
                    reverbDamping = v
                    pushReverb()
                }
            }
            ZONE_REVERB_WET -> {
                val rect = reverbSliderRects["Микс"] ?: return
                val ratio = ((x - rect.left) / rect.width()).coerceIn(0f, 1f)
                val v = (ratio * 100f).roundToInt().coerceIn(0, 100)
                if (v != reverbWet) {
                    reverbWet = v
                    pushReverb()
                }
            }
        }
    }

    /** Отправляет настройки реверберации в ядро одним вызовом. */
    private fun pushReverb() {
        player.setReverb(reverbEnabled, reverbRoomSize, reverbDamping, reverbWet)
        invalidate()
    }

    /** Отправляет текущие значения EQ в Rust-ядро. */
    private fun pushEq() {
        player.setEq(eqLow, eqMid, eqHigh)
        invalidate()
    }

    /**
     * Позиция слайдера с центром в нуле -> значение EQ (в десятых долях дБ).
     *
     * Центр слайдера = 0 дБ, край = ±12 дБ.
     */
    private fun centeredRatioToEq(x: Float, rect: RectF): Int {
        if (rect.width() <= 0f) return 0
        val ratio = ((x - rect.centerX()) / (rect.width() / 2f)).coerceIn(-1f, 1f)
        return (ratio * MAX_EQ).roundToInt().coerceIn(-MAX_EQ, MAX_EQ)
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

    /** Форматирует значение EQ: «+3.5 дБ» / «-2.0 дБ». */
    private fun formatDb(tenths: Int): String {
        val db = tenths / 10f
        return if (tenths > 0) {
            String.format("+%.1f дБ", db)
        } else {
            String.format("%.1f дБ", db)
        }
    }

    /** Обновляет внешнее состояние (например, после смены трека). */
    fun syncState() {
        bassStrength = player.bassStrength
        volumePercent = player.volumePercent()
        soundpadMode = player.mode == AudioPlayer.MODE_SOUND
        repeatEnabled = player.isRepeatEnabled()
        shuffleEnabled = player.isShuffleEnabled()
        reverbEnabled = player.reverbEnabled
        reverbRoomSize = player.reverbRoomSize
        reverbDamping = player.reverbDamping
        reverbWet = player.reverbWet
        normalizeEnabled = player.normalizeEnabled
        eqLow = player.eqLow
        eqMid = player.eqMid
        eqHigh = player.eqHigh
        stereoWidth = player.stereoWidth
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
