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
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
 * Meteor mode on phones with RAW output. Detection runs on RAW frames straight from the sensor
 * (no noise smoothing, no sharpening, no 8-bit squeeze). When given an encoder surface it also
 * feeds the video recorder, so each meteor gets a clip as well as a DNG and a JPEG.
 *
 * A triggered frame is held (copied) until the detector confirms it was not a plane or satellite,
 * then saved. If the detector cancels it, it is dropped.
 */
class StillsCamera(private val ctx: Context, private val listener: Listener) {

    interface Listener {
        /** Every analyzed frame, for the status box, the detection flash, and clip control. */
        fun onStillFrame(res: Detector.Result)
        /** A photo was saved. If [attachToClip], it belongs to the video clip being recorded. */
        fun onStillSaved(e: EventLog.Event, attachToClip: Boolean)
        fun onStillsError(msg: String)
        /** A near miss worth a snapshot? Asked only for frames with a near miss. */
        fun wantNearMissSnapshot(res: Detector.Result): Boolean = false
        /** An 8-bit crop around the near miss, [box] in 0..1 of the crop. */
        fun onNearMissSnapshot(y: ByteArray, w: Int, h: Int, box: FloatArray, res: Detector.Result) {}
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
    private var previewSurface: Surface? = null
    private var encoderSurface: Surface? = null
    private var rawSurface: Surface? = null
    private var cfg: CameraController.Config? = null
    private var chars: CameraCharacteristics? = null
    private val results = ConcurrentHashMap<Long, TotalCaptureResult>()
    private var grid = FloatArray(0)
    private var lastHoldMs = 0L
    @Volatile private var closed = false

    // The frame being held while the plane check runs (work thread only).
    private var held: ByteBuffer? = null
    private var heldW = 0
    private var heldH = 0
    private var heldTs = 0L
    private var heldRes: Detector.Result? = null
    private var heldKind = "meteor"
    private var heldAtMs = 0L

    @Volatile var detector: Detector? = null
    @Volatile var armed = false
    @Volatile var sessionId = 0L
    @Volatile var orientationHint = 0
    /** Settings summary added to each log entry, e.g. "1/2 s · ISO 3200 · sens 80". */
    @Volatile var settingsInfo = ""
    /** Save the next frame no matter what (the Save now button). */
    @Volatile var forceSave = false
    /** True while the video encoder is part of the camera session. */
    @Volatile var withVideo = false
        private set
    /** Free version: stamp the FlashCatch mark on the JPEG. */
    @Volatile var watermark = false
    /** Save the full RAW (DNG) file. Pro only. */
    @Volatile var saveRaw = true
    /** Pro: add each catch to the session's stacked image. */
    @Volatile var stacking = false
    /** Called with the stack's catch count after each update. */
    @Volatile var onStacked: ((Int) -> Unit)? = null

