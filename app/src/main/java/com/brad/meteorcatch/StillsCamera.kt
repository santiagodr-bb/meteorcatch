package com.brad.meteorcatch

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Meteor stills mode. Shoots back-to-back RAW frames straight from the sensor (no noise
 * smoothing, no sharpening, no 8-bit squeeze), checks each one for a new streak, and saves only
 * the frames that have one: a DNG (the full RAW file, for editing) plus a brightened JPEG preview.
 */
class StillsCamera(private val ctx: Context, private val listener: Listener) {

    interface Listener {
        /** Every analyzed frame, for the status box and the detection flash. */
        fun onStillFrame(res: Detector.Result)
        fun onStillSaved(e: EventLog.Event)
        fun onStillsError(msg: String)
    }

    class Settings(
        val exposureMs: Int,
        val iso: Int,
        val focusInfinity: Boolean,
        val zoom: Float,
        val lowNr: Boolean
    )

    private val manager = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val camThread = HandlerThread("stills-camera").apply { start() }
    private val camHandler = Handler(camThread.looper)
    private val workThread = HandlerThread("stills-work").apply { start() }
    private val workHandler = Handler(workThread.looper)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var targets: List<Surface> = emptyList()
    private var cfg: CameraController.Config? = null
    private var chars: CameraCharacteristics? = null
    private val results = ConcurrentHashMap<Long, TotalCaptureResult>()
    private var grid = FloatArray(0)
    private var lastSaveMs = 0L
    @Volatile private var closed = false

    @Volatile var detector: Detector? = null
    @Volatile var armed = false
    @Volatile var sessionId = 0L
    @Volatile var orientationHint = 0
    /** Settings summary added to each log entry, e.g. "1/2 s · ISO 3200 · sens 80". */
    @Volatile var settingsInfo = ""
    /** Save the next frame no matter what (the Save now button). */
    @Volatile var forceSave = false

