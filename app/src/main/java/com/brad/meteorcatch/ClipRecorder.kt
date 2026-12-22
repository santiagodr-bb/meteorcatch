package com.brad.meteorcatch

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Encodes the camera feed to H.264 all the time, but only keeps the last few seconds in memory.
 * When [trigger] is called, it waits for the post-trigger seconds, then writes the buffered
 * packets (from just before the trigger to just after) to an MP4 in Movies/FlashCatch and
 * saves the brightest moment as a JPEG in Pictures/FlashCatch. Everything else is discarded.
 *
 * Times are camera frame timestamps. The analysis frames and the encoder get the same timestamp
 * for the same capture, so a trigger names the exact video frame the detector saw. (Before this fix
 * the trigger used the newest encoded frame instead, which lags the camera by up to half a second,
 * so lightning photos could land on a dark frame before the flash.)
 */
class ClipRecorder(
    private val ctx: Context,
    width: Int,
    height: Int,
    fps: Int,
    private val orientationHint: Int,
    private val listener: Listener
) {
    interface Listener {
        fun onClipSaved(e: EventLog.Event)
        fun onRecorderError(msg: String)
    }

    private class Packet(val data: ByteArray, val ptsUs: Long, val key: Boolean)

    private class Pending(
        val kind: String,
        val wallTime: Long,
        val firstUs: Long,
        var startUs: Long,
        var endUs: Long,
        var bestUs: Long,
        var bestScore: Float,
        var info: String,
        /** Photo made from RAW in Meteor mode; used instead of a frame from the video. */
        var photo: String? = null,
        /** Detection box at the best moment (0..1 of the camera frame). */
        var box: FloatArray? = null,
        /** Score of the first trigger frame, for the log. */
        val trigScore: Float = bestScore,
        /** The trigger's frame time could not be matched to the video, so the newest frame was used. */
        val timingFallback: Boolean = false
    )

    private val thread = HandlerThread("encoder").apply { start() }
    private val handler = Handler(thread.looper)
    private val saver = Executors.newSingleThreadExecutor()
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MIME)
    val inputSurface: Surface

    // Only touched on the encoder thread.
    private var outFormat: MediaFormat? = null
    private val ring = ArrayDeque<Packet>()
    private var pending: Pending? = null
    private var lastPtsUs = 0L
    private var released = false

    @Volatile var preUs = 3_000_000L
    @Volatile var postUs = 4_000_000L
    @Volatile var sessionId = 0L
    /** Encoded video frames so far, for the session report. */
    @Volatile var packets = 0L
        private set
    /** Free version without the video mark: stamp the mark on the saved photo instead. */
    @Volatile var stampPhotos = false
    /** Pro: add each catch's best frame to the session's stacked image. */
    @Volatile var stacking = false
    /** Called with the stack's catch count after each update. */
    @Volatile var onStacked: ((Int) -> Unit)? = null

    init {
        val format = MediaFormat.createVideoFormat(MIME, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, if (width >= 1920) 16_000_000 else 8_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        codec.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                if (released) return
                try {
                    val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!isConfig && info.size > 0) {
                        val buf = codec.getOutputBuffer(index)
                        if (buf != null) {
                            val data = ByteArray(info.size)
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            buf.get(data)
                            onPacket(Packet(data, info.presentationTimeUs,
                                info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0))
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "output after stop", e)
                }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                listener.onRecorderError("Encoder error: ${e.diagnosticInfo}")
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                outFormat = format
            }
        }, handler)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = codec.createInputSurface()
        codec.start()
    }

    /**
     * Called from any thread when the detector fires. Overlapping triggers extend one clip.
     * [frameUs] is the camera timestamp (microseconds) of the frame that fired, or -1 if unknown.
     */
    fun trigger(kind: String, score: Float, info: String = "", box: FloatArray? = null, frameUs: Long = -1L) {
        handler.post {
            if (released) return@post
            val fallback = frameUs > 0 && !sameClock(frameUs)
            val now = if (frameUs > 0 && !fallback) frameUs else lastPtsUs
            val p = pending
            if (p == null) {
                pending = Pending(
                    kind, System.currentTimeMillis(), now,
                    startUs = now - preUs, endUs = now + postUs,
                    bestUs = now, bestScore = score, info = info, box = box,
                    timingFallback = fallback
                )
            } else {
                p.endUs = maxOf(p.endUs, minOf(now + postUs, p.firstUs + MAX_CLIP_US))
                if (score > p.bestScore) { p.bestScore = score; p.bestUs = now; p.info = info; p.box = box }
            }
        }
    }

    /**
     * Lightning: offer every frame's flash brightness while a clip is being collected. The photo
     * becomes the brightest frame between the trigger and the end of the clip, so it shows the
     * peak of the flash rather than its first, dimmer moment. Any thread.
     */
    fun offerPeak(frameUs: Long, score: Float) {
        handler.post {
            val p = pending ?: return@post
            if (p.kind != "lightning" || p.timingFallback) return@post
            if (frameUs < p.firstUs || frameUs > p.endUs) return@post
            if (score > p.bestScore) { p.bestScore = score; p.bestUs = frameUs }
        }
    }

    /**
     * True if a frame timestamp is on the same clock as the encoder's. The encoder lags the
     * camera, so a real frame is at most a few seconds ahead of the newest encoded one.
     */
    private fun sameClock(frameUs: Long): Boolean {
        if (lastPtsUs == 0L) return true
        return frameUs in (lastPtsUs - 1_000_000L)..(lastPtsUs + 3_000_000L)
    }

    /** Drop the clip being collected (the detector decided it was a plane or satellite). */
    fun cancel() {
        handler.post { pending = null }
    }

    /** Attach the RAW photo of this meteor to the clip being collected. */
    fun attachPhoto(uri: String, info: String) {
        handler.post {
            val p = pending
            if (p != null) {
                p.photo = uri
                if (info.isNotEmpty()) p.info = info
            } else {
                // The clip already finished; log the photo on its own.
                saver.execute {
                    val e = EventLog.Event(System.currentTimeMillis(), sessionId, "meteor", "", uri, 0f, info)
                    EventLog.append(ctx, e)
                    listener.onClipSaved(e)
                }
            }
        }
    }

    /** Save whatever is pending right now (used when disarming or stopping). */
    fun flush() {
        handler.post { finish() }
    }

    fun release() {
        handler.post {
            finish()
            released = true
            try { codec.stop() } catch (_: Exception) {}
            try { codec.release() } catch (_: Exception) {}
            inputSurface.release()
            ring.clear()
            thread.quitSafely()
            saver.shutdown()
        }
    }

    private fun onPacket(p: Packet) {
        packets++
        lastPtsUs = p.ptsUs
        ring.addLast(p)
        val pend = pending
        if (pend != null) {
            if (p.ptsUs >= pend.endUs) finish()
            return
        }
        val keepFrom = p.ptsUs - preUs - 2_000_000L
        while (ring.size > 1 && ring.first().ptsUs < keepFrom) ring.removeFirst()
    }

    private fun finish() {
        val pend = pending ?: return
        pending = null
        val fmt = outFormat ?: return
        val list = ring.toList()
        var startIdx = list.indexOfLast { it.key && it.ptsUs <= pend.startUs }
        if (startIdx < 0) startIdx = list.indexOfFirst { it.key }
        if (startIdx < 0) return
        val clip = list.subList(startIdx, list.size).toList()
        saver.execute {
            try {
                save(clip, fmt, pend)
            } catch (e: Exception) {
                Log.e(TAG, "save failed", e)
                listener.onRecorderError("Could not save clip: ${e.message}")
            }
        }
    }

    private fun save(clip: List<Packet>, fmt: MediaFormat, pend: Pending) {
        val resolver = ctx.contentResolver
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(pend.wallTime))
        val name = "${pend.kind}_$stamp"

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/FlashCatch")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val videoUri = resolver.insert(
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values
        ) ?: throw IllegalStateException("MediaStore insert failed")

        val base = clip.first().ptsUs
        val lastRel = clip.last().ptsUs - base
        resolver.openFileDescriptor(videoUri, "rw")!!.use { pfd ->
            val muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                muxer.setOrientationHint(orientationHint)
                val track = muxer.addTrack(fmt)
                muxer.start()
                val info = MediaCodec.BufferInfo()
                var bb = ByteBuffer.allocateDirect(512 * 1024)
                for (p in clip) {
                    if (bb.capacity() < p.data.size) bb = ByteBuffer.allocateDirect(p.data.size)
                    bb.clear()
                    bb.put(p.data)
                    bb.flip()
                    info.set(0, p.data.size, p.ptsUs - base,
                        if (p.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    muxer.writeSampleData(track, bb, info)
                }
                muxer.stop()
            } finally {
                muxer.release()
            }
        }
        values.clear()
        values.put(MediaStore.Video.Media.IS_PENDING, 0)
        resolver.update(videoUri, values, null, null)

        val photoUri = if (pend.photo != null) Uri.parse(pend.photo) else try {
            saveBestFrame(videoUri, (pend.bestUs - base).coerceIn(0L, lastRel), name, pend)
        } catch (e: Exception) {
            Log.w(TAG, "best frame failed", e)
            null
        }
        // Say which clip frame became the photo, so the log shows whether it got the peak.
        // Frame numbers count from 1, the way video tools number them.
        if (pend.photo == null && photoUri != null && pend.kind != "manual") {
            fun frameNo(us: Long): Int = clip.indexOfFirst { it.ptsUs >= us }.let { if (it < 0) clip.size else it + 1 }
            val photoNo = frameNo(pend.bestUs)
            val trigNo = frameNo(pend.firstUs)
            pend.info += when {
                pend.timingFallback -> " · photo frame $photoNo of ${clip.size} (timing fallback)"
                pend.kind == "lightning" ->
                    " · photo frame $photoNo of ${clip.size}, brightness ${"%.1f".format(pend.bestScore)}" +
                        " (trigger frame $trigNo, ${"%.1f".format(pend.trigScore)})"
                else -> " · photo frame $photoNo of ${clip.size} (trigger frame $trigNo)"
            }
        }

        val event = EventLog.Event(
            time = pend.wallTime,
            session = sessionId,
            kind = pend.kind,
            video = videoUri.toString(),
            photo = photoUri?.toString(),
            seconds = lastRel / 1_000_000f,
            info = pend.info
        )
        EventLog.append(ctx, event)
        listener.onClipSaved(event)
    }

    private fun saveBestFrame(videoUri: Uri, timeUs: Long, name: String, pend: Pending): Uri? {
        val r = MediaMetadataRetriever()
        var bmp: Bitmap? = try {
            r.setDataSource(ctx, videoUri)
            r.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
        } finally {
            r.release()
        }
        if (bmp == null) return null

        // Pro: add this catch to the session's stack. The frame comes back already turned
        // the way the clip plays, so turn the detection box the same way.
        if (stacking && pend.kind != "manual") {
            val lightning = pend.kind == "lightning"
            val box = pend.box?.let { turnBox(it, orientationHint) }
            val n = Stacker.add(ctx, sessionId, bmp, box, whole = lightning || box == null)
            if (n > 0) onStacked?.invoke(n)
        }
        if (stampPhotos) bmp = Watermark.stamp(bmp)

        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$name.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/FlashCatch")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values
        ) ?: return null
        resolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        bmp.recycle()
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return uri
    }

    private fun turnBox(b: FloatArray, deg: Int): FloatArray {
        fun turn(x: Float, y: Float): Pair<Float, Float> = when (deg) {
            90 -> Pair(1f - y, x)
            180 -> Pair(1f - x, 1f - y)
            270 -> Pair(y, 1f - x)
            else -> Pair(x, y)
        }
        val (ax, ay) = turn(b[0], b[1])
        val (bx, by) = turn(b[2], b[3])
        return floatArrayOf(minOf(ax, bx), minOf(ay, by), maxOf(ax, bx), maxOf(ay, by))
    }

    companion object {
        private const val TAG = "ClipRecorder"
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val MAX_CLIP_US = 60_000_000L
    }
}
