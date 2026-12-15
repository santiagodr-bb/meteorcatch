package com.brad.meteorcatch

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Finds sudden brightening in a fine luma grid (one cell = 2x2 pixels of the analysis frame).
 *
 * Each cell keeps its own running background and its own noise level. A cell is "hot" when it
 * brightens by more than [sigmaK] times its usual noise, so busy spots (twinkling stars, sensor
 * noise) need a bigger jump than calm dark sky. Small cells keep thin, faint streaks from being
 * averaged away.
 *
 * Lightning mode fires when a large share of the sky brightens at once.
 * Meteor mode ignores whole-sky changes and fires on a small hot blob that is either a long
 * thin streak in one frame (long exposures), or a blob that moves fast in a steady direction
 * across frames (short exposures).
 */
class Detector(val gw: Int, val gh: Int) {

    enum class Kind { METEOR, LIGHTNING }

    class Result(
        val triggered: Boolean,
        val score: Float,
        val hotCells: Int,
        /** Normalized l, t, r, b of the detection in image coordinates, or null. */
        val box: FloatArray?
    )

    @Volatile var mode = Kind.METEOR
    /** How many times its own noise a cell must brighten to count as hot. Lower = more sensitive. */
    @Volatile var sigmaK = 4.5f
    /** Meteor: smallest blob in cells. */
    @Volatile var minCells = 3
    /** Lightning: share of unmasked sky that must brighten. */
    @Volatile var minAreaFrac = 0.10f
    /** true = ignore this cell. Replaced wholesale, never mutated in place. */
    @Volatile var mask = BooleanArray(gw * gh)

    /** Grid cells per pixel of a 1280-wide frame, so pixel-based limits work at any grid size. */
    private val cellsPerPx = gw / 1280f
    /** Slowest motion that counts as a meteor (planes and satellites are slower). */
    private val minSpeed = 64f * cellsPerPx
    /** Shortest single-frame streak that counts. */
    private val minStreak = 24f * cellsPerPx
    /** Farther than this between frames means a different object. */
    private val maxJump = 240f * cellsPerPx

    private val n = gw * gh
    private val bg = FloatArray(n)
    private val vr = FloatArray(n)
    private val cur = FloatArray(n)
    private val hot = BooleanArray(n)
    private val seen = BooleanArray(n)
    private val queue = IntArray(n)
    private val acc = IntArray(gw)
    private var rowBuf = ByteArray(0)
    private var frames = 0
    private var startNs = 0L
    private var lastNs = 0L
    private var frameNs = 33_000_000L

    private val trackX = ArrayList<Float>()
    private val trackY = ArrayList<Float>()
    private val trackT = ArrayList<Long>()

    @Volatile private var resetRequested = false

    /** Re-learn the background on the next frame (after setting changes, arming, zoom, etc). */
    fun reset() { resetRequested = true }

