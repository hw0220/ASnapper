package com.asnapper.app.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class CropSelectionView(
    context: Context,
    private val screenshot: Bitmap,
    private val onSelectionChanged: (RectF) -> Unit,
    private val onDoubleTapInsideCancel: () -> Unit
) : View(context) {

    private val density = context.resources.displayMetrics.density
    private val handleTouchRadius = 30f * density
    private val minSelectionSize = 64f * density

    val selectionRect = RectF()
    private var initialized = false
    private var doubleTapCanceled = false
    private var rectBeforeFullScreen: RectF? = null
    private var lastNonFullScreenRect: RectF? = null

    val isFullScreenActive: Boolean
        get() = rectBeforeFullScreen != null

    private val doubleTapDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val x = e.x.coerceIn(0f, width.toFloat())
                val y = e.y.coerceIn(0f, height.toFloat())
                if (selectionRect.contains(x, y)) {
                    doubleTapCanceled = true
                    dragMode = DragMode.NONE
                    onDoubleTapInsideCancel()
                    return true
                }
                return false
            }
        }
    )

    private enum class DragMode {
        NONE, NEW_BOX, MOVE, LEFT, TOP, RIGHT, BOTTOM, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT
    }

    private var dragMode = DragMode.NONE
    private var lastX = 0f
    private var lastY = 0f
    private var anchorX = 0f
    private var anchorY = 0f

    private val scrimPaint = Paint().apply {
        color = Color.argb(145, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }

    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3B82F6")
        style = Paint.Style.STROKE
        strokeWidth = 2.25f * density
        strokeCap = Paint.Cap.ROUND
    }

    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(205, 15, 23, 42)
        style = Paint.Style.FILL
    }

    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12f * density
        isFakeBoldText = true
    }

    private val srcRect = Rect()
    private val dstRect = RectF()

    private fun buildDefaultRect(w: Int, h: Int): RectF {
        val boxW = w * 0.72f
        val boxH = h * 0.44f
        return RectF(
            (w - boxW) / 2f,
            (h - boxH) / 2f,
            (w + boxW) / 2f,
            (h + boxH) / 2f
        )
    }

    private fun isFullScreenRect(rect: RectF = selectionRect): Boolean {
        return width > 0 && height > 0 &&
            rect.left <= 1f &&
            rect.top <= 1f &&
            rect.right >= width - 1f &&
            rect.bottom >= height - 1f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!initialized && w > 0 && h > 0) {
            initialized = true
            // Default centered 72% x 44% box so user can adjust or drag a brand new box immediately
            selectionRect.set(buildDefaultRect(w, h))
            lastNonFullScreenRect = RectF(selectionRect)
            onSelectionChanged(selectionRect)
        }
    }

    fun selectFullScreen() {
        if (width <= 0 || height <= 0) return
        val previous = if (!isFullScreenRect()) {
            RectF(selectionRect)
        } else {
            lastNonFullScreenRect?.let { RectF(it) } ?: buildDefaultRect(width, height)
        }
        rectBeforeFullScreen = previous
        lastNonFullScreenRect = RectF(previous)
        selectionRect.set(0f, 0f, width.toFloat(), height.toFloat())
        invalidate()
        onSelectionChanged(selectionRect)
    }

    fun restoreFromFullScreen() {
        val previous = rectBeforeFullScreen ?: return
        rectBeforeFullScreen = null
        selectionRect.set(previous)
        invalidate()
        onSelectionChanged(selectionRect)
    }

    fun toggleFullScreen() {
        if (isFullScreenActive) {
            restoreFromFullScreen()
        } else {
            selectFullScreen()
        }
    }

    fun getCropRectInBitmap(): Rect {
        if (width <= 0 || height <= 0) {
            return Rect(0, 0, screenshot.width, screenshot.height)
        }
        val sx = screenshot.width.toFloat() / width.toFloat()
        val sy = screenshot.height.toFloat() / height.toFloat()
        val left = (selectionRect.left * sx).toInt().coerceIn(0, screenshot.width - 1)
        val top = (selectionRect.top * sy).toInt().coerceIn(0, screenshot.height - 1)
        val right = (selectionRect.right * sx).toInt().coerceIn(left + 1, screenshot.width)
        val bottom = (selectionRect.bottom * sy).toInt().coerceIn(top + 1, screenshot.height)
        return Rect(left, top, right, bottom)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        srcRect.set(0, 0, screenshot.width, screenshot.height)
        dstRect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawBitmap(screenshot, srcRect, dstRect, null)

        val r = selectionRect
        // 4 dark scrim regions around selection
        canvas.drawRect(0f, 0f, width.toFloat(), r.top, scrimPaint)
        canvas.drawRect(0f, r.bottom, width.toFloat(), height.toFloat(), scrimPaint)
        canvas.drawRect(0f, r.top, r.left, r.bottom, scrimPaint)
        canvas.drawRect(r.right, r.top, width.toFloat(), r.bottom, scrimPaint)

        // Subtle rule-of-thirds grid
        val thirdW = r.width() / 3f
        val thirdH = r.height() / 3f
        canvas.drawLine(r.left + thirdW, r.top, r.left + thirdW, r.bottom, gridPaint)
        canvas.drawLine(r.left + thirdW * 2, r.top, r.left + thirdW * 2, r.bottom, gridPaint)
        canvas.drawLine(r.left, r.top + thirdH, r.right, r.top + thirdH, gridPaint)
        canvas.drawLine(r.left, r.top + thirdH * 2, r.right, r.top + thirdH * 2, gridPaint)

        // White border
        canvas.drawRect(r, borderPaint)

        // Corner accent brackets (1/2 size & 1/2 line thickness)
        val len = min(11f * density, min(r.width(), r.height()) / 6f)
        // Top-left
        canvas.drawLine(r.left, r.top, r.left + len, r.top, cornerPaint)
        canvas.drawLine(r.left, r.top, r.left, r.top + len, cornerPaint)
        // Top-right
        canvas.drawLine(r.right, r.top, r.right - len, r.top, cornerPaint)
        canvas.drawLine(r.right, r.top, r.right, r.top + len, cornerPaint)
        // Bottom-left
        canvas.drawLine(r.left, r.bottom, r.left + len, r.bottom, cornerPaint)
        canvas.drawLine(r.left, r.bottom, r.left, r.bottom - len, cornerPaint)
        // Bottom-right
        canvas.drawLine(r.right, r.bottom, r.right - len, r.bottom, cornerPaint)
        canvas.drawLine(r.right, r.bottom, r.right, r.bottom - len, cornerPaint)

        // Pixel size badge
        val bmpRect = getCropRectInBitmap()
        val text = "${bmpRect.width()} × ${bmpRect.height()}"
        val textW = badgeTextPaint.measureText(text)
        val padH = 10f * density
        val padV = 6f * density
        val badgeH = badgeTextPaint.textSize + padV * 2
        val badgeW = textW + padH * 2
        val bx = r.left.coerceIn(12f * density, (width - badgeW - 12f * density).coerceAtLeast(0f))
        val by = if (r.top > badgeH + 24f * density) r.top - badgeH - 8f * density else r.top + 8f * density
        val badgeRect = RectF(bx, by, bx + badgeW, by + badgeH)
        canvas.drawRoundRect(badgeRect, 8f * density, 8f * density, badgeBgPaint)
        canvas.drawText(text, bx + padH, by + badgeH - padV - 2f * density, badgeTextPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            doubleTapCanceled = false
        }
        if (doubleTapDetector.onTouchEvent(event) || doubleTapCanceled) {
            return true
        }

        val x = event.x.coerceIn(0f, width.toFloat())
        val y = event.y.coerceIn(0f, height.toFloat())

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = x
                lastY = y
                anchorX = x
                anchorY = y
                dragMode = hitTest(x, y)
                if (dragMode == DragMode.NEW_BOX) {
                    selectionRect.set(x, y, x + 2f, y + 2f)
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = x - lastX
                val dy = y - lastY
                lastX = x
                lastY = y

                when (dragMode) {
                    DragMode.NEW_BOX -> {
                        selectionRect.set(
                            min(anchorX, x),
                            min(anchorY, y),
                            max(anchorX, x),
                            max(anchorY, y)
                        )
                    }
                    DragMode.MOVE -> {
                        val w = selectionRect.width()
                        val h = selectionRect.height()
                        val newLeft = (selectionRect.left + dx).coerceIn(0f, width - w)
                        val newTop = (selectionRect.top + dy).coerceIn(0f, height - h)
                        selectionRect.set(newLeft, newTop, newLeft + w, newTop + h)
                    }
                    DragMode.LEFT -> {
                        selectionRect.left = (selectionRect.left + dx).coerceIn(0f, selectionRect.right - minSelectionSize)
                    }
                    DragMode.RIGHT -> {
                        selectionRect.right = (selectionRect.right + dx).coerceIn(selectionRect.left + minSelectionSize, width.toFloat())
                    }
                    DragMode.TOP -> {
                        selectionRect.top = (selectionRect.top + dy).coerceIn(0f, selectionRect.bottom - minSelectionSize)
                    }
                    DragMode.BOTTOM -> {
                        selectionRect.bottom = (selectionRect.bottom + dy).coerceIn(selectionRect.top + minSelectionSize, height.toFloat())
                    }
                    DragMode.TOP_LEFT -> {
                        selectionRect.left = (selectionRect.left + dx).coerceIn(0f, selectionRect.right - minSelectionSize)
                        selectionRect.top = (selectionRect.top + dy).coerceIn(0f, selectionRect.bottom - minSelectionSize)
                    }
                    DragMode.TOP_RIGHT -> {
                        selectionRect.right = (selectionRect.right + dx).coerceIn(selectionRect.left + minSelectionSize, width.toFloat())
                        selectionRect.top = (selectionRect.top + dy).coerceIn(0f, selectionRect.bottom - minSelectionSize)
                    }
                    DragMode.BOTTOM_LEFT -> {
                        selectionRect.left = (selectionRect.left + dx).coerceIn(0f, selectionRect.right - minSelectionSize)
                        selectionRect.bottom = (selectionRect.bottom + dy).coerceIn(selectionRect.top + minSelectionSize, height.toFloat())
                    }
                    DragMode.BOTTOM_RIGHT -> {
                        selectionRect.right = (selectionRect.right + dx).coerceIn(selectionRect.left + minSelectionSize, width.toFloat())
                        selectionRect.bottom = (selectionRect.bottom + dy).coerceIn(selectionRect.top + minSelectionSize, height.toFloat())
                    }
                    DragMode.NONE -> Unit
                }
                if (!isFullScreenRect()) {
                    rectBeforeFullScreen = null
                    lastNonFullScreenRect = RectF(selectionRect)
                }
                invalidate()
                onSelectionChanged(selectionRect)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (selectionRect.width() < minSelectionSize || selectionRect.height() < minSelectionSize) {
                    val cx = selectionRect.centerX()
                    val cy = selectionRect.centerY()
                    val half = minSelectionSize / 2f
                    selectionRect.set(
                        (cx - half).coerceIn(0f, (width - minSelectionSize).coerceAtLeast(0f)),
                        (cy - half).coerceIn(0f, (height - minSelectionSize).coerceAtLeast(0f)),
                        (cx + half).coerceIn(minSelectionSize, width.toFloat()),
                        (cy + half).coerceIn(minSelectionSize, height.toFloat())
                    )
                }
                dragMode = DragMode.NONE
                if (!isFullScreenRect()) {
                    rectBeforeFullScreen = null
                    lastNonFullScreenRect = RectF(selectionRect)
                }
                invalidate()
                onSelectionChanged(selectionRect)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun hitTest(x: Float, y: Float): DragMode {
        val r = selectionRect
        val nearLeft = abs(x - r.left) <= handleTouchRadius
        val nearRight = abs(x - r.right) <= handleTouchRadius
        val nearTop = abs(y - r.top) <= handleTouchRadius
        val nearBottom = abs(y - r.bottom) <= handleTouchRadius
        val inX = x >= r.left - handleTouchRadius && x <= r.right + handleTouchRadius
        val inY = y >= r.top - handleTouchRadius && y <= r.bottom + handleTouchRadius

        if (nearLeft && nearTop) return DragMode.TOP_LEFT
        if (nearRight && nearTop) return DragMode.TOP_RIGHT
        if (nearLeft && nearBottom) return DragMode.BOTTOM_LEFT
        if (nearRight && nearBottom) return DragMode.BOTTOM_RIGHT
        if (nearLeft && inY) return DragMode.LEFT
        if (nearRight && inY) return DragMode.RIGHT
        if (nearTop && inX) return DragMode.TOP
        if (nearBottom && inX) return DragMode.BOTTOM
        if (r.contains(x, y)) return DragMode.MOVE
        return DragMode.NEW_BOX
    }
}
