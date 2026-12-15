package com.brad.meteorcatch

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlin.math.abs

/** Opens the main back camera and feeds three outputs: preview, encoder, and analysis frames. */
class CameraController(private val ctx: Context, private val listener: Listener) {

    interface Listener {
        fun onFrame(image: Image)
        fun onCameraError(msg: String)
    }

    class Config(
        val id: String,
        val videoSize: Size,
        val analysisSize: Size,
        val sensorOrientation: Int,
        val manualSensor: Boolean,
        val isoRange: Range<Int>?,
        val exposureRange: Range<Long>?,
        val canFocusInfinity: Boolean,
        val fpsRanges: Array<Range<Int>>,
        val maxFrameNs: Long,
        val zoomRange: Range<Float>?,
        /** Largest RAW sensor size, or null if the camera has no RAW output. */
        val rawSize: Size?,
        /** Average sensor black level, subtracted from RAW values. */
        val blackLevel: Float,
        val nrModes: IntArray,
        val edgeModes: IntArray
    ) {
        fun defaultIso(): Int = isoRange?.let { minOf(it.upper, maxOf(it.lower, 3200)) } ?: 800
    }

    private val manager = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val camThread = HandlerThread("camera").apply { start() }
    private val camHandler = Handler(camThread.looper)
    private val analysisThread = HandlerThread("analysis").apply { start() }
    private val analysisHandler = Handler(analysisThread.looper)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var targets: List<Surface> = emptyList()
    private var config: Config? = null
    @Volatile private var closed = false

