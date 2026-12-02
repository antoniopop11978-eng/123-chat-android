package ru.kaptur.dash

import android.content.Context
import android.graphics.*
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Приборка в стиле современных BMW: угловатые шкалы по краям,
 * спидометр слева, тахометр справа (зеркально), инфо в центре.
 */
class DashView(context: Context) : View(context) {

    enum class Mode { COMFORT, SPORT }
    var mode = Mode.COMFORT
        set(v) { field = v; invalidate() }

    /** Объём бака Kaptur, л. Литры = % датчика × объём (примерно, ±2–3 л). */
    private val TANK_LITERS = 52f

    private val maxSpeed = 240f
    private val maxRpm = 7000f
    private val redRpm = 6000f

    // Плавные (отображаемые) значения
    private var shownSpeed = 0f
    private var shownRpm = 0f

    private val leftPath = Path()
    private val rightPath = Path()
    private val leftMeasure = PathMeasure()
    private val rightMeasure = PathMeasure()
    private val seg = Path()
    private val pos = FloatArray(2)
    private val tan = FloatArray(2)

    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.argb(255, 38, 44, 54); strokeJoin = Paint.Join.ROUND
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
    }
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
    }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeCap = Paint.Cap.ROUND }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 235, 240, 245); textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
    }
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(255, 150, 160, 170); textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(160, 200, 210, 220) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    private val clock = SimpleDateFormat("HH:mm", Locale.getDefault())

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null) // нужно для свечения (BlurMaskFilter)
        setBackgroundColor(Color.BLACK)
    }

    private val accent get() = if (mode == Mode.SPORT) Color.rgb(255, 40, 20) else Color.rgb(0, 150, 255)
    private val accent2 get() = if (mode == Mode.SPORT) Color.rgb(255, 170, 30) else Color.rgb(120, 220, 255)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        // Угловатая «шестигранная» шкала, как у BMW. Координаты в долях экрана.
        val pts = arrayOf(
            0.40f to 0.90f, 0.07f to 0.76f, 0.03f to 0.47f, 0.09f to 0.14f, 0.34f to 0.05f
        )
        leftPath.reset(); rightPath.reset()
        pts.forEachIndexed { i, (x, y) ->
            val lx = x * w; val rx = (1 - x) * w; val py = y * h
            if (i == 0) { leftPath.moveTo(lx, py); rightPath.moveTo(rx, py) }
            else { leftPath.lineTo(lx, py); rightPath.lineTo(rx, py) }
        }
        leftMeasure.setPath(leftPath, false)
        rightMeasure.setPath(rightPath, false)

        val s = h / 100f
        track.strokeWidth = 2.2f * s
        glow.strokeWidth = 7f * s
        glow.maskFilter = BlurMaskFilter(3.5f * s, BlurMaskFilter.Blur.NORMAL)
        bar.strokeWidth = 3.6f * s
        tick.strokeWidth = 0.6f * s
        label.textSize = 5.4f * s
        line.strokeWidth = 0.25f * s
    }

    override fun onDraw(c: Canvas) {
        // Плавное подтягивание к реальным значениям
        shownSpeed += (CarData.speed - shownSpeed) * 0.2f
        shownRpm += (CarData.rpm - shownRpm) * 0.25f

        val w = width.toFloat(); val h = height.toFloat(); val s = h / 100f

        drawGauge(c, leftMeasure, leftPath, shownSpeed / maxSpeed, inwardSign = 1f,
            labels = (0..6).map { it * 40 }.map { it.toString() }, red = null)
        drawGauge(c, rightMeasure, rightPath, shownRpm / maxRpm, inwardSign = -1f,
            labels = (0..7).map { it.toString() }, red = redRpm / maxRpm)

        // Скорость
        big.textSize = 22f * s
        c.drawText(shownSpeed.roundToInt().toString(), w * 0.27f, h * 0.55f, big)
        small.textSize = 4.5f * s
        c.drawText("km/h", w * 0.27f, h * 0.64f, small)
        c.drawLine(w * 0.17f, h * 0.67f, w * 0.37f, h * 0.67f, line)

        // Обороты + режим
        big.textSize = 9f * s
        c.drawText(String.format(Locale.US, "%.1f", shownRpm / 1000f), w * 0.73f, h * 0.55f, big)
        c.drawText("1/min ×1000", w * 0.73f, h * 0.62f, small)
        small.color = accent2
        small.textSize = 4.5f * s
        c.drawText(if (mode == Mode.SPORT) "SPORT" else "COMFORT", w * 0.66f, h * 0.30f, small)
        // Реальные (не сглаженные) значения — чтобы передача не «плыла» вместе с анимацией
        val gear = VirtualGear.label(CarData.speed, CarData.rpm)
        big.textSize = 14f * s
        big.color = if (gear == "R") Color.rgb(255, 60, 60) else accent2
        c.drawText(gear, w * 0.80f, h * 0.34f, big)
        big.color = Color.WHITE
        small.color = Color.argb(255, 150, 160, 170)
        c.drawLine(w * 0.63f, h * 0.67f, w * 0.83f, h * 0.67f, line)

        // Центр: часы, топливо, температура, напряжение
        small.textSize = 5.5f * s
        small.color = Color.WHITE
        c.drawText(clock.format(Date()), w * 0.5f, h * 0.20f, small)
        small.color = Color.argb(255, 150, 160, 170)

        val cw = w * 0.16f
        val cx0 = w * 0.5f - cw / 2
        drawMiniBar(c, cx0, h * 0.40f, cw, "ТОПЛИВО",
            CarData.fuel?.let { "${(it / 100f * TANK_LITERS).roundToInt()} л" } ?: "—", (CarData.fuel ?: 0f) / 100f, accent2, s)
        val temp = CarData.coolant
        val tempFrac = ((temp ?: 40f) - 40f) / 90f // 40..130 °C
        drawMiniBar(c, cx0, h * 0.56f, cw, "ТЕМП. ОЖ",
            temp?.let { "${it.roundToInt()} °C" } ?: "—", tempFrac,
            if ((temp ?: 0f) > 105f) Color.rgb(255, 60, 60) else Color.rgb(245, 165, 36), s)

        small.textSize = 4.2f * s
        c.drawText(CarData.voltage?.let { String.format(Locale.US, "%.1f V", it) } ?: "",
            w * 0.5f, h * 0.76f, small)
        c.drawText(if (CarData.status == "OK") "" else CarData.status, w * 0.5f, h * 0.86f, small)

        postInvalidateOnAnimation()
    }

    private fun drawGauge(
        c: Canvas, m: PathMeasure, path: Path, frac: Float, inwardSign: Float,
        labels: List<String>, red: Float?
    ) {
        val len = m.length
        val f = frac.coerceIn(0f, 1f)
        val s = height / 100f

        c.drawPath(path, track)

        // Красная зона
        if (red != null) {
            seg.reset(); m.getSegment(len * red, len, seg, true)
            bar.color = Color.rgb(220, 40, 40); c.drawPath(seg, bar)
        }

        // Заполнение со свечением
        if (f > 0.002f) {
            seg.reset(); m.getSegment(0f, len * f, seg, true)
            glow.color = accent; glow.alpha = 255; c.drawPath(seg, glow)
            bar.color = accent2; c.drawPath(seg, bar)
        }

        // Риски и подписи
        val major = labels.size - 1
        val minorPer = 4
        for (i in 0..major * minorPer) {
            m.getPosTan(len * i / (major * minorPer), pos, tan)
            val nx = -tan[1] * inwardSign; val ny = tan[0] * inwardSign
            val isMajor = i % minorPer == 0
            val l = (if (isMajor) 3.2f else 1.6f) * s
            tick.alpha = if (isMajor) 255 else 150
            c.drawLine(pos[0], pos[1], pos[0] + nx * l, pos[1] + ny * l, tick)
            if (isMajor) {
                val t = labels[i / minorPer]
                c.drawText(t, pos[0] + nx * 8f * s, pos[1] + ny * 8f * s + label.textSize / 3, label)
            }
        }

        // Стрелка-маркер на конце
        m.getPosTan(len * f, pos, tan)
        val nx = -tan[1] * inwardSign; val ny = tan[0] * inwardSign
        glow.color = accent; glow.alpha = 255
        c.drawLine(pos[0] - nx * 1.5f * s, pos[1] - ny * 1.5f * s, pos[0] + nx * 9f * s, pos[1] + ny * 9f * s, glow)
        tick.alpha = 255
        tick.strokeWidth = 1.2f * s
        c.drawLine(pos[0] - nx * 1.5f * s, pos[1] - ny * 1.5f * s, pos[0] + nx * 9f * s, pos[1] + ny * 9f * s, tick)
        tick.strokeWidth = 0.6f * s
    }

    private fun drawMiniBar(
        c: Canvas, x: Float, y: Float, w: Float, title: String, value: String,
        frac: Float, color: Int, s: Float
    ) {
        small.textSize = 3.6f * s
        small.textAlign = Paint.Align.LEFT
        c.drawText(title, x, y, small)
        small.textAlign = Paint.Align.RIGHT
        small.color = Color.WHITE
        c.drawText(value, x + w, y, small)
        small.color = Color.argb(255, 150, 160, 170)
        small.textAlign = Paint.Align.CENTER

        val top = y + 2f * s; val bh = 2.4f * s
        fill.color = Color.argb(255, 40, 46, 54)
        c.drawRoundRect(x, top, x + w, top + bh, bh / 2, bh / 2, fill)
        fill.color = color
        c.drawRoundRect(x, top, x + w * frac.coerceIn(0f, 1f), top + bh, bh / 2, bh / 2, fill)
    }
}