    @SuppressLint("MissingPermission")
    fun open(c: CameraController.Config, preview: Surface, settings: () -> Settings) {
        val raw = c.rawSize ?: run { listener.onStillsError("This camera has no RAW output"); return }
        cfg = c
        closed = false
        chars = manager.getCameraCharacteristics(c.id)
        val r = ImageReader.newInstance(raw.width, raw.height, ImageFormat.RAW_SENSOR, 3)
        r.setOnImageAvailableListener({ ir ->
            val img = try { ir.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            try {
                if (!closed) handle(img)
            } catch (e: Exception) {
                Log.e(TAG, "frame failed", e)
            } finally {
                img.close()
            }
        }, workHandler)
        reader = r
        targets = listOf(preview, r.surface)

        try {
            manager.openCamera(c.id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (closed) { camera.close(); return }
                    device = camera
                    startSession(camera, settings())
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    device = null
                    listener.onStillsError("Camera disconnected")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    device = null
                    listener.onStillsError("Camera error $error")
                }
            }, camHandler)
        } catch (e: Exception) {
            listener.onStillsError("Could not open camera: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun startSession(camera: CameraDevice, s: Settings) {
        try {
            camera.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(cs: CameraCaptureSession) {
                    if (closed) { cs.close(); return }
                    session = cs
                    applySettings(s)
                }

                override fun onConfigureFailed(cs: CameraCaptureSession) {
                    listener.onStillsError("This camera could not run preview and RAW together")
                }
            }, camHandler)
        } catch (e: Exception) {
            listener.onStillsError("Session failed: ${e.message}")
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            results[ts] = result
            if (results.size > 12) {
                val oldest = results.keys.sorted().take(results.size - 12)
                oldest.forEach { results.remove(it) }
            }
        }
    }

    /** Exposure, ISO, focus, zoom and noise settings. Safe from any thread. */
    fun applySettings(s: Settings) {
        camHandler.post {
            val cam = device ?: return@post
            val cs = session ?: return@post
            val c = cfg ?: return@post
            try {
                val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                targets.forEach { b.addTarget(it) }
                b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                var expNs = s.exposureMs * 1_000_000L
                c.exposureRange?.let { expNs = expNs.coerceIn(it.lower, it.upper) }
                var frameNs = expNs
                if (c.maxFrameNs > 0) frameNs = min(frameNs, c.maxFrameNs)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, min(expNs, frameNs))
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, frameNs)
                c.isoRange?.let { b.set(CaptureRequest.SENSOR_SENSITIVITY, s.iso.coerceIn(it.lower, it.upper)) }
                if (s.focusInfinity && c.canFocusInfinity) {
                    b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                    b.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    c.zoomRange?.let { b.set(CaptureRequest.CONTROL_ZOOM_RATIO, s.zoom.coerceIn(it.lower, it.upper)) }
                }
                CameraController.applyLowNoise(b, c, s.lowNr)
                cs.setRepeatingRequest(b.build(), captureCallback, camHandler)
            } catch (e: Exception) {
                listener.onStillsError("Could not apply camera settings: ${e.message}")
            }
        }
    }

    private fun handle(img: Image) {
        val det = detector ?: return
        val c = cfg ?: return
        val w = img.width
        val h = img.height
        val gw = det.gw
        val gh = det.gh
        val cell = w / gw
        if (grid.size != gw * gh) grid = FloatArray(gw * gh)

        // Average each cell of raw pixels (all four Bayer colors), minus the sensor's black level.
        val plane = img.planes[0]
        val sb = plane.buffer.asShortBuffer()
        val rowShorts = plane.rowStride / 2
        val row = ShortArray(w)
        val acc = LongArray(gw)
        val perCell = (cell * cell).toFloat()
        for (gy in 0 until gh) {
            java.util.Arrays.fill(acc, 0L)
            for (yy in gy * cell until (gy + 1) * cell) {
                sb.position(yy * rowShorts)
                sb.get(row, 0, w)
                var x = 0
                for (gx in 0 until gw) {
                    var s = 0L
                    val xEnd = x + cell
                    while (x < xEnd) { s += row[x].toInt() and 0xFFFF; x++ }
                    acc[gx] += s
                }
            }
            val base = gy * gw
            for (gx in 0 until gw) grid[base + gx] = acc[gx] / perCell - c.blackLevel
        }

        val res = det.processGrid(grid, img.timestamp)
        listener.onStillFrame(res)

        val now = System.currentTimeMillis()
        val force = forceSave
        if (force || (res.triggered && armed && now - lastSaveMs > 2000)) {
            forceSave = false
            lastSaveMs = now
            save(img, res, if (force) "manual" else "meteor")
        }
    }

    private fun save(img: Image, res: Detector.Result, kind: String) {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "${kind}_still_$stamp"
        val resolver = ctx.contentResolver

        // 1) The full RAW file. Its capture details may arrive a moment after the image.
        var result: TotalCaptureResult? = null
        for (i in 0 until 25) {
            result = results[img.timestamp]
            if (result != null) break
            Thread.sleep(20)
        }
        var dngUri: Uri? = null
        val ch = chars
        val capRes = result
        if (capRes != null && ch != null) {
            try {
                dngUri = insert(resolver, "$name.dng", "image/x-adobe-dng")
                resolver.openOutputStream(dngUri!!)?.use { out ->
                    DngCreator(ch, capRes).use { dc ->
                        dc.setOrientation(exifOrientation(orientationHint))
                        dc.writeImage(out, img)
                    }
                }
                publish(resolver, dngUri)
            } catch (e: Exception) {
                Log.e(TAG, "DNG failed", e)
                dngUri?.let { try { resolver.delete(it, null, null) } catch (_: Exception) {} }
                dngUri = null
            }
        }

        // 2) A brightened JPEG preview, with the detection boxed.
        var jpgUri: Uri? = null
        try {
            val bmp = preview(img, res)
            jpgUri = insert(resolver, "$name.jpg", "image/jpeg")
            resolver.openOutputStream(jpgUri!!)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            bmp.recycle()
            publish(resolver, jpgUri)
        } catch (e: Exception) {
            Log.e(TAG, "preview failed", e)
            listener.onStillsError("Could not save photo: ${e.message}")
            return
        }

        val info = buildString {
            if (kind == "manual") append("manual save") else {
                append(res.reason).append(" · ").append(res.lengthPx).append(" px · jump ")
                append(String.format(Locale.US, "%.1f", res.meanJump)).append(" · ").append(res.cells).append(" cells")
            }
            if (settingsInfo.isNotEmpty()) append(" · ").append(settingsInfo)
            if (dngUri == null) append(" · no RAW file")
        }
        val e = EventLog.Event(
            time = System.currentTimeMillis(),
            session = sessionId,
            kind = kind,
            video = "",
            photo = jpgUri.toString(),
            seconds = 0f,
            info = info
        )
        EventLog.append(ctx, e)
        listener.onStillSaved(e)
    }

    /** Half-resolution grayscale from the RAW data. Dark sky stays dark; stars and streaks stand out. */
    private fun preview(img: Image, res: Detector.Result): Bitmap {
        val c = cfg!!
        val w = img.width
        val h = img.height
        val pw = w / 2
        val ph = h / 2

        // Average each 2x2 Bayer block (one value per color group), minus black level.
        val plane = img.planes[0]
        val sb = plane.buffer.asShortBuffer()
        val rowShorts = plane.rowStride / 2
        val r0 = ShortArray(w)
        val r1 = ShortArray(w)
        val vals = FloatArray(pw * ph)
        for (y in 0 until ph) {
            sb.position((2 * y) * rowShorts); sb.get(r0, 0, w)
            sb.position((2 * y + 1) * rowShorts); sb.get(r1, 0, w)
            for (x in 0 until pw) {
                val sum = (r0[2 * x].toInt() and 0xFFFF) + (r0[2 * x + 1].toInt() and 0xFFFF) +
                    (r1[2 * x].toInt() and 0xFFFF) + (r1[2 * x + 1].toInt() and 0xFFFF)
                vals[y * pw + x] = sum / 4f - c.blackLevel
            }
        }

        // Sky level and noise from a sample. Black point sits just above the sky so the grain
        // stays dark; white point is far above it so stars and streaks keep their shape.
        val step = max(1, vals.size / 200_000)
        val sample = FloatArray(vals.size / step) { vals[it * step] }
        java.util.Arrays.sort(sample)
        val p50 = sample[(sample.size * 0.50).toInt()]
        val p84 = sample[(sample.size * 0.84).toInt()]
        val sigma = max(0.5f, p84 - p50)
        val lo = p50 + 0.5f * sigma
        val span = 50f * sigma

        val px = IntArray(pw * ph)
        for (i in vals.indices) {
            val v = ((vals[i] - lo) / span).coerceIn(0f, 1f)
            val g = (v.pow(0.6f) * 255f).toInt()
            px[i] = Color.rgb(g, g, g)
        }
        var bmp = Bitmap.createBitmap(px, pw, ph, Bitmap.Config.ARGB_8888)
        res.box?.let { b ->
            val m = bmp.copy(Bitmap.Config.ARGB_8888, true)
            bmp.recycle()
            bmp = m
            val p = Paint().apply { color = Color.RED; style = Paint.Style.STROKE; strokeWidth = 4f }
            val pad = 20f
            Canvas(bmp).drawRect(b[0] * pw - pad, b[1] * ph - pad, b[2] * pw + pad, b[3] * ph + pad, p)
        }
        if (orientationHint != 0) {
            val rot = Bitmap.createBitmap(bmp, 0, 0, pw, ph, Matrix().apply { postRotate(orientationHint.toFloat()) }, true)
            bmp.recycle()
            bmp = rot
        }
        return bmp
    }

    private fun insert(resolver: android.content.ContentResolver, name: String, mime: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/FlashCatch")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        return resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw IllegalStateException("MediaStore insert failed")
    }

    private fun publish(resolver: android.content.ContentResolver, uri: Uri) {
        val v = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
        resolver.update(uri, v, null, null)
    }

    private fun exifOrientation(deg: Int): Int = when (deg) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    /** Close the camera and wait for it. */
    fun close() {
        closed = true
        val done = CountDownLatch(1)
        camHandler.post {
            try { session?.close() } catch (_: Exception) {}
            try { device?.close() } catch (_: Exception) {}
            session = null
            device = null
            done.countDown()
        }
        done.await(2, TimeUnit.SECONDS)
        val r = reader
        reader = null
        workHandler.post { try { r?.close() } catch (_: Exception) {} }
        results.clear()
    }

    fun shutdown() {
        camThread.quitSafely()
        workThread.quitSafely()
    }

    companion object {
        private const val TAG = "StillsCamera"

        /** Exposure choices in milliseconds, limited to what the camera allows. */
        fun exposureChoices(c: CameraController.Config): List<Int> {
            val maxMs = minOf(
                c.exposureRange?.upper?.div(1_000_000L) ?: 1000L,
                if (c.maxFrameNs > 0) c.maxFrameNs / 1_000_000L else Long.MAX_VALUE
            )
            return listOf(250, 500, 1000, 2000, 4000).filter { it <= maxMs }.ifEmpty { listOf(250) }
        }

        fun label(ms: Int): String = if (ms < 1000) "1/${1000 / ms} s" else "${ms / 1000} s"
    }
}