    fun process(plane: ByteBuffer, rowStride: Int, w: Int, h: Int, tsNs: Long): Result {
        if (resetRequested) {
            resetRequested = false
            frames = 0
            clearTrack()
        }
        downsample(plane, rowStride, w, h)

        if (frames == 0) {
            System.arraycopy(cur, 0, bg, 0, n)
            java.util.Arrays.fill(vr, 4f)
            startNs = tsNs
        } else if (tsNs > lastNs) {
            frameNs = tsNs - lastNs
        }
        lastNs = tsNs
        frames++
        // Learn the sky for about a second (at least 5 frames) before anything can trigger.
        val warm = frames < 5 || tsNs - startNs < 1_000_000_000L

        val m = mask
        val k = sigmaK
        var hotCount = 0
        var unmasked = 0
        var sumD = 0f
        for (i in 0 until n) {
            val d = cur[i] - bg[i]
            val thr = max(FLOOR, k * sqrt(vr[i]))
            val isHot = !m[i] && d > thr && !warm
            hot[i] = isHot
            if (!m[i]) unmasked++
            if (isHot) {
                hotCount++
                sumD += d
                // Adapt slowly so a meteor does not erase itself; leave the noise estimate alone.
                bg[i] += 0.02f * d
            } else {
                bg[i] += 0.06f * d
                vr[i] += (if (warm) 0.15f else 0.03f) * (d * d - vr[i])
            }
        }

        if (warm || unmasked == 0) {
            clearTrack()
            return Result(false, 0f, hotCount, null)
        }

        val frac = hotCount.toFloat() / unmasked

        if (mode == Kind.LIGHTNING) {
            return if (frac >= minAreaFrac) Result(true, sumD, hotCount, null)
            else Result(false, 0f, hotCount, null)
        }

        // Meteor mode. A big global change (lightning, headlights, exposure shift) is not a meteor.
        if (frac > 0.05f) {
            clearTrack()
            return Result(false, 0f, hotCount, null)
        }

        val gapNs = max(TRACK_GAP_NS, frameNs * 5 / 2)
        val blob = largestBlob() ?: run {
            expireTrack(tsNs, gapNs)
            return Result(false, 0f, hotCount, null)
        }
        val maxCells = max(60, n / 40)
        if (blob.size < minCells || blob.size > maxCells) {
            expireTrack(tsNs, gapNs)
            return Result(false, 0f, hotCount, null)
        }

        val box = floatArrayOf(
            blob.minX.toFloat() / gw, blob.minY.toFloat() / gh,
            (blob.maxX + 1).toFloat() / gw, (blob.maxY + 1).toFloat() / gh
        )

        // 1) A long thin streak inside one frame.
        val streak = blob.length >= minStreak && blob.elongation >= 3f

        // 2) A blob moving fast in a steady direction over several frames.
        expireTrack(tsNs, gapNs)
        trackX.add(blob.cx); trackY.add(blob.cy); trackT.add(tsNs)
        if (trackX.size > 2) {
            val last = trackX.size - 1
            val jump = dist(trackX[last - 1], trackY[last - 1], trackX[last], trackY[last])
            if (jump > maxJump) {
                // Too far to be the same object. Start over from this point.
                val x = trackX[last]; val y = trackY[last]; val t = trackT[last]
                clearTrack(); trackX.add(x); trackY.add(y); trackT.add(t)
            }
        }
        while (trackX.size > 8) { trackX.removeAt(0); trackY.removeAt(0); trackT.removeAt(0) }

        // Motion only counts at short exposures (1/15 s and faster). At longer exposures a meteor
        // already shows as a streak inside one frame, and random noise specks can fake a moving dot.
        // The dot must be seen at least 4 times, always moving forward along one straight line.
        var moving = false
        if (frameNs <= 85_000_000L && trackX.size >= 4) {
            val last = trackX.size - 1
            val dt = (trackT[last] - trackT[0]) / 1e9f
            var ux = trackX[last] - trackX[0]
            var uy = trackY[last] - trackY[0]
            val disp = sqrt(ux * ux + uy * uy)
            if (dt > 0f && disp >= minStreak && disp / dt >= minSpeed) {
                ux /= disp; uy /= disp
                val tol = max(3f, 0.1f * disp)
                moving = true
                for (j in 0..last) {
                    if (j > 0 && (trackX[j] - trackX[j - 1]) * ux + (trackY[j] - trackY[j - 1]) * uy <= 0f) moving = false
                    if (abs((trackX[j] - trackX[0]) * uy - (trackY[j] - trackY[0]) * ux) > tol) moving = false
                }
            }
        }

        return if (streak || moving) Result(true, blob.sumD, hotCount, box)
        else Result(false, 0f, hotCount, box)
    }

