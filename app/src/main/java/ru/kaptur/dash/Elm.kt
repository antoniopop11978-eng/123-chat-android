package ru.kaptur.dash

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlin.concurrent.thread

/**
 * ELM327: подключение и прослушка CAN. Только ЧТЕНИЕ:
 * мониторинг (ATMA), запросы OBD режима 01 и UDS 0x22 (ReadDataByIdentifier).
 */
class Elm(private val sock: BluetoothSocket) {
    private val inp: InputStream = sock.inputStream
    private val out: OutputStream = sock.outputStream
    var protoOk = false

    fun close() { try { sock.close() } catch (_: Exception) {} }

    fun cmd(c: String, timeoutMs: Long = 1500): String {
        out.write((c + "\r").toByteArray()); out.flush()
        val sb = StringBuilder(); val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            if (inp.available() > 0) {
                val ch = inp.read().toChar()
                if (ch == '>') break
                sb.append(ch)
            } else Thread.sleep(3)
        }
        return sb.toString()
    }

    fun setup() {
        cmd("ATZ", 3000); Thread.sleep(200)
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH1", "ATD0", "ATSP6", "ATCAF0")) cmd(c)
        protoOk = true
    }

    /** Слушать шину ms миллисекунд с фильтром ID (filter/mask), отдавать каждый кадр. */
    fun monitor(filter: Int, mask: Int, ms: Long, stopWhen: (() -> Boolean)? = null, onFrame: (Int, IntArray) -> Unit) {
        cmd("ATCAF0", 600)
        cmd("ATCF%03X".format(filter), 600)
        cmd("ATCM%03X".format(mask), 600)
        val end = System.currentTimeMillis() + ms
        val line = StringBuilder()
        while (System.currentTimeMillis() < end && stopWhen?.invoke() != true) {
            out.write("ATMA\r".toByteArray()); out.flush()
            var prompt = false
            while (System.currentTimeMillis() < end && stopWhen?.invoke() != true) {
                if (inp.available() > 0) {
                    val ch = inp.read().toChar()
                    if (ch == '>') { prompt = true; break }        // BUFFER FULL / остановка — перезапустим
                    if (ch == '\r' || ch == '\n') { parse(line.toString(), onFrame); line.setLength(0) } else line.append(ch)
                } else Thread.sleep(2)
            }
            if (!prompt) {
                out.write("\r".toByteArray()); out.flush()
                val t0 = System.currentTimeMillis()
                while (System.currentTimeMillis() - t0 < 700) {
                    if (inp.available() > 0) {
                        val ch = inp.read().toChar()
                        if (ch == '>') break
                        if (ch == '\r' || ch == '\n') { parse(line.toString(), onFrame); line.setLength(0) } else line.append(ch)
                    } else Thread.sleep(2)
                }
                break
            }
        }
        parse(line.toString(), onFrame)
        cmd("ATCF000", 600); cmd("ATCM000", 600); cmd("ATAR", 600)
    }

    private fun parse(s: String, onFrame: (Int, IntArray) -> Unit) {
        val t = s.replace(" ", "").trim()
        if (t.length < 5 || t.length % 2 == 0) return            // 3 символа ID + пары байт
        if (!t.all { it in "0123456789ABCDEFabcdef" }) return
        val id = t.substring(0, 3).toInt(16)
        val n = (t.length - 3) / 2
        if (n > 8) return
        onFrame(id, IntArray(n) { t.substring(3 + it * 2, 5 + it * 2).toInt(16) })
    }

    /** OBD режим 01 — вернуть байты A,B,… или null. */
    fun pid(p: Int): IntArray? {
        val r = cmd("01%02X".format(p)).replace("\r", "").replace("\n", "").replace(" ", "")
        val k = r.indexOf("41%02X".format(p)); if (k < 0) return null
        val h = r.substring(k + 4)
        return try { IntArray(minOf(4, h.length / 2)) { h.substring(it * 2, it * 2 + 2).toInt(16) } } catch (e: Exception) { null }
    }

    fun obdMode() { cmd("ATCAF1", 600); cmd("ATSH7DF", 600); cmd("ATAR", 600) }

    /** UDS 0x22 к блоку tx/rx — только чтение. Ответ без заголовков: "62 DID ...". */
    fun udsSetup(tx: Int, rx: Int) {
        cmd("ATCAF1"); cmd("ATH0"); cmd("ATSH%03X".format(tx)); cmd("ATCRA%03X".format(rx))
        cmd("ATFCSH%03X".format(tx)); cmd("ATFCSD300000"); cmd("ATFCSM1"); cmd("ATST32")
    }
    fun udsRead(did: Int): IntArray? {
        val r = cmd("22%04X".format(did), 1200).uppercase()
        val hex = r.split('\r', '\n').map { it.replace(" ", "").trim() }.filter { it.isNotEmpty() && it.all { c -> c in "0123456789ABCDEF:" } }
        // многокадровый ответ ELM: "0:6202..." "1:...": склеиваем, отбрасывая ID и номера строк
        val sb = StringBuilder()
        for (l in hex) {
            var x = l
            if (x.contains(':')) x = x.substringAfter(':') else if (x.length > 3 && x.length % 2 == 1) x = x.substring(3)
            sb.append(x)
        }
        val s = sb.toString()
        val k = s.indexOf("62%04X".format(did)); if (k < 0) return null
        val d = s.substring(k + 6)
        return IntArray(d.length / 2) { d.substring(it * 2, it * 2 + 2).toInt(16) }
    }
    fun udsEnd() { cmd("ATH1"); cmd("ATAR"); cmd("ATST00"); cmd("ATFCSM0") }

    companion object {
        private val spp: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private val NAMES = listOf("OBD", "ELM", "V-LINK", "VLINK", "VGATE", "ICAR", "KONNWEI", "VIECAR", "CHX", "OBDLINK")

        @SuppressLint("MissingPermission")
        fun connect(ctx: Context): Elm {
            val ad = BluetoothAdapter.getDefaultAdapter() ?: throw Exception("нет Bluetooth")
            val mac = ctx.getSharedPreferences("dash", Context.MODE_PRIVATE).getString("mac", null)
            val bonded = ad.bondedDevices
            val dev: BluetoothDevice = bonded.firstOrNull { it.address == mac }
                ?: bonded.firstOrNull { d -> val n = (d.name ?: "").uppercase(); NAMES.any { n.contains(it) } }
                ?: throw Exception("ELM не найден — выбери его долгим нажатием на приборке")
            try { ad.cancelDiscovery() } catch (_: SecurityException) {}
            val tries = listOf<() -> BluetoothSocket>(
                { dev.createRfcommSocketToServiceRecord(spp) },
                { dev.createInsecureRfcommSocketToServiceRecord(spp) },
                { dev.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType).invoke(dev, 1) as BluetoothSocket }
            )
            for (mk in tries) {
                try {
                    val sk = mk(); val ok = arrayOf(false)
                    val t = thread { try { sk.connect(); ok[0] = true } catch (_: Exception) {} }
                    t.join(8000)
                    if (ok[0]) return Elm(sk)
                    try { sk.close() } catch (_: Exception) {}
                } catch (_: Exception) {}
            }
            throw Exception("не подключился к ${dev.name}")
        }
    }
}
