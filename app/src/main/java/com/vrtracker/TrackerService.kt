package com.vrtracker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.WindowManager
import android.widget.TextView
import java.util.Locale
import kotlin.math.asin
import kotlin.math.atan2

const val PORT = 28080
const val ACTION_STOP = "com.vrtracker.STOP"

/** Ориентация (радианы) и позиция (метры) головы. Y вверх, как в Roblox. */
class Pose(val yaw: Float, val pitch: Float, val roll: Float, val x: Float, val y: Float, val z: Float)

class TrackerService : Service(), SensorEventListener {
    companion object {
        @Volatile var status = "остановлен"
    }

    private var server: PoseServer? = null
    private var ar: ArTracker? = null
    private var camera: CameraSource? = null
    private var vision: Vision? = null
    private var stand = false
    private var lastTick = 0L
    private var cameraRestarted = 0L
    @Volatile private var sensorTime = 0L
    private var lastProblem = ""
    private var wake: PowerManager.WakeLock? = null
    private var overlay: TextView? = null
    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var arPose: Pose? = null
    @Volatile private var arTime = 0L
    @Volatile private var gyroPose: Pose? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (server != null) return START_NOT_STICKY

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("t", "Трекинг", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1, Intent(this, TrackerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(this, "t")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("VR-трекинг работает")
            .addAction(Notification.Action.Builder(null, "Стоп", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 30) startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        else startForeground(1, note)

        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vrtracker:run").apply { acquire(3 * 60 * 60 * 1000L) }

        val sm = getSystemService(SensorManager::class.java)
        sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        stand = getSharedPreferences("s", MODE_PRIVATE).getBoolean("stand", false)
        val prefs = getSharedPreferences("s", MODE_PRIVATE)
        if (prefs.getBoolean("running", false)) Journal.add(this, "прошлый раз система убила приложение")
        prefs.edit().putBoolean("running", true).apply()
        Journal.add(this, "старт")
        val v = newVision()
        vision = v
        val useAr = !stand && getSharedPreferences("s", MODE_PRIVATE).getBoolean("arcore", false)
        if (!useAr) {
            startCamera()
        } else {
            ar = ArTracker(applicationContext, { m ->
                // m: столбцы = вправо, вверх, назад, позиция (мир ARCore, Y вверх)
                arPose = pose(m[0], m[1], m[2], m[4], m[5], m[6], -m[8], -m[9], -m[10], m[12], m[13], m[14])
                arTime = SystemClock.elapsedRealtime()
            }, { vision?.wants() == true }, { vision?.submit(it, rotationDegrees(90, false)) }, { handler.post { if (server != null) startCamera() } })
                .also { it.start() }
        }
        server = PoseServer(PORT, ::json).also { it.start() }
        showOverlay()
        handler.post(refresh)
        return START_NOT_STICKY
    }

    private fun displayDegrees() =
        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).rotation * 90

    /** На сколько градусов повернуть кадр сенсора, чтобы он стоял «как на экране». */
    private fun rotationDegrees(sensor: Int, front: Boolean) =
        if (front) (sensor + displayDegrees()) % 360 else (sensor - displayDegrees() + 360) % 360

    private fun newVision() = Vision(applicationContext, stand) {
        val p = gyroPose
        // наклон камеры: у фронтальной знак обратный
        if (p == null) 0f else if (stand) -p.pitch else p.pitch
    }

    private fun startCamera() {
        camera?.stop()
        camera = CameraSource(applicationContext, stand, { vision?.wants() == true }) { frame, sensor ->
            vision?.submit(frame, rotationDegrees(sensor, stand))
        }.also { it.start() }
    }

    /** Следит, чтобы камера, распознавание и гироскоп не умирали молча. */
    private fun watchdog() {
        val now = SystemClock.elapsedRealtime()
        if (lastTick != 0L && now - lastTick > 5000) {
            Journal.add(this, "система замораживала приложение на ${(now - lastTick) / 1000} с")
        }
        lastTick = now
        val c = camera
        if (c != null && now - c.lastFrame > 4000 && now - cameraRestarted > 8000) {
            Journal.add(this, "камера молчит (${c.status}), открываю заново")
            cameraRestarted = now
            startCamera()
        }
        if (vision?.stuck() == true) {
            Journal.add(this, "распознавание зависло, перезапускаю")
            vision = newVision()
        }
        val seen = vision?.seen ?: ""
        if (seen.startsWith("ошибка") && seen != lastProblem) {
            lastProblem = seen
            Journal.add(this, seen)
        }
        if (sensorTime != 0L && now - sensorTime > 3000) {
            Journal.add(this, "гироскоп замолчал, подключаю заново")
            sensorTime = now
            val sm = getSystemService(SensorManager::class.java)
            sm.unregisterListener(this)
            sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)?.let {
                sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
            }
        }
    }

