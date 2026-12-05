package ru.kaptur.dash

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * Capture Master — пошаговый поиск сигналов CAN.
 * Только чтение шины: ничего в машину не отправляется, кроме стандартных
 * запросов OBD (режим 01) и UDS 0x22 (чтение) к щитку.
 */
class CaptureActivity : Activity() {

    // ---------- шаги ----------
    enum class T { TOGGLE, MULTI, SWEEP }
    data class Step(val group: String, val name: String, val type: T,
                    val off: String = "", val on: String = "",
                    val pos: List<String> = emptyList(), val note: String = "", val reps: Int = 3)

    private fun tg(g: String, n: String, off: String, on: String, note: String = "", reps: Int = 3) = Step(g, n, T.TOGGLE, off, on, note = note, reps = reps)
    private val ENG = "Двигатель заведён"
    // «Проверка стоя»: всё на заведённом двигателе, 5 повторов — чтобы отсеять кадры, которые меняются сами по себе
    private val CHK = "Проверка стоя"
    private val ENG5 = "Двигатель заведён, селектор в P. Повторов 5 — так меньше ложных находок"

    private val steps = listOf(
        tg(CHK, "Ближний (заведён)", "Выключи свет: переключатель в ноль", "Включи ближний свет", ENG5, 5),
        tg(CHK, "Дальний (заведён)", "Горит ближний, дальний выключен", "Включи дальний: рычаг от себя", ENG5, 5),
        Step(CHK, "Круиз/ограничитель (заведён)", T.MULTI, pos = listOf("Выключено", "Круиз", "Ограничитель"),
            note = "$ENG5. Переключай режим клавишей круиза/ограничителя", reps = 4),
        tg(CHK, "Обогрев руля (заведён)", "Обогрев руля выключен", "Включи обогрев руля", ENG5, 5),
        tg(CHK, "Обогрев лобового (заведён)", "Обогрев лобового выключен", "Включи обогрев лобового стекла", ENG5, 5),
        tg(CHK, "Кондиционер (заведён)", "Кондиционер выключен", "Включи кондиционер, кнопка A/C", ENG5, 5),
        tg(CHK, "Печка вкл/выкл (заведён)", "Выключи вентилятор печки полностью", "Включи вентилятор печки на любую скорость", ENG5, 5),
        tg(CHK, "Передние ПТФ (заведён)", "Горит ближний, передние противотуманки выключены", "Включи передние противотуманки", ENG5, 5),
        Step(CHK, "Ручной режим 1–3 (заведён)", T.MULTI, pos = listOf("1", "2", "3"),
            note = "$ENG5. Нога на тормозе! Переведи селектор в ручной режим и ставь передачу", reps = 4),
        tg(CHK, "Дворники 2-я скорость (заведён)", "Дворники выключены", "Включи вторую скорость дворников", ENG5, 5),
        tg(CHK, "Обогрев сиденья водителя (заведён)", "Обогрев сиденья водителя выключен", "Включи обогрев сиденья водителя", ENG5, 5),
        tg("Кузов", "Дверь водителя", "Закрой дверь водителя", "Открой дверь водителя"),
        tg("Кузов", "Дверь пассажира", "Закрой переднюю пассажирскую дверь", "Открой переднюю пассажирскую дверь"),
        tg("Кузов", "Задняя левая дверь", "Закрой заднюю левую дверь", "Открой заднюю левую дверь"),
        tg("Кузов", "Задняя правая дверь", "Закрой заднюю правую дверь", "Открой заднюю правую дверь"),
        tg("Кузов", "Багажник", "Закрой багажник", "Открой багажник"),
        tg("Кузов", "Капот", "Закрой капот", "Открой капот"),
        tg("Кузов", "Центральный замок", "Открой замки кнопкой в салоне", "Закрой замки кнопкой в салоне"),
        tg("Тормоза", "Педаль тормоза", "Отпусти тормоз", "Нажми и держи тормоз"),
        tg("Тормоза", "Ручник", "Опусти ручник", "Подними ручник"),
        tg("Свет", "Габариты", "Свет выключен", "Включи габариты"),
        tg("Свет", "Ближний", "Свет выключен", "Включи ближний свет"),
        tg("Свет", "Дальний", "Включи ближний, дальний выключен", "Включи дальний свет"),
        tg("Свет", "Моргнуть дальним", "Отпусти рычаг", "Потяни рычаг на себя и держи"),
        tg("Свет", "Передние ПТФ", "Передние противотуманки выключены", "Включи передние противотуманки"),
        tg("Свет", "Задний противотуманный", "Задний противотуманный выключен", "Включи задний противотуманный"),
        tg("Свет", "Левый поворотник", "Поворотник выключен", "Включи левый поворотник"),
        tg("Свет", "Правый поворотник", "Поворотник выключен", "Включи правый поворотник"),
        tg("Свет", "Аварийка", "Аварийка выключена", "Включи аварийку"),
        tg("Ремни", "Ремень водителя", "Отстегни ремень водителя", "Пристегни ремень водителя"),
        tg("Ремни", "Ремень пассажира", "Отстегни ремень пассажира", "Пристегни ремень пассажира"),
        Step("Вариатор", "Селектор PRND", T.MULTI, pos = listOf("P", "R", "N", "D"), note = "$ENG, нога на тормозе"),
        Step("Вариатор", "Ручной режим 1–3", T.MULTI, pos = listOf("1", "2", "3"),
            note = "$ENG, нога на тормозе. Переведи селектор в ручной режим и ставь передачу (стоя доступны 1–3, 4–6 найдутся в поездке)"),
        Step("Круиз", "Режим круиз/ограничитель", T.MULTI, pos = listOf("Выключено", "Круиз", "Ограничитель"), note = ENG),
        tg("Круиз", "Кнопка SET/+", "Отпусти кнопки", "Нажми и держи SET плюс", ENG),
        tg("Круиз", "Кнопка минус", "Отпусти кнопки", "Нажми и держи минус", ENG),
        tg("Круиз", "Кнопка R", "Отпусти кнопки", "Нажми и держи R", ENG),
        tg("Круиз", "Кнопка 0", "Отпусти кнопки", "Нажми и держи ноль", ENG),
        tg("ECO", "Кнопка ECO", "ECO выключен", "Включи ECO", ENG),
        tg("Обогревы", "Заднее стекло и зеркала", "Обогрев заднего стекла выключен", "Включи обогрев заднего стекла", ENG),
        tg("Обогревы", "Лобовое стекло", "Обогрев лобового выключен", "Включи обогрев лобового", ENG),
        tg("Обогревы", "Сиденье водителя", "Обогрев сиденья водителя выключен", "Включи обогрев сиденья водителя", ENG),
        tg("Обогревы", "Сиденье пассажира", "Обогрев сиденья пассажира выключен", "Включи обогрев сиденья пассажира", ENG),
        tg("Обогревы", "Руль", "Обогрев руля выключен", "Включи обогрев руля", ENG),
        tg("Климат", "Кондиционер A/C", "Кондиционер выключен", "Включи кондиционер", ENG),
        tg("Климат", "AUTO", "Режим AUTO выключен", "Включи AUTO", ENG),
        tg("Климат", "MAX обдув стекла", "MAX обдув выключен", "Включи MAX обдув стекла", ENG),
        tg("Климат", "Рециркуляция", "Рециркуляция выключена", "Включи рециркуляцию", ENG),
        Step("Климат", "Скорость вентилятора", T.MULTI, pos = listOf("Вентилятор выключен", "Минимальная скорость", "Средняя скорость", "Максимальная скорость"), note = ENG),
        Step("Климат", "Режим обдува", T.MULTI, pos = listOf("На лицо", "Лицо и ноги", "На ноги", "Ноги и стекло"), note = ENG),
        Step("Климат", "Температура", T.SWEEP, on = "Крути температуру от минимума до максимума и обратно", note = ENG),
        tg("Дворники", "Прерывистый", "Дворники выключены", "Включи прерывистый режим"),
        tg("Дворники", "Первая скорость", "Дворники выключены", "Включи первую скорость"),
        tg("Дворники", "Вторая скорость", "Дворники выключены", "Включи вторую скорость"),
        tg("Дворники", "Омыватель лобового", "Отпусти рычаг", "Потяни рычаг омывателя и держи"),
        tg("Дворники", "Задний дворник", "Задний дворник выключен", "Включи задний дворник"),
        tg("Дворники", "Омыватель заднего", "Отпусти рычаг", "Включи омыватель заднего и держи"),
        tg("Кнопки", "Громкость плюс", "Отпусти кнопки", "Нажми и держи громкость плюс"),
        tg("Кнопки", "Громкость минус", "Отпусти кнопки", "Нажми и держи громкость минус"),
        tg("Кнопки", "Mute", "Отпусти кнопки", "Нажми и держи mute"),
        tg("Кнопки", "Источник SRC", "Отпусти кнопки", "Нажми и держи источник"),
        Step("Кнопки", "Колесико джойстика", T.SWEEP, on = "Крути колесико джойстика вверх и вниз"),
        tg("Кнопки", "Кнопка бортового компьютера", "Отпусти кнопку", "Нажми и держи кнопку на конце рычага"),
        tg("ESP", "ESP OFF", "ESP включён", "Отключи ESP кнопкой", ENG),
        Step("Шасси", "Угол руля", T.SWEEP, on = "Крути руль влево и вправо до упора", note = ENG),
        Step("Шасси", "Педаль газа", T.SWEEP, on = "Плавно нажимай и отпускай газ. Селектор в P!", note = ENG)
    )

