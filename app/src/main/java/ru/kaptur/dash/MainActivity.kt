package ru.kaptur.dash

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Toast

/**
 * Тап по экрану — COMFORT/SPORT.
 * Долгое нажатие — меню: выбрать адаптер / демо-режим.
 */
class MainActivity : Activity() {

    private lateinit var dash: DashView
    private var obd: ObdClient? = null
    private var demo: DemoSource? = null
    private val prefs by lazy { getSharedPreferences("dash", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        dash = DashView(this)
        setContentView(dash)
        hideSystemUi()

        dash.mode = if (prefs.getBoolean("sport", false)) DashView.Mode.SPORT else DashView.Mode.COMFORT
        dash.setOnClickListener {
            dash.mode = if (dash.mode == DashView.Mode.SPORT) DashView.Mode.COMFORT else DashView.Mode.SPORT
            prefs.edit().putBoolean("sport", dash.mode == DashView.Mode.SPORT).apply()
        }
        dash.setOnLongClickListener { showMenu(); true }

        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1)
        } else {
            startSource()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        startSource()
    }

    private fun startSource() {
        stopAll()
        if (prefs.getBoolean("demo", false)) {
            demo = DemoSource().also { it.start() }
            return
        }
        val addr = prefs.getString("addr", null)
        if (addr == null) pickDevice() else obd = ObdClient(addr).also { it.start() }
    }

    private fun stopAll() {
        obd?.stop(); obd = null
        demo?.stop(); demo = null
    }

    private fun showMenu() {
        val items = arrayOf("Выбрать OBD-адаптер", "Демо-режим (без машины)")
        AlertDialog.Builder(this)
            .setTitle("Настройки")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> { prefs.edit().putBoolean("demo", false).apply(); pickDevice() }
                    1 -> { prefs.edit().putBoolean("demo", true).apply(); startSource() }
                }
            }.show()
    }

    @SuppressLint("MissingPermission")
    private fun pickDevice() {
        val bt = BluetoothAdapter.getDefaultAdapter()
        if (bt == null || !bt.isEnabled) {
            Toast.makeText(this, "Включи Bluetooth и спарь адаптер (PIN 1234 или 0000)", Toast.LENGTH_LONG).show()
            return
        }
        val devices = try { bt.bondedDevices.toList() } catch (e: SecurityException) { emptyList() }
        if (devices.isEmpty()) {
            Toast.makeText(this, "Нет сопряжённых устройств. Спарь OBD-адаптер в настройках Bluetooth.", Toast.LENGTH_LONG).show()
            return
        }
        val names = devices.map { "${it.name ?: "?"}\n${it.address}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("OBD-адаптер")
            .setItems(names) { _, i ->
                prefs.edit().putString("addr", devices[i].address).putBoolean("demo", false).apply()
                startSource()
            }.show()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    override fun onDestroy() {
        stopAll()
        super.onDestroy()
    }
}
