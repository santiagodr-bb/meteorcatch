package com.brad.meteorcatch

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Environment
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sqrt

/**
 * Saves exactly what the detector saw when it fired: the uncompressed analysis frame, brightened,
 * with the detection boxed in red and the trigger details written along the bottom.
 * Goes to Pictures/FlashCatch/Diagnostics.
 */
object Diagnostics {

    /** Returns the saved picture, or null. [prefix] starts the file name ("diag" or "nearmiss"). */
    fun save(ctx: Context, y: ByteArray, w: Int, h: Int, box: FloatArray?, info: String,
             prefix: String = "diag"): android.net.Uri? {
        // Stretch from the median (sky) to the 99.9th percentile so faint detail shows.
        val hist = IntArray(256)
        for (b in y) hist[b.toInt() and 0xFF]++
        fun pct(p: Double): Int {
            val target = (y.size * p).toLong()
            var acc = 0L
            for (i in 0 until 256) {
                acc += hist[i]
                if (acc >= target) return i
            }
            return 255
        }
        val lo = pct(0.5)
        val hi = maxOf(lo + 4, pct(0.999))
        val span = (hi - lo).toFloat()

        val px = IntArray(w * h)
        for (i in px.indices) {
            val v = (((y[i].toInt() and 0xFF) - lo) / span).coerceIn(0f, 1f)
            val g = (sqrt(v) * 255f).toInt()
            px[i] = Color.rgb(g, g, g)
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        val c = Canvas(bmp)
        box?.let {
            val p = Paint().apply { color = Color.RED; style = Paint.Style.STROKE; strokeWidth = 3f }
            c.drawRect(it[0] * w - 12f, it[1] * h - 12f, it[2] * w + 12f, it[3] * h + 12f, p)
        }
        val tp = Paint().apply { color = Color.YELLOW; textSize = 22f; isAntiAlias = true }
        c.drawText(info, 16f, h - 16f, tp)

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "${prefix}_$stamp.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/FlashCatch/Diagnostics")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
        if (uri == null) {
            bmp.recycle()
            return null
        }
        resolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        bmp.recycle()
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return uri
    }
}
