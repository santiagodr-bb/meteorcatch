package com.brad.meteorcatch

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * Drawn on top of the preview. Shows the mask rectangles, flashes a box around detections,
 * and in mask-edit mode lets you drag to add a rectangle or tap one to remove it.
 */
class OverlayView(ctx: Context) : View(ctx) {

    var rects: MutableList<RectF> = mutableListOf()
        set(v) { field = v; invalidate() }

    var editing = false
        set(v) { field = v; invalidate() }

    var redMode = false
        set(v) { field = v; invalidate() }

    /** Called with the new list after every edit. */
    var onMaskChanged: ((List<RectF>) -> Unit)? = null

    /** Called with the pinch scale factor while not editing the mask. */
    var onZoom: ((Float) -> Unit)? = null

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            onZoom?.invoke(detector.scaleFactor)
            return true
        }
    })

    private var flashBox: RectF? = null
    private var flashWhole = false
    private var flashUntil = 0L
    private var dragStart: Pair<Float, Float>? = null
    private var dragRect: RectF? = null

    private val maskFill = Paint().apply { style = Paint.Style.FILL }
    private val maskEdge = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 3f; isAntiAlias = true }
    private val hitPaint = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 5f; isAntiAlias = true }
    private val textPaint = Paint().apply { textSize = 42f; isAntiAlias = true }

    /** Box in normalized screen coordinates, or null for a whole-frame flash. */
    fun showDetection(box: RectF?) {
        flashBox = box
        flashWhole = box == null
        flashUntil = SystemClock.uptimeMillis() + 1200
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val accent = if (redMode) Color.rgb(255, 40, 40) else Color.rgb(80, 255, 140)
        maskFill.color = if (redMode) Color.argb(110, 60, 0, 0) else Color.argb(110, 0, 0, 0)
        maskEdge.color = if (redMode) Color.rgb(140, 0, 0) else Color.argb(200, 255, 200, 0)

        for (r in rects) drawNorm(canvas, r, w, h, maskFill, maskEdge)
        dragRect?.let { drawNorm(canvas, it, w, h, maskFill, maskEdge) }

        if (SystemClock.uptimeMillis() < flashUntil) {
            hitPaint.color = accent
            val b = flashBox
            if (flashWhole || b == null) {
                canvas.drawRect(6f, 6f, w - 6f, h - 6f, hitPaint)
            } else {
                val pad = 18f
                canvas.drawRect(b.left * w - pad, b.top * h - pad, b.right * w + pad, b.bottom * h + pad, hitPaint)
            }
            postInvalidateDelayed(100)
        }

        if (editing) {
            textPaint.color = if (redMode) Color.rgb(255, 60, 60) else Color.WHITE
            canvas.drawText("Drag to block an area. Tap a box to remove it.", 24f, h - 30f, textPaint)
        }
    }

    private fun drawNorm(c: Canvas, r: RectF, w: Float, h: Float, fill: Paint, edge: Paint) {
        c.drawRect(r.left * w, r.top * h, r.right * w, r.bottom * h, fill)
        c.drawRect(r.left * w, r.top * h, r.right * w, r.bottom * h, edge)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!editing) {
            scaler.onTouchEvent(e)
            return true
        }
        if (width == 0 || height == 0) return false
        val x = (e.x / width).coerceIn(0f, 1f)
        val y = (e.y / height).coerceIn(0f, 1f)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragStart = x to y
                dragRect = null
            }
            MotionEvent.ACTION_MOVE -> {
                val s = dragStart ?: return true
                dragRect = RectF(min(s.first, x), min(s.second, y), max(s.first, x), max(s.second, y))
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                val s = dragStart
                val r = dragRect
                dragStart = null
                dragRect = null
                if (r != null && r.width() > 0.02f && r.height() > 0.02f) {
                    rects.add(r)
                } else if (s != null) {
                    // A tap: remove the top-most box under the finger.
                    val hit = rects.lastOrNull { it.contains(s.first, s.second) }
                    if (hit != null) rects.remove(hit)
                }
                onMaskChanged?.invoke(rects.toList())
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                dragStart = null
                dragRect = null
                invalidate()
            }
        }
        return true
    }
}
