package com.brad.meteorcatch

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.Image
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

class MainActivity : Activity(), CameraController.Listener, ClipRecorder.Listener, SurfaceHolder.Callback {

    private lateinit var prefs: Prefs
    private lateinit var camera: CameraController
    private var cfg: CameraController.Config? = null
    private lateinit var stills: StillsCamera
    private var stillsActive = false
    @Volatile private var diagOn = true
    private var lastDiagMs = 0L
    private val diagExec = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var recorder: ClipRecorder? = null
    private var watermarker: VideoWatermark? = null
    @Volatile private var stackCount = 0
    private var versionTaps = 0
    private var lastVersionTap = 0L
    @Volatile private var detector: Detector? = null
    /** The armed session's report, written to the log at stop and every 10 minutes. */
    @Volatile private var report: SessionReport? = null
    /** Warnings since the camera started, copied into the next session report. */
    private val cameraWarnings = java.util.Collections.synchronizedList(ArrayList<String>())
    /** How the free version's watermark step is doing, for the session report. */
    @Volatile private var watermarkStatus = "not used"
    /** Video health check while armed: encoder frame count at the last check. */
    private var lastPackets = -1L
    private var stalledChecks = 0

    private var surfaceReady = false
    private var running = false
    @Volatile private var armed = false
    @Volatile private var flip = false
    private var orientationHint = 0
    private var sessionId = 0L
    private var savedCount = 0
    @Volatile private var lastHot = 0
    @Volatile private var lastUiUpdate = 0L
    private var batteryPct = 100
    private var plugged = true
    private var darkLevel = 0 // 0 normal, 1 red, 2 blackout
    private var message: String? = null
    private var messageUntil = 0L

    private val ui = Handler(Looper.getMainLooper())