    @SuppressLint("MissingPermission")
    fun open(cfg: Config, preview: Surface, encoder: Surface, settings: () -> RequestSettings) {
        config = cfg
        closed = false
        val r = ImageReader.newInstance(cfg.analysisSize.width, cfg.analysisSize.height, ImageFormat.YUV_420_888, 3)
        r.setOnImageAvailableListener({ ir ->
            val img = try { ir.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            try { if (!closed) listener.onFrame(img) } catch (_: Exception) { } finally { img.close() }
        }, analysisHandler)
        reader = r
        targets = listOf(preview, encoder, r.surface)

        try {
            manager.openCamera(cfg.id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (closed) { camera.close(); return }
                    device = camera
                    startSession(camera, settings())
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    device = null
                    listener.onCameraError("Camera disconnected")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    device = null
                    listener.onCameraError("Camera error $error")
                }
            }, camHandler)
        } catch (e: Exception) {
            listener.onCameraError("Could not open camera: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun startSession(camera: CameraDevice, s: RequestSettings) {
        try {
            camera.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(cs: CameraCaptureSession) {
                    if (closed) { cs.close(); return }
                    session = cs
                    applySettings(s)
                }

                override fun onConfigureFailed(cs: CameraCaptureSession) {
                    listener.onCameraError("This camera could not run preview, recording and analysis together")
                }
            }, camHandler)
        } catch (e: Exception) {
            listener.onCameraError("Session failed: ${e.message}")
        }
    }

    class RequestSettings(
        val fps: Int,
        val nightBoost: Boolean,
        val iso: Int,
        val focusInfinity: Boolean,
        val zoom: Float,
        val lowNr: Boolean
    )

    /** Rebuild and apply the repeating request (ISO, exposure, focus). Safe from any thread. */
    fun applySettings(s: RequestSettings) {
        camHandler.post {
            val cam = device ?: return@post
            val cs = session ?: return@post
            val cfg = config ?: return@post
            try {
                val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                targets.forEach { b.addTarget(it) }
                b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                val wantNs = 1_000_000_000L / s.fps
                val frameNs = if (cfg.maxFrameNs > 0) minOf(wantNs, cfg.maxFrameNs) else wantNs
                if (s.nightBoost && cfg.manualSensor && cfg.isoRange != null && cfg.exposureRange != null) {
                    b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                    b.set(CaptureRequest.SENSOR_FRAME_DURATION, frameNs)
                    val exp = minOf(frameNs * 95 / 100, cfg.exposureRange.upper)
                    b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, maxOf(exp, cfg.exposureRange.lower))
                    b.set(CaptureRequest.SENSOR_SENSITIVITY,
                        s.iso.coerceIn(cfg.isoRange.lower, cfg.isoRange.upper))
                } else {
                    b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                    pickFpsRange(cfg.fpsRanges, s.fps)?.let {
                        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
                    }
                }
                if (s.focusInfinity && cfg.canFocusInfinity) {
                    b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                    b.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
                } else {
                    b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    cfg.zoomRange?.let {
                        b.set(CaptureRequest.CONTROL_ZOOM_RATIO, s.zoom.coerceIn(it.lower, it.upper))
                    }
                }
                applyLowNoise(b, cfg, s.lowNr)
                cs.setRepeatingRequest(b.build(), null, camHandler)
            } catch (e: Exception) {
                listener.onCameraError("Could not apply camera settings: ${e.message}")
            }
        }
    }

    /** Close the camera and wait for it, so the encoder can be released safely afterwards. */
    fun close() {
        closed = true
        val done = java.util.concurrent.CountDownLatch(1)
        camHandler.post {
            try { session?.close() } catch (_: Exception) {}
            try { device?.close() } catch (_: Exception) {}
            session = null
            device = null
            done.countDown()
        }
        done.await(2, java.util.concurrent.TimeUnit.SECONDS)
        val r = reader
        reader = null
        analysisHandler.post { try { r?.close() } catch (_: Exception) {} }
    }

    fun shutdown() {
        camThread.quitSafely()
        analysisThread.quitSafely()
    }

    companion object {
        fun pick(ctx: Context): Config? {
            val manager = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            // Prefer the first back camera (on Pixels this is the main wide lens).
            val id = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraMetadata.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull() ?: return null
            val ch = manager.getCameraCharacteristics(id)
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null

            val recSizes = map.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
            val sixteenNine = recSizes.filter { abs(it.width * 9 - it.height * 16) <= 16 }
            val video = sixteenNine.filter { it.width <= 1920 }.maxByOrNull { it.width }
                ?: recSizes.filter { it.width <= 1920 }.maxByOrNull { it.width * it.height }
                ?: return null

            val yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
            val sameAspect = yuvSizes.filter {
                abs(it.width.toLong() * video.height - it.height.toLong() * video.width) <= video.width.toLong() * 8
            }
            val analysis = sameAspect.filter { it.width in 640..1280 }.maxByOrNull { it.width }
                ?: yuvSizes.filter { it.width in 320..1280 }.maxByOrNull { it.width }
                ?: return null

            val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val manual = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
            val minFocus = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f

            return Config(
                id = id,
                videoSize = video,
                analysisSize = analysis,
                sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
                manualSensor = manual,
                isoRange = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE),
                exposureRange = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE),
                canFocusInfinity = minFocus > 0f,
                fpsRanges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray(),
                maxFrameNs = ch.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: 0L,
                zoomRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                    ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null,
                rawSize = if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW))
                    map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }
                else null,
                blackLevel = ch.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let { p ->
                    (p.getOffsetForIndex(0, 0) + p.getOffsetForIndex(1, 0) +
                        p.getOffsetForIndex(0, 1) + p.getOffsetForIndex(1, 1)) / 4f
                } ?: 64f,
                nrModes = ch.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0),
                edgeModes = ch.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: IntArray(0)
            )
        }

        /** Less noise smoothing and no sharpening: both turn sensor noise into streak-like blobs. */
        fun applyLowNoise(b: CaptureRequest.Builder, c: Config, on: Boolean) {
            if (!on) return
            val nr = when {
                c.nrModes.contains(CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL) -> CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL
                c.nrModes.contains(CameraMetadata.NOISE_REDUCTION_MODE_OFF) -> CameraMetadata.NOISE_REDUCTION_MODE_OFF
                else -> null
            }
            nr?.let { b.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
            if (c.edgeModes.contains(CameraMetadata.EDGE_MODE_OFF)) {
                b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
            }
        }

        fun pickFpsRange(ranges: Array<Range<Int>>, fps: Int): Range<Int>? {
            // A wide range like 7-30 lets auto exposure slow down in the dark; prefer it.
            return ranges.filter { it.upper == fps }.minByOrNull { it.lower }
                ?: ranges.filter { fps in it.lower..it.upper }.minByOrNull { it.upper - it.lower }
        }
    }
}
