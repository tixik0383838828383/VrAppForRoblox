package com.vrtracker

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock

/** Копия кадра YUV_420_888. focal — фокусное расстояние в пикселях. */
class Frame(
    val w: Int, val h: Int,
    val y: ByteArray, val u: ByteArray, val v: ByteArray,
    val yRow: Int, val uvRow: Int, val uvPix: Int,
    val focal: Float,
) {
    companion object {
        fun of(img: Image, focal: Float): Frame {
            fun bytes(i: Int): ByteArray {
                val b = img.planes[i].buffer
                return ByteArray(b.remaining()).also { b.get(it) }
            }
            return Frame(img.width, img.height, bytes(0), bytes(1), bytes(2),
                img.planes[0].rowStride, img.planes[1].rowStride, img.planes[1].pixelStride, focal)
        }
    }
}

/** Обычная камера (Camera2) из фонового сервиса. */
class CameraSource(
    private val ctx: Context,
    private val front: Boolean,
    private val wantsFrame: () -> Boolean,
    private val onFrame: (Frame, Int) -> Unit,
) {
    @Volatile var status = "запуск…"
    private val thread = HandlerThread("camera").also { it.start() }
    private val handler = Handler(thread.looper)
    private val reader = ImageReader.newInstance(320, 240, ImageFormat.YUV_420_888, 3)
    private var device: CameraDevice? = null
    @Volatile private var closed = false
    @Volatile var lastFrame = SystemClock.elapsedRealtime()
        private set

    @SuppressLint("MissingPermission")
    fun start() {
        try {
            val cm = ctx.getSystemService(CameraManager::class.java)
            val facing = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val id = cm.cameraIdList.first { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing }
            val info = cm.getCameraCharacteristics(id)
            val sensor = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val mm = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4.5f
            val width = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: 6.4f
            val focal = mm / width * 320
            // камера не быстрее, чем нужно: так она меньше греется
            val want = ctx.getSharedPreferences("s", Context.MODE_PRIVATE).getInt("fps", 12)
            val need = if (want <= 15) 15 else 30
            val fps = info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.filter { it.upper >= need }?.minByOrNull { it.upper * 100 + it.lower }

            reader.setOnImageAvailableListener({ r ->
                try {
                    r.acquireLatestImage()?.use {
                        status = "работает"
                        lastFrame = SystemClock.elapsedRealtime()
                        if (wantsFrame()) onFrame(Frame.of(it, focal), sensor)
                    }
                } catch (_: Exception) {
                }
            }, handler)

            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (closed) { camera.close(); return }
                    device = camera
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    request.addTarget(reader.surface)
                    if (fps != null) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
                    @Suppress("DEPRECATION")
                    camera.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            try { session.setRepeatingRequest(request.build(), null, handler) }
                            catch (e: Exception) { status = "ошибка: ${e.message}" }
                        }
                        override fun onConfigureFailed(session: CameraCaptureSession) { status = "не настроилась" }
                    }, handler)
                }
                override fun onDisconnected(camera: CameraDevice) { status = "камеру забрали"; camera.close() }
                override fun onError(camera: CameraDevice, error: Int) { status = "ошибка $error"; camera.close() }
            }, handler)
        } catch (e: Exception) {
            status = "не открылась: ${e.message}"
        }
    }

    fun stop() {
        closed = true
        handler.post {
            device?.close()
            reader.close()
            thread.quitSafely()
        }
    }
}
