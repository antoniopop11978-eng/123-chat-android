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
            if (rateOk) { val r = pid(out, inp, 0x5E); if (r != null) direct = (r[0] * 256 + r[1]) / 20.0 else rateOk = false }
            if (direct == null && mafOk) { val r = pid(out, inp, 0x10); if (r != null) mafGs = (r[0] * 256 + r[1]) / 100.0 else mafOk = false }
            if (direct == null && mafGs == null) {
                pid(out, inp, 0x0B)?.let { map = it[0].toDouble() }
                if (n % 5 == 0) pid(out, inp, 0x0F)?.let { iat = it[0] - 40.0 }
                if (map > 0) mafGs = rpm * map / (iat + 273.15) / 120.0 * DISP_L * VE * 28.97 / 8.314
            }
            if (n % 2 == 0) pid(out, inp, 0x11)?.let { thr = it[0] * 100.0 / 255 }
            if (rpm > 300 && (direct != null || mafGs != null)) {
                val raw = direct ?: (mafGs!! * 3600.0 / (14.7 * 745.0))      // л/ч
                val cut = thr < 2.0 && rpm > 1100 && speed > 10                 // газ отпущен на ходу = отсечка
                val v = if (cut) 0.0 else raw
                lphS += (v - lphS) * (if (v > lphS) 0.7 else 0.4)               // быстро вверх при газе, плавнее вниз
                o.put("lph", if (cut) 0.0 else lphS)
                o.put("l100", if (speed > 10) lphS / speed * 100 else JSONObject.NULL)
            }
            // средний — за всю поездку, включая холостой ход
            avgL += lphS * dt; avgKm += speed * dt
            if (avgKm > 0.2) o.put("avg", avgL / avgKm * 100)
            if (n % 10 == 0) {
                pid(out, inp, 0x05)?.let { o.put("temp", it[0] - 40) }
                pid(out, inp, 0x2F)?.let { a ->
                    val now = System.currentTimeMillis()
                    fuelHist.addLast(now to a[0] * 100.0 / 255)
                    while (fuelHist.isNotEmpty() && now - fuelHist.first().first > 20000) fuelHist.removeFirst()
                    val pct = fuelHist.map { it.second }.average()
                    o.put("fuel", pct / 100); o.put("fuelL", pct * tankL / 100)
                }
            }
            if (n % 50 == 0) pid(out, inp, 0x46)?.let { o.put("ambient", it[0] - 40) }
            if (n % 3 == 0) pid(out, inp, 0x04)?.let { o.put("load", it[0] * 100.0 / 255) }
            if (n % 20 == 0) pid(out, inp, 0x42)?.let { o.put("volt", (it[0] * 256 + it[1]) / 1000.0) }
            if (n % 20 == 5 && oilOk) { val r = pid(out, inp, 0x5C); if (r != null) o.put("oil", r[0] - 40) else oilOk = false }
            if (o.length() > 0) feed(o)
            n++
        }
    }
}
