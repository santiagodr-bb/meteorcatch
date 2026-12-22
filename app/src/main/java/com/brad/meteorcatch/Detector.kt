package com.brad.meteorcatch

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Finds sudden brightening in a fine brightness grid.
 *
 * Each cell keeps its own running background and its own noise level. A cell is "hot" when it
 * brightens by more than [sigmaK] times its usual noise AND by at least [minJump] levels, so
 * busy spots (twinkling stars, sensor noise) need a bigger jump than calm dark sky, and nothing
 * below a real minimum brightness change counts.
 *
 * Lightning mode fires when a large share of the sky brightens at once.
 * Meteor mode first removes any small brightening of the whole frame (a porch light, thin cloud
 * catching light) and then looks for either a straight, thin, unbroken streak in one frame, or
 * (at short exposures only) a dot moving forward along a straight line across 4+ frames.
 * Planes and satellites: anything seen for over a second moving along one steady straight path
 * is skipped, and a trigger whose object keeps moving steadily afterwards is cancelled.
 */
class Detector(val gw: Int, val gh: Int) {

    enum class Kind { METEOR, LIGHTNING }

    class Result(
        val triggered: Boolean,
        val score: Float,
        val hotCells: Int,
        /** Normalized l, t, r, b of the detection in image coordinates, or null. */
        val box: FloatArray?,
        /** "streak", "motion" or "flash" when triggered. */
        val reason: String = "",
        /** Streak length in pixels of a 1280-wide frame. */
        val lengthPx: Int = 0,
        /** Average brightness jump of the detected cells. */
        val meanJump: Float = 0f,
        val cells: Int = 0,
        /** Brightness shift of the whole frame that was removed this frame. */
        val shift: Float = 0f,
        /** Timestamp of an earlier trigger that turned out to be a plane or satellite (cancel it). */
        val vetoTs: Long = 0L,
        /** Timestamp of an earlier trigger that passed the plane check (safe to keep). */
        val keepTs: Long = 0L,
        /**
         * Report only, never changes what fires. When a streak-like object was turned down, the
         * tests it failed (for example "too short, too faint"). Empty when there was no candidate.
         */
        val nearMiss: String = "",
        /** How close the near miss came to passing every test, 0..1 (1 = passed them all). */
        val nearScore: Float = 0f,
        /** A streak was found but it was moving like a plane or satellite, so it was skipped. */
        val planeBlock: Boolean = false,
        /** Meteor mode: a big part of the frame changed at once (lights, clouds, exposure). */
        val skyChange: Boolean = false,
        /** Share of the unmasked sky that brightened this frame. */
        val skyFrac: Float = 0f,
        /** The near miss is only a small piece (under half the shortest streak). Report only. */
        val nearSmall: Boolean = false,
        /**
         * Report only: something is moving along a steady path like a plane or satellite, either
         * as a blob the plane check already tracks or as a small dot it would not otherwise see.
         */
        val planeSeen: Boolean = false,
        /**
         * Lightning mode: how much brighter the unmasked sky is than its background on average.
         * Measured on every frame, so the brightest frame of a flash can be picked for the photo.
         */
        val flash: Float = 0f
    )

    @Volatile var mode = Kind.METEOR
    /** How many times its own noise a cell must brighten to count as hot. Lower = more sensitive. */
    @Volatile var sigmaK = 4.5f
    /** Smallest brightness jump that can ever count, in the input's brightness units. */
    @Volatile var minJump = 5f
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
    private val dd = FloatArray(n)
    private val hot = BooleanArray(n)
    private val seen = BooleanArray(n)
    private val queue = IntArray(n)
    private val acc = IntArray(gw)
    private var rowBuf = ByteArray(0)
    private var frames = 0
    private var startNs = 0L
    private var lastNs = 0L
    private var frameNs = 33_000_000L