    // ---------- UI ----------
    private lateinit var tvHead: TextView
    private lateinit var tvBig: TextView
    private lateinit var tvInfo: TextView
    private lateinit var btnOk: Button
    private var tts: TextToSpeech? = null
    private val taps = LinkedBlockingQueue<String>()
    @Volatile private var busy = false
    private var elm: Elm? = null
    private val prefs by lazy { getSharedPreferences("capture", MODE_PRIVATE) }
    private val results: JSONObject by lazy { try { JSONObject(prefs.getString("results", "{}")!!) } catch (e: Exception) { JSONObject() } }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(8, 12, 20)); setPadding(24, 16, 24, 16) }
        tvHead = TextView(this).apply { setTextColor(Color.rgb(127, 147, 168)); textSize = 18f }
        tvBig = TextView(this).apply { setTextColor(Color.WHITE); textSize = 34f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; setPadding(0, 24, 0, 24) }
        tvInfo = TextView(this).apply { setTextColor(Color.rgb(159, 179, 200)); textSize = 15f; typeface = Typeface.MONOSPACE }
        val sc = ScrollView(this).apply { addView(tvInfo) }
        btnOk = Button(this).apply { text = "ГОТОВО"; textSize = 28f; setBackgroundColor(Color.rgb(20, 120, 70)); setTextColor(Color.WHITE)
            setOnClickListener { taps.offer("ok") } }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun small(t: String, f: () -> Unit) = Button(this).apply { text = t; setOnClickListener { f() } }.also {
            row.addView(it, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)) }
        small("Пропустить") { taps.offer("skip") }
        small("Меню") { if (busy) taps.offer("stop") else menu() }
        small("Результаты") { showResults() }
        small("Поделиться") { share() }
        root.addView(tvHead)
        root.addView(tvBig)
        root.addView(btnOk, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 160))
        root.addView(row)
        root.addView(sc, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        tts = TextToSpeech(this) { if (it == TextToSpeech.SUCCESS) tts?.language = Locale("ru") }
        big("Capture Master", "Поиск сигналов CAN. Ничего в машину не пишется — только чтение.")
        menu()
    }

    override fun onDestroy() { elm?.close(); tts?.shutdown(); super.onDestroy() }

    private fun ui(f: () -> Unit) = runOnUiThread(f)
    private fun big(head: String, t: String) = ui { tvHead.text = head; tvBig.text = t }
    private fun say(t: String) { tts?.speak(t, TextToSpeech.QUEUE_FLUSH, null, "c") }
    private fun info(t: String) = ui { tvInfo.text = t }
    private fun addInfo(t: String) = ui { tvInfo.append(t + "\n") }
    private fun okBtn(t: String, on: Boolean) = ui { btnOk.text = t; btnOk.isEnabled = on; btnOk.alpha = if (on) 1f else .4f }

    private fun menu() {
        val done = steps.count { results.has(it.name) }
        val groups = steps.map { it.group }.distinct()
        val chk = steps.filter { it.group == CHK }
        val items = arrayOf("Проверка стоя: свет, круиз, обогревы, кондиционер, печка (${chk.count { results.has(it.name) }}/${chk.size})",
            "Мастер: все шаги ($done/${steps.size} сделано)", "Мастер: только несделанные", "Выбрать блок…",
            "Поездка: найти скорость, обороты, газ", "Прочитать щиток (пробег, конфигурация)", "Найти все ID на шине", "Сбросить результаты")
        AlertDialog.Builder(this).setTitle("Capture Master").setItems(items) { _, i ->
            when (i) {
                0 -> run { runSteps(chk) }
                1 -> run { runSteps(steps.filter { it.group != CHK }) }
                2 -> run { runSteps(steps.filter { it.group != CHK && !results.has(it.name) }) }
                3 -> AlertDialog.Builder(this).setItems(groups.toTypedArray()) { _, g -> run { runSteps(steps.filter { it.group == groups[g] }) } }.show()
                4 -> run { trip() }
                5 -> run { readCluster() }
                6 -> run { discover(true) }
                7 -> AlertDialog.Builder(this).setMessage("Стереть все найденные сигналы?").setPositiveButton("Да") { _, _ ->
                    results.keys().asSequence().toList().forEach { results.remove(it) }; save() }.setNegativeButton("Нет", null).show()
            }
        }.show()
    }

    private fun run(f: () -> Unit) {
        if (busy) return
        busy = true; taps.clear()
        thread {
            try {
                if (elm == null) {
                    big("Подключение", "Подключаюсь к ELM…"); okBtn("…", false)
                    elm = Elm.connect(this).also { it.setup() }
                }
                f()
            } catch (e: StopEx) {
                big("Остановлено", "Нажми «Меню», чтобы продолжить")
            } catch (e: Exception) {
                big("Ошибка", "${e.message}"); elm?.close(); elm = null
            } finally { busy = false; okBtn("ГОТОВО", true) }
        }
    }

    class StopEx : Exception()
    private fun waitTap(text: String = "ГОТОВО"): String {
        okBtn(text, true)
        val t = taps.take()
        okBtn("…", false)
        if (t == "stop") throw StopEx()
        return t
    }

    // ---------- шина: список ID и «снимки» ----------
    private val SEED = listOf(0x090, 0x0C6, 0x12E, 0x17A, 0x17E, 0x184, 0x186, 0x189, 0x18A, 0x191, 0x19D, 0x1A0, 0x1B0, 0x1F6,
        0x204, 0x211, 0x214, 0x217, 0x218, 0x242, 0x29A, 0x29C, 0x2A7, 0x2A9, 0x2B7, 0x2B9, 0x2BC, 0x2C6, 0x303, 0x350, 0x352,
        0x357, 0x392, 0x3A5, 0x3B7, 0x3F7, 0x3FA, 0x41A, 0x41D, 0x4AC, 0x4AD, 0x4DE, 0x4F8, 0x4FA, 0x500, 0x511, 0x552, 0x55D,
        0x563, 0x564, 0x575, 0x5D7, 0x5DA, 0x5DE, 0x5DF, 0x62C, 0x634, 0x646, 0x648, 0x653, 0x65C, 0x666, 0x66A, 0x671, 0x685,
        0x699, 0x69F, 0x6FB)
    private val known: MutableSet<Int> by lazy {
        val s = prefs.getString("ids", null)?.split(",")?.mapNotNull { it.toIntOrNull(16) }?.toMutableSet() ?: mutableSetOf()
        (s + SEED).filter { it !in 0x700..0x7FF }.toMutableSet()
    }

    /** Наблюдения: id -> (байт*8+бит) -> маска 1=видели 0, 2=видели 1; плюс множество значений байтов. */
    class Snap {
        val bits = HashMap<Int, IntArray>()          // id -> 64 ячейки
        val bytes = HashMap<Int, Array<MutableSet<Int>>>()
        fun add(id: Int, d: IntArray) {
            val b = bits.getOrPut(id) { IntArray(64) }
            val v = bytes.getOrPut(id) { Array(8) { mutableSetOf<Int>() } }
            for (i in d.indices) { v[i].add(d[i]); for (k in 0 until 8) b[i * 8 + k] = b[i * 8 + k] or (if ((d[i] shr k) and 1 == 1) 2 else 1) }
        }
    }

    /** Обойти шину блоками по 64 ID и собрать кадры. only — ограничить набором ID. */
    private fun snap(only: Set<Int>? = null, slow: Boolean = false, label: String = ""): Snap {
        val e = elm!!; val s = Snap()
        val ids = (only ?: known).toList()
        val blocks = ids.groupBy { it and 0x7C0 }.toSortedMap()
        var n = 0
        for ((blk, inBlk) in blocks) {
            n++
            ui { tvHead.text = "$label  читаю шину ${n}/${blocks.size}" }
            val need = inBlk.toMutableSet()
            val t0 = System.currentTimeMillis()
            val maxMs = if (slow) 2500L else 1500L
            val mask = if (inBlk.size == 1) 0x7FF else 0x7C0
            val filt = if (inBlk.size == 1) inBlk[0] else blk
            e.monitor(filt, mask, maxMs, stopWhen = { need.isEmpty() && System.currentTimeMillis() - t0 > (if (slow) 900 else 250) }) { id, d ->
                if (only == null || id in only) { s.add(id, d); need.remove(id) }
                if (id !in 0x700..0x7FF && known.add(id)) saveIds()
            }
            if (taps.peek() == "stop") throw StopEx()
        }
        return s
    }

    private fun discover(show: Boolean) {
        big("Поиск ID", "Включи зажигание. Слушаю всю шину ~30 с…"); say("Включи зажигание")
        val e = elm!!; val found = sortedSetOf<Int>()
        for (g in 0 until 32) {
            ui { tvHead.text = "Поиск ID: блок ${g + 1}/32" }
            e.monitor(g shl 6, 0x7C0, 900) { id, _ -> found.add(id) }
        }
        found.filter { it !in 0x700..0x7FF }.forEach { known.add(it) }
        saveIds()
        if (show) { big("Готово", "Найдено ID: ${found.size}"); info(found.joinToString(" ") { "%03X".format(it) }) }
    }

    // ---------- мастер ----------
    private fun runSteps(list: List<Step>) {
        for ((i, st) in list.withIndex()) {
            val head = "${st.group} · ${i + 1}/${list.size} · ${st.name}"
            info(if (st.note.isNotEmpty()) "Условие: ${st.note}" else "")
            val r = when (st.type) { T.TOGGLE -> toggle(st, head); T.MULTI -> multi(st, head); T.SWEEP -> sweep(st, head) }
            if (r != null) { results.put(st.name, r); save() }
        }
        big("Готово", "Шаги пройдены. Жми «Результаты» или «Поделиться»."); say("Готово")
    }

    private fun prompt(head: String, text: String, note: String = ""): String {
        big(head, text); say(text)
        if (note.isNotEmpty()) addInfo("Условие: $note")
        return waitTap("ГОТОВО — сделал")
    }

    private fun toggle(st: Step, head: String): JSONObject? {
        val offs = ArrayList<Snap>(); val ons = ArrayList<Snap>()
        var cand: Set<Int>? = null
        val R = st.reps
        for (rep in 1..R) {
            if (prompt("$head · повтор $rep/$R", st.off) == "skip") return null
            big("$head · повтор $rep/$R", "${st.off}\nНе трогай… читаю"); offs.add(snap(cand, label = "выкл"))
            if (prompt("$head · повтор $rep/$R", st.on) == "skip") return null
            big("$head · повтор $rep/$R", "${st.on}\nДержи… читаю"); ons.add(snap(cand, label = "вкл"))
            say("Отпусти")
            val c = bitCandidates(offs, ons)
            cand = c.map { it.first }.toSet()
            addInfo("повтор $rep: кандидатов ${c.size}")
            if (c.isEmpty()) break
        }
        val c = bitCandidates(offs, ons)
        val arr = JSONArray()
        for ((id, bit, onVal) in c.take(8)) arr.put(JSONObject().put("id", "%03X".format(id)).put("byte", bit / 8)
            .put("mask", "0x%02X".format(1 shl (bit % 8))).put("on", onVal))
        val txt = if (c.isEmpty()) "Сигнал не найден" else c.take(8).joinToString("\n") { (id, bit, v) ->
            "%03X  байт %d  бит 0x%02X  вкл=%d".format(id, bit / 8, 1 shl (bit % 8), v) }
        big(head, if (c.isEmpty()) "Не найдено" else "Найдено ✓"); info(txt); say(if (c.isEmpty()) "Не найдено" else "Найдено")
        Thread.sleep(1500)
        return JSONObject().put("type", "bit").put("found", arr)
    }

    /** Биты, которые во всех повторах стабильны внутри состояния и различны между «выкл» и «вкл». */
    private fun bitCandidates(offs: List<Snap>, ons: List<Snap>): List<Triple<Int, Int, Int>> {
        val out = ArrayList<Triple<Int, Int, Int>>()
        val ids = ons.last().bits.keys
        for (id in ids) for (bit in 0 until 64) {
            var onV = -1; var ok = true
            for (r in offs.indices) {
                val a = offs[r].bits[id]?.get(bit) ?: 0; val b = ons[r].bits[id]?.get(bit) ?: 0
                if (a == 0 || b == 0 || a == 3 || b == 3 || a == b) { ok = false; break }
                val v = if (b == 2) 1 else 0
                if (onV == -1) onV = v else if (onV != v) { ok = false; break }
            }
            if (ok && onV >= 0) out.add(Triple(id, bit, onV))
        }
        return out.sortedWith(compareBy({ it.first }, { it.second }))
    }

    private fun multi(st: Step, head: String): JSONObject? {
        if (st.note.isNotEmpty()) { big(head, st.note); say(st.note); if (waitTap("ГОТОВО — понял") == "skip") return null }
        val rounds = ArrayList<List<Snap>>()
        var cand: Set<Int>? = null
        val R = st.reps
        for (rep in 1..R) {
            val row = ArrayList<Snap>()
            for (p in st.pos) {
                if (prompt("$head · круг $rep/$R", "Поставь: $p") == "skip") return null
                big("$head · круг $rep/$R", "$p\nНе трогай… читаю"); row.add(snap(cand, label = p))
            }
            rounds.add(row)
            val c = byteCandidates(rounds, st.pos.size)
            cand = c.map { it.first }.toSet()
            addInfo("круг $rep: кандидатов ${c.size}")
            if (c.isEmpty()) break
        }
        val c = byteCandidates(rounds, st.pos.size)
        val arr = JSONArray(); val sb = StringBuilder()
        for ((id, byte, vals) in c.take(6)) {
            val m = JSONObject(); st.pos.forEachIndexed { i, p -> m.put(p, "0x%02X".format(vals[i])) }
            arr.put(JSONObject().put("id", "%03X".format(id)).put("byte", byte).put("values", m))
            sb.append("%03X байт %d: ".format(id, byte)).append(st.pos.indices.joinToString("  ") { "${st.pos[it]}=%02X".format(vals[it]) }).append("\n")
        }
        big(head, if (c.isEmpty()) "Не найдено" else "Найдено ✓"); info(if (c.isEmpty()) "Сигнал не найден" else sb.toString())
        say(if (c.isEmpty()) "Не найдено" else "Найдено"); Thread.sleep(1500)
        return JSONObject().put("type", "enum").put("found", arr)
    }

    /** Байты, у которых в каждом положении одно значение, повторяемое во всех кругах, и есть различия между положениями. */
    private fun byteCandidates(rounds: List<List<Snap>>, n: Int): List<Triple<Int, Int, IntArray>> {
        val out = ArrayList<Triple<Int, Int, IntArray>>()
        val ids = rounds.last()[0].bytes.keys
        for (id in ids) for (byte in 0 until 8) {
            val vals = IntArray(n) { -1 }; var ok = true
            loop@ for (r in rounds) for (p in 0 until n) {
                val set: Set<Int>? = r[p].bytes[id]?.get(byte)
                if (set == null || set.size != 1) { ok = false; break@loop }
                val v = set.first()
                if (vals[p] == -1) vals[p] = v else if (vals[p] != v) { ok = false; break@loop }
            }
            if (ok && vals.all { it >= 0 } && vals.toSet().size > 1) out.add(Triple(id, byte, vals))
        }
        return out.sortedByDescending { it.third.toSet().size }
    }

    private fun sweep(st: Step, head: String): JSONObject? {
        if (prompt(head, "Ничего не трогай", st.note) == "skip") return null
        big(head, "Не трогай… читаю"); val rest = snap(label = "покой")
        if (prompt(head, st.on + "\nНажми ГОТОВО и сразу начинай") == "skip") return null
        big(head, st.on + "\nПродолжай… читаю"); say("Продолжай")
        val act = snap(slow = true, label = "действие")
        say("Хватит")
        val sc = ArrayList<Triple<Int, Int, Int>>()
        for ((id, arr) in act.bytes) for (b in 0 until 8) {
            val r = rest.bytes[id]?.get(b) ?: continue
            if (r.size <= 1 && arr[b].size >= 4) sc.add(Triple(id, b, arr[b].size))
        }
        sc.sortByDescending { it.third }
        val ja = JSONArray(); sc.take(6).forEach { ja.put(JSONObject().put("id", "%03X".format(it.first)).put("byte", it.second).put("distinct", it.third)) }
        big(head, if (sc.isEmpty()) "Не найдено" else "Кандидаты ✓")
        info(sc.take(6).joinToString("\n") { "%03X байт %d — %d разных значений".format(it.first, it.second, it.third) })
        Thread.sleep(1500)
        return JSONObject().put("type", "sweep").put("found", ja)
    }

    // ---------- поездка: корреляция с OBD ----------
    private fun trip() {
        big("Поездка", "Езди как обычно 10–15 минут: разгоны, торможения, остановки. Часть пути — в ручном режиме, передачи 1→6.\nНажми ГОТОВО, когда закончишь.")
        say("Поехали. Нажми готово, когда закончишь")
        val e = elm!!
        val frames = HashMap<Int, ArrayList<Pair<Long, IntArray>>>()
        val obd = HashMap<String, ArrayList<Pair<Long, Double>>>()
        val hot = known.filter { it < 0x400 }.groupBy { it and 0x7C0 }.toSortedMap().toList()
        okBtn("ГОТОВО — закончил", true)
        var bi = 0; var cycles = 0
        while (true) {
            val t = taps.poll()
            if (t == "stop") throw StopEx()
            if (t != null) break
            e.obdMode()
            fun put(k: String, v: Double) = obd.getOrPut(k) { ArrayList() }.add(System.currentTimeMillis() to v)
            e.pid(0x0D)?.let { put("Скорость", it[0].toDouble()) }
            e.pid(0x0C)?.let { if (it.size >= 2) put("Обороты", (it[0] * 256 + it[1]) / 4.0) }
            e.pid(0x11)?.let { put("Газ", it[0] * 100.0 / 255) }
            if (cycles % 5 == 0) e.pid(0x05)?.let { put("Температура", it[0] - 40.0) }
            if (cycles % 3 == 0) e.pid(0x04)?.let { put("Нагрузка", it[0] * 100.0 / 255) }
            val (blk, ids) = hot[bi % hot.size]; bi++
            e.monitor(blk, 0x7C0, 300) { id, d -> if (id in ids || id in known) frames.getOrPut(id) { ArrayList() }.add(System.currentTimeMillis() to d) }
            cycles++
            if (cycles % 5 == 0) ui { tvHead.text = "Поездка: циклов $cycles, скорость ${obd["Скорость"]?.lastOrNull()?.second?.toInt() ?: "—"}" }
        }
        big("Поездка", "Считаю совпадения…")
        val res = JSONObject(); val sb = StringBuilder()
        for ((sig, ser) in obd) {
            if (ser.size < 20) continue
            var best: Array<Any>? = null
            for ((id, fr) in frames) {
                if (fr.size < 20) continue
                val n = fr.maxOf { it.second.size }
                val fields = ArrayList<Pair<String, (IntArray) -> Double?>>()
                for (b in 0 until n) {
                    fields.add("байт $b" to { d: IntArray -> if (b < d.size) d[b].toDouble() else null })
                    if (b + 1 < n) {
                        fields.add("байты $b-${b + 1} BE" to { d: IntArray -> if (b + 1 < d.size) (d[b] * 256 + d[b + 1]).toDouble() else null })
                        fields.add("байты $b-${b + 1} LE" to { d: IntArray -> if (b + 1 < d.size) (d[b + 1] * 256 + d[b]).toDouble() else null })
                    }
                }
                for ((fname, f) in fields) {
                    val xs = ArrayList<Double>(); val ys = ArrayList<Double>()
                    for ((tt, d) in fr) { val x = f(d) ?: continue; val y = interp(ser, tt) ?: continue; xs.add(x); ys.add(y) }
                    if (xs.size < 20) continue
                    val (r, k, c) = fit(xs, ys)
                    if (best == null || r > best[0] as Double) best = arrayOf(r, id, fname, k, c)
                }
            }
            best?.let {
                val r = it[0] as Double
                res.put(sig, JSONObject().put("id", "%03X".format(it[1] as Int)).put("field", it[2]).put("r", r).put("k", it[3]).put("c", it[4]))
                sb.append("%s: %03X %s  ×%.5f %+.2f  (совпадение %.0f%%)\n".format(sig, it[1] as Int, it[2], it[3] as Double, it[4] as Double, r * 100))
            }
        }
        // передачи вариатора в поездке: какие значения 3F7 байт 0 встречались и на какой скорости
        frames[0x3F7]?.let { fr ->
            val byVal = fr.groupBy { it.second[0] }
            val g = JSONObject()
            sb.append("\nВариатор 3F7 байт 0:\n")
            for ((v, l) in byVal.toSortedMap()) {
                val sp = l.mapNotNull { interp(obd["Скорость"] ?: return@mapNotNull null, it.first) }.average()
                g.put("0x%02X".format(v), JSONObject().put("кадров", l.size).put("скорость", if (sp.isNaN()) 0 else sp.toInt()))
                sb.append("  0x%02X — %d кадров, средняя скорость %s\n".format(v, l.size, if (sp.isNaN()) "—" else sp.toInt().toString()))
            }
            res.put("Передачи 3F7", g)
        }
        results.put("Поездка", res); save()
        big("Поездка", "Готово ✓"); info(sb.toString().ifEmpty { "Мало данных — поезди подольше с разной скоростью" }); say("Готово")
    }

    private fun interp(s: List<Pair<Long, Double>>, t: Long): Double? {
        if (t < s.first().first || t > s.last().first) return null
        var lo = 0; var hi = s.size - 1
        while (hi - lo > 1) { val m = (lo + hi) / 2; if (s[m].first <= t) lo = m else hi = m }
        val (t0, v0) = s[lo]; val (t1, v1) = s[hi]
        if (t1 - t0 > 3000) return null
        return if (t1 == t0) v0 else v0 + (v1 - v0) * (t - t0) / (t1 - t0)
    }

    /** Корреляция |r| и линейная формула y = k*x + c. */
    private fun fit(x: List<Double>, y: List<Double>): Triple<Double, Double, Double> {
        val n = x.size; val mx = x.average(); val my = y.average()
        var sxy = 0.0; var sxx = 0.0; var syy = 0.0
        for (i in 0 until n) { val a = x[i] - mx; val b = y[i] - my; sxy += a * b; sxx += a * a; syy += b * b }
        if (sxx == 0.0 || syy == 0.0) return Triple(0.0, 0.0, 0.0)
        val r = sxy / sqrt(sxx * syy); val k = sxy / sxx
        return Triple(kotlin.math.abs(r), k, my - k * mx)
    }

    // ---------- щиток: только чтение UDS 0x22 ----------
    private fun readCluster() {
        big("Щиток", "Включи зажигание. Читаю данные щитка (только чтение)…"); say("Включи зажигание")
        val e = elm!!
        e.udsSetup(0x743, 0x763)
        val out = JSONObject(); val sb = StringBuilder()
        fun rd(did: Int, label: String? = null) {
            val r = e.udsRead(did) ?: return
            val hex = r.joinToString(" ") { "%02X".format(it) }
            val ascii = r.map { if (it in 32..126) it.toChar() else '.' }.joinToString("")
            out.put("%04X".format(did), hex)
            sb.append("%04X %s: %s  %s\n".format(did, label ?: "", hex, ascii))
        }
        rd(0x0207, "пробег")
        out.optString("0207").split(" ").mapNotNull { it.toIntOrNull(16) }.takeIf { it.size >= 3 }?.let {
            sb.append("Пробег: ${(it[0] shl 16) + (it[1] shl 8) + it[2]} км\n") }
        for ((did, l) in listOf(0xF190 to "VIN", 0xF187 to "номер детали", 0xF188 to "ПО", 0xF18C to "серийный", 0xF191 to "железо")) rd(did, l)
        info(sb.toString())
        for (did in (0x0100..0x02FF) + (0x2100..0x21FF)) {
            if (taps.peek() == "stop") break
            if (did % 16 == 0) ui { tvHead.text = "Щиток: DID %04X".format(did) }
            rd(did)
            if (did % 16 == 0) info(sb.toString())
        }
        e.udsEnd()
        results.put("Щиток", out); save()
        big("Щиток", "Готово ✓"); info(sb.toString()); say("Готово")
    }

    // ---------- сохранение и экспорт ----------
    private fun save() { prefs.edit().putString("results", results.toString()).apply() }
    private fun saveIds() { prefs.edit().putString("ids", known.sorted().joinToString(",") { "%03X".format(it) }).apply() }

    private fun summary(): String {
        val sb = StringBuilder("Capture Master — Renault Kaptur\n\n")
        for (st in steps) {
            val r = results.optJSONObject(st.name) ?: continue
            val f = r.optJSONArray("found") ?: JSONArray()
            sb.append("${st.group} / ${st.name}: ")
            if (f.length() == 0) sb.append("не найдено\n")
            else { sb.append("\n"); for (i in 0 until f.length()) sb.append("   ").append(f.getJSONObject(i).toString()).append("\n") }
        }
        results.optJSONObject("Поездка")?.let { sb.append("\nПоездка: ").append(it.toString(1)).append("\n") }
        results.optJSONObject("Щиток")?.let { sb.append("\nЩиток: ").append(it.toString(1)).append("\n") }
        return sb.toString()
    }

    private fun showResults() { tvHead.text = "Результаты"; tvBig.text = "${steps.count { results.has(it.name) }}/${steps.size} шагов"; tvInfo.text = summary() }

    private fun share() {
        val txt = summary() + "\n\nJSON:\n" + results.toString()
        try { File(getExternalFilesDir(null), "capture_master.json").writeText(results.toString(1)) } catch (_: Exception) {}
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, txt) }, "Отправить результаты"))
    }
}
