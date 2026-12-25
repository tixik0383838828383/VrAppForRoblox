package com.vrtracker

import android.content.Context
import android.hardware.display.DisplayManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.SystemClock
import android.view.Display
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.TrackingState

/**
 * ARCore без экрана: свой поток с невидимым EGL-контекстом. Работает ли это, пока на экране
 * другое приложение, зависит от телефона — статус показывается пользователю.
 */
class ArTracker(
    private val ctx: Context,
    private val onPose: (FloatArray) -> Unit,
    private val wantsFrame: () -> Boolean,
    private val onFrame: (Frame) -> Unit,
    private val onDead: () -> Unit,
) : Thread("arcore") {
    @Volatile private var running = true
    @Volatile var status = "запуск…"

    fun shutdown() {
        running = false
        try { join(1500) } catch (_: InterruptedException) {}
    }

    override fun run() {
        val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        var session: Session? = null
        try {
            val v = IntArray(2)
            EGL14.eglInitialize(dpy, v, 0, v, 1)
            val configs = arrayOfNulls<EGLConfig>(1)
            val n = IntArray(1)
            EGL14.eglChooseConfig(dpy, intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE), 0, configs, 0, 1, n, 0)
            val context = EGL14.eglCreateContext(dpy, configs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            val surface = EGL14.eglCreatePbufferSurface(dpy, configs[0],
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
            EGL14.eglMakeCurrent(dpy, surface, surface, context)
            val tex = IntArray(1)
            GLES20.glGenTextures(1, tex, 0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0])

            val s = Session(ctx)
            session = s
            val cfg = Config(s)
            cfg.updateMode = Config.UpdateMode.BLOCKING
            cfg.planeFindingMode = Config.PlaneFindingMode.DISABLED
            cfg.lightEstimationMode = Config.LightEstimationMode.DISABLED
            s.configure(cfg)
            s.setCameraTextureName(tex[0])
            s.resume()

            val display = (ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
                .getDisplay(Display.DEFAULT_DISPLAY)
            val m = FloatArray(16)
            var failures = 0
            var lastStamp = 0L
            var lastFresh = SystemClock.elapsedRealtime()
            val previous = FloatArray(16)
            while (running) {
                // в фоне ARCore может молча отдавать один и тот же старый кадр
                if (SystemClock.elapsedRealtime() - lastFresh > 2500) {
                    status = "камера ARCore остановилась, перешли на обычную камеру"
                    break
                }
                try {
                    s.setDisplayGeometry(display.rotation, 1280, 720)
                    val frame = s.update()
                    val cam = frame.camera
                    failures = 0
                    if (frame.timestamp == lastStamp) {
                        sleep(10)
                        continue
                    }
                    lastStamp = frame.timestamp
                    lastFresh = SystemClock.elapsedRealtime()
                    if (cam.trackingState == TrackingState.TRACKING) {
                        cam.displayOrientedPose.toMatrix(m, 0)
                        // живой трекер всегда чуть дрожит; замершая поза = нет данных
                        if (!m.contentEquals(previous)) {
                            m.copyInto(previous)
                            onPose(m)
                        }
                        status = "следит"
                    } else {
                        status = "нет слежения (${cam.trackingFailureReason})"
                    }
                    if (wantsFrame()) try {
                        frame.acquireCameraImage().use { img ->
                            onFrame(Frame.of(img, cam.imageIntrinsics.focalLength[0]))
                        }
                    } catch (_: Exception) {
                        // кадр ещё не готов
                    }
                } catch (e: Exception) {
                    status = "ошибка: ${e.javaClass.simpleName}"
                    // камеру забрали: пробуем открыть заново
                    if (++failures % 20 == 0) {
                        try { s.pause(); s.resume() } catch (_: Exception) {}
                    }
                    sleep(100)
                }
            }
        } catch (e: Throwable) {
            status = "не запустился: ${e.javaClass.simpleName} ${e.message ?: ""}"
        } finally {
            try { session?.pause(); session?.close() } catch (_: Throwable) {}
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (running) onDead()
        }
    }
}
