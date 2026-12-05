package ru.kaptur.dash

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothSocket
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Приборка: WebView с index.html + чтение ELM327 по Bluetooth.
 * Только ЧТЕНИЕ: шлём стандартные OBD-запросы режима 01.
 * ELM должен быть сопряжён в настройках Bluetooth (имя содержит OBD / ELM / V-LINK / Vgate).
 */
class MainActivity : Activity() {
    private lateinit var web: WebView
    @Volatile private var running = true
    private val spp: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    private val tankL = 52.0
    private val DISP_L = 1.598   // объём двигателя, л (1.6). Для 1.3 TCe поставь 1.332
    private val VE = 0.85        // наполнение, подстрой по реальной заправке
    private var speed = 0.0; private var rpm = 0.0; private var map = 0.0; private var iat = 20.0
    private var oilOk = true; private var mafOk = true; private var rateOk = true; private var thr = 0.0; private var lphS = 0.0; private var avgL = 0.0; private var avgKm = 0.0; private var lastT = 0L
    private fun dtH(): Double { val now = System.currentTimeMillis(); val d = if (lastT == 0L) 0.0 else (now - lastT) / 3600000.0; lastT = now; return d }
    private val fuelHist = ArrayDeque<Pair<Long, Double>>()
    private var rateFail = 0; private var mafFail = 0; private var thrMin = 100.0; private var src = "—"
    private var thrAt = 0L; private var loadV: Double? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(v: WebView?, url: String?) { pushStatus() }
        }
        web.setOnLongClickListener { longMenu(); true }
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
        // статус повторяем раз в 2 с, чтобы он точно был виден
        thread { while (running) { Thread.sleep(2000); pushStatus() } }

        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1)
        } else startObd()
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, r: IntArray) {
        if (r.isNotEmpty() && r[0] == PackageManager.PERMISSION_GRANTED) startObd()
        else status("нет разрешения Bluetooth")
    }

    override fun onDestroy() { running = false; super.onDestroy() }

    // Capture Master забирает ELM себе: на это время приборка отпускает соединение
    @Volatile private var paused = false
    override fun onPause() { paused = true; try { curSock?.close() } catch (_: Exception) {}; super.onPause() }
    override fun onResume() { paused = false; super.onResume() }

    private fun longMenu() {
        AlertDialog.Builder(this).setItems(arrayOf("Выбрать ELM327", "Capture Master — поиск сигналов CAN")) { _, i ->
            if (i == 0) pickDevice() else startActivity(android.content.Intent(this, CaptureActivity::class.java))
        }.show()
    }

    @Volatile private var lastStatus = "запуск…"
    private fun pushStatus() = runOnUiThread {
        web.evaluateJavascript("window.dashStatus && window.dashStatus(${JSONObject.quote(lastStatus)})", null)
    }
    private fun status(t: String) { lastStatus = t; pushStatus() }
    private val prefs by lazy { getSharedPreferences("dash", MODE_PRIVATE) }
    @Volatile private var curSock: BluetoothSocket? = null

    /** Долгое нажатие — выбрать ELM327 из списка сопряжённых устройств. */
    @SuppressLint("MissingPermission")
    private fun pickDevice() {
        val ad = BluetoothAdapter.getDefaultAdapter() ?: return
        val list = try { ad.bondedDevices.toList() } catch (e: SecurityException) { status("нет разрешения Bluetooth"); return }
        if (list.isEmpty()) { Toast.makeText(this, "Нет сопряжённых устройств. Сопряги ELM327 в настройках Bluetooth", Toast.LENGTH_LONG).show(); return }
        val names = list.map { "${it.name ?: "без имени"}\n${it.address}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Выбери ELM327")
            .setItems(names) { _, i ->
                prefs.edit().putString("mac", list[i].address).apply()
                status("выбран ${list[i].name}, подключаюсь…")
                try { curSock?.close() } catch (_: Exception) {}
            }.show()
    }
    private fun feed(o: JSONObject) = runOnUiThread {
        web.evaluateJavascript("window.feed && window.feed($o)", null)
    }

    @SuppressLint("MissingPermission")
    private fun startObd() = thread {
        while (running) {
            if (paused) { Thread.sleep(500); continue }
            var sock: BluetoothSocket? = null
            try {
                val ad = BluetoothAdapter.getDefaultAdapter()
                if (ad == null) { status("нет Bluetooth"); return@thread }
                val bonded = ad.bondedDevices
                val mac = prefs.getString("mac", null)
                val dev: BluetoothDevice? = bonded.firstOrNull { it.address == mac } ?: bonded.firstOrNull { d ->
                    val n = (d.name ?: "").uppercase()
                    listOf("OBD", "ELM", "V-LINK", "VLINK", "VGATE", "ICAR", "KONNWEI", "VIECAR", "CHX", "OBDLINK").any { n.contains(it) }
                }
                if (dev == null) { status("ELM не найден — зажми экран и выбери его из списка"); Thread.sleep(3000); continue }
                status("подключаюсь к ${dev.name}…")
                try { ad.cancelDiscovery() } catch (_: SecurityException) {}  // на Android 12+ требует отдельное разрешение — не нужно
                sock = connectWithFallback(dev)
                curSock = sock
                val inp = sock.inputStream; val out = sock.outputStream
                for (c in listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATH0", "ATSP0")) { cmd(out, inp, c, if (c == "ATZ") 3000 else 1500); Thread.sleep(100) }
                status("ELM подключён, жду данные (включи зажигание)")
                loop(out, inp)
            } catch (e: Exception) {
                status("нет связи с ELM (${e.javaClass.simpleName}: ${(e.message ?: "").take(60)}). Закрой Car Scanner. Зажми экран — выбрать ELM")
                try { sock?.close() } catch (_: Exception) {}
                Thread.sleep(3000)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectWithFallback(dev: BluetoothDevice): BluetoothSocket {
        val tries = listOf<() -> BluetoothSocket>(
            { dev.createRfcommSocketToServiceRecord(spp) },
            { dev.createInsecureRfcommSocketToServiceRecord(spp) },
            { dev.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType).invoke(dev, 1) as BluetoothSocket }
        )
        var last: Exception? = null
        for (mk in tries) {
            try {
                val sk = mk()
                val ok = arrayOf(false)
                val t = thread { try { sk.connect(); ok[0] = true } catch (_: Exception) {} }
                t.join(8000)
                if (ok[0]) return sk
                try { sk.close() } catch (_: Exception) {}
                last = Exception("таймаут")
            } catch (e: Exception) { last = e }
        }
        throw last ?: Exception("не подключился")
    }

    private fun cmd(out: OutputStream, inp: InputStream, c: String, timeoutMs: Long = 1500): String {
        out.write((c + "\r").toByteArray()); out.flush()
        val sb = StringBuilder(); val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            if (inp.available() > 0) {
                val ch = inp.read().toChar()
                if (ch == '>') break
                sb.append(ch)
            } else Thread.sleep(5)
        }
        return sb.toString()
    }

    private fun pid(out: OutputStream, inp: InputStream, p: Int): IntArray? {
        val r = cmd(out, inp, "01%02X".format(p)).replace("\r", "").replace(" ", "")
        val k = r.indexOf("41%02X".format(p)); if (k < 0) return null
        val h = r.substring(k + 4)
        return try {
            intArrayOf(h.substring(0, 2).toInt(16), if (h.length >= 4) h.substring(2, 4).toInt(16) else 0)
        } catch (e: Exception) { null }
    }

    // ---------- CAN: прослушка кадров Kaptur (найдены Capture Master) ----------
    @Volatile private var canOk = true
    private var canErr = 0
    private var canTemp = false; private var canFuel = false; private var lowOn = false
    private val lastRaw = HashMap<Int, IntArray>()
    private var lastSel = ""
    // самообучение руля: упоры — по крайним значениям, середина — среднее при езде быстрее 40 км/ч (почти всегда прямо)
    private var stMin = Int.MAX_VALUE; private var stMax = Int.MIN_VALUE; private var stMid = Double.NaN; private var stN = 0
    private fun steerNorm(r: Int): Double? {
        if (stMid.isNaN()) { stMin = prefs.getInt("stMin", Int.MAX_VALUE); stMax = prefs.getInt("stMax", Int.MIN_VALUE)
            stMid = prefs.getFloat("stMid", Float.NaN).toDouble(); if (stMid.isNaN()) stMid = -1e9 }
        if (r < stMin) stMin = r; if (r > stMax) stMax = r
        if (speed > 40) stMid = if (stMid < -1e8) r.toDouble() else stMid + (r - stMid) * 0.02
        if (++stN % 30 == 0) prefs.edit().putInt("stMin", stMin).putInt("stMax", stMax).putFloat("stMid", stMid.toFloat()).apply()
        val mid = if (stMid < -1e8) (stMin + stMax) / 2.0 else stMid
        val left = mid - stMin; val right = stMax - mid
        if (left < 50 || right < 50) return null                            // ещё не видели упоров — не врём
        return if (r >= mid) ((r - mid) / right).coerceAtMost(1.0) else ((r - mid) / left).coerceAtLeast(-1.0)
    }

    /** Слушать шину с фильтром, пока не увидим все need или не выйдет время. Возвращает последний кадр по каждому ID. */
    private fun mon(out: OutputStream, inp: InputStream, filt: Int, mask: Int, maxMs: Long, need: Set<Int>): Map<Int, IntArray> {
        val got = HashMap<Int, IntArray>()
        cmd(out, inp, "ATCF%03X".format(filt), 500); cmd(out, inp, "ATCM%03X".format(mask), 500)
        out.write("ATMA\r".toByteArray()); out.flush()
        val line = StringBuilder(); val t0 = System.currentTimeMillis(); var prompt = false
        fun parse() {
            val t = line.toString().replace(" ", "").trim(); line.setLength(0)
            if (t.length < 5 || t.length % 2 == 0 || !t.all { it in "0123456789ABCDEFabcdef" }) return
            val id = t.substring(0, 3).toInt(16); val nb = (t.length - 3) / 2
            if (nb in 1..8) got[id] = IntArray(nb) { t.substring(3 + it * 2, 5 + it * 2).toInt(16) }
        }
        while (System.currentTimeMillis() - t0 < maxMs && !got.keys.containsAll(need)) {
            if (inp.available() > 0) {
                val ch = inp.read().toChar()
                if (ch == '>') { prompt = true; break }
                if (ch == '\r' || ch == '\n') parse() else line.append(ch)
            } else Thread.sleep(2)
        }
        if (!prompt) {
            out.write("\r".toByteArray()); out.flush()
            val t1 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t1 < 500) {
                if (inp.available() > 0) { val ch = inp.read().toChar(); if (ch == '>') break; if (ch == '\r' || ch == '\n') parse() else line.append(ch) } else Thread.sleep(2)
            }
        }
        return got
    }

    private fun bit(m: Map<Int, IntArray>, id: Int, b: Int, mask: Int): Boolean? = m[id]?.let { if (b < it.size) (it[b] and mask) != 0 else null }

    private fun canPhase(out: OutputStream, inp: InputStream, o: JSONObject, n: Int) {
        cmd(out, inp, "ATH1", 500); cmd(out, inp, "ATCAF0", 500)
        val m = HashMap<Int, IntArray>()
        m.putAll(mon(out, inp, 0x300, 0x700, 350, setOf(0x350, 0x3F7, 0x303, 0x392)))
        m.putAll(mon(out, inp, 0x500, 0x700, 250, setOf(0x563, 0x564, 0x5D7, 0x5DA, 0x5DE)))
        if (n % 2 == 0) { m.putAll(mon(out, inp, 0x211, 0x7FF, 200, setOf(0x211))); m.putAll(mon(out, inp, 0x4F8, 0x7FF, 300, setOf(0x4F8))) }
        if (n % 3 == 0) m.putAll(mon(out, inp, 0x66A, 0x7FF, 500, setOf(0x66A)))
        // руль: на заднем ходу — каждый круг (линии траектории), иначе изредка — для самообучения середины
        if (lastSel == "R" || n % 5 == 0) m.putAll(mon(out, inp, 0x0C6, 0x7FF, 150, setOf(0x0C6)))
        if (n % 15 == 0) m.putAll(mon(out, inp, 0x600, 0x700, 3500, setOf(0x666, 0x699, 0x6FB)))
        cmd(out, inp, "ATCF000", 500); cmd(out, inp, "ATCM000", 500); cmd(out, inp, "ATAR", 500)
        cmd(out, inp, "ATCAF1", 500); cmd(out, inp, "ATH0", 500)
        if (m.isEmpty()) { canErr++; if (canErr > 8) canOk = false; return }
        canErr = 0
        m[0x350]?.let { d ->
            if (d.size >= 8) {
                val hz = d[7] and 0x10 != 0
                o.put("left", hz || d[5] and 0x01 != 0); o.put("right", hz || d[5] and 0x02 != 0)
                o.put("brake", d[5] and 0x40 != 0)
                val doors = ArrayList<String>()
                if (d[6] and 0x20 != 0) doors.add("водитель"); if (d[6] and 0x08 != 0) doors.add("пассажир")
                if (d[7] and 0x08 != 0) doors.add("задняя лев."); if (d[7] and 0x02 != 0) doors.add("задняя пр.")
                if (d[4] and 0x08 != 0) doors.add("багажник"); if (d[6] and 0x40 != 0) doors.add("капот")
                o.put("door", doors.isNotEmpty()); o.put("doors", doors.joinToString(", "))
                // по отдельности — для схемы дверей на приборке
                o.put("dFL", d[6] and 0x20 != 0); o.put("dFR", d[6] and 0x08 != 0)
                o.put("dRL", d[7] and 0x08 != 0); o.put("dRR", d[7] and 0x02 != 0)
                o.put("trunk", d[4] and 0x08 != 0); o.put("hood", d[6] and 0x40 != 0)
            }
        }
        m[0x3F7]?.let { d -> when (d[0]) { 0x08 -> "P"; 0x10 -> "R"; 0x18 -> "N"; 0x20 -> "D"; else -> if (d[0] > 0x20) "D" else null }?.let { o.put("sel", it); lastSel = it }; o.put("selRaw", d[0]) }
        // угол руля: 0C6 байты 1–2 (байт 2 старший, со знаком). Масштаб и середина — самообучение
        m[0x0C6]?.let { d -> if (d.size >= 3) { var r = (d[2] shl 8) or d[1]; if (r > 32767) r -= 65536; o.put("steerRaw", r); steerNorm(r)?.let { o.put("steer", it) } } }
        bit(m, 0x5DE, 0, 0x10)?.let { o.put("fogR", it) }
        bit(m, 0x5DE, 7, 0x01)?.let { o.put("eco", it) }
        // дальний: оба бита 0x08 и 0x20 вместе и только при включённом свете (один бит 0x08 горел постоянно)
        m[0x563]?.let { d -> o.put("high", (d[0] and 0x28) == 0x28 && (m[0x211]?.let { it.size >= 6 && it[5] and 0x08 != 0 } ?: lowOn)) }
        // круиз/ограничитель: 66A байт 0 — 0x20 выкл, 0x25 круиз, 0x22 ограничитель (найдено Capture Master)
        m[0x66A]?.let { d -> o.put("cruise", when (d[0] and 0x07) { 5 -> "cruise"; 2 -> "limit"; else -> "off" }) }
        // сырые байты для диагностики (дальний, топливо, круиз) — держим последние, т.к. часть кадров читается не каждый цикл
        m.forEach { (id, d) -> lastRaw[id] = d }
        fun hx(id: Int, vararg bs: Int) = lastRaw[id]?.let { d -> bs.joinToString("") { b -> if (b < d.size) "%02X".format(d[b]) else "--" } } ?: "--"
        status("CAN ✓ 563:${hx(0x563, 0, 1)} 211:${hx(0x211, 5, 6)} 66A:${hx(0x66A, 0)} 303:${hx(0x303, 1)} 0C6:${hx(0x0C6, 0, 1, 2)} 6FB:${hx(0x6FB, 0, 1, 2, 3)} $src др${if (System.currentTimeMillis() - thrAt < 3000) thr.toInt().toString() else "—"}")
        m[0x5DA]?.let { o.put("temp", it[0] - 40); canTemp = true }
        m[0x5D7]?.let { d -> if (d.size >= 6) { val v = (d[2].toLong() shl 24) or (d[3].toLong() shl 16) or (d[4].toLong() shl 8) or d[5].toLong(); if (v > 0) o.put("odo", v / 1600.0) } }
        m[0x211]?.let { d -> if (d.size >= 6) { o.put("park", d[5] and 0x20 != 0); lowOn = d[5] and 0x08 != 0; o.put("low", lowOn) } }
        bit(m, 0x4F8, 0, 0x08)?.let { o.put("hand", it) }
        bit(m, 0x666, 0, 0x04)?.let { o.put("espOff", !it) }
        bit(m, 0x699, 0, 0x10)?.let { o.put("defrost", it) }
        bit(m, 0x699, 6, 0x02)?.let { o.put("ac", it) }
        // обогрев руля: 303 байт 1 бит 0x08, инвертирован (0 = включён) — Capture Master
        m[0x303]?.let { d -> if (d.size > 1) o.put("wheelHeat", d[1] and 0x08 == 0) }
        bit(m, 0x392, 2, 0x02)?.let { o.put("wsHeat", it) }   // обогрев лобового
        m[0x6FB]?.let { val l = it[0] / 2.0; o.put("fuelL", l); o.put("fuel", l / tankL); canFuel = true }
    }

    private fun loop(out: OutputStream, inp: InputStream) {
        var n = 0
        while (running && !paused) {
            val o = JSONObject()
            pid(out, inp, 0x0D)?.let { o.put("speed", it[0]); speed = it[0].toDouble() }
            pid(out, inp, 0x0C)?.let { o.put("rpm", (it[0] * 256 + it[1]) / 4.0); rpm = (it[0] * 256 + it[1]) / 4.0 }
            // экономайзер: сначала MAF (0x10), если ЭБУ его не отдаёт — расчёт по MAP/IAT (1.6 H4M)
            val dt = dtH()
            var mafGs: Double? = null
            var direct: Double? = null                                          // PID 0x5E — расход топлива л/ч прямо от ЭБУ
            // источник отключаем только после 5 неответов подряд (раньше хватало одного сбоя — и до перезапуска считалось по оценке)
            if (rateOk) { val r = pid(out, inp, 0x5E); if (r != null) { direct = (r[0] * 256 + r[1]) / 20.0; rateFail = 0 } else if (++rateFail >= 5) rateOk = false }
            if (direct == null && mafOk) { val r = pid(out, inp, 0x10); if (r != null) { mafGs = (r[0] * 256 + r[1]) / 100.0; mafFail = 0 } else if (++mafFail >= 5) mafOk = false }
            src = when { direct != null -> "5E"; mafGs != null -> "MAF"; else -> "MAP" }
            if (direct == null && mafGs == null) {
                pid(out, inp, 0x0B)?.let { map = it[0].toDouble() }
                if (n % 5 == 0) pid(out, inp, 0x0F)?.let { iat = it[0] - 40.0 }
                if (map > 0) mafGs = rpm * map / (iat + 273.15) / 120.0 * DISP_L * VE * 28.97 / 8.314
            }
            if (n % 2 == 0) pid(out, inp, 0x11)?.let { thr = it[0] * 100.0 / 255; thrAt = System.currentTimeMillis(); if (rpm > 500 && thr < thrMin) thrMin = thr }
            if (n % 3 == 0) pid(out, inp, 0x04)?.let { loadV = it[0] * 100.0 / 255; o.put("load", loadV) }
            var v = 0.0
            if (rpm > 300 && (direct != null || mafGs != null)) {
                val raw = direct ?: (mafGs!! * 3600.0 / (14.7 * 745.0))      // л/ч
                // отсечка: газ отпущен на ходу. Только если дроссель реально отвечает (иначе thr навсегда 0 и расход
                // на ходу всегда обнулялся — отсюда «2 л/100»), плюс низкая расчётная нагрузка как подтверждение
                val thrFresh = System.currentTimeMillis() - thrAt < 3000
                val cut = thrFresh && thr < thrMin + 1.5 && (loadV ?: 0.0) < 25.0 && rpm > 1100 && speed > 10
                v = if (cut) 0.0 else raw
                lphS += (v - lphS) * 0.5                                        // одинаково вверх и вниз — без завышения
                o.put("lph", if (cut) 0.0 else lphS)
                o.put("l100", if (speed > 10) lphS / speed * 100 else JSONObject.NULL)
            }
            // средний — за всю поездку, включая холостой ход; копим несглаженное значение
            avgL += v * dt; avgKm += speed * dt
            if (avgKm > 0.2) o.put("avg", avgL / avgKm * 100)
            if (n % 10 == 0) {
                if (!canTemp) pid(out, inp, 0x05)?.let { o.put("temp", it[0] - 40) }
                if (!canFuel) pid(out, inp, 0x2F)?.let { a ->
                    val now = System.currentTimeMillis()
                    fuelHist.addLast(now to a[0] * 100.0 / 255)
                    while (fuelHist.isNotEmpty() && now - fuelHist.first().first > 20000) fuelHist.removeFirst()
                    val pct = fuelHist.map { it.second }.average()
                    o.put("fuel", pct / 100); o.put("fuelL", pct * tankL / 100)
                }
            }
            if (canOk) try { canPhase(out, inp, o, n) } catch (e: Exception) { canErr++; if (canErr > 5) canOk = false }
            if (n % 50 == 0) pid(out, inp, 0x46)?.let { o.put("ambient", it[0] - 40) }
            if (n % 20 == 0) pid(out, inp, 0x42)?.let { o.put("volt", (it[0] * 256 + it[1]) / 1000.0) }
            if (n % 20 == 5 && oilOk) { val r = pid(out, inp, 0x5C); if (r != null) o.put("oil", r[0] - 40) else oilOk = false }
            if (o.length() > 0) feed(o)
            n++
        }
    }
}
