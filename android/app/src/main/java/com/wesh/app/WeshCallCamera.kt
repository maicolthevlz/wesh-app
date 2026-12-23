package com.wesh.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Size
import android.view.Display
import android.view.Surface
import com.wesh.app.nexus.CallRules
import java.io.ByteArrayOutputStream

/**
 * The camera of a WESH video call: small JPEG frames (about 320x240, 8 a second) taken from the
 * front camera, or the back one when [front] is false. Frames are only handed to [onFrame], never
 * stored. It runs only while WESH is on screen: Android does not lend the camera to an app behind
 * others, and WESH asks for no background camera access.
 */
internal class WeshCallCamera(
    context: Context,
    private val front: Boolean,
    /** A frame ready to go out: the JPEG and the quarter turns clockwise that show it upright. */
    private val onFrame: (ByteArray, Int) -> Unit,
    /** The camera failed or was taken by another app, in words for the person. */
    private val onError: (String) -> Unit
) {
    private val app = context.applicationContext
    private val thread = HandlerThread("wesh-call-camera").apply { start() }
    private val handler = Handler(thread.looper)
    @Volatile private var device: CameraDevice? = null
    private var capture: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var sensor = 0
    private var facingFront = true
    private var lastFrame = 0L
    @Volatile private var open = false
    private val closed = java.util.concurrent.CountDownLatch(1)

    /** Opens the camera. Null when it is opening; otherwise why it cannot. Needs the camera permission. */
    @SuppressLint("MissingPermission")
    fun start(): String? {
        val manager = app.getSystemService(CameraManager::class.java) ?: return "Este teléfono no tiene cámara."
        val ids = runCatching { manager.cameraIdList.toList() }.getOrDefault(emptyList())
        val wanted = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val id = ids.firstOrNull { facing(manager, it) == wanted } ?: ids.firstOrNull() ?: return "Este teléfono no tiene cámara."
        val traits = manager.getCameraCharacteristics(id)
        sensor = traits.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        facingFront = traits.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        val sizes = traits.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
        val size = pick(sizes) ?: return "La cámara de este teléfono no da imágenes para videollamada."
        val images = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
        reader = images
        images.setOnImageAvailableListener({ source ->
            val image = runCatching { source.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                val now = SystemClock.elapsedRealtime()
                if (open && now - lastFrame >= CallRules.VIDEO_FRAME_MS) {
                    lastFrame = now
                    jpeg(image)?.let { onFrame(it, turns()) }
                }
            } finally {
                image.close()
            }
        }, handler)
        open = true
        return try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!open) { camera.close(); return }
                    device = camera
                    begin(camera, images.surface)
                }
                override fun onClosed(camera: CameraDevice) = closed.countDown()
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    fail("Otra app tomó la cámara.")
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    fail("No se pudo usar la cámara.")
                }
            }, handler)
            null
        } catch (_: Exception) {
            stop()
            "No se pudo abrir la cámara."
        }
    }

    /**
     * Closes the camera. Off the camera thread it waits (briefly) until Android released it, so the
     * other camera can open right after: many phones open only one camera at a time.
     */
    fun stop() {
        open = false
        val opened = device != null
        val close = {
            runCatching { capture?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            capture = null
            device = null
            reader = null
        }
        if (android.os.Looper.myLooper() == thread.looper) {
            close()
            thread.quitSafely()
            return
        }
        if (!handler.post(close)) return
        if (opened) closed.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
        thread.quitSafely()
    }

    private fun fail(reason: String) {
        if (!open) return
        stop()
        onError(reason)
    }

    @Suppress("DEPRECATION")
    private fun begin(camera: CameraDevice, surface: Surface) {
        try {
            camera.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (!open) { session.close(); return }
                    capture = session
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply { addTarget(surface) }
                    runCatching { session.setRepeatingRequest(request.build(), null, handler) }
                        .onFailure { fail("No se pudo usar la cámara.") }
                }
                override fun onConfigureFailed(session: CameraCaptureSession) = fail("No se pudo usar la cámara.")
            }, handler)
        } catch (_: Exception) {
            fail("No se pudo usar la cámara.")
        }
    }

    /** Quarter turns clockwise that show the frame upright for how the phone is held now. */
    private fun turns(): Int {
        val display = app.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
        val screen = when (display?.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return CallVideoFrames.turns(sensor, screen, facingFront)
    }

    private fun jpeg(image: Image): ByteArray? {
        val nv21 = CallVideoFrames.nv21(image.width, image.height,
            image.planes.map { CallVideoFrames.Plane(it.buffer, it.rowStride, it.pixelStride) }) ?: return null
        val yuv = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
        // Lower the quality until the frame fits one packet; a frame that never fits is dropped.
        for (quality in intArrayOf(55, 40, 28, 18)) {
            val out = ByteArrayOutputStream()
            if (!yuv.compressToJpeg(Rect(0, 0, image.width, image.height), quality, out)) return null
            if (out.size() <= CallRules.MAX_VIDEO) return out.toByteArray()
        }
        return null
    }

    private fun facing(manager: CameraManager, id: String): Int? =
        runCatching { manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) }.getOrNull()

    private fun pick(sizes: List<Size>): Size? = CallVideoFrames.pick(sizes.map { it.width to it.height })
        ?.let { (width, height) -> Size(width, height) }
}

/** Pure helpers of the video call camera, testable on the JVM. */
internal object CallVideoFrames {
    class Plane(val buffer: java.nio.ByteBuffer, val rowStride: Int, val pixelStride: Int)

    /** The frame size: the smallest one at least 320 wide, near 4:3, and never above 640x480. */
    fun pick(sizes: List<Pair<Int, Int>>): Pair<Int, Int>? {
        val small = sizes.filter { (w, h) -> w in 320..640 && h in 180..480 }
        return small.minWithOrNull(compareBy<Pair<Int, Int>>({ (w, h) -> kotlin.math.abs(w * 3 - h * 4) > w / 4 }, { (w, h) -> w * h }))
            ?: sizes.filter { (w, h) -> w * h > 0 }.minByOrNull { (w, h) -> w * h }
    }

    /**
     * Quarter turns clockwise to show a camera frame upright. [screen] is the display rotation in
     * degrees; the front camera turns the other way because the person faces it.
     */
    fun turns(sensor: Int, screen: Int, front: Boolean): Int {
        val degrees = if (front) (sensor + screen) % 360 else (sensor - screen + 360) % 360
        return (degrees / 90) % 4
    }

    /** YUV_420_888 planes as NV21 (Y, then V and U interleaved), whatever the strides. */
    fun nv21(width: Int, height: Int, planes: List<Plane>): ByteArray? {
        if (planes.size < 3 || width <= 0 || height <= 0) return null
        val out = ByteArray(width * height * 3 / 2)
        val y = planes[0]
        var at = 0
        for (row in 0 until height) {
            for (column in 0 until width) {
                out[at++] = y.buffer.get(row * y.rowStride + column * y.pixelStride)
            }
        }
        val u = planes[1]
        val v = planes[2]
        for (row in 0 until height / 2) {
            for (column in 0 until width / 2) {
                out[at++] = v.buffer.get(row * v.rowStride + column * v.pixelStride)
                out[at++] = u.buffer.get(row * u.rowStride + column * u.pixelStride)
            }
        }
        return out
    }
}
