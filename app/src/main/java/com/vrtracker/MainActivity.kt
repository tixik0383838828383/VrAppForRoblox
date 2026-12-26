package com.vrtracker

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.google.ar.core.ArCoreApk

class MainActivity : Activity() {
    private lateinit var status: TextView
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        fun button(text: String, action: () -> Unit) {
            box.addView(Button(this).apply { this.text = text; setOnClickListener { action() } })
        }
        button("Старт") { start() }
        button("Стоп") { stopService(Intent(this, TrackerService::class.java)) }
        button("Разрешить значок поверх игры") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        val prefs = getSharedPreferences("s", MODE_PRIVATE)
        val mode = Button(this)
        fun label() {
            mode.text = if (prefs.getBoolean("stand", false))
                "Режим: телефон стоит напротив (всё тело, фронтальная камера)"
            else "Режим: телефон на голове (поворот и руки)"
        }
        label()
        mode.setOnClickListener {
            prefs.edit().putBoolean("stand", !prefs.getBoolean("stand", false)).apply()
            label()
            stopService(Intent(this, TrackerService::class.java))
        }
        box.addView(mode)
        val arcore = Button(this)
        fun arLabel() {
            arcore.text = if (prefs.getBoolean("arcore", false))
                "ARCore: включён (ходьба по комнате, нагружает телефон)"
            else "ARCore: выключен (легче для телефона)"
        }
        arLabel()
        arcore.setOnClickListener {
            prefs.edit().putBoolean("arcore", !prefs.getBoolean("arcore", false)).apply()
            arLabel()
            stopService(Intent(this, TrackerService::class.java))
        }
        box.addView(arcore)
        fun restartButton(label: () -> String, change: () -> Unit) {
            val b = Button(this)
            b.text = label()
            b.setOnClickListener {
                change()
                b.text = label()
                stopService(Intent(this, TrackerService::class.java))
            }
            box.addView(b)
        }
        val fpsText = TextView(this).apply { textSize = 16f; setPadding(16, 24, 16, 0) }
        fun fpsLabel(v: Int) {
            fpsText.text = "Кадров в секунду для рук и тела: $v (больше: плавнее, но греется)"
        }
        val bar = SeekBar(this)
        bar.max = 25
        bar.progress = prefs.getInt("fps", 12) - 5
        fpsLabel(bar.progress + 5)
        bar.setPadding(48, 24, 48, 24)
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) = fpsLabel(p + 5)
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {
                prefs.edit().putInt("fps", s.progress + 5).apply()
                stopService(Intent(this@MainActivity, TrackerService::class.java))
            }
        })
        box.addView(fpsText)
        box.addView(bar)
        restartButton({
            if (prefs.getBoolean("swap", false)) "Руки: поменяны местами" else "Руки: обычные"
        }) { prefs.edit().putBoolean("swap", !prefs.getBoolean("swap", false)).apply() }
        button("Не усыплять приложение (важно)") {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
        status = TextView(this).apply { textSize = 16f; setPadding(0, 32, 0, 32) }
        box.addView(status)
        box.addView(TextView(this).apply {
            text = "1. Разреши значок поверх игры.\n2. Нажми «Старт», разреши камеру.\n" +
                "3. Открой Roblox, запусти мувсет Sub Rosa VR и нажми «VR».\n" +
                "4. Значок внизу показывает углы поворота и что видит камера.\n" +
                "После любой настройки снова нажми «Старт»."
        })
        setContentView(ScrollView(this).apply { addView(box) })
    }

    private fun start() {
        val need = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(missing.toTypedArray(), 1)
            return
        }
        try {
            if (ArCoreApk.getInstance().requestInstall(this, true) == ArCoreApk.InstallStatus.INSTALL_REQUESTED) return
        } catch (_: Exception) {
            // без ARCore останется гироскоп
        }
        startForegroundService(Intent(this, TrackerService::class.java))
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) start()
    }

    private val refresh = object : Runnable {
        override fun run() {
            status.text = TrackerService.status + "\n\nЖурнал:\n" + Journal.read(this@MainActivity)
            handler.postDelayed(this, 500)
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }
}