    private fun pose(rx: Float, ry: Float, rz: Float, ux: Float, uy: Float, uz: Float,
                     fx: Float, fy: Float, fz: Float, x: Float, y: Float, z: Float) =
        Pose(atan2(-fx, -fz), asin(fy.coerceIn(-1f, 1f)), atan2(ry, uy), x, y, z)

    /** ARCore, пока он свежий; иначе гироскоп (только повороты). */
    private fun current(): Pair<String, Pose?> {
        val a = arPose
        if (a != null && SystemClock.elapsedRealtime() - arTime < 500) return "arcore" to a
        return "gyro" to gyroPose
    }

    private fun json(): String {
        val (src, p) = current()
        val seen = vision?.json() ?: ""
        if (stand) return "{\"ok\":true,\"mode\":\"stand\",\"src\":\"body\",\"yaw\":0,\"pitch\":0,\"roll\":0,\"x\":0,\"y\":0,\"z\":0$seen}"
        if (p == null) return "{\"ok\":false}"
        return String.format(Locale.US,
            "{\"ok\":true,\"mode\":\"head\",\"src\":\"%s\",\"yaw\":%.3f,\"pitch\":%.3f,\"roll\":%.3f,\"x\":%.3f,\"y\":%.3f,\"z\":%.3f",
            src, p.yaw, p.pitch, p.roll, p.x, p.y, p.z) + seen + "}"
    }

    override fun onSensorChanged(e: SensorEvent) {
        sensorTime = SystemClock.elapsedRealtime()
        val r = FloatArray(9)
        SensorManager.getRotationMatrixFromVector(r, e.values)
        val rotation = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).rotation
        // оси экрана в координатах устройства: вправо и вверх
        val (right, up) = when (rotation) {
            Surface.ROTATION_90 -> floatArrayOf(0f, -1f, 0f) to floatArrayOf(1f, 0f, 0f)
            Surface.ROTATION_270 -> floatArrayOf(0f, 1f, 0f) to floatArrayOf(-1f, 0f, 0f)
            Surface.ROTATION_180 -> floatArrayOf(-1f, 0f, 0f) to floatArrayOf(0f, -1f, 0f)
            else -> floatArrayOf(1f, 0f, 0f) to floatArrayOf(0f, 1f, 0f)
        }
        // в мир (Z вверх), затем в Y вверх: (x, z, -y)
        fun world(v: FloatArray): FloatArray {
            val w = FloatArray(3) { i -> r[i * 3] * v[0] + r[i * 3 + 1] * v[1] + r[i * 3 + 2] * v[2] }
            return floatArrayOf(w[0], w[2], -w[1])
        }
        val a = world(right)
        val b = world(up)
        val f = world(floatArrayOf(0f, 0f, -1f))
        gyroPose = pose(a[0], a[1], a[2], b[0], b[1], b[2], f[0], f[1], f[2], 0f, 0f, 0f)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun showOverlay() {
        if (!Settings.canDrawOverlays(this)) return
        val t = TextView(this)
        t.textSize = 10f
        t.setTextColor(Color.WHITE)
        t.setBackgroundColor(0x88000000.toInt())
        t.setPadding(8, 2, 8, 2)
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        lp.alpha = 0.8f
        getSystemService(Context.WINDOW_SERVICE).let { it as WindowManager }.addView(t, lp)
        overlay = t
    }

    private val refresh = object : Runnable {
        override fun run() {
            val (src, p) = current()
            val s = server ?: return
            watchdog()
            // цифры на значке показывают, жив ли поворот в самом приложении
            val turn = if (p == null) "нет данных" else String.format(Locale.US, "%s %d° %d°",
                if (src == "arcore") "ARCore" else "гироскоп",
                Math.toDegrees(p.yaw.toDouble()).toInt(), Math.toDegrees(p.pitch.toDouble()).toInt())
            overlay?.text = if (stand) "VR тело: ${vision?.seen}${vision?.rate}${vision?.heat}" else "VR: $turn | ${vision?.seen}${vision?.rate}${vision?.heat}"
            status = buildString {
                append("Источник: ").append(if (p == null) "нет данных" else src)
                if (!stand) append("\nARCore: ").append(ar?.status ?: "выключен")
                append("\nКамера: ").append(camera?.status ?: "от ARCore")
                append("\nСкелет: ").append(vision?.seen).append(vision?.rate)
                append("\nСкрипт: WebSocket ").append(s.sockets.get()).append(", запросов ").append(s.requests.get())
                if (s.error.isNotEmpty()) append("\n").append(s.error)
            }
            handler.postDelayed(this, 300)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(refresh)
        getSharedPreferences("s", MODE_PRIVATE).edit().putBoolean("running", false).apply()
        Journal.add(this, "стоп")
        getSystemService(SensorManager::class.java).unregisterListener(this)
        server?.stop()
        server = null
        ar?.shutdown()
        camera?.stop()
        vision?.close()
        overlay?.let { (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(it) }
        wake?.let { if (it.isHeld) it.release() }
        status = "остановлен"
        super.onDestroy()
    }
}