    /** Where the main bright object was in recent frames, to spot planes and satellites. */
    private class Seen(val ts: Long, val cx: Float, val cy: Float, val size: Int)
    private val seenLog = ArrayDeque<Seen>()
    /** The trigger being watched to see whether it keeps moving like a plane. */
    private var watch: Seen? = null
    /** Report only: recent positions of the main small dot, to spot planes seen only as dots. */
    private val dotLog = ArrayDeque<Seen>()

    private val trackX = ArrayList<Float>()
    private val trackY = ArrayList<Float>()
    private val trackT = ArrayList<Long>()

    @Volatile private var resetRequested = false

    /** Re-learn the background on the next frame (after setting changes, arming, zoom, etc). */
    fun reset() { resetRequested = true }

    /** Video path: an 8-bit luma plane, averaged into the grid here. */
    fun process(plane: ByteBuffer, rowStride: Int, w: Int, h: Int, tsNs: Long): Result {
        downsample(plane, rowStride, w, h)
        return analyze(tsNs)
    }

    /** Stills path: a grid already filled by the caller (gw * gh values). */
    fun processGrid(values: FloatArray, tsNs: Long): Result {
        System.arraycopy(values, 0, cur, 0, n)
        return analyze(tsNs)
    }

    private fun analyze(tsNs: Long): Result {
        if (resetRequested) {
            resetRequested = false
            frames = 0
            clearTrack()
            seenLog.clear()
            dotLog.clear()
            watch = null
        }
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
        val floor = max(0.5f, minJump)

        // Whole-frame brightness shift, measured on calm cells only (meteor mode). In lightning
        // mode the whole-frame change is the signal, so it is left in.
        var shift = 0f
        if (mode == Kind.METEOR && !warm) {
            var sum = 0.0
            var cnt = 0
            for (i in 0 until n) {
                if (m[i]) continue
                val d = cur[i] - bg[i]
                if (abs(d) < 3f * sqrt(vr[i]) + floor) { sum += d; cnt++ }
            }
            if (cnt > 0) shift = (sum / cnt).toFloat()
        }

        var hotCount = 0
        var unmasked = 0
        var sumD = 0f
        for (i in 0 until n) {
            val d = cur[i] - bg[i] - shift
            dd[i] = d
            val thr = max(floor, k * sqrt(vr[i]))
            val isHot = !m[i] && d > thr && !warm
            hot[i] = isHot
            if (!m[i]) unmasked++
            if (isHot) {
                hotCount++
                sumD += d
                // Adapt slowly so a meteor does not erase itself; leave the noise estimate alone.
                bg[i] += shift + 0.02f * d
            } else {
                bg[i] += shift + 0.06f * d
                vr[i] += (if (warm) 0.15f else 0.03f) * (d * d - vr[i])
            }
        }

        // A trigger that nothing contradicted for the whole watch window is confirmed.
        var keepTs = 0L
        watch?.let {
            if (tsNs - it.ts > max(2_500_000_000L, frameNs * 7 / 2)) { keepTs = it.ts; watch = null }
        }

        if (warm || unmasked == 0) {
            clearTrack()
            return Result(false, 0f, hotCount, null, shift = shift, keepTs = keepTs)
        }

        val frac = hotCount.toFloat() / unmasked

        if (mode == Kind.LIGHTNING) {
            var rise = 0.0
            for (i in 0 until n) if (!m[i] && dd[i] > 0f) rise += dd[i]
            val flash = (rise / unmasked).toFloat()
            return if (frac >= minAreaFrac)
                Result(true, sumD, hotCount, null, "flash", meanJump = sumD / max(1, hotCount), cells = hotCount,
                    skyFrac = frac, flash = flash)
            else Result(false, 0f, hotCount, null, skyFrac = frac, flash = flash)
        }

        // Meteor mode. A big change across the frame (headlights, exposure jump) is not a meteor.
        if (frac > 0.05f) {
            clearTrack()
            return Result(false, 0f, hotCount, null, shift = shift, keepTs = keepTs, skyChange = true, skyFrac = frac)
        }

        val gapNs = max(TRACK_GAP_NS, frameNs * 5 / 2)
        val blob = largestBlob() ?: run {
            expireTrack(tsNs, gapNs)
            return Result(false, 0f, hotCount, null, shift = shift, keepTs = keepTs)
        }
        val movingDot = trackDot(blob, tsNs)
        val maxCells = max(60, n / 40)
        if (blob.size < minCells || blob.size > maxCells) {
            expireTrack(tsNs, gapNs)
            return Result(false, 0f, hotCount, null, shift = shift, keepTs = keepTs, planeSeen = movingDot)
        }

        // Plane or satellite: this object has been seen for over a second along one steady path.
        // Meteors are gone within about a second.
        val cur = Seen(tsNs, blob.cx, blob.cy, blob.size)
        val slowMover = steady(seenLog.toList() + cur, anchorFirst = false)
        // A trigger being watched whose object keeps moving steadily afterwards was a plane.
        var vetoTs = 0L
        val w = watch
        if (w != null) {
            val pts = ArrayList<Seen>()
            pts.add(w)
            for (s in seenLog) if (s.ts > w.ts) pts.add(s)
            pts.add(cur)
            if (steady(pts, anchorFirst = true)) {
                vetoTs = w.ts
                watch = null
            }
        }
        seenLog.addLast(cur)
        while (seenLog.isNotEmpty() && tsNs - seenLog.first().ts > 3_000_000_000L) seenLog.removeFirst()

        val box = floatArrayOf(
            blob.minX.toFloat() / gw, blob.minY.toFloat() / gh,
            (blob.maxX + 1).toFloat() / gw, (blob.maxY + 1).toFloat() / gh
        )

        // 1) A straight, thin, unbroken streak inside one frame that is clearly above the floor.
        val streak = blob.length >= minStreak && blob.elongation >= 3f &&
            blob.coverage >= 0.75f && blob.width <= 2f && blob.meanJump >= 1.5f * floor

        // 2) At short exposures (1/15 s and faster) only: a dot seen at least 4 times, always
        //    moving forward along one straight line. At longer exposures a meteor already shows
        //    as a streak, and random noise specks can fake a moving dot.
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

        val fire = (streak || moving) && !slowMover && vetoTs == 0L
        if (fire && watch == null) watch = cur

        // For the session report only: why a streak-like object did not fire.
        val planeBlock = !fire && (streak || moving)
        val planeSeen = !fire && (planeBlock || slowMover || movingDot)
        var nearMiss = ""
        var nearScore = 0f
        if (!fire && !planeSeen && blob.length >= 0.25f * minStreak) {
            val failed = ArrayList<String>()
            var score = 1f
            fun test(ratio: Float, name: String) {
                if (ratio < 1f) { failed.add(name); score *= max(0f, ratio) }
            }
            test(blob.length / minStreak, "too short")
            test(blob.elongation / 3f, "not thin enough")
            test(blob.coverage / 0.75f, "broken")
            test(2f / max(blob.width, 0.01f), "too wide")
            test(blob.meanJump / (1.5f * floor), "too faint")
            if (failed.isNotEmpty()) { nearMiss = failed.joinToString(", "); nearScore = score }
        }

        return if (fire) Result(
            true, blob.sumD, hotCount, box,
            reason = if (streak) "streak" else "motion",
            lengthPx = (blob.length / cellsPerPx).toInt(),
            meanJump = blob.meanJump,
            cells = blob.size,
            shift = shift,
            vetoTs = vetoTs,
            keepTs = keepTs
        ) else Result(
            false, 0f, hotCount, box,
            lengthPx = (blob.length / cellsPerPx).toInt(),
            meanJump = blob.meanJump,
            cells = blob.size,
            shift = shift, vetoTs = vetoTs, keepTs = keepTs,
            nearMiss = nearMiss, nearScore = nearScore, planeBlock = planeBlock, skyFrac = frac,
            nearSmall = nearMiss.isNotEmpty() && blob.length < 0.5f * minStreak,
            planeSeen = planeSeen
        )
    }

