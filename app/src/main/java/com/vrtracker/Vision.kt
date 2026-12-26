package com.vrtracker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Скелет из кадров камеры. Телефон на голове: кисти рук. Телефон напротив: всё тело.
 * Одновременно работает только одна модель, чтобы телефон не перегревался.
 */
class Vision(private val ctx: Context, private val body: Boolean, private val cameraPitch: () -> Float) {
    @Volatile var seen = "жду камеру"
        private set
    @Volatile private var result = ""
    @Volatile private var resultTime = 0L

    private val worker = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    private var hands: HandLandmarker? = null
    private var pose: PoseLandmarker? = null
    @Volatile private var closed = false
    private val grip = BooleanArray(2)
    private val streak = IntArray(2)
    @Volatile private var lastStart = 0L

    private val prefs = ctx.getSharedPreferences("s", Context.MODE_PRIVATE)
    private val swap = prefs.getBoolean("swap", false)
    private val baseInterval = 1000L / prefs.getInt("fps", 12).coerceIn(5, 30)
    private var due = 0L
    private var done = 0
    private var countFrom = 0L

    /** Сколько кадров в секунду распознаётся на самом деле. */
    @Volatile var rate = ""
        private set
    private val power = ctx.getSystemService(PowerManager::class.java)
    @Volatile private var emptySince = 0L
    private var interval = 80L
    private var lastX = floatArrayOf(-1f, -1f)
    private var lastSeenAt = LongArray(2)

    @Volatile var heat = ""
        private set