    @SuppressLint("MissingPermission")
    fun open(c: CameraController.Config, preview: Surface, encoder: Surface?, settings: () -> Settings) {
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
        previewSurface = preview
        encoderSurface = encoder
        rawSurface = r.surface
        withVideo = encoder != null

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

    private fun targets(): List<Surface> =
        listOfNotNull(previewSurface, if (withVideo) encoderSurface else null, rawSurface)

    @Suppress("DEPRECATION")
    private fun startSession(camera: CameraDevice, s: Settings) {
        try {
            camera.createCaptureSession(targets(), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(cs: CameraCaptureSession) {
                    if (closed) { cs.close(); return }
                    session = cs
                    applySettings(s)
                }

                override fun onConfigureFailed(cs: CameraCaptureSession) {
                    if (withVideo) {
                        // This phone can't run RAW and video together. Fall back to photos only.
                        withVideo = false
                        listener.onStillsError("This phone can't record video alongside RAW. Meteor mode will save photos only.")
                        startSession(camera, s)
                    } else {
                        listener.onStillsError("This camera could not run preview and RAW together")
                    }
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
            if (results.size > 40) {
                val oldest = results.keys.sorted().take(results.size - 40)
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
                val template = if (withVideo) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
                val b = cam.createCaptureRequest(template)
                targets().forEach { b.addTarget(it) }
                b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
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
                // Detection reads RAW, which noise reduction never touches, so the less-smoothing
                // setting would only make the video noisier. Meteor mode keeps the camera's own
                // noise reduction for the clip.
                if (withVideo && c.nrModes.contains(CameraMetadata.NOISE_REDUCTION_MODE_FAST)) {
                    b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
                }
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
        val nmBox = res.box
        if (armed && res.nearMiss.isNotEmpty() && !res.nearSmall && nmBox != null && listener.wantNearMissSnapshot(res)) {
            val crop = try {
                nearMissCrop(img, nmBox, c.blackLevel)
            } catch (e: Exception) {
                Log.w(TAG, "near-miss snapshot failed", e)
                null
            }
            // Always answer, even with nothing, so the next near miss can be considered.
            listener.onNearMissSnapshot(crop?.y ?: ByteArray(0), crop?.w ?: 0, crop?.h ?: 0, crop?.box ?: nmBox, res)
        }

        // Resolve the held frame: drop it if it was a plane, save it once it is confirmed.
        if (heldTs != 0L) {
            when {
                res.vetoTs == heldTs -> heldTs = 0L
                res.keepTs == heldTs -> flushHeld()
                System.currentTimeMillis() - heldAtMs > 20_000L -> flushHeld()
            }
        }

        if (forceSave) {
            forceSave = false
            flushHeld()
            hold(img, res, "manual")
            flushHeld()
            return
        }

        val now = System.currentTimeMillis()
        if (res.triggered && armed && heldTs == 0L && now - lastHoldMs > 2000) {
            lastHoldMs = now
            hold(img, res, "meteor")
        }
    }

    private data class Crop(val y: ByteArray, val w: Int, val h: Int, val box: FloatArray)

    /**
     * A grayscale crop around a near miss at half resolution (each 2x2 Bayer block averaged),
     * at least 640 pixels square, stretched from the sky level to the brightest detail.
     * Not turned upright: it shows the sensor's own orientation, like the other diagnostics.
     */
    private fun nearMissCrop(img: Image, b: FloatArray, black: Float): Crop {
        val w = img.width
        val h = img.height
        val side = 1280
        val cx = ((b[0] + b[2]) / 2f * w).toInt()
        val cy = ((b[1] + b[3]) / 2f * h).toInt()
        val bw = ((b[2] - b[0]) * w).toInt() + 200
        val bh = ((b[3] - b[1]) * h).toInt() + 200
        val cw = (maxOf(side, bw).coerceAtMost(w)) and 1.inv()
        val chh = (maxOf(side, bh).coerceAtMost(h)) and 1.inv()
        val x0 = ((cx - cw / 2).coerceIn(0, w - cw)) and 1.inv()
        val y0 = ((cy - chh / 2).coerceIn(0, h - chh)) and 1.inv()
        val ow = cw / 2
        val oh = chh / 2
        val v = FloatArray(ow * oh)
        val plane = img.planes[0]
        val sb = plane.buffer.asShortBuffer()
        val rowShorts = plane.rowStride / 2
        val r0 = ShortArray(cw)
        val r1 = ShortArray(cw)
        for (oy in 0 until oh) {
            sb.position((y0 + oy * 2) * rowShorts + x0); sb.get(r0, 0, cw)
            sb.position((y0 + oy * 2 + 1) * rowShorts + x0); sb.get(r1, 0, cw)
            for (ox in 0 until ow) {
                val x = ox * 2
                val s = (r0[x].toInt() and 0xFFFF) + (r0[x + 1].toInt() and 0xFFFF) +
                    (r1[x].toInt() and 0xFFFF) + (r1[x + 1].toInt() and 0xFFFF)
                v[oy * ow + ox] = s / 4f - black
            }
        }
        // Stretch from the median (sky) to the 99.9th percentile, from a sample.
        val step = maxOf(1, v.size / 20_000)
        val sample = FloatArray((v.size + step - 1) / step) { v[minOf(it * step, v.size - 1)] }
        sample.sort()
        val lo = sample[sample.size / 2]
        val hi = maxOf(lo + 4f, sample[minOf(sample.size - 1, (sample.size * 0.999).toInt())])
        val y = ByteArray(v.size)
        for (i in v.indices) y[i] = (((v[i] - lo) / (hi - lo)).coerceIn(0f, 1f) * 255f).toInt().toByte()
        val box = floatArrayOf(
            ((b[0] * w - x0) / cw).coerceIn(0f, 1f), ((b[1] * h - y0) / chh).coerceIn(0f, 1f),
            ((b[2] * w - x0) / cw).coerceIn(0f, 1f), ((b[3] * h - y0) / chh).coerceIn(0f, 1f)
        )
        return Crop(y, ow, oh, box)
    }

    /** Copy the RAW frame (packed, no row padding) so the camera can reuse its buffer. */
    private fun hold(img: Image, res: Detector.Result, kind: String) {
        val w = img.width
        val h = img.height
        val need = w * h * 2
        var buf = held
        if (buf == null || buf.capacity() < need) {
            buf = ByteBuffer.allocateDirect(need).order(ByteOrder.nativeOrder())
            held = buf
        }
        buf!!.clear()
        val plane = img.planes[0]
        val src = plane.buffer.duplicate()
        val rs = plane.rowStride
        val rowBytes = w * 2
        for (y in 0 until h) {
            src.limit(y * rs + rowBytes)
            src.position(y * rs)
            buf.put(src)
        }
        buf.flip()
        heldW = w
        heldH = h
        heldTs = img.timestamp
        heldRes = res
        heldKind = kind
        heldAtMs = System.currentTimeMillis()
    }

    /** Save the held frame now (DNG + JPEG), if there is one. Work thread only. */
    private fun flushHeld() {
        val ts = heldTs
        if (ts == 0L) return
        heldTs = 0L
        val buf = held ?: return
        val res = heldRes ?: return
        try {
            save(buf, heldW, heldH, ts, res, heldKind)
        } catch (e: Exception) {
            Log.e(TAG, "save failed", e)
            listener.onStillsError("Could not save photo: ${e.message}")
        }
    }

    /** Save any held frame now (used when disarming). */
    fun flush() {
        workHandler.post { flushHeld() }
    }

    private fun save(buf: ByteBuffer, w: Int, h: Int, ts: Long, res: Detector.Result, kind: String) {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "${kind}_still_$stamp"
        val resolver = ctx.contentResolver

        // 1) The full RAW file.
        var dngUri: Uri? = null
        val ch = chars
        val capRes = results[ts]
        if (saveRaw && capRes != null && ch != null) {
            try {
                dngUri = insert(resolver, "$name.dng", "image/x-adobe-dng")
                resolver.openOutputStream(dngUri!!)?.use { out ->
                    DngCreator(ch, capRes).use { dc ->
                        dc.setOrientation(exifOrientation(orientationHint))
                        val px = buf.duplicate().order(ByteOrder.nativeOrder())
                        px.position(0)
                        dc.writeByteBuffer(out, Size(w, h), px, 0)
                    }
                }
                publish(resolver, dngUri)
            } catch (e: Exception) {
                Log.e(TAG, "DNG failed", e)
                dngUri?.let { try { resolver.delete(it, null, null) } catch (_: Exception) {} }
                dngUri = null
            }
        }

        // 2) A clean upright picture, added to the session's stack (Pro).
        val clean = preview(buf, w, h)
        val box = res.box?.let { rotateBox(it, orientationHint) }
        if (stacking && kind != "manual") {
            val n = Stacker.add(ctx, sessionId, clean, box, whole = false)
            if (n > 0) onStacked?.invoke(n)
        }

        // 3) The JPEG: the detection boxed in red, plus the mark in the free version.
        var bmp = clean.copy(Bitmap.Config.ARGB_8888, true)
        clean.recycle()
        box?.let { b ->
            val p = Paint().apply { color = Color.RED; style = Paint.Style.STROKE; strokeWidth = 4f }
            val pad = 20f
            Canvas(bmp).drawRect(b[0] * bmp.width - pad, b[1] * bmp.height - pad,
                b[2] * bmp.width + pad, b[3] * bmp.height + pad, p)
        }
        if (watermark) bmp = Watermark.stamp(bmp)
        val jpgUri = insert(resolver, "$name.jpg", "image/jpeg")
        resolver.openOutputStream(jpgUri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bmp.recycle()
        publish(resolver, jpgUri)

        val info = buildString {
            if (kind == "manual") append("manual save") else {
                append(res.reason).append(" · ").append(res.lengthPx).append(" px · jump ")
                append(String.format(Locale.US, "%.1f", res.meanJump)).append(" · ").append(res.cells).append(" cells")
            }
            if (settingsInfo.isNotEmpty()) append(" · ").append(settingsInfo)
            if (saveRaw && dngUri == null) append(" · no RAW file")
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
        val attach = withVideo
        if (!attach) EventLog.append(ctx, e)
        listener.onStillSaved(e, attach)
    }

    /** Box (0..1) in the camera's frame, turned the same way as the upright picture. */
    private fun rotateBox(b: FloatArray, deg: Int): FloatArray {
        fun turn(x: Float, y: Float): Pair<Float, Float> = when (deg) {
            90 -> Pair(1f - y, x)
            180 -> Pair(1f - x, 1f - y)
            270 -> Pair(y, 1f - x)
            else -> Pair(x, y)
        }
        val (ax, ay) = turn(b[0], b[1])
        val (bx, by) = turn(b[2], b[3])
        return floatArrayOf(min(ax, bx), min(ay, by), max(ax, bx), max(ay, by))
    }

    /** Half-resolution grayscale from the RAW data, turned upright. Dark sky stays dark; stars and streaks stand out. */
    private fun preview(buf: ByteBuffer, w: Int, h: Int): Bitmap {
        val c = cfg!!
        val pw = w / 2
        val ph = h / 2

        // Average each 2x2 Bayer block (one value per color group), minus black level.
        val sb = buf.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer()
        val r0 = ShortArray(w)
        val r1 = ShortArray(w)
        val vals = FloatArray(pw * ph)
        for (y in 0 until ph) {
            sb.position((2 * y) * w); sb.get(r0, 0, w)
            sb.position((2 * y + 1) * w); sb.get(r1, 0, w)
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

    /** Close the camera and wait for it. A frame still being held is saved first. */
    fun close() {
        closed = true
        workHandler.post { flushHeld() }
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
        workHandler.post {
            try { r?.close() } catch (_: Exception) {}
            results.clear()
        }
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
            return listOf(125, 250, 500, 1000, 2000, 4000).filter { it <= maxMs }.ifEmpty { listOf(250) }
        }

        fun label(ms: Int): String = if (ms < 1000) "1/${1000 / ms} s" else "${ms / 1000} s"
    }
}
