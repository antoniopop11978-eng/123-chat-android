package ru.kaptur.dash

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothSocket
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlin.math.sin

/** Текущие показания. Пишет поток OBD, читает DashView. */
object CarData {
    @Volatile var speed = 0f        // км/ч
    @Volatile var rpm = 0f          // об/мин
    @Volatile var coolant: Float? = null // °C
    @Volatile var fuel: Float? = null    // %
    @Volatile var voltage: Float? = null // В
    @Volatile var load: Float? = null    // нагрузка двигателя, %
    @Volatile var throttle: Float? = null // дроссель, %
    @Volatile var status = "Нет подключения"
    /** Передача (P/R/N/D). null — пока не знаем, показываем по скорости. Заполним после лога CAN. */
    @Volatile var gear: String? = null
}

/**
 * Клиент ELM327 по Bluetooth (SPP).
 * Опрашивает стандартные PID: 010D скорость, 010C обороты, 0105 ОЖ, 012F топливо, 0142 напряжение.
 */
class ObdClient(private val address: String) {

    private val sppUuid: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    @Volatile private var running = false
    private var socket: BluetoothSocket? = null
    private var thread: Thread? = null

    // Если ЭБУ не отдаёт PID, перестаём его спрашивать, чтобы не тормозить опрос.
    private var fuelSupported = true
    private var voltSupported = true

    fun start() {
        running = true
        thread = Thread { loop() }.apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        try { socket?.close() } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        while (running) {
            try {
                CarData.status = "Подключение…"
                val dev = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address)
                val s = dev.createRfcommSocketToServiceRecord(sppUuid)
                socket = s
                s.connect()
                val inp = s.inputStream
                val out = s.outputStream

                for (cmd in listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATH0", "ATSP0")) {
                    send(out, inp, cmd, if (cmd == "ATZ") 3000 else 1500)
                }
                CarData.status = "OK"

                var tick = 0
                while (running) {
                    query(out, inp, "0D")?.let { CarData.speed = it[0].toFloat() }
                    query(out, inp, "0C")?.let { if (it.size >= 2) CarData.rpm = (it[0] * 256 + it[1]) / 4f }
                    if (tick % 2 == 0) {
                        query(out, inp, "04")?.let { CarData.load = it[0] * 100f / 255f }
                        query(out, inp, "11")?.let { CarData.throttle = it[0] * 100f / 255f }
                    }
                    // Медленные параметры раз в ~10 циклов
                    if (tick % 10 == 0) {
                        query(out, inp, "05")?.let { CarData.coolant = it[0] - 40f }
                        if (fuelSupported) {
                            val f = query(out, inp, "2F")
                            if (f == null) fuelSupported = false else CarData.fuel = f[0] * 100f / 255f
                        }
                        if (voltSupported) {
                            val v = query(out, inp, "42")
                            if (v == null || v.size < 2) voltSupported = false
                            else CarData.voltage = (v[0] * 256 + v[1]) / 1000f
                        }
                    }
                    tick++
                }
            } catch (e: Exception) {
                CarData.status = "Ошибка: ${e.message ?: e.javaClass.simpleName}"
                try { socket?.close() } catch (_: Exception) {}
                if (running) Thread.sleep(3000) // переподключение
            }
        }
    }

    /** Отправить команду и прочитать ответ до приглашения '>'. */
    private fun send(out: OutputStream, inp: InputStream, cmd: String, timeoutMs: Long = 1000): String {
        out.write((cmd + "\r").toByteArray())
        out.flush()
        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (inp.available() > 0) {
                val c = inp.read()
                if (c < 0) throw java.io.IOException("Поток закрыт")
                if (c.toChar() == '>') break
                sb.append(c.toChar())
            } else {
                Thread.sleep(5)
            }
        }
        return sb.toString()
    }

    /** Запрос режима 01. Возвращает байты данных после "41 PID" или null. */
    private fun query(out: OutputStream, inp: InputStream, pid: String): IntArray? {
        val raw = send(out, inp, "01$pid").uppercase().replace(" ", "").replace("\r", "\n")
        for (line in raw.split("\n")) {
            val idx = line.indexOf("41$pid")
            if (idx >= 0) {
                val hex = line.substring(idx + 4)
                val bytes = hex.chunked(2).filter { it.length == 2 }.mapNotNull { it.toIntOrNull(16) }
                if (bytes.isNotEmpty()) return bytes.toIntArray()
            }
        }
        return null
    }
}

/** Демо-режим без машины: значения «катаются» сами. */
class DemoSource {
    @Volatile private var running = false

    fun start() {
        running = true
        Thread {
            val t0 = System.currentTimeMillis()
            CarData.status = "ДЕМО"
            while (running) {
                val t = (System.currentTimeMillis() - t0) / 1000.0
                val phase = (t % 12) / 12.0
                CarData.speed = (110 * (0.5 - 0.5 * kotlin.math.cos(phase * 2 * Math.PI))).toFloat()
                val gearPhase = (t % 3) / 3.0
                CarData.rpm = (1200 + 3800 * gearPhase + 300 * sin(t * 3)).toFloat()
                CarData.coolant = 88f + (sin(t / 10) * 2).toFloat()
                CarData.fuel = 62f
                CarData.voltage = 14.1f
                CarData.load = (20 + 60 * gearPhase).toFloat()
                CarData.throttle = (10 + 50 * gearPhase).toFloat()
                Thread.sleep(50)
            }
        }.apply { isDaemon = true; start() }
    }

    fun stop() { running = false }
}
