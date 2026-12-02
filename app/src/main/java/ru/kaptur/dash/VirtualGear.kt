package ru.kaptur.dash

import kotlin.math.abs
import kotlin.math.ln

/**
 * Виртуальная передача вариатора в режиме D.
 *
 * Считаем k = обороты / скорость (об/мин на 1 км/ч). Чем больше k, тем «ниже» передача.
 * Диапазон k делим на 6 ступеней по геометрической прогрессии (как у ступенчатой коробки).
 *
 * Пример: 20 км/ч при 2200 об/мин → k=110 → 1-я; 100 км/ч при 1800 → k=18 → 6-я.
 * Константы K_LOW / K_HIGH подбираются по реальной машине (см. калибровку в README).
 */
object VirtualGear {
    /** k на самой «короткой» передаче (разгон с места). */
    var K_LOW = 110f
    /** k на самой «длинной» передаче (трасса). */
    var K_HIGH = 17f
    const val STEPS = 6

    private const val MIN_SPEED = 4f      // ниже — стоим, передачу не считаем
    private const val MIN_RPM = 600f
    private const val HOLD_MS = 500L      // новая передача должна держаться столько, чтобы не дёргалась

    private var smoothK = 0f
    private var current = 0
    private var candidate = 0
    private var candidateSince = 0L

    /** Номер передачи 1..6, 0 — стоим/непонятно. */
    fun update(speed: Float, rpm: Float, now: Long = System.currentTimeMillis()): Int {
        if (speed < MIN_SPEED || rpm < MIN_RPM) {
            current = 0; candidate = 0; smoothK = 0f
            return 0
        }
        val k = rpm / speed
        smoothK = if (smoothK == 0f) k else smoothK + (k - smoothK) * 0.15f

        // Позиция k в логарифмической шкале между K_LOW (0.0) и K_HIGH (1.0)
        val t = (ln(K_LOW) - ln(smoothK)) / (ln(K_LOW) - ln(K_HIGH))
        val g = (1 + Math.round(t * (STEPS - 1))).coerceIn(1, STEPS)

        if (current == 0) { current = g; candidate = g; return g }
        if (g != candidate) { candidate = g; candidateSince = now }
        // Переключаем только если новая передача стабильна и отличается не случайно
        if (candidate != current && now - candidateSince >= HOLD_MS) current = candidate
        return current
    }

    /** Текст для приборки: "D4", "D" (стоим) или значение с шины, если оно есть. */
    fun label(speed: Float, rpm: Float): String {
        CarData.gear?.let { return it } // реальная передача с CAN (после расшифровки лога)
        val g = update(speed, rpm)
        return if (g == 0) "D" else "D$g"
    }

    /** Текущее сглаженное k — пригодится для калибровки (показываем мелко на экране). */
    fun currentK(): Float = if (abs(smoothK) < 0.01f) 0f else smoothK
}
