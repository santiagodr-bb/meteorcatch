package com.brad.meteorcatch

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What happened during one armed session, caught or not, so a quiet sky can be told apart from
 * a broken night. Written to the session log when the session stops, and every 10 minutes while
 * armed so a crash or heat stop still leaves a record.
 *
 * Updated from the camera threads, read from the UI thread; every method is synchronized.
 */
class SessionReport(
    val sessionId: Long,
    private val mode: String,
    private val plan: String,
    private val settings: String,
    private val batteryStart: Int,
    private val charging: Boolean
) {
    class NearMiss(val time: Long, val reason: String, val lengthPx: Int, val jump: Float, val score: Float)

    private val startMs = System.currentTimeMillis()
    private var frames = 0L
    private var firstNs = 0L
    private var lastNs = 0L
    private val noiseHist = IntArray(101)
    private var maxNoise = 0
    private var noisyFrames = 0L
    private var maxSkyFrac = 0f

    private var triggers = 0
    private var photos = 0
    private var clips = 0
    private val planes = ArrayList<Long>()
    private var lastPlaneMs = 0L
    private var skyChanges = 0
    private var lastSkyChangeMs = 0L

    private var nearMisses = 0
    private var lastNearMs = 0L
    private var smallPieces = 0
    private var lastSmallMs = 0L
    private val best = ArrayList<NearMiss>()

    private val warnings = LinkedHashSet<String>()
    private var hottest = 0

    /** Video encoder and watermark frame counters when the session started. */
    var encoderStart = -1L
    var watermarkStart = -1L

    @Synchronized
    fun onFrame(res: Detector.Result, tsNs: Long) {
        frames++
        if (firstNs == 0L) firstNs = tsNs
        lastNs = tsNs
        val hot = res.hotCells
        noiseHist[hot.coerceIn(0, 100)]++
        if (hot > maxNoise) maxNoise = hot
        if (hot > 5) noisyFrames++
        if (res.skyFrac > maxSkyFrac && !res.triggered) maxSkyFrac = res.skyFrac

        val now = System.currentTimeMillis()
        if (res.triggered) triggers++
        // One plane can block many frames in a row; count it once per 5 s.
        if (res.planeBlock || res.planeSeen || res.vetoTs != 0L) {
            if (now - lastPlaneMs > 5_000L) planes.add(now)
            lastPlaneMs = now
        }
        if (res.skyChange) {
            if (now - lastSkyChangeMs > 2_000L) skyChanges++
            lastSkyChangeMs = now
        }
        if (res.nearMiss.isNotEmpty() && res.nearSmall) {
            // Small pieces: counted, but never listed or snapshotted (mostly noise lining up).
            if (now - lastSmallMs > 1_000L) smallPieces++
            lastSmallMs = now
        } else if (res.nearMiss.isNotEmpty()) {
            if (now - lastNearMs > 1_000L) nearMisses++
            lastNearMs = now
            if (best.size < 5 || res.nearScore > best.last().score) {
                // The same object over several frames: keep only its best frame.
                val same = best.indexOfFirst { now - it.time < 1_500L }
                val nm = NearMiss(now, res.nearMiss, res.lengthPx, res.meanJump, res.nearScore)
                if (same >= 0) {
                    if (best[same].score < nm.score) best[same] = nm
                } else {
                    best.add(nm)
                }
                best.sortByDescending { it.score }
                while (best.size > 5) best.removeAt(best.size - 1)
            }
        }
    }

    @Synchronized fun photoSaved() { photos++ }
    @Synchronized fun clipSaved() { clips++ }
    @Synchronized fun warn(msg: String) { if (warnings.size < 10) warnings.add(msg) }
    @Synchronized fun thermal(status: Int) { if (status > hottest) hottest = status }

    // ------------------------------------------------------------- near-miss snapshots

    private class Snap(val score: Float, val uri: android.net.Uri)
    private val snaps = ArrayList<Snap>()
    private var lastSnapMs = 0L
    private var snapPending = false

    /** True if a snapshot of this near miss would be among the session's best 5. */
    @Synchronized
    fun wantSnapshot(score: Float): Boolean {
        if (score < 0.5f || snapPending) return false
        val now = System.currentTimeMillis()
        if (now - lastSnapMs < 10_000L) return false
        if (snaps.size >= 5 && score <= snaps.minOf { it.score }) return false
        lastSnapMs = now
        snapPending = true
        return true
    }

    /** Record a saved snapshot. Returns the snapshot that dropped out of the best 5, to delete. */
    @Synchronized
    fun addSnapshot(score: Float, uri: android.net.Uri?): android.net.Uri? {
        snapPending = false
        if (uri == null) return null
        snaps.add(Snap(score, uri))
        if (snaps.size <= 5) return null
        val worst = snaps.minByOrNull { it.score }!!
        snaps.remove(worst)
        return worst.uri
    }

    // ------------------------------------------------------------- the report

    @Synchronized
    fun text(
        stopReason: String?,
        batteryEnd: Int,
        encoderNow: Long,
        watermark: String,
        watermarkNow: Long,
        loggedSaves: Int
    ): String {
        val now = System.currentTimeMillis()
        val t = SimpleDateFormat("h:mm a", Locale.US)
        val ts = SimpleDateFormat("h:mm:ss a", Locale.US)
        val minutes = (now - startMs) / 60_000.0
        val secs = maxOf(1.0, (now - startMs) / 1000.0)
        fun rate(n: Long) = String.format(Locale.US, "%.1f", n / secs)
        fun num(n: Long) = String.format(Locale.US, "%,d", n)

        return buildString {
            append("Session report · ").append(mode).append(" · ").append(plan).append('\n')
            append("Armed ").append(t.format(Date(startMs))).append(" to ").append(t.format(Date(now)))
            append(String.format(Locale.US, " (%.0f min)", minutes))
            append(" · ").append(if (stopReason == null) "still armed (checkpoint)" else "stopped: $stopReason").append('\n')
            append("Settings: ").append(settings).append('\n')
            append("Camera: ").append(num(frames)).append(" frames analyzed (").append(rate(frames)).append(" per second)")
            if (frames == 0L) append(" · NO FRAMES: the camera was not delivering pictures")
            append('\n')
            if (encoderStart >= 0) {
                val enc = encoderNow - encoderStart
                append("Video: ").append(num(enc)).append(" frames encoded (").append(rate(enc)).append(" per second)")
                if (enc == 0L && frames > 0) append(" · NO VIDEO FRAMES: clips could not be saved")
                append('\n')
            } else {
                append("Video: off\n")
            }
            append("Watermark step: ").append(watermark)
            if (watermarkStart >= 0) append(", ").append(num(watermarkNow - watermarkStart)).append(" frames passed")
            append('\n')
            append("Noise: typical ").append(median()).append(" · highest ").append(maxNoise)
            val pct = if (frames > 0) noisyFrames * 100.0 / frames else 0.0
            append(String.format(Locale.US, " · above 5 for %.1f%% of frames", pct)).append('\n')
            if (mode.startsWith("Lightning")) {
                append(String.format(Locale.US, "Biggest brightening that did not fire: %.1f%% of the sky\n", maxSkyFrac * 100))
            }
            append("Catches: ").append(triggers).append(" trigger frames · ").append(photos).append(" photos · ")
            append(clips).append(" clips · ").append(loggedSaves).append(" logged saves").append('\n')
            append("Planes or satellites skipped: ").append(planes.size)
            if (planes.isNotEmpty()) {
                append(" (").append(planes.take(30).joinToString(", ") { ts.format(Date(it)) })
                if (planes.size > 30) append(", ...")
                append(")")
            }
            append('\n')
            append("Whole-sky changes ignored: ").append(skyChanges).append('\n')
            append("Near misses: ").append(nearMisses)
            if (best.isNotEmpty()) {
                append(" · best ").append(best.size).append(':')
                for (b in best) {
                    append("\n  ").append(ts.format(Date(b.time))).append(" · ").append(b.reason)
                    append(" · ").append(b.lengthPx).append(" px · jump ")
                    append(String.format(Locale.US, "%.1f", b.jump))
                    append(String.format(Locale.US, " · %.0f%% of the way to passing", b.score * 100))
                }
            }
            append('\n')
            append("Small pieces (under half a streak, not listed): ").append(smallPieces).append('\n')
            append("Near-miss snapshots: ").append(snaps.size)
            if (snaps.isNotEmpty()) append(" in Pictures/FlashCatch/Diagnostics (nearmiss_...)")
            append('\n')
            append("Battery ").append(batteryStart).append("% to ").append(batteryEnd).append('%')
            if (charging) append(" (charging at start)")
            append(" · hottest: ").append(thermalName(hottest)).append('\n')
            append("Warnings: ").append(if (warnings.isEmpty()) "none" else warnings.joinToString(" | "))
        }
    }

    private fun median(): Int {
        if (frames == 0L) return 0
        var acc = 0L
        for (i in noiseHist.indices) {
            acc += noiseHist[i]
            if (acc * 2 >= frames) return i
        }
        return 100
    }

    private fun thermalName(s: Int) = when (s) {
        0 -> "normal"
        1 -> "light"
        2 -> "moderate"
        3 -> "severe"
        4 -> "critical"
        else -> "emergency"
    }
}
