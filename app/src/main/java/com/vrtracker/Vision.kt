package com.vrtracker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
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

    /** Пора ли брать кадр: не чаще ~12 раз в секунду, чтобы игре хватало процессора. */
    fun wants() = !closed && !busy.get() && SystemClock.elapsedRealtime() - lastStart >= 80

    /** Кусок JSON (начинается с запятой) или пусто, если данные устарели. */
    fun json() = if (SystemClock.elapsedRealtime() - resultTime < 400) result else ""

    fun submit(f: Frame, rotation: Int) {
        if (!wants() || !busy.compareAndSet(false, true)) return
        lastStart = SystemClock.elapsedRealtime()
        worker.execute {
            try {
                val image = BitmapImageBuilder(upright(f, rotation)).build()
                if (body) detectBody(image) else detectHands(image, f, rotation)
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
        // берём каждый второй пиксель: в 4 раза меньше работы
        val w = f.w / 2
        val h = f.h / 2
        val px = IntArray(w * h)
        for (row in 0 until h) for (col in 0 until w) {
            val x = col * 2
            val y = row * 2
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
            val p = world[i]
            val inside = screen[i].x() in 0f..1f && screen[i].y() in 0f..1f
            val vis = if (inside) screen[i].visibility().orElse(0f) else 0f
            if (vis > 0.5f) visible++
            // оси человека: x вправо, y вверх, -z вперёд (к камере), с поправкой на наклон телефона
            val x = -p.x()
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
        val w = if (rotation % 180 == 0) f.w else f.h
        val h = if (rotation % 180 == 0) f.h else f.w
        val order = (0 until found).sortedBy { r.landmarks()[it][0].x() }
        val out = StringBuilder(",\"hands\":[")
        var written = 0
        val present = BooleanArray(2)
        for ((n, i) in order.withIndex()) {
            val p = r.landmarks()[i]
            val wl = r.worldLandmarks()[i]
            val left = when {
                found >= 2 -> n == 0
                p[0].x() < 0.3f -> true
                p[0].x() > 0.7f -> false
                // задняя камера не зеркальная, метки MediaPipe наоборот
                else -> r.handedness()[i].firstOrNull()?.categoryName() == "Right"
            }
            fun px(a: Int, b: Int) = hypot((p[a].x() - p[b].x()) * w, (p[a].y() - p[b].y()) * h)
            fun dist(a: Int, b: Int): Float {
                val dx = wl[a].x() - wl[b].x()
                val dy = wl[a].y() - wl[b].y()
                val dz = wl[a].z() - wl[b].z()
                return sqrt(dx * dx + dy * dy + dz * dz)
            }
            // глубина по размеру ладони: берём размер, который меньше искажён поворотом
            val perMeter = max(px(5, 17) / 0.072f, px(0, 9) / 0.095f).coerceAtLeast(1f)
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
                .append(",\"g\":").append(if (grip[side]) 1 else 0).append('}')
        }
        for (side in 0..1) if (!present[side]) streak[side] = 0
        publish(out.append(']').toString())
    }
}
