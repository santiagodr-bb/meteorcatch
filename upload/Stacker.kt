package com.brad.meteorcatch

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pro: streak stacking. Every catch in an armed session is layered onto one picture, saved as
 * Pictures/FlashCatch/stack_<session start>.jpg and updated after each new catch.
 *
 * The first catch becomes the background. After that, meteors are blended in only around the
 * streak (a soft-edged patch), so the stars elsewhere stay sharp instead of smearing as the sky
 * turns. Lightning is blended across the whole frame. "Lighten" blending keeps whichever pixel is
 * brighter, the way stacked meteor and lightning photos are usually made.
 */
object Stacker {
    private const val TAG = "Stacker"

    private var session = 0L
    private var pixels: IntArray? = null
    private var w = 0
    private var h = 0
    private var count = 0
    private var uri: Uri? = null

    /**
     * Add one catch. [photo] must be clean (no red box, no watermark) and already turned upright.
     * [box] is left, top, right, bottom as 0..1 of that upright photo, or null for the whole frame.
     * Returns how many catches the stack now holds, or 0 if it failed.
     */
    @Synchronized
    fun add(ctx: Context, sessionId: Long, photo: Bitmap, box: FloatArray?, whole: Boolean): Int {
        try {
            val pw = photo.width
            val ph = photo.height
            val px = IntArray(pw * ph)
            photo.getPixels(px, 0, pw, 0, 0, pw, ph)

            val base = pixels
            if (sessionId != session || base == null || pw != w || ph != h) {
                // New session (or the picture size changed): start a fresh stack.
                session = sessionId
                pixels = px
                w = pw
                h = ph
                count = 1
                uri = null
            } else {
                if (whole || box == null) lightenAll(base, px)
                else lightenPatch(base, px, box)
                count++
            }
            write(ctx)
            return count
        } catch (e: Exception) {
            Log.e(TAG, "stack failed", e)
            return 0
        }
    }

    private fun lightenAll(base: IntArray, add: IntArray) {
        for (i in base.indices) base[i] = lighten(base[i], add[i], 1f)
    }

    /** Blend in a patch around the streak, fading out over its border. */
    private fun lightenPatch(base: IntArray, add: IntArray, box: FloatArray) {
        val padX = max(24f, w * 0.04f)
        val padY = max(24f, h * 0.04f)
        val feather = max(12f, min(w, h) * 0.02f)
        val x0 = box[0] * w - padX
        val y0 = box[1] * h - padY
        val x1 = box[2] * w + padX
        val y1 = box[3] * h + padY
        val ix0 = max(0, x0.toInt())
        val iy0 = max(0, y0.toInt())
        val ix1 = min(w - 1, x1.roundToInt())
        val iy1 = min(h - 1, y1.roundToInt())
        for (y in iy0..iy1) {
            val dy = min(y - y0, y1 - y)
            for (x in ix0..ix1) {
                val dx = min(x - x0, x1 - x)
                val wgt = (min(dx, dy) / feather).coerceIn(0f, 1f)
                if (wgt <= 0f) continue
                val i = y * w + x
                base[i] = lighten(base[i], add[i], wgt)
            }
        }
    }

    private fun lighten(a: Int, b: Int, wgt: Float): Int {
        fun ch(sa: Int, sb: Int): Int {
            val gain = sb - sa
            return if (gain <= 0) sa else sa + (gain * wgt).toInt()
        }
        val r = ch((a shr 16) and 255, (b shr 16) and 255)
        val g = ch((a shr 8) and 255, (b shr 8) and 255)
        val bl = ch(a and 255, b and 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
    }

    private fun write(ctx: Context) {
        val px = pixels ?: return
        val bmp = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        val resolver = ctx.contentResolver
        var target = uri
        if (target == null) {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(session))
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "stack_$stamp.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/FlashCatch")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            target = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: throw IllegalStateException("MediaStore insert failed")
            uri = target
            resolver.openOutputStream(target, "wt")?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(target, values, null, null)
        } else {
            resolver.openOutputStream(target, "wt")?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        }
        bmp.recycle()
    }

    /** Forget the current stack (the next catch starts a new one). */
    @Synchronized
    fun reset() {
        session = 0L
        pixels = null
        count = 0
        uri = null
    }
}
