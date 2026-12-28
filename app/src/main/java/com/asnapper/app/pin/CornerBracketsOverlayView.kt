package com.asnapper.app.pin

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.min

class CornerBracketsOverlayView(context: Context) : View(context) {

    enum class Corner {
        NONE, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT
    }

    private val density = context.resources.displayMetrics.density

    /** false = normal pin state (blue corners, matching crop mode); true = double-tapped menu open (red corners). */
    var isMenuActive: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var activeCorner: Corner = Corner.NONE
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(225, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 3.1f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val bluePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3B82F6")
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val activeBluePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#60A5FA")
        style = Paint.Style.STROKE
        strokeWidth = 2.3f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val redPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EF4444")
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val activeRedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F87171")
        style = Paint.Style.STROKE
        strokeWidth = 2.3f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val path = Path()

    init {
        isClickable = false
        isFocusable = false
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 4f) return

        // Flush on all 4 exact corners, 1/2 size & 1/2 stroke thickness
        val inset = 1.2f * density
        val arm = min(10f * density, min(w, h) / 6.4f)

        // Top-Left
        drawCorner(canvas, Corner.TOP_LEFT, inset, inset + arm, inset, inset, inset + arm, inset)
        // Top-Right
        drawCorner(canvas, Corner.TOP_RIGHT, w - inset - arm, inset, w - inset, inset, w - inset, inset + arm)
        // Bottom-Left
        drawCorner(canvas, Corner.BOTTOM_LEFT, inset, h - inset - arm, inset, h - inset, inset + arm, h - inset)
        // Bottom-Right
        drawCorner(canvas, Corner.BOTTOM_RIGHT, w - inset - arm, h - inset, w - inset, h - inset, w - inset, h - inset - arm)
    }

    private fun drawCorner(
        canvas: Canvas,
        corner: Corner,
        x1: Float, y1: Float,
        cx: Float, cy: Float,
        x2: Float, y2: Float
    ) {
        path.reset()
        path.moveTo(x1, y1)
        path.lineTo(cx, cy)
        path.lineTo(x2, y2)
        canvas.drawPath(path, haloPaint)

        val paint = when {
            isMenuActive && activeCorner == corner -> activeRedPaint
            isMenuActive -> redPaint
            activeCorner == corner -> activeBluePaint
            else -> bluePaint
        }
        canvas.drawPath(path, paint)
    }
}