    /**
     * Report only, never changes what fires: follow the frame's main dot (2 to 60 cells) and say
     * whether it has been moving along one steady line for over a second, like a plane's lights
     * or a satellite that is too small for the plane check to track. Stricter than the plane
     * check (3 points must line up, not 2) so random noise rarely counts.
     */
    private fun trackDot(blob: Blob, tsNs: Long): Boolean {
        while (dotLog.isNotEmpty() && tsNs - dotLog.first().ts > 4_000_000_000L) dotLog.removeFirst()
        if (blob.size < 2 || blob.size > 60) return false
        dotLog.addLast(Seen(tsNs, blob.cx, blob.cy, blob.size))
        return steady(dotLog.toList(), anchorFirst = false, minFits = 3)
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
        val length: Float, val elongation: Float,
        /** Share of the streak's length that has hot cells (1 = no gaps). */
        val coverage: Float,
        /** Spread across the streak, in cells. */
        val width: Float,
        val meanJump: Float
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
            sx += x; sy += y; sumD += max(0f, dd[i])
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

        // Direction of the long axis, then how much of its length is actually filled.
        var vx: Float
        var vy: Float
        if (abs(xy) > 1e-6f) { vx = xy; vy = l1 - xx } else if (xx >= yy) { vx = 1f; vy = 0f } else { vx = 0f; vy = 1f }
        val nv = sqrt(vx * vx + vy * vy)
        vx /= nv; vy /= nv
        var pMin = Int.MAX_VALUE
        var pMax = Int.MIN_VALUE
        val bins = HashSet<Int>()
        for (q in 0 until size) {
            val i = queue[q]
            val p = Math.round(((i % gw) - cx) * vx + ((i / gw) - cy) * vy)
            bins.add(p)
            if (p < pMin) pMin = p
            if (p > pMax) pMax = p
        }
        val coverage = bins.size.toFloat() / (pMax - pMin + 1)

        return Blob(
            size, cx, cy, sumD, minX, minY, maxX, maxY,
            length = sqrt(12f * l1),
            elongation = sqrt(l1 / l2),
            coverage = coverage,
            width = sqrt(l2),
            meanJump = sumD / size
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

    /**
     * True if the newest point, a point at least 1 s older, and at least two points in between
     * all lie on one straight path at a steady 10 to 400 px/s, with similar sizes. With
     * [anchorFirst], the older point must be the first one (the trigger being checked).
     */
    private fun steady(points: List<Seen>, anchorFirst: Boolean, minFits: Int = 2): Boolean {
        if (points.size < 4) return false
        val nw = points[points.size - 1]
        for (i in 0 until points.size - 1) {
            if (anchorFirst && i > 0) break
            val o = points[i]
            val dt = (nw.ts - o.ts) / 1e9f
            if (dt < 1f || o.size * 3 < nw.size || o.size > nw.size * 3) continue
            val vx = (nw.cx - o.cx) / dt
            val vy = (nw.cy - o.cy) / dt
            val speedPx = sqrt(vx * vx + vy * vy) / cellsPerPx
            if (speedPx < 10f || speedPx > 400f) continue
            val tol = max(15f * cellsPerPx, 0.1f * dist(o.cx, o.cy, nw.cx, nw.cy))
            var fits = 0
            for (j in i + 1 until points.size - 1) {
                val m = points[j]
                if (m.ts - o.ts < 200_000_000L || nw.ts - m.ts < 200_000_000L) continue
                if (m.size * 3 < nw.size || m.size > nw.size * 3) continue
                val t = (m.ts - o.ts) / 1e9f
                if (dist(o.cx + vx * t, o.cy + vy * t, m.cx, m.cy) <= tol) fits++
            }
            if (fits >= minFits) return true
        }
        return false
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
        const val TRACK_GAP_NS = 200_000_000L
    }
}