    // Views
    private lateinit var surfaceView: SurfaceView
    private lateinit var overlay: OverlayView
    private lateinit var redTint: View
    private lateinit var blackout: View
    private lateinit var status: TextView
    private lateinit var buttonColumn: LinearLayout
    private lateinit var armBtn: Button
    private lateinit var modeBtn: Button
    private lateinit var saveBtn: Button
    private lateinit var maskBtn: Button
    private lateinit var darkBtn: Button
    private lateinit var logBtn: Button
    private lateinit var setBtn: Button
    private lateinit var settingsScroll: ScrollView
    private lateinit var settingsBox: LinearLayout

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this)
        camera = CameraController(this, this)
        stills = StillsCamera(this, stillsListener)
        diagOn = prefs.diagnostics
        cfg = try { CameraController.pick(this) } catch (_: Exception) { null }

        buildUi()
        hideSystemBars()

        surfaceView.holder.addCallback(this)
        cfg?.let { surfaceView.holder.setFixedSize(it.videoSize.width, it.videoSize.height) }
        if (cfg == null) showMessage("No usable camera found", 600_000)

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
        applyDarkLevel()
        refreshButtons()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .addThermalStatusListener(mainExecutor, thermalListener)
        maybeStart()
        ui.post(statusTick)
    }

    override fun onPause() {
        super.onPause()
        if (armed) setArmed(false, "app closed or screen turned off")
        stopCamera()
        try { unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
        (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .removeThermalStatusListener(thermalListener)
        ui.removeCallbacks(statusTick)
    }

    override fun onDestroy() {
        super.onDestroy()
        stopCamera()
        camera.shutdown()
        stills.shutdown()
        diagExec.shutdown()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) maybeStart()
            else showMessage("Camera permission is needed to watch the sky", 600_000)
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        maybeStart()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        if (armed) setArmed(false, "app closed or screen turned off")
        stopCamera()
    }

    // ---------------------------------------------------------------- camera pipeline

    private fun maybeStart() {
        if (running || !surfaceReady) return
        cameraWarnings.clear()
        watermarkStatus = "not used (no video)"
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val c = cfg ?: return
        orientationHint = computeOrientationHint(c.sensorOrientation)
        flip = orientationHint == 180
        if (useStills()) {
            startStills(c)
            return
        }

        val rec = try {
            ClipRecorder(this, c.videoSize.width, c.videoSize.height, prefs.fps, orientationHint, this)
        } catch (e: Exception) {
            showMessage("Could not start video encoder: ${e.message}", 15_000)
            return
        }
        rec.preUs = prefs.preSec * 1_000_000L
        rec.postUs = maxOf(prefs.postSec * 1_000_000L, minPostUs())
        recorder = rec
        applyPlan()

        val d = Detector(c.analysisSize.width / 2, c.analysisSize.height / 2)
        applyDetectorSettings(d)
        detector = d

        camera.open(c, surfaceView.holder.surface, encoderInput(rec, c)) { requestSettings() }
        running = true
        refreshButtons()
    }

    private fun stopCamera() {
        if (!running) return
        if (armed) endReport("camera restarted (settings change) or stopped")
        running = false
        armed = false
        detector = null
        if (stillsActive) {
            stills.detector = null
            stills.armed = false
            stills.close()
            stillsActive = false
        } else {
            camera.close()
        }
        // The camera has stopped; take down the watermark step before the encoder.
        watermarker?.release()
        watermarker = null
        recorder?.release()
        recorder = null
        refreshButtons()
    }

    private fun restartCamera() {
        val wasArmed = armed
        stopCamera()
        maybeStart()
        if (wasArmed) setArmed(true)
    }

    private fun requestSettings(): CameraController.RequestSettings {
        val c = cfg
        val iso = if (prefs.iso > 0) prefs.iso else c?.defaultIso() ?: 800
        return CameraController.RequestSettings(prefs.fps, prefs.nightBoost, iso, prefs.focusInfinity, prefs.zoom, prefs.lowNr)
    }

    /** Meteor mode runs on RAW frames whenever the camera offers them. */
    private fun useStills(): Boolean =
        prefs.mode == Detector.Kind.METEOR && cfg?.rawSize != null

    /** How long after a meteor trigger the plane check may still cancel it. */
    private fun watchWindowMs(): Long {
        val frameMs = if (useStills()) prefs.stillsMs.toLong() else 1000L / prefs.fps
        return maxOf(2_500L, frameMs * 7 / 2)
    }

    /** Clips must stay open past the plane check, and long enough for the RAW photo to attach. */
    private fun minPostUs(): Long = when {
        prefs.mode != Detector.Kind.METEOR -> 0L
        useStills() -> watchWindowMs() * 1000 + 4_000_000L
        else -> watchWindowMs() * 1000 + 1_500_000L
    }

    private fun startStills(c: CameraController.Config) {
        val raw = c.rawSize ?: return
        stillsActive = true
        val d = Detector(raw.width / 8, raw.height / 8)
        applyDetectorSettings(d)
        detector = d
        stills.detector = d
        stills.orientationHint = orientationHint
        stills.settingsInfo = settingsSummary()
        // Video clips alongside RAW: the recorder runs at the RAW frame rate (at least 1 fps).
        var encoder: Surface? = null
        if (prefs.meteorVideo) {
            val fps = maxOf(1, 1000 / prefs.stillsMs)
            val rec = try {
                ClipRecorder(this, c.videoSize.width, c.videoSize.height, fps, orientationHint, this)
            } catch (e: Exception) {
                showMessage("Video clips unavailable: ${e.message}", 15_000)
                null
            }
            if (rec != null) {
                rec.preUs = prefs.preSec * 1_000_000L
                rec.postUs = maxOf(prefs.postSec * 1_000_000L, minPostUs())
                rec.sessionId = sessionId
                recorder = rec
                encoder = encoderInput(rec, c)
            }
        }
        applyPlan()
        stills.open(c, surfaceView.holder.surface, encoder) { stillsSettings() }
        running = true
        refreshButtons()
    }

    /**
     * The surface the camera should draw video into. Free: through the watermark step.
     * Pro (or if the watermark step can't start): straight into the encoder.
     */
    private fun encoderInput(rec: ClipRecorder, c: CameraController.Config): Surface {
        if (prefs.pro) {
            watermarkStatus = "off (Pro)"
            return rec.inputSurface
        }
        return try {
            val wm = VideoWatermark(rec.inputSurface, c.videoSize.width, c.videoSize.height, orientationHint)
            watermarker = wm
            watermarkStatus = "on"
            wm.inputSurface
        } catch (e: Exception) {
            // Clips go unmarked; mark their photos instead.
            rec.stampPhotos = true
            watermarkStatus = "unavailable (${e.message})"
            warn("Video watermark unavailable on this phone")
            showMessage("Video watermark unavailable on this phone", 8_000)
            rec.inputSurface
        }
    }

    /** Free/Pro features that can change without restarting the camera. */
    private fun applyPlan() {
        val pro = prefs.pro
        val stack = pro && prefs.stacking
        val onStacked: (Int) -> Unit = { n -> stackCount = n }
        stills.watermark = !pro
        stills.saveRaw = pro
        stills.stacking = stack
        stills.onStacked = onStacked
        recorder?.let {
            it.stacking = stack
            it.onStacked = onStacked
        }
    }

    private fun stillsSettings(): StillsCamera.Settings {
        val r = requestSettings()
        return StillsCamera.Settings(prefs.stillsMs, r.iso, prefs.focusInfinity, prefs.zoom, prefs.lowNr)
    }

    /** Send the current exposure, ISO, focus, zoom and noise settings to whichever camera is running. */
    private fun pushCameraSettings() {
        if (stillsActive) {
            stills.settingsInfo = settingsSummary()
            stills.applySettings(stillsSettings())
        } else {
            camera.applySettings(requestSettings())
        }
    }

    /** Short settings summary added to every log entry. */
    private fun settingsSummary(): String {
        val iso = requestSettings().iso
        val exp = when {
            stillsActive -> StillsCamera.label(prefs.stillsMs)
            prefs.nightBoost -> "1/${prefs.fps} s"
            else -> "auto ${prefs.fps} fps"
        }
        // Meteor mode on RAW ignores the less-smoothing setting (its video keeps noise reduction).
        val nr = if (stillsActive) (if (stills.withVideo) " · video NR on" else "") else if (prefs.lowNr) " · low NR" else ""
        return "$exp · ISO $iso · sens ${prefs.sensitivity}$nr"
    }

    private val stillsListener = object : StillsCamera.Listener {
        override fun onStillFrame(res: Detector.Result) {
            lastHot = res.hotCells
            if (armed) report?.onFrame(res, SystemClock.elapsedRealtimeNanos())
            if (res.vetoTs != 0L) {
                recorder?.cancel()
                ui.post { showMessage("Skipped a plane or satellite", 4_000) }
            }
            if (res.triggered && armed) {
                val info = "${res.reason} · ${res.lengthPx} px · jump ${"%.1f".format(res.meanJump)} · " +
                    "${res.cells} cells · ${settingsSummary()}"
                recorder?.trigger("meteor", res.score, info)
                val box = res.box?.let {
                    if (flip) RectF(1f - it[2], 1f - it[3], 1f - it[0], 1f - it[1])
                    else RectF(it[0], it[1], it[2], it[3])
                }
                ui.post { overlay.showDetection(box) }
            }
        }

        override fun onStillSaved(e: EventLog.Event, attachToClip: Boolean) {
            if (e.kind != "manual") report?.photoSaved()
            val rec = recorder
            val photo = e.photo
            if (attachToClip && rec != null && photo != null) rec.attachPhoto(photo, e.info)
            else onClipSaved(e)
        }

        override fun onStillsError(msg: String) {
            warn(msg)
            ui.post { showMessage(msg, 15_000) }
        }

        override fun wantNearMissSnapshot(res: Detector.Result): Boolean =
            diagOn && report?.wantSnapshot(res.nearScore) == true

        override fun onNearMissSnapshot(y: ByteArray, w: Int, h: Int, box: FloatArray, res: Detector.Result) {
            saveNearMiss(y, w, h, box, res)
        }
    }

    private fun warn(msg: String) {
        if (cameraWarnings.size < 10 && msg !in cameraWarnings) cameraWarnings.add(msg)
        report?.warn(msg)
    }

    /** Copy an 8-bit plane without row padding. */
    private fun copyY(buf: java.nio.ByteBuffer, rowStride: Int, w: Int, h: Int): ByteArray {
        val y = ByteArray(w * h)
        val lim = buf.limit()
        for (r in 0 until h) {
            val start = r * rowStride
            val len = minOf(w, lim - start)
            if (len <= 0) break
            buf.position(start)
            buf.get(y, r * w, len)
        }
        return y
    }

    /** Save a near-miss snapshot; keep only the session's best 5 on the phone. */
    private fun saveNearMiss(y: ByteArray, w: Int, h: Int, box: FloatArray, res: Detector.Result) {
        val r = report ?: return
        if (y.isEmpty() || w == 0) { r.addSnapshot(res.nearScore, null); return }
        val info = "near miss: ${res.nearMiss} · ${res.lengthPx} px · jump ${"%.1f".format(res.meanJump)} · " +
            "${(res.nearScore * 100).toInt()}% of the way · ${settingsSummary()}"
        val ctx = applicationContext
        diagExec.execute {
            var uri: android.net.Uri? = null
            try { uri = Diagnostics.save(ctx, y, w, h, box, info, "nearmiss") } catch (_: Exception) {}
            val drop = r.addSnapshot(res.nearScore, uri)
            if (drop != null) try { ctx.contentResolver.delete(drop, null, null) } catch (_: Exception) {}
        }
    }

    /** Copy the analysis frame now (the camera reuses it), then save it in the background. */
    private fun saveDiagnostic(buf: java.nio.ByteBuffer, rowStride: Int, w: Int, h: Int, box: FloatArray?, info: String) {
        val now = SystemClock.uptimeMillis()
        if (now - lastDiagMs < 5_000) return
        lastDiagMs = now
        val y = copyY(buf, rowStride, w, h)
        val ctx = applicationContext
        diagExec.execute {
            try { Diagnostics.save(ctx, y, w, h, box, info) } catch (_: Exception) {}
        }
    }

    @Suppress("DEPRECATION")
    private fun computeOrientationHint(sensor: Int): Int {
        val deg = when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return (sensor - deg + 360) % 360
    }

    private fun applyDetectorSettings(d: Detector) {
        d.mode = prefs.mode
        d.sigmaK = prefs.sigmaK()
        d.minCells = prefs.minCells()
        d.minAreaFrac = prefs.minAreaFrac()
        d.minJump = if (stillsActive) 1f else prefs.minJump()
        d.mask = buildMask(d)
        if (stillsActive) stills.settingsInfo = settingsSummary()
    }

    private fun setZoom(z: Float) {
        val range = cfg?.zoomRange ?: return
        val nz = z.coerceIn(range.lower, range.upper)
        if (kotlin.math.abs(nz - prefs.zoom) < 0.01f) return
        prefs.zoom = nz
        pushCameraSettings()
        detector?.reset()
        updateStatus()
    }

    private fun buildMask(d: Detector): BooleanArray {
        val rects = prefs.maskRects
        val m = BooleanArray(d.gw * d.gh)
        if (rects.isEmpty()) return m
        for (gy in 0 until d.gh) for (gx in 0 until d.gw) {
            var x = (gx + 0.5f) / d.gw
            var y = (gy + 0.5f) / d.gh
            if (flip) { x = 1f - x; y = 1f - y }
            m[gy * d.gw + gx] = rects.any { it.contains(x, y) }
        }
        return m
    }

    // Analysis thread.
    override fun onFrame(image: Image) {
        val d = detector ?: return
        val plane = image.planes[0]
        val res = d.process(plane.buffer, plane.rowStride, image.width, image.height, image.timestamp)
        lastHot = res.hotCells
        if (armed) {
            report?.onFrame(res, image.timestamp)
            val b = res.box
            if (b != null && res.nearMiss.isNotEmpty() && !res.nearSmall && diagOn && report?.wantSnapshot(res.nearScore) == true) {
                saveNearMiss(copyY(plane.buffer, plane.rowStride, image.width, image.height),
                    image.width, image.height, b, res)
            }
        }
        if (res.vetoTs != 0L) {
            recorder?.cancel()
            ui.post { showMessage("Skipped a plane or satellite", 4_000) }
        }
        // Camera timestamp of this frame. The encoder gets the same timestamp for the same
        // capture, so the recorder can find this exact frame in the video.
        val frameUs = image.timestamp / 1000L
        val lightning = d.mode == Detector.Kind.LIGHTNING
        if (res.triggered && armed) {
            val kind = if (lightning) "lightning" else "meteor"
            val info = "${res.reason} · ${res.lengthPx} px · jump ${"%.1f".format(res.meanJump)} · " +
                "${res.cells} cells · ${settingsSummary()}"
            // Lightning photos go to the brightest frame of the flash, so rank by sky brightness.
            recorder?.trigger(kind, if (lightning) res.flash else res.score, info, res.box, frameUs)
            if (diagOn) saveDiagnostic(plane.buffer, plane.rowStride, image.width, image.height, res.box, info)
            val box = res.box?.let {
                if (flip) RectF(1f - it[2], 1f - it[3], 1f - it[0], 1f - it[1])
                else RectF(it[0], it[1], it[2], it[3])
            }
            ui.post { overlay.showDetection(box) }
        }
        // Keep ranking frames after the trigger: the flash usually peaks a frame or more later.
        if (lightning && armed) recorder?.offerPeak(frameUs, res.flash)
    }

    override fun onCameraError(msg: String) {
        warn(msg)
        ui.post { showMessage(msg, 15_000) }
    }

    override fun onClipSaved(e: EventLog.Event) {
        if (e.video.isNotEmpty() && e.kind != "manual") report?.clipSaved()
        ui.post {
            if (e.session == sessionId) savedCount++
            if (e.video.isEmpty()) showMessage("Saved ${e.kind} photo", 4_000)
            else showMessage("Saved ${e.kind} clip (${"%.1f".format(e.seconds)} s)", 4_000)
        }
    }

    override fun onRecorderError(msg: String) {
        warn(msg)
        ui.post { showMessage(msg, 15_000) }
    }

    // ---------------------------------------------------------------- arming and guards

    private fun setArmed(on: Boolean, stopReason: String = "STOP tapped") {
        if (on) {
            if (!running) maybeStart()
            if (!running) {
                showMessage("Camera is not running", 6_000)
                return
            }
            sessionId = System.currentTimeMillis()
            savedCount = 0
            stackCount = 0
            recorder?.sessionId = sessionId
            stills.sessionId = sessionId
            detector?.reset()
            startReport()
            armed = true
            stills.armed = true
        } else {
            if (armed) endReport(stopReason)
            armed = false
            stills.armed = false
            stills.flush()
            recorder?.flush()
        }
        refreshButtons()
        updateStatus()
    }

    private fun modeLabel(): String = when {
        prefs.mode == Detector.Kind.LIGHTNING -> "Lightning"
        useStills() && stills.withVideo -> "Meteor (RAW + video)"
        useStills() -> "Meteor (RAW photos)"
        else -> "Meteor (video)"
    }

    private fun planLabel(): String = "${if (prefs.pro) "Pro" else "Free"} · build ${BuildConfig.VERSION_NAME}"

    private fun startReport() {
        val c = cfg
        val focus = if (prefs.focusInfinity && c?.canFocusInfinity == true) " · focus infinity" else ""
        val zoom = if (c?.zoomRange != null) " · ${"%.1f".format(prefs.zoom)}x" else ""
        val mask = if (prefs.maskRects.isNotEmpty()) " · mask on" else ""
        val r = SessionReport(sessionId, modeLabel(), planLabel(), settingsSummary() + focus + zoom + mask,
            batteryPct, plugged)
        recorder?.let { r.encoderStart = it.packets }
        watermarker?.let { r.watermarkStart = it.framesDrawn }
        synchronized(cameraWarnings) { cameraWarnings.forEach { r.warn(it) } }
        r.thermal((getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus)
        report = r
        lastPackets = -1L
        stalledChecks = 0
        ui.removeCallbacks(checkpoint)
        ui.postDelayed(checkpoint, CHECKPOINT_MS)
        ui.removeCallbacks(videoCheck)
        ui.postDelayed(videoCheck, VIDEO_CHECK_MS)
    }

    private fun reportText(r: SessionReport, stopReason: String?): String {
        val wm = watermarker
        val status = if (wm != null && wm.frameErrors > 0) "$watermarkStatus, ${wm.frameErrors} frames failed"
            else watermarkStatus
        return r.text(stopReason, batteryPct, recorder?.packets ?: 0L, status, wm?.framesDrawn ?: 0L, savedCount)
    }

    private fun writeReport(r: SessionReport, stopReason: String?) {
        val text = reportText(r, stopReason)
        val e = EventLog.Event(System.currentTimeMillis(), r.sessionId, "session", "", null,
            ((System.currentTimeMillis() - r.sessionId) / 1000f), text)
        val ctx = applicationContext
        diagExec.execute { try { EventLog.putSession(ctx, e) } catch (_: Exception) {} }
    }

    private fun endReport(stopReason: String) {
        val r = report ?: return
        report = null
        ui.removeCallbacks(checkpoint)
        ui.removeCallbacks(videoCheck)
        writeReport(r, stopReason)
    }

    private val checkpoint = object : Runnable {
        override fun run() {
            val r = report ?: return
            writeReport(r, null)
            ui.postDelayed(this, CHECKPOINT_MS)
        }
    }

    /**
     * While armed with video on: if the encoder has had no new frames for two checks in a row,
     * clips can't be saved. Say so on screen and in the report. Photos still save.
     */
    private val videoCheck = object : Runnable {
        override fun run() {
            if (report == null) return
            val rec = recorder
            if (rec != null) {
                val now = rec.packets
                if (lastPackets >= 0 && now == lastPackets) stalledChecks++ else stalledChecks = 0
                lastPackets = now
                if (stalledChecks == 2) {
                    val wm = watermarker
                    val why = if (wm != null) " (watermark step passed ${wm.framesDrawn} frames)" else ""
                    val msg = "Video is not recording: clips can't be saved right now$why. Photos still save."
                    warn(msg)
                    showMessage(msg, 600_000)
                }
            }
            ui.postDelayed(this, VIDEO_CHECK_MS)
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level >= 0 && scale > 0) batteryPct = level * 100 / scale
            plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            if (armed && !plugged && batteryPct <= prefs.batteryStop) {
                setArmed(false, "battery cutoff at $batteryPct%")
                showMessage("Stopped at $batteryPct% battery. Clips captured so far are saved.", 600_000)
            }
        }
    }

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { st ->
        report?.thermal(st)
        if (st >= PowerManager.THERMAL_STATUS_SEVERE && running) {
            if (armed) setArmed(false, "heat guard (phone too hot)")
            stopCamera()
            showMessage("Stopped: the phone is too hot. Let it cool, then tap ARM.", 600_000)
        }
    }

    // ---------------------------------------------------------------- status

    private val statusTick = object : Runnable {
        override fun run() {
            updateStatus()
            ui.postDelayed(this, 500)
        }
    }

    private fun showMessage(msg: String, durationMs: Long) {
        message = msg
        messageUntil = SystemClock.uptimeMillis() + durationMs
        updateStatus()
    }

    private fun updateStatus() {
        lastUiUpdate = SystemClock.uptimeMillis()
        val modeName = when {
            prefs.mode == Detector.Kind.LIGHTNING -> "LIGHTNING"
            useStills() && stills.withVideo -> "METEOR (RAW + video)"
            useStills() -> "METEOR (RAW photos)"
            else -> "METEOR"
        }
        val head = when {
            armed -> "● ARMED · $modeName"
            running -> "○ Watching, not armed · $modeName"
            else -> "○ Camera stopped"
        }
        val c = cfg
        val exposure = if (useStills()) "${StillsCamera.label(prefs.stillsMs)} · ISO ${requestSettings().iso}"
        else if (prefs.nightBoost && c?.manualSensor == true) {
            val iso = requestSettings().iso
            "1/${prefs.fps}s · ISO $iso"
        } else "Auto exposure · ${prefs.fps} fps"
        val focus = if (prefs.focusInfinity && c?.canFocusInfinity == true) " · focus ∞" else ""
        val zoom = if (c?.zoomRange != null) " · ${"%.1f".format(prefs.zoom)}x" else ""
        val power = if (plugged) "Battery $batteryPct% (charging)" else "Battery $batteryPct%"
        val sb = StringBuilder()
        sb.append(head).append('\n')
        val stacked = if (prefs.pro && prefs.stacking && stackCount > 0) " · Stacked: $stackCount" else ""
        sb.append("Saved: $savedCount$stacked · Noise: $lastHot cells · $power").append('\n')
        sb.append(exposure).append(focus).append(zoom).append(if (prefs.pro) " · Pro" else " · Free")
        val m = message
        if (m != null && SystemClock.uptimeMillis() < messageUntil) sb.append('\n').append(m)
        status.text = sb.toString()
    }

    // ---------------------------------------------------------------- UI

    private fun fg(): Int = if (darkLevel > 0) Color.rgb(255, 50, 50) else Color.WHITE

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        val frame = AspectFrame(this)
        cfg?.let { frame.aspect = it.videoSize.width.toFloat() / it.videoSize.height }
        surfaceView = SurfaceView(this)
        redTint = View(this).apply { setBackgroundColor(Color.argb(150, 90, 0, 0)) }
        blackout = View(this).apply { setBackgroundColor(Color.BLACK) }
        overlay = OverlayView(this).apply {
            rects = prefs.maskRects.toMutableList()
            onMaskChanged = { list ->
                prefs.maskRects = list
                detector?.let { it.mask = buildMask(it) }
            }
            onZoom = { f -> setZoom(prefs.zoom * f) }
        }
        val match = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        frame.addView(surfaceView, match)
        frame.addView(redTint, FrameLayout.LayoutParams(match))
        frame.addView(blackout, FrameLayout.LayoutParams(match))
        frame.addView(overlay, FrameLayout.LayoutParams(match))
        root.addView(frame, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))

        status = TextView(this).apply {
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setBackgroundColor(Color.argb(140, 0, 0, 0))
        }
        root.addView(status, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START
        ).apply { setMargins(dp(12), dp(12), dp(12), dp(12) ) })

        buttonColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        armBtn = addButton("ARM") { setArmed(!armed) }
        modeBtn = addButton("MODE") {
            // Meteor (RAW + video where possible) <-> Lightning (video)
            prefs.mode = if (prefs.mode == Detector.Kind.METEOR) Detector.Kind.LIGHTNING else Detector.Kind.METEOR
            if (useStills() != stillsActive) restartCamera()
            else detector?.let { applyDetectorSettings(it); it.reset() }
            refreshButtons(); updateStatus()
            if (settingsScroll.visibility == View.VISIBLE) buildSettings()
        }
        saveBtn = addButton("SAVE NOW") {
            if (running) {
                if (stillsActive) stills.forceSave = true
                recorder?.trigger("manual", 0f, "manual save · ${settingsSummary()}")
                showMessage("Saving...", 4_000)
            }
        }
        maskBtn = addButton("MASK") {
            overlay.editing = !overlay.editing
            refreshButtons()
        }
        darkBtn = addButton("RED") {
            darkLevel = (darkLevel + 1) % 3
            applyDarkLevel()
        }
        logBtn = addButton("LOG") { startActivity(Intent(this, LogActivity::class.java)) }
        setBtn = addButton("SETTINGS") {
            if (settingsScroll.visibility == View.VISIBLE) settingsScroll.visibility = View.GONE
            else { buildSettings(); settingsScroll.visibility = View.VISIBLE }
        }
        root.addView(buttonColumn, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL
        ).apply { setMargins(dp(8), dp(8), dp(12), dp(8)) })

        settingsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(16))
        }
        settingsScroll = ScrollView(this).apply {
            setBackgroundColor(Color.argb(235, 12, 12, 16))
            addView(settingsBox)
            visibility = View.GONE
        }
        root.addView(settingsScroll, FrameLayout.LayoutParams(
            dp(380), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END
        ).apply { rightMargin = dp(130) })

        setContentView(root)
    }

    private fun addButton(text: String, onClick: () -> Unit): Button {
        val b = Button(this).apply {
            this.text = text
            textSize = 12f
            isAllCaps = false
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { onClick() }
        }
        buttonColumn.addView(b, LinearLayout.LayoutParams(dp(112), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })
        return b
    }

    private fun styleButton(b: Button, active: Boolean) {
        val color = fg()
        b.setTextColor(if (active && darkLevel == 0) Color.BLACK else color)
        b.background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(
                when {
                    active && darkLevel == 0 -> Color.rgb(80, 255, 140)
                    active -> Color.argb(200, 90, 0, 0)
                    else -> Color.argb(150, 0, 0, 0)
                }
            )
            setStroke(dp(1), if (darkLevel > 0) Color.rgb(120, 0, 0) else Color.argb(120, 255, 255, 255))
        }
    }

    private fun refreshButtons() {
        if (!::armBtn.isInitialized) return
        armBtn.text = if (armed) "STOP" else "ARM"
        modeBtn.text = when {
            prefs.mode == Detector.Kind.LIGHTNING -> "Mode: Lightning"
            else -> "Mode: Meteor"
        }
        saveBtn.text = "Save now"
        maskBtn.text = if (overlay.editing) "Mask: done" else "Mask"
        darkBtn.text = when (darkLevel) { 1 -> "Red mode"; 2 -> "Screen dark"; else -> "Normal view" }
        logBtn.text = "Log"
        setBtn.text = "Settings"
        styleButton(armBtn, armed)
        styleButton(modeBtn, false)
        styleButton(saveBtn, false)
        styleButton(maskBtn, overlay.editing)
        styleButton(darkBtn, false)
        styleButton(logBtn, false)
        styleButton(setBtn, false)
    }

    private fun applyDarkLevel() {
        redTint.visibility = if (darkLevel == 1) View.VISIBLE else View.GONE
        blackout.visibility = if (darkLevel == 2) View.VISIBLE else View.GONE
        overlay.redMode = darkLevel > 0
        status.setTextColor(fg())
        val lp = window.attributes
        lp.screenBrightness = if (darkLevel > 0) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
        refreshButtons()
        if (settingsScroll.visibility == View.VISIBLE) buildSettings()
    }

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
        }
    }

    // ---------------------------------------------------------------- settings panel

    private fun buildSettings() {
        val box = settingsBox
        box.removeAllViews()
        val c = cfg

        box.addView(heading("Settings"))

        box.addView(note("Sensitivity: set it as high as you can while the Noise number stays near 0 to 2."))
        box.addView(slider(1, 100, prefs.sensitivity, { "Sensitivity: $it" }) {
            prefs.sensitivity = it
            detector?.let { d -> applyDetectorSettings(d) }
        })

        val sizeTitle: (Int) -> String = if (prefs.mode == Detector.Kind.LIGHTNING) {
            { v -> "Smallest flash: ${((0.02f + v / 100f * 0.48f) * 100).roundToInt()}% of sky" }
        } else {
            { v -> "Smallest streak: ${1 + v / 10} cells" }
        }
        box.addView(slider(1, 100, prefs.minSize, sizeTitle) {
            prefs.minSize = it
            detector?.let { d -> applyDetectorSettings(d) }
        })

        box.addView(slider(1, 10, prefs.preSec, { "Keep before trigger: $it s" }) {
            prefs.preSec = it
            recorder?.preUs = it * 1_000_000L
        })
        box.addView(slider(1, 15, prefs.postSec, { "Keep after trigger: $it s" }) {
            prefs.postSec = it
            recorder?.postUs = maxOf(it * 1_000_000L, minPostUs())
        })

        box.addView(heading("Camera"))
        box.addView(note(if (prefs.mode == Detector.Kind.METEOR)
            "Exposure per frame. Longer exposures gather more light, so fainter meteors show up, " +
                "but the video gets choppier. For faster speeds, switch to Lightning mode."
            else "Exposure per frame. Use 1/30 s for the sharpest lightning video; longer exposures " +
                "show fainter flashes but the video gets choppier."))
        if (useStills() && c != null) {
            box.addView(note("Meteor mode reads the sensor's RAW data directly, with no smoothing. Each meteor " +
                "is saved as a JPEG (plus a full RAW DNG in Pro), and a video clip if turned on below."))
            val sRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (ms in StillsCamera.exposureChoices(c)) {
                val b = Button(this).apply {
                    text = StillsCamera.label(ms)
                    isAllCaps = false
                    textSize = 12f
                    setOnClickListener {
                        if (prefs.stillsMs != ms) {
                            prefs.stillsMs = ms
                            // The video recorder's frame rate follows the exposure, so restart it.
                            if (prefs.meteorVideo) restartCamera() else {
                                pushCameraSettings()
                                detector?.reset()
                            }
                            buildSettings()
                        }
                    }
                }
                styleButton(b, prefs.stillsMs == ms)
                sRow.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = dp(6)
                })
            }
            box.addView(sRow)
            box.addView(toggle("Record video clips too", prefs.meteorVideo) {
                prefs.meteorVideo = it
                restartCamera()
                buildSettings()
            })
        }
        if (!useStills()) {
        val longOk = c?.manualSensor == true && prefs.nightBoost
        val rates = if (longOk) intArrayOf(30, 15, 8, 4, 2) else intArrayOf(30, 15)
        val fpsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (f in rates) {
            val b = Button(this).apply {
                text = "1/$f"
                isAllCaps = false
                textSize = 12f
                setOnClickListener {
                    if (prefs.fps != f) {
                        prefs.fps = f
                        restartCamera()
                        buildSettings()
                    }
                }
            }
            styleButton(b, prefs.fps == f)
            fpsRow.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6)
            })
        }
        box.addView(fpsRow)
        }

        if (c?.manualSensor == true) {
            if (!useStills()) box.addView(toggle("Night boost (manual exposure)", prefs.nightBoost) {
                prefs.nightBoost = it
                if (!it && prefs.fps < 15) {
                    // Long exposures need manual mode.
                    prefs.fps = 15
                    restartCamera()
                } else {
                    pushCameraSettings()
                    detector?.reset()
                }
                buildSettings()
            })
            val range = c.isoRange
            if ((prefs.nightBoost || useStills()) && range != null) {
                val lo = ln(range.lower.toDouble())
                val hi = ln(range.upper.toDouble())
                fun toIso(p: Int) = exp(lo + (hi - lo) * p / 100.0).roundToInt()
                fun toPos(iso: Int) = ((ln(iso.toDouble()) - lo) / (hi - lo) * 100).roundToInt().coerceIn(0, 100)
                val current = requestSettings().iso
                box.addView(slider(0, 100, toPos(current), { "ISO ${toIso(it)}" }) {
                    prefs.iso = toIso(it)
                    pushCameraSettings()
                    detector?.reset()
                })
            }
        } else {
            box.addView(note("This camera does not allow manual exposure, so auto exposure is used."))
        }

        if (c?.canFocusInfinity == true) {
            box.addView(toggle("Lock focus at infinity", prefs.focusInfinity) {
                prefs.focusInfinity = it
                pushCameraSettings()
            })
        }

        if (c?.zoomRange != null) {
            box.addView(note("Pinch the preview to zoom. Wider views cover more sky, so they catch more meteors."))
            box.addView(Button(this).apply {
                text = "Reset zoom to 1x"
                isAllCaps = false
                styleButton(this, false)
                setOnClickListener { setZoom(1f) }
            })
        }

        box.addView(heading("Detection"))
        box.addView(toggle("Less noise smoothing (recommended)", prefs.lowNr) {
            prefs.lowNr = it
            pushCameraSettings()
            detector?.reset()
        })
        box.addView(note("Lightning mode only. Meteor mode reads RAW, which is never smoothed, and keeps " +
            "the camera's noise reduction for its video so clips look cleaner."))
        box.addView(toggle("Save diagnostic snapshots", prefs.diagnostics) {
            prefs.diagnostics = it
            diagOn = it
        })
        box.addView(note("Saved to Pictures/FlashCatch/Diagnostics. Meteor mode saves the session's best 5 " +
            "near misses (nearmiss_...), objects that almost passed as a meteor, so you can see what was turned " +
            "down. Its own photo already shows each catch. Lightning mode saves a snapshot of each trigger " +
            "(diag_...). Every session also writes a report to the Log, caught or not. Share sends it."))

        box.addView(heading("FlashCatch Pro"))
        if (prefs.pro) {
            box.addView(note("Pro is on: no watermark, full RAW (DNG) files in Meteor mode, and streak stacking."))
            box.addView(toggle("Streak stacking", prefs.stacking) {
                prefs.stacking = it
                applyPlan()
            })
            box.addView(note("Each armed session builds one picture with every catch layered in, updated after " +
                "each catch: Pictures/FlashCatch/stack_(start time).jpg."))
        } else {
            box.addView(note("Free version: photos and clips carry a small FlashCatch mark, and Meteor mode saves " +
                "JPEG photos only. Pro removes the mark and adds full RAW (DNG) files and streak stacking."))
            box.addView(toggle("Streak stacking (Pro)", false) {
                showMessage("Streak stacking is part of FlashCatch Pro", 5_000)
                buildSettings()
            })
        }

        box.addView(heading("Power"))
        box.addView(slider(5, 50, prefs.batteryStop, { "Stop at battery: $it%" }) { prefs.batteryStop = it })

        box.addView(heading("Mask"))
        box.addView(Button(this).apply {
            text = "Clear all mask boxes"
            isAllCaps = false
            styleButton(this, false)
            setOnClickListener {
                prefs.maskRects = emptyList()
                this@MainActivity.overlay.rects = mutableListOf()
                detector?.let { d -> d.mask = buildMask(d) }
            }
        })

        box.addView(TextView(this).apply {
            text = "FlashCatch ${BuildConfig.VERSION_NAME} · ${if (prefs.pro) "Pro" else "Free"}"
            textSize = 12f
            setTextColor(if (darkLevel > 0) Color.rgb(170, 30, 30) else Color.rgb(140, 140, 150))
            setPadding(0, dp(18), 0, dp(4))
            setOnClickListener { onVersionTap() }
        })

        box.addView(Button(this).apply {
            text = "Close"
            isAllCaps = false
            styleButton(this, true)
            setOnClickListener { settingsScroll.visibility = View.GONE }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(16)
        })
    }

    /** Test builds only: tap the version 7 times to switch between Free and Pro. */
    private fun onVersionTap() {
        if (!BuildConfig.TEST_TOOLS) return
        val now = SystemClock.uptimeMillis()
        if (now - lastVersionTap > 1_500) versionTaps = 0
        lastVersionTap = now
        versionTaps++
        if (versionTaps in 4..6) showMessage("${7 - versionTaps} more taps for the test switch", 1_500)
        if (versionTaps >= 7) {
            versionTaps = 0
            prefs.pro = !prefs.pro
            // The watermark step sits in the camera pipeline, so restart it.
            restartCamera()
            buildSettings()
            showMessage(if (prefs.pro) "Test switch: Pro" else "Test switch: Free", 6_000)
        }
    }

    private fun heading(t: String) = TextView(this).apply {
        text = t
        textSize = 17f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(fg())
        setPadding(0, dp(14), 0, dp(4))
    }

    private fun note(t: String) = TextView(this).apply {
        text = t
        textSize = 12f
        setTextColor(if (darkLevel > 0) Color.rgb(170, 30, 30) else Color.rgb(170, 170, 180))
        setPadding(0, dp(2), 0, dp(4))
    }

    private fun slider(min: Int, max: Int, value: Int, title: (Int) -> String, onChange: (Int) -> Unit): View {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), 0, dp(6)) }
        val label = TextView(this).apply { textSize = 14f; setTextColor(fg()); text = title(value) }
        val bar = SeekBar(this).apply {
            this.min = min
            this.max = max
            progress = value.coerceIn(min, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    label.text = title(p)
                    if (fromUser) onChange(p)
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        wrap.addView(label)
        wrap.addView(bar)
        return wrap
    }

    @Suppress("UseSwitchCompatOrMaterialCode")
    private fun toggle(t: String, value: Boolean, onChange: (Boolean) -> Unit): View {
        return Switch(this).apply {
            text = t
            textSize = 14f
            setTextColor(fg())
            isChecked = value
            setPadding(0, dp(8), 0, dp(8))
            setOnCheckedChangeListener { _, on -> onChange(on) }
        }
    }

    companion object {
        private const val CHECKPOINT_MS = 10 * 60_000L
        private const val VIDEO_CHECK_MS = 15_000L
        private const val REQ_CAMERA = 1
    }
}

/** Keeps the preview at the camera's aspect ratio, centered and as large as fits. */
class AspectFrame(ctx: Context) : FrameLayout(ctx) {
    var aspect = 16f / 9f

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        var mw = w
        var mh = (w / aspect).toInt()
        if (mh > h) {
            mh = h
            mw = (h * aspect).toInt()
        }
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(mw, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(mh, MeasureSpec.EXACTLY)
        )
    }
}
