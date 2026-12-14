package com.brad.meteorcatch

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Finds sudden brightening in a downsampled luma grid.
 *
 * Each camera frame is averaged into a coarse grid (one cell = 8x8 pixels), compared to a
 * slowly adapting background, and cells that got brighter than the threshold become "hot".
 *
 * Lightning mode fires when a large share of the sky brightens at once.
 * Meteor mode ignores whole-sky changes and fires on a small hot blob that is either a long
 * thin streak in a single frame, or a blob that moves fast in a steady direction across frames.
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
    /** Brightness jump (0..255 levels, block averaged) for a cell to count as hot. */
    @Volatile var threshold = 18f
    /** Meteor: smallest blob in cells. */
    @Volatile var minCells = 3
    /** Lightning: share of unmasked sky that must brighten. */
    @Volatile var minAreaFrac = 0.10f
    /** Meteor: slowest motion that still counts, in grid cells per second. Planes are slower. */
    @Volatile var minSpeedCellsPerSec = 8f
    /** true = ignore this cell. Replaced wholesale, never mutated in place. */
    @Volatile var mask = BooleanArray(gw * gh)

    private val n = gw * gh
    private val bg = FloatArray(n)
    private val cur = FloatArray(n)
    private val hot = BooleanArray(n)
    private val seen = BooleanArray(n)
    private val queue = IntArray(n)
    private val acc = IntArray(gw)
    private var rowBuf = ByteArray(0)
    private var frames = 0

    private val trackX = ArrayList<Float>()
    private val trackY = ArrayList<Float>()
    private val trackT = ArrayList<Long>()

    @Volatile private var resetRequested = false

    /** Re-learn the background on the next frame (after setting changes, arming, etc). */
    fun reset() { resetRequested = true }

    fun process(plane: ByteBuffer, rowStride: Int, w: Int, h: Int, tsNs: Long): Result {
        if (resetRequested) {
            resetRequested = false
            frames = 0
            clearTrack()
        }
        downsample(plane, rowStride, w, h)

        if (frames == 0) System.arraycopy(cur, 0, bg, 0, n)
        frames++

        val m = mask
        val thr = threshold
        var hotCount = 0
        var unmasked = 0
        var sumD = 0f
        for (i in 0 until n) {
            val d = cur[i] - bg[i]
            val isHot = !m[i] && d > thr
            hot[i] = isHot
            if (!m[i]) unmasked++
            if (isHot) { hotCount++; sumD += d }
            // Hot cells adapt slowly so a meteor does not erase itself from the background.
            val alpha = if (isHot) 0.02f else 0.06f
            bg[i] += alpha * (cur[i] - bg[i])
        }

        if (frames < WARMUP_FRAMES || unmasked == 0) {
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

        val blob = largestBlob(thr) ?: run {
            expireTrack(tsNs)
            return Result(false, 0f, hotCount, null)
        }
        val maxCells = max(60, n / 40)
        if (blob.size < minCells || blob.size > maxCells) {
            expireTrack(tsNs)
            return Result(false, 0f, hotCount, null)
        }

        val box = floatArrayOf(
            blob.minX.toFloat() / gw, blob.minY.toFloat() / gh,
            (blob.maxX + 1).toFloat() / gw, (blob.maxY + 1).toFloat() / gh
        )

        // 1) A long thin streak inside one frame.
        val streak = blob.length >= max(4f, minCells + 2f) && blob.elongation >= 3f

        // 2) A blob moving fast in a steady direction over several frames.
        expireTrack(tsNs)
        trackX.add(blob.cx); trackY.add(blob.cy); trackT.add(tsNs)
        if (trackX.size > 2) {
            val k = trackX.size - 1
            val jump = dist(trackX[k - 1], trackY[k - 1], trackX[k], trackY[k])
            if (jump > MAX_JUMP_CELLS) {
                // Too far to be the same object. Start over from this point.
                val x = trackX[k]; val y = trackY[k]; val t = trackT[k]
                clearTrack(); trackX.add(x); trackY.add(y); trackT.add(t)
            }
        }
        while (trackX.size > 8) { trackX.removeAt(0); trackY.removeAt(0); trackT.removeAt(0) }

        var moving = false
        if (trackX.size >= 3) {
            val k = trackX.size - 1
            val dt = (trackT[k] - trackT[0]) / 1e9f
            val disp = dist(trackX[0], trackY[0], trackX[k], trackY[k])
            if (dt > 0f && disp >= 3f && disp / dt >= minSpeedCellsPerSec) {
                val ax = trackX[1] - trackX[0]; val ay = trackY[1] - trackY[0]
                val bx = trackX[k] - trackX[k - 1]; val by = trackY[k] - trackY[k - 1]
                val na = sqrt(ax * ax + ay * ay); val nb = sqrt(bx * bx + by * by)
                // Steady direction: first and latest steps point roughly the same way.
                moving = na < 0.3f || nb < 0.3f || (ax * bx + ay * by) / (na * nb) > 0.5f
            }
        }

        return if (streak || moving) Result(true, blob.sumD, hotCount, box)
        else Result(false, 0f, hotCount, box)
    }

    private fun downsample(plane: ByteBuffer, rowStride: Int, w: Int, h: Int) {
        val bw = w / gw
        val bh = h / gh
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
                    while (x < xEnd) { s += rowBuf[x].toInt() and 0xFF; x += 2 }
                    acc[gx] += s
                }
                rows++
                y += 2
            }
            val perRow = (bw + 1) / 2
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

    private fun largestBlob(thr: Float): Blob? {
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
        var sx = 0f; var sy = 0f; var sw = 0f; var sumD = 0f
        var minX = gw; var minY = gh; var maxX = 0; var maxY = 0
        for (q in 0 until size) {
            val i = queue[q]
            val x = i % gw; val y = i / gw
            val d = cur[i] - bg[i] + thr // weights stay positive even after bg moved
            sx += x * d; sy += y * d; sw += d; sumD += max(0f, cur[i] - bg[i])
            if (x < minX) minX = x; if (y < minY) minY = y
            if (x > maxX) maxX = x; if (y > maxY) maxY = y
        }
        val cx = sx / sw; val cy = sy / sw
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

    private fun expireTrack(tsNs: Long) {
        if (trackT.isNotEmpty() && abs(tsNs - trackT[trackT.size - 1]) > TRACK_GAP_NS) clearTrack()
    }

    private fun clearTrack() { trackX.clear(); trackY.clear(); trackT.clear() }

    private fun dist(x0: Float, y0: Float, x1: Float, y1: Float): Float {
        val dx = x1 - x0; val dy = y1 - y0
        return sqrt(dx * dx + dy * dy)
    }

    companion object {
        const val WARMUP_FRAMES = 20
        const val MAX_JUMP_CELLS = 30f
        const val TRACK_GAP_NS = 200_000_000L
    }
}
