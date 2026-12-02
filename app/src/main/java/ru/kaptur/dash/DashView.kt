package ru.kaptur.dash

import android.content.Context
import android.graphics.*
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Приборка: два полукруга (спидометр слева, тахометр справа), цветные зоны
 * белый → синий → жёлтый → красный, в центре топливо, ОЖ и экономайзер.
 */
class DashView(context: Context) : View(context) {

    enum class Mode { COMFORT, SPORT }
    var mode = Mode.COMFORT
        set(v) { field = v; invalidate() }

    /** Объём бака Kaptur, л. Литры = % датчика × объём (примерно, ±2–3 л). */
    private val TANK_LITERS = 52f

    private val maxSpeed = 200f
    private val maxRpm = 7000f

    // ---- Цвета ----
    private val WHITE = Color.rgb(255, 255, 255)
    private val BLUE = Color.rgb(0, 150, 255)
    private val YELLOW = Color.rgb(255, 210, 0)
    private val RED = Color.rgb(255, 40, 30)
    private val GREEN = Color.rgb(40, 220, 90)
    private val ORANGE = Color.rgb(255, 140, 20)
    private val GREY = Color.rgb(150, 160, 170)

    /** Зоны: пары (значение, цвет). Между точками — плавный переход. */
    private val speedZones = listOf(0f to WHITE, 20f to WHITE, 35f to BLUE, 60f to BLUE,
        75f to YELLOW, 95f to YELLOW, 105f to RED, 200f to RED)
    private val rpmZones = listOf(0f to WHITE, 1500f to WHITE, 2200f to BLUE, 3500f to BLUE,
        4200f to YELLOW, 5200f to YELLOW, 5600f to RED, 7000f to RED)
    // топливо в % (0 — пусто)
    private val fuelZones = listOf(0f to RED, 12f to RED, 20f to YELLOW, 35f to YELLOW,
        50f to GREEN, 70f to GREEN, 85f to BLUE, 100f to BLUE)
    // температура ОЖ, °C (шкала 40..130)
    private val tempZones = listOf(40f to BLUE, 60f to BLUE, 75f to GREEN, 98f to GREEN,
        103f to YELLOW, 106f to YELLOW, 110f to RED, 130f to RED)

    private fun zoneColor(v: Float, zones: List<Pair<Float, Int>>): Int {
        for (i in 0 until zones.size - 1) {
            val (v0, c0) = zones[i]; val (v1, c1) = zones[i + 1]
            if (v <= v1) {
                val t = if (v1 == v0) 1f else ((v - v0) / (v1 - v0)).coerceIn(0f, 1f)
                return lerpColor(c0, c1, t)
            }
        }
        return zones.last().second
    }

