package com.brad.meteorcatch

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import kotlin.math.max
import kotlin.math.roundToInt

/** The free version's "FlashCatch" mark, drawn in the bottom-right corner. */
object Watermark {

    /** Mark width as a share of the image width. */
    private const val WIDTH_FRAC = 0.22f
    /** Gap from the edges as a share of the image height. */
    const val MARGIN_FRAC = 0.035f

    /** The mark on a transparent background, [widthPx] wide. Premultiplied ARGB. */
    fun bitmap(widthPx: Int): Bitmap {
        val w = max(120, widthPx)
        val h = (w * 0.24f).roundToInt()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val textSize = h * 0.62f
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(215, 255, 255, 255)
            this.textSize = textSize
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setShadowLayer(h * 0.08f, 0f, 0f, Color.argb(200, 0, 0, 0))
        }
        // A small bolt in front of the name.
        val boltW = h * 0.42f
        val top = h * 0.16f
        val bot = h * 0.84f
        val bolt = Path().apply {
            moveTo(boltW * 0.62f, top)
            lineTo(boltW * 0.08f, h * 0.55f)
            lineTo(boltW * 0.46f, h * 0.55f)
            lineTo(boltW * 0.30f, bot)
            lineTo(boltW * 0.92f, h * 0.42f)
            lineTo(boltW * 0.54f, h * 0.42f)
            close()
        }
        val boltPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(225, 255, 214, 64)
            setShadowLayer(h * 0.08f, 0f, 0f, Color.argb(200, 0, 0, 0))
        }
        c.drawPath(bolt, boltPaint)
        val name = "FlashCatch"
        val avail = w - boltW * 1.15f - h * 0.1f
        val tw = text.measureText(name)
        if (tw > avail) text.textSize = textSize * avail / tw
        val fm = text.fontMetrics
        val baseline = h / 2f - (fm.ascent + fm.descent) / 2f
        c.drawText(name, boltW * 1.15f, baseline, text)
        return bmp
    }

    /** Draw the mark onto a finished photo (already turned the right way up). */
    fun stamp(photo: Bitmap): Bitmap {
        val out = if (photo.isMutable) photo else photo.copy(Bitmap.Config.ARGB_8888, true).also { photo.recycle() }
        val mark = bitmap((out.width * WIDTH_FRAC).roundToInt())
        val m = out.height * MARGIN_FRAC
        Canvas(out).drawBitmap(mark, out.width - m - mark.width, out.height - m - mark.height, null)
        mark.recycle()
        return out
    }

    /** Mark width in pixels for an image of the given width. */
    fun widthFor(imageWidth: Int): Int = (imageWidth * WIDTH_FRAC).roundToInt()
}