    /** Пора ли брать кадр. Греется телефон или рук не видно: берём реже. */
    fun wants(): Boolean {
        if (closed || busy.get()) return false
        val now = SystemClock.elapsedRealtime()
        var interval = baseInterval
        val thermal = if (Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else 0
        if (thermal >= PowerManager.THERMAL_STATUS_SEVERE) { interval *= 3; heat = " · перегрев" }
        else if (thermal >= PowerManager.THERMAL_STATUS_MODERATE) { interval *= 2; heat = " · греется" }
        else heat = ""
        if (emptySince != 0L && now - emptySince > 3000) interval = max(interval, 300L)
        this.interval = interval
        return now >= due
    }

    /** Распознавание зависло и само уже не вернётся. */
    fun stuck() = busy.get() && SystemClock.elapsedRealtime() - lastStart > 8000

    /** Кусок JSON (начинается с запятой) или пусто, если данные устарели. */
    fun json() = if (SystemClock.elapsedRealtime() - resultTime < 400) result else ""

    fun submit(f: Frame, rotation: Int) {
        if (!wants() || !busy.compareAndSet(false, true)) return
        lastStart = SystemClock.elapsedRealtime()
        // по расписанию, а не «не раньше чем через»: иначе из-за шага камеры выходит меньше заданного
        due = max(due + interval, lastStart - interval / 2)
        worker.execute {
            try {
                val image = BitmapImageBuilder(upright(f, rotation)).build()
                if (body) detectBody(image) else detectHands(image, f, rotation)
                val now = SystemClock.elapsedRealtime()
                done++
                if (now - countFrom >= 2000) {
                    if (countFrom != 0L) rate = " · ${(done * 1000f / (now - countFrom)).roundToInt()} к/с"
                    countFrom = now
                    done = 0
                }
            } catch (e: Throwable) {
                seen = "ошибка: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                busy.set(false)
            }
        }
    }

    fun close() {
        closed = true
        worker.execute { hands?.close(); pose?.close() }
        worker.shutdown()
    }

    private fun upright(f: Frame, rotation: Int): Bitmap {
        // большие кадры (от ARCore) уменьшаем вдвое
        val step = if (f.w > 400) 2 else 1
        val w = f.w / step
        val h = f.h / step
        val px = IntArray(w * h)
        for (row in 0 until h) for (col in 0 until w) {
            val x = col * step
            val y = row * step
            val l = f.y[y * f.yRow + x].toInt() and 0xFF
            val i = (y shr 1) * f.uvRow + (x shr 1) * f.uvPix
            val u = (f.u[i].toInt() and 0xFF) - 128
            val v = (f.v[i].toInt() and 0xFF) - 128
            val r = (l + ((1436 * v) shr 10)).coerceIn(0, 255)
            val g = (l - ((352 * u + 731 * v) shr 10)).coerceIn(0, 255)
            val b = (l + ((1815 * u) shr 10)).coerceIn(0, 255)
            px[row * w + col] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val bmp = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        if (rotation == 0) return bmp
        return Bitmap.createBitmap(bmp, 0, 0, w, h, Matrix().apply { postRotate(rotation.toFloat()) }, false)
    }

    private fun base(model: String) = BaseOptions.builder().setModelAssetPath(model).build()

    private fun publish(text: String) {
        result = text
        resultTime = SystemClock.elapsedRealtime()
    }

    private fun num(v: Float) = String.format(Locale.US, "%.3f", v)

    private fun detectBody(image: com.google.mediapipe.framework.image.MPImage) {
        val model = pose ?: PoseLandmarker.createFromOptions(ctx, PoseLandmarker.PoseLandmarkerOptions.builder()
            .setBaseOptions(base("pose_landmarker.task"))
            .setRunningMode(RunningMode.VIDEO)
            .setNumPoses(1)
            .build()).also { pose = it }
        val r = model.detectForVideo(image, SystemClock.uptimeMillis())
        emptySince = if (r.worldLandmarks().isEmpty()) emptySince.takeIf { it != 0L } ?: SystemClock.elapsedRealtime() else 0L
        if (r.worldLandmarks().isEmpty()) {
            seen = "человека не видно"
            return
        }
        val world = r.worldLandmarks()[0]
        val screen = r.landmarks()[0]
        val c = cos(cameraPitch())
        val s = sin(cameraPitch())
        val out = StringBuilder(",\"body\":{")
        var visible = 0
        for ((n, i) in intArrayOf(0, 7, 8, 11, 12, 13, 14, 15, 16, 23, 24, 25, 26, 27, 28).withIndex()) {
            // «поменять руки»: зеркалим тело, левые точки берём у правых
            val src = if (!swap || i == 0) i else if (i % 2 == 1) i + 1 else i - 1
            val p = world[src]
            val inside = screen[src].x() in 0f..1f && screen[src].y() in 0f..1f
            val vis = if (inside) screen[src].visibility().orElse(0f) else 0f
            if (vis > 0.5f) visible++
            // оси человека: x вправо, y вверх, -z вперёд (к камере), с поправкой на наклон телефона
            val x = if (swap) p.x() else -p.x()
            val y = -p.y() * c + p.z() * s
            val z = p.y() * s + p.z() * c
            if (n > 0) out.append(',')
            out.append('"').append(i).append("\":[").append(num(x)).append(',').append(num(y)).append(',')
                .append(num(z)).append(',').append(num(vis)).append(']')
        }
        seen = "точек тела $visible из 15"
        publish(out.append('}').toString())
    }

    private fun detectHands(image: com.google.mediapipe.framework.image.MPImage, f: Frame, rotation: Int) {
        val model = hands ?: HandLandmarker.createFromOptions(ctx, HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(base("hand_landmarker.task"))
            .setRunningMode(RunningMode.VIDEO)
            .setNumHands(2)
            .setMinHandDetectionConfidence(0.65f)
            .setMinHandPresenceConfidence(0.6f)
            .build()).also { hands = it }
        val r = model.detectForVideo(image, SystemClock.uptimeMillis())
        val found = r.landmarks().size
        seen = "рук: $found"
        val now = SystemClock.elapsedRealtime()
        emptySince = if (found == 0) emptySince.takeIf { it != 0L } ?: now else 0L
        val w = if (rotation % 180 == 0) f.w else f.h
        val h = if (rotation % 180 == 0) f.h else f.w
        val order = (0 until found).sortedBy { r.landmarks()[it][0].x() }
        val out = StringBuilder(",\"hands\":[")
        var written = 0
        val present = BooleanArray(2)
        for ((n, i) in order.withIndex()) {
            val p = r.landmarks()[i]
            val wl = r.worldLandmarks()[i]
            // сторона по положению в кадре; одна рука, переехавшая через середину, сторону не меняет
            val at = p[0].x()
            val near = (0..1).filter { now - lastSeenAt[it] < 600 && kotlin.math.abs(at - lastX[it]) < 0.25f }
                .minByOrNull { kotlin.math.abs(at - lastX[it]) }
            val here = when {
                found >= 2 -> if (n == 0) 0 else 1
                near != null -> near
                else -> if (at < 0.5f) 0 else 1
            }
            lastX[here] = at
            lastSeenAt[here] = now
            val left = (here == 0) != swap
            fun px(a: Int, b: Int) = hypot((p[a].x() - p[b].x()) * w, (p[a].y() - p[b].y()) * h)
            fun dist(a: Int, b: Int): Float {
                val dx = wl[a].x() - wl[b].x()
                val dy = wl[a].y() - wl[b].y()
                val dz = wl[a].z() - wl[b].z()
                return sqrt(dx * dx + dy * dy + dz * dz)
            }
            // глубина по размеру ладони: берём размер, который меньше искажён поворотом
            var onScreen = 0f
            var real = 0f
            for ((a, b) in listOf(0 to 5, 0 to 9, 0 to 17, 5 to 17)) {
                onScreen += px(a, b)
                real += hypot(wl[a].x() - wl[b].x(), wl[a].y() - wl[b].y())
            }
            val perMeter = (onScreen / real.coerceAtLeast(0.01f)).coerceAtLeast(1f)
            val depth = (f.focal / perMeter).coerceIn(0.15f, 1.0f)
            val x = (p[9].x() - 0.5f) * w / f.focal * depth
            val y = -(p[9].y() - 0.5f) * h / f.focal * depth
            val curl = (dist(0, 8) + dist(0, 12) + dist(0, 16) + dist(0, 20)) / 4 / dist(0, 9).coerceAtLeast(0.01f)
            val side = if (left) 0 else 1
            if (curl < 1.15f) grip[side] = true else if (curl > 1.4f) grip[side] = false
            // рука считается настоящей только на третьем кадре подряд: случайные «руки» отсеиваются
            present[side] = true
            if (++streak[side] < 3) continue
            if (written++ > 0) out.append(',')
            out.append("{\"s\":").append(if (left) -1 else 1)
                .append(",\"x\":").append(num(x)).append(",\"y\":").append(num(y)).append(",\"z\":").append(num(-depth))
                .append(",\"g\":").append(if (grip[side]) 1 else 0)
            // куда смотрят пальцы (d) и в какую сторону большой палец (t): x вправо, y вверх, z назад
            fun direction(name: String, from: Int, to: Int) {
                val dx = wl[to].x() - wl[from].x()
                val dy = wl[from].y() - wl[to].y()
                val dz = wl[from].z() - wl[to].z()
                val len = sqrt(dx * dx + dy * dy + dz * dz).coerceAtLeast(1e-4f)
                out.append(",\"").append(name).append("\":[").append(num(dx / len)).append(',')
                    .append(num(dy / len)).append(',').append(num(dz / len)).append(']')
            }
            direction("d", 0, 9)
            direction("t", 17, 5)
            out.append('}')
        }
        for (side in 0..1) if (!present[side]) streak[side] = 0
        publish(out.append(']').toString())
    }
}