    private fun downsample(plane: ByteBuffer, rowStride: Int, w: Int, h: Int) {
        val bw = w / gw
        val bh = h / gh
        val step = if (bw >= 4) 2 else 1
        if (rowBuf.size < w) rowBuf = ByteArray(w)
        val limit = plane.limit()
        for (gy in 0 until gh) {
            java.util.Arrays.fill(acc, 0)
            var rows = 0
            var y = gy * bh
            val yEnd = (gy + 1) * bh
            while (y < yEnd) {
                val start = y * rowStride
                val len = minOf(w, limit - start)
                if (len <= 0) break
                plane.position(start)
                plane.get(rowBuf, 0, len)
                for (gx in 0 until gw) {
                    var s = 0
                    var x = gx * bw
                    val xEnd = minOf((gx + 1) * bw, len)
                    while (x < xEnd) { s += rowBuf[x].toInt() and 0xFF; x += step }
                    acc[gx] += s
                }
                rows++
                y += step
            }
            val perRow = (bw + step - 1) / step
            val count = max(1, rows * perRow)
            val base = gy * gw
            for (gx in 0 until gw) cur[base + gx] = acc[gx].toFloat() / count
        }
    }

    private class Blob(
        val size: Int, val cx: Float, val cy: Float, val sumD: Float,
        val minX: Int, val minY: Int, val maxX: Int, val maxY: Int,
        val length: Float, val elongation: Float
    )

    private fun largestBlob(): Blob? {
        java.util.Arrays.fill(seen, false)
        var bestStart = -1
        var bestSize = 0
        for (i in 0 until n) {
            if (!hot[i] || seen[i]) continue
            val size = flood(i)
            if (size > bestSize) { bestSize = size; bestStart = i }
        }
        if (bestStart < 0) return null

        // Measure the winning blob.
        java.util.Arrays.fill(seen, false)
        val size = flood(bestStart)
        var sx = 0f; var sy = 0f; var sumD = 0f
        var minX = gw; var minY = gh; var maxX = 0; var maxY = 0
        for (q in 0 until size) {
            val i = queue[q]
            val x = i % gw; val y = i / gw
            sx += x; sy += y; sumD += max(0f, cur[i] - bg[i])
            if (x < minX) minX = x; if (y < minY) minY = y
            if (x > maxX) maxX = x; if (y > maxY) maxY = y
        }
        val cx = sx / size; val cy = sy / size
        var xx = 0f; var yy = 0f; var xy = 0f
        for (q in 0 until size) {
            val i = queue[q]
            val dx = (i % gw) + 0f - cx; val dy = (i / gw) + 0f - cy
            xx += dx * dx; yy += dy * dy; xy += dx * dy
        }
        xx /= size; yy /= size; xy /= size
        val tr = xx + yy
        val disc = sqrt(max(0f, (xx - yy) * (xx - yy) / 4f + xy * xy))
        val l1 = tr / 2f + disc
        val l2 = max(tr / 2f - disc, 1f / 12f) // a single cell row still has width 1
        return Blob(
            size, cx, cy, sumD, minX, minY, maxX, maxY,
            length = sqrt(12f * l1),
            elongation = sqrt(l1 / l2)
        )
    }

    /** 8-connected flood fill from [start]; fills [queue] and returns the blob size. */
    private fun flood(start: Int): Int {
        var head = 0
        var tail = 0
        queue[tail++] = start
        seen[start] = true
        while (head < tail) {
            val i = queue[head++]
            val x = i % gw; val y = i / gw
            for (dy in -1..1) {
                val ny = y + dy
                if (ny < 0 || ny >= gh) continue
                for (dx in -1..1) {
                    val nx = x + dx
                    if ((dx == 0 && dy == 0) || nx < 0 || nx >= gw) continue
                    val j = ny * gw + nx
                    if (hot[j] && !seen[j]) { seen[j] = true; queue[tail++] = j }
                }
            }
        }
        return tail
    }

    private fun expireTrack(tsNs: Long, gapNs: Long) {
        if (trackT.isNotEmpty() && abs(tsNs - trackT[trackT.size - 1]) > gapNs) clearTrack()
    }

    private fun clearTrack() { trackX.clear(); trackY.clear(); trackT.clear() }

    private fun dist(x0: Float, y0: Float, x1: Float, y1: Float): Float {
        val dx = x1 - x0; val dy = y1 - y0
        return sqrt(dx * dx + dy * dy)
    }

    companion object {
        /** Never treat a jump smaller than this many brightness levels as hot. */
        const val FLOOR = 2f
        const val TRACK_GAP_NS = 200_000_000L
    }
}