    private fun lerpColor(a: Int, b: Int, t: Float) = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt()
    )

    private fun dim(c: Int, k: Float = 0.22f) =
        Color.rgb((Color.red(c) * k).toInt(), (Color.green(c) * k).toInt(), (Color.blue(c) * k).toInt())

    // Плавные (отображаемые) значения
    private var shownSpeed = 0f
    private var shownRpm = 0f
    private var shownEco = 0f

    private val leftPath = Path()
    private val rightPath = Path()
    private val leftMeasure = PathMeasure()
    private val rightMeasure = PathMeasure()
    private val seg = Path()
    private val pos = FloatArray(2)
    private val tan = FloatArray(2)

    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.BUTT
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(240, 240, 240); textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = GREY; textAlign = Paint.Align.CENTER; typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barGlow = Paint(Paint.ANTI_ALIAS_FLAG)

    private val clock = SimpleDateFormat("HH:mm", Locale.getDefault())

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null) // нужно для свечения (BlurMaskFilter)
        setBackgroundColor(Color.BLACK)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        // Полукруги: открыты к центру экрана, 0 — снизу.
        val r = 0.44f * h
        val lc = 0.25f * w; val rc = 0.75f * w; val cy = 0.5f * h
        leftPath.reset()
        leftPath.arcTo(RectF(lc - r, cy - r, lc + r, cy + r), 60f, 240f, true)
        rightPath.reset()
        rightPath.arcTo(RectF(rc - r, cy - r, rc + r, cy + r), 120f, -240f, true)
        leftMeasure.setPath(leftPath, false)
        rightMeasure.setPath(rightPath, false)

        val s = h / 100f
        arc.strokeWidth = 3.6f * s
        glow.strokeWidth = 7f * s
        glow.maskFilter = BlurMaskFilter(3.5f * s, BlurMaskFilter.Blur.NORMAL)
        barGlow.maskFilter = BlurMaskFilter(2.5f * s, BlurMaskFilter.Blur.NORMAL)
        label.textSize = 4.2f * s
    }

    override fun onDraw(c: Canvas) {
        shownSpeed += (CarData.speed - shownSpeed) * 0.2f
        shownRpm += (CarData.rpm - shownRpm) * 0.25f
        shownEco += (ecoValue() - shownEco) * 0.08f

        val w = width.toFloat(); val h = height.toFloat(); val s = h / 100f

        val sc = drawGauge(c, leftMeasure, shownSpeed, maxSpeed, speedZones,
            (0..10).map { (it * 20).toString() }, minorPer = 2, inwardSign = 1f)
        val rc = drawGauge(c, rightMeasure, shownRpm, maxRpm, rpmZones,
            (0..7).map { it.toString() }, minorPer = 4, inwardSign = -1f)

        // Скорость (цвет зоны)
        big.color = sc; big.textSize = 21f * s
        c.drawText(shownSpeed.roundToInt().toString(), w * 0.25f, h * 0.56f, big)
        small.textSize = 5.2f * s
        c.drawText("км/ч", w * 0.25f, h * 0.66f, small)

        // Обороты (цвет зоны)
        big.color = rc; big.textSize = 15f * s
        c.drawText(String.format(Locale.US, "%.1f", shownRpm / 1000f), w * 0.75f, h * 0.56f, big)
        small.textSize = 4.4f * s
        c.drawText("×1000 об/мин", w * 0.75f, h * 0.65f, small)

        // Передача + режим
        val gear = VirtualGear.label(CarData.speed, CarData.rpm)
        big.color = if (gear == "R") RED else WHITE; big.textSize = 9f * s
        c.drawText(gear, w * 0.75f, h * 0.34f, big)
        small.textSize = 3.6f * s
        small.color = if (mode == Mode.SPORT) ORANGE else BLUE
        c.drawText(if (mode == Mode.SPORT) "SPORT" else "COMFORT", w * 0.75f, h * 0.22f, small)
        small.color = GREY

        // ---- Центр ----
        small.textSize = 6.5f * s; small.color = WHITE
        small.typeface = Typeface.create("sans-serif", Typeface.BOLD)
        c.drawText(clock.format(Date()), w * 0.5f, h * 0.18f, small)
        small.typeface = Typeface.create("sans-serif", Typeface.NORMAL); small.color = GREY

        val x0 = w * 0.405f; val x1 = w * 0.595f
        val fuel = CarData.fuel
        drawZoneBar(c, x0, x1, h * 0.36f, "ТОПЛИВО",
            fuel?.let { "${(it / 100f * TANK_LITERS).roundToInt()} л" } ?: "—",
            fuel ?: 0f, 0f, 100f, fuelZones, fuel != null, s)
        val temp = CarData.coolant
        drawZoneBar(c, x0, x1, h * 0.52f, "ТЕМП. ОЖ",
            temp?.let { "${it.roundToInt()} °C" } ?: "—",
            temp ?: 40f, 40f, 130f, tempZones, temp != null, s)
        drawEco(c, x0, x1, h * 0.68f, s)

        small.textSize = 4f * s
        c.drawText(CarData.voltage?.let { String.format(Locale.US, "%.1f V", it) } ?: "", w * 0.5f, h * 0.88f, small)
        if (CarData.status != "OK") c.drawText(CarData.status, w * 0.5f, h * 0.95f, small)

        postInvalidateOnAnimation()
    }

    /** Рисует полукруг. Возвращает цвет текущей зоны. */
    private fun drawGauge(
        c: Canvas, m: PathMeasure, value: Float, maxV: Float, zones: List<Pair<Float, Int>>,
        labels: List<String>, minorPer: Int, inwardSign: Float
    ): Int {
        val len = m.length
        val f = (value / maxV).coerceIn(0f, 1f)
        val s = height / 100f
        val n = 120

        for (i in 0 until n) {
            val a = i / n.toFloat(); val b = (i + 1) / n.toFloat()
            val col = zoneColor(maxV * a, zones)
            seg.reset(); m.getSegment(len * a, len * b + 1f, seg, true)
            if (a < f) {
                glow.color = col; glow.alpha = 200; c.drawPath(seg, glow)
                arc.color = col
            } else {
                arc.color = dim(col)
            }
            c.drawPath(seg, arc)
        }

        // Риски и подписи
        val major = labels.size - 1
        val total = major * minorPer
        for (i in 0..total) {
            m.getPosTan(len * i / total, pos, tan)
            val nx = -tan[1] * inwardSign; val ny = tan[0] * inwardSign
            val isMajor = i % minorPer == 0
            val st = 3f * s
            val l = (if (isMajor) 4.6f else 2.4f) * s
            tick.color = if (isMajor) Color.rgb(235, 240, 245) else Color.rgb(140, 150, 160)
            tick.strokeWidth = (if (isMajor) 0.7f else 0.4f) * s
            c.drawLine(pos[0] + nx * st, pos[1] + ny * st, pos[0] + nx * (st + l), pos[1] + ny * (st + l), tick)
            if (isMajor) {
                c.drawText(labels[i / minorPer], pos[0] + nx * 12.5f * s,
                    pos[1] + ny * 12.5f * s + label.textSize / 3, label)
            }
        }

        // Стрелка на конце заполнения
        val col = zoneColor(value.coerceIn(0f, maxV), zones)
        m.getPosTan(len * f, pos, tan)
        val nx = -tan[1] * inwardSign; val ny = tan[0] * inwardSign
        glow.color = col; glow.alpha = 255
        c.drawLine(pos[0] - nx * 2.5f * s, pos[1] - ny * 2.5f * s, pos[0] + nx * 11f * s, pos[1] + ny * 11f * s, glow)
        tick.color = WHITE; tick.strokeWidth = 1.1f * s
        c.drawLine(pos[0] - nx * 2.5f * s, pos[1] - ny * 2.5f * s, pos[0] + nx * 11f * s, pos[1] + ny * 11f * s, tick)
        return col
    }

    /** Толстая цветная полоса с зонами (топливо, температура). */
    private fun drawZoneBar(
        c: Canvas, x0: Float, x1: Float, y: Float, title: String, valueText: String,
        value: Float, minV: Float, maxV: Float, zones: List<Pair<Float, Int>>, known: Boolean, s: Float
    ) {
        small.textSize = 3.6f * s; small.textAlign = Paint.Align.LEFT; small.color = GREY
        c.drawText(title, x0, y, small)
        val frac = ((value - minV) / (maxV - minV)).coerceIn(0f, 1f)
        small.textAlign = Paint.Align.RIGHT; small.textSize = 4.6f * s
        small.typeface = Typeface.create("sans-serif", Typeface.BOLD)
        small.color = if (known) zoneColor(value, zones) else WHITE
        c.drawText(valueText, x1, y, small)
        small.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        small.textAlign = Paint.Align.CENTER; small.color = GREY

        val top = y + 2f * s; val bh = 3.6f * s
        c.save()
        val clip = Path().apply { addRoundRect(RectF(x0, top, x1, top + bh), bh / 2, bh / 2, Path.Direction.CW) }
        c.clipPath(clip)
        val n = 80
        for (i in 0 until n) {
            val a = i / n.toFloat()
            val col = zoneColor(minV + (maxV - minV) * a, zones)
            fill.color = if (known && a < frac) col else dim(col)
            c.drawRect(x0 + (x1 - x0) * a, top, x0 + (x1 - x0) * (i + 1) / n + 1f, top + bh, fill)
        }
        c.restore()
        if (known) {
            val xe = x0 + (x1 - x0) * frac
            fill.color = WHITE
            c.drawRoundRect(xe - 0.5f * s, top - 1.1f * s, xe + 0.5f * s, top + bh + 1.1f * s, 0.4f * s, 0.4f * s, fill)
        }
    }

    /** 0..1: 0 — максимально экономно, 1 — полная мощность. По нагрузке, дросселю и оборотам. */
    private fun ecoValue(): Float {
        val load = CarData.load ?: return 0f
        val thr = CarData.throttle ?: load
        val rpmPart = ((CarData.rpm - 1000f) / 4000f).coerceIn(0f, 1f)
        return (0.55f * load / 100f + 0.25f * thr / 100f + 0.2f * rpmPart).coerceIn(0f, 1f)
    }

    /** Экономайзер: ECO / NORMAL / POWER. */
    private fun drawEco(c: Canvas, x0: Float, x1: Float, y: Float, s: Float) {
        val zones = listOf(Triple(0f, 0.40f, GREEN), Triple(0.40f, 0.75f, BLUE), Triple(0.75f, 1f, ORANGE))
        val v = shownEco.coerceIn(0f, 1f)
        val cur = zones.firstOrNull { v >= it.first && v < it.second } ?: zones.last()
        val th = 4.6f * s
        val gap = 0.5f * s
        val known = CarData.load != null
        for ((a, b, col) in zones) {
            val xa = x0 + (x1 - x0) * a + gap; val xb = x0 + (x1 - x0) * b - gap
            fill.color = dim(col, 0.25f)
            c.drawRoundRect(xa, y, xb, y + th, th / 2, th / 2, fill)
            if (known && a < v) {
                val xe = minOf(xb, x0 + (x1 - x0) * v)
                barGlow.color = cur.third
                c.drawRoundRect(xa, y - th * 0.3f, xe, y + th * 1.3f, th, th, barGlow)
                fill.color = cur.third
                c.drawRoundRect(xa, y, xe, y + th, th / 2, th / 2, fill)
            }
        }
        if (known) {
            val xe = x0 + (x1 - x0) * v
            fill.color = WHITE
            c.drawRoundRect(xe - 0.6f * s, y - 1.2f * s, xe + 0.6f * s, y + th + 1.2f * s, 0.4f * s, 0.4f * s, fill)
        }
        val ty = y + th + 4.6f * s
        small.textSize = 3.6f * s
        val names = listOf("ECO" to Paint.Align.LEFT, "NORMAL" to Paint.Align.CENTER, "POWER" to Paint.Align.RIGHT)
        val xs = listOf(x0, (x0 + x1) / 2, x1)
        names.forEachIndexed { i, (t, al) ->
            small.textAlign = al
            val active = known && zones[i] == cur
            small.color = if (active) zones[i].third else Color.rgb(110, 120, 130)
            small.typeface = Typeface.create("sans-serif", if (active) Typeface.BOLD else Typeface.NORMAL)
            c.drawText(t, xs[i], ty, small)
        }
        small.textAlign = Paint.Align.CENTER; small.color = GREY
        small.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
}
