package com.asnapper.app.ocr

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Interactive screenshot canvas for manual tap-to-extract and drag-box OCR:
 * - Two-finger pinch-to-zoom (1x..5x) & pan for inspecting tiny Chinese text.
 * - Single tap on text -> animated cyan ripple + snaps to local text line via PP-OCRv4.
 * - Single-finger drag -> live cyan selection box with dimmed surrounding mask.
 * - Active selection box exposes 4 blue-filled white-bordered corner drag handles for free resizing.
 * - Append mode shows numbered sky-blue badges (1, 2, ...) and per-box delete buttons.
 */
class OcrSelectionCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    data class SelectionItem(
        val id: Int,
        val rectBmp: RectF,
        var text: String
    )

    private enum class Corner {
        TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT
    }

    private enum class TouchMode {
        NONE, PENDING_TAP_OR_DRAG, DRAG_NEW_BOX, RESIZE_CORNER, ZOOM_PAN
    }

    var onTapExtract: ((bmpPoint: PointF, maxSnapDistBmp: Float) -> Unit)? = null
    var onRegionDrawn: ((rectBmp: RectF) -> Unit)? = null
    var onSelectionResized: ((itemId: Int, newRectBmp: RectF) -> Unit)? = null
    var onSelectionRemoved: ((itemId: Int) -> Unit)? = null

    private var baseBitmap: Bitmap? = null
    private val selections = mutableListOf<SelectionItem>()
    private var activeSelectionId: Int? = null
    private var appendMode: Boolean = false

    private var draftRectBmp: RectF? = null
    private var scanningRectBmp: RectF? = null
    private var scanProgress: Float = 0f
    private var scanAnimator: ValueAnimator? = null

    private var tapRippleBmp: PointF? = null
    private var tapRippleProgress: Float = 0f
    private var rippleAnimator: ValueAnimator? = null

    private var baseScale: Float = 1f
    private var baseLeft: Float = 0f
    private var baseTop: Float = 0f
    private var userZoom: Float = 1f
    private var userPanX: Float = 0f
    private var userPanY: Float = 0f

    private val imageDisplayRect = RectF()
    private val bmpToViewMatrix = Matrix()
    private val viewToBmpMatrix = Matrix()

    private var touchMode: TouchMode = TouchMode.NONE
    private val downViewPt = PointF()
    private val downBmpPt = PointF()
    private var resizingItem: SelectionItem? = null
    private var resizingCorner: Corner? = null
    private val resizeFixedBmp = PointF()
    private val resizeOriginalRect = RectF()

    private var lastPanFocusX = 0f
    private var lastPanFocusY = 0f
    private var isPanFocusValid = false

    private val density = resources.displayMetrics.density
    private val dragSlopPx = 10f * density
    private val handleRadiusPx = 6.5f * density
    private val handleHitSlopPx = 22f * density
    private val closeBadgeRadiusPx = 10f * density

    private val dimOverlayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(122, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val imageBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(46, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }

    private val boxGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(42, 56, 189, 248)
        style = Paint.Style.STROKE
        strokeWidth = 6f * density
    }

    private val boxStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
    }

    private val inactiveBoxStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 56, 189, 248)
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
    }

    private val draftFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(36, 56, 189, 248)
        style = Paint.Style.FILL
    }

    private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2F7CF6")
        style = Paint.Style.FILL
    }

    private val handleBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * density
    }

    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0EA5E9")
        style = Paint.Style.FILL
    }

    private val badgeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
    }

    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
        textSize = 11f * density
    }

    private val closeBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#334155")
        style = Paint.Style.FILL
    }

    private val closeCrossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 1.7f * density
        strokeCap = Paint.Cap.ROUND
    }

    private val rippleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
    }

    private val rippleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.FILL
    }

    private val scanLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.FILL
    }

    private val maskPath = Path()
    private val tmpViewRect = RectF()

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val bmp = baseBitmap ?: return false
                val prevZoom = userZoom
                val nextZoom = (userZoom * detector.scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
                val factor = nextZoom / prevZoom
                if (factor != 1f) {
                    val fx = detector.focusX
                    val fy = detector.focusY
                    val prevOriginX = baseLeft + userPanX
                    val prevOriginY = baseTop + userPanY
                    val nextOriginX = fx - (fx - prevOriginX) * factor
                    val nextOriginY = fy - (fy - prevOriginY) * factor
                    userZoom = nextZoom
                    userPanX = nextOriginX - baseLeft
                    userPanY = nextOriginY - baseTop
                    clampPan(bmp)
                    rebuildMatrix()
                    invalidate()
                }
                return true
            }
        }
    )

    fun setBitmap(bitmap: Bitmap) {
        baseBitmap = bitmap
        selections.clear()
        activeSelectionId = null
        draftRectBmp = null
        stopScanning()
        userZoom = 1f
        userPanX = 0f
        userPanY = 0f
        updateBaseTransform()
        invalidate()
    }

    fun setAppendMode(enabled: Boolean) {
        appendMode = enabled
        invalidate()
    }

    fun setSelections(items: List<SelectionItem>, activeId: Int?) {
        selections.clear()
        selections.addAll(items)
        activeSelectionId = activeId
        invalidate()
    }

    fun startScanning(regionBmp: RectF?) {
        scanningRectBmp = regionBmp?.let { RectF(it) }
        scanAnimator?.cancel()
        scanAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 850L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                scanProgress = va.animatedValue as Float
                invalidate()
            }
            start()
        }
        invalidate()
    }

    fun stopScanning() {
        scanAnimator?.cancel()
        scanAnimator = null
        scanningRectBmp = null
        invalidate()
    }

    private fun triggerTapRipple(bmpPt: PointF) {
        tapRippleBmp = PointF(bmpPt.x, bmpPt.y)
        rippleAnimator?.cancel()
        rippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420L
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                tapRippleProgress = va.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateBaseTransform()
    }

    private fun updateBaseTransform() {
        val bmp = baseBitmap ?: return
        if (width <= 0 || height <= 0) return

        val pad = 12f * density
        val availW = (width - pad * 2).coerceAtLeast(1f)
        val availH = (height - pad * 2).coerceAtLeast(1f)
        baseScale = min(availW / bmp.width, availH / bmp.height)
        val drawW = bmp.width * baseScale
        val drawH = bmp.height * baseScale
        baseLeft = (width - drawW) / 2f
        baseTop = (height - drawH) / 2f

        clampPan(bmp)
        rebuildMatrix()
    }

    private fun clampPan(bmp: Bitmap) {
        if (userZoom <= 1.01f) {
            userZoom = 1f
            userPanX = 0f
            userPanY = 0f
            return
        }
        val totalScale = baseScale * userZoom
        val scaledW = bmp.width * totalScale
        val scaledH = bmp.height * totalScale
        val minVisible = 48f * density
        val minLeft = minVisible - scaledW
        val maxLeft = width - minVisible
        val minTop = minVisible - scaledH
        val maxTop = height - minVisible

        val clampedLeft = (baseLeft + userPanX).coerceIn(minLeft, maxLeft)
        val clampedTop = (baseTop + userPanY).coerceIn(minTop, maxTop)
        userPanX = clampedLeft - baseLeft
        userPanY = clampedTop - baseTop
    }

    private fun rebuildMatrix() {
        val bmp = baseBitmap ?: return
        val totalScale = baseScale * userZoom
        val left = baseLeft + userPanX
        val top = baseTop + userPanY

        bmpToViewMatrix.reset()
        bmpToViewMatrix.postScale(totalScale, totalScale)
        bmpToViewMatrix.postTranslate(left, top)
        bmpToViewMatrix.invert(viewToBmpMatrix)

        imageDisplayRect.set(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat())
        bmpToViewMatrix.mapRect(imageDisplayRect)
    }

    private fun viewToBitmapPoint(vx: Float, vy: Float, clamp: Boolean = true): PointF {
        val pts = floatArrayOf(vx, vy)
        viewToBmpMatrix.mapPoints(pts)
        val bmp = baseBitmap
        return if (clamp && bmp != null) {
            PointF(
                pts[0].coerceIn(0f, bmp.width.toFloat()),
                pts[1].coerceIn(0f, bmp.height.toFloat())
            )
        } else {
            PointF(pts[0], pts[1])
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = baseBitmap ?: return

        canvas.save()
        canvas.clipRect(imageDisplayRect)
        canvas.concat(bmpToViewMatrix)
        canvas.drawBitmap(bmp, 0f, 0f, null)
        canvas.restore()

        val hasVisibleBoxes = selections.isNotEmpty() || draftRectBmp != null
        val cornerR = 6f * density

        // Soft dimmed mask outside selected regions so extracted Chinese text pops brightly
        if (hasVisibleBoxes) {
            maskPath.reset()
            maskPath.fillType = Path.FillType.EVEN_ODD
            maskPath.addRect(imageDisplayRect, Path.Direction.CW)
            for (item in selections) {
                bmpToViewMatrix.mapRect(tmpViewRect, item.rectBmp)
                maskPath.addRoundRect(tmpViewRect, cornerR, cornerR, Path.Direction.CW)
            }
            draftRectBmp?.let { dr ->
                bmpToViewMatrix.mapRect(tmpViewRect, dr)
                if (tmpViewRect.width() > 2f && tmpViewRect.height() > 2f) {
                    maskPath.addRoundRect(tmpViewRect, cornerR, cornerR, Path.Direction.CW)
                }
            }
            canvas.save()
            canvas.clipRect(imageDisplayRect)
            canvas.drawPath(maskPath, dimOverlayPaint)
            canvas.restore()
        }

        canvas.drawRect(imageDisplayRect, imageBorderPaint)

        // Draw committed selection boxes
        selections.forEachIndexed { idx, item ->
            bmpToViewMatrix.mapRect(tmpViewRect, item.rectBmp)
            val isActive = item.id == activeSelectionId
            if (isActive) {
                canvas.drawRoundRect(tmpViewRect, cornerR, cornerR, boxGlowPaint)
                canvas.drawRoundRect(tmpViewRect, cornerR, cornerR, boxStrokePaint)
            } else {
                canvas.drawRoundRect(tmpViewRect, cornerR, cornerR, inactiveBoxStrokePaint)
            }

            // Corner handles on active selection (matching ASnapper v1.6.12 blue-filled white-border handles)
            if (isActive) {
                drawCornerHandle(canvas, tmpViewRect.left, tmpViewRect.top)
                drawCornerHandle(canvas, tmpViewRect.right, tmpViewRect.top)
                drawCornerHandle(canvas, tmpViewRect.left, tmpViewRect.bottom)
                drawCornerHandle(canvas, tmpViewRect.right, tmpViewRect.bottom)
            }

            // Numbered badge & per-box delete badge when in append mode or multiple boxes exist
            if (appendMode || selections.size > 1) {
                drawNumberBadge(canvas, tmpViewRect.left, tmpViewRect.top, idx + 1)
                drawCloseBadge(canvas, tmpViewRect.right, tmpViewRect.top)
            }
        }

        // Draw live dragged draft rectangle
        draftRectBmp?.let { dr ->
            bmpToViewMatrix.mapRect(tmpViewRect, dr)
            if (tmpViewRect.width() > 2f && tmpViewRect.height() > 2f) {
                canvas.drawRoundRect(tmpViewRect, cornerR, cornerR, draftFillPaint)
                canvas.drawRoundRect(tmpViewRect, cornerR, cornerR, boxStrokePaint)
            }
        }

        // Scanning shimmer line inside active extracting box
        scanningRectBmp?.let { sr ->
            bmpToViewMatrix.mapRect(tmpViewRect, sr)
            if (tmpViewRect.width() > 4f && tmpViewRect.height() > 4f) {
                val bandH = min(tmpViewRect.height() * 0.28f, 16f * density).coerceAtLeast(3f * density)
                val y = tmpViewRect.top + (tmpViewRect.height() - bandH) * scanProgress
                scanLinePaint.alpha = 115
                canvas.save()
                canvas.clipRect(tmpViewRect)
                canvas.drawRect(tmpViewRect.left, y, tmpViewRect.right, y + bandH, scanLinePaint)
                canvas.restore()
            }
        }

        // Animated tap ripple indicator
        tapRippleBmp?.let { pt ->
            if (tapRippleProgress < 0.99f) {
                val pts = floatArrayOf(pt.x, pt.y)
                bmpToViewMatrix.mapPoints(pts)
                val maxR = 26f * density
                val r = 6f * density + (maxR - 6f * density) * tapRippleProgress
                val alpha = ((1f - tapRippleProgress) * 210).toInt().coerceIn(0, 255)
                rippleStrokePaint.alpha = alpha
                rippleFillPaint.alpha = (alpha * 0.28f).toInt()
                canvas.drawCircle(pts[0], pts[1], r, rippleFillPaint)
                canvas.drawCircle(pts[0], pts[1], r, rippleStrokePaint)
            }
        }
    }

    private fun drawCornerHandle(canvas: Canvas, cx: Float, cy: Float) {
        canvas.drawCircle(cx, cy, handleRadiusPx, handleFillPaint)
        canvas.drawCircle(cx, cy, handleRadiusPx, handleBorderPaint)
    }

    private fun drawNumberBadge(canvas: Canvas, bx: Float, by: Float, number: Int) {
        val r = 10f * density
        val cx = (bx - 2f * density).coerceIn(r + 2f, width - r - 2f)
        val cy = (by - 2f * density).coerceIn(r + 2f, height - r - 2f)
        canvas.drawCircle(cx, cy, r, badgeBgPaint)
        canvas.drawCircle(cx, cy, r, badgeBorderPaint)
        val fm = badgeTextPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) / 2f
        canvas.drawText(number.toString(), cx, baseline, badgeTextPaint)
    }

    private fun drawCloseBadge(canvas: Canvas, bx: Float, by: Float) {
        val r = closeBadgeRadiusPx
        val cx = (bx + 2f * density).coerceIn(r + 2f, width - r - 2f)
        val cy = (by - 2f * density).coerceIn(r + 2f, height - r - 2f)
        canvas.drawCircle(cx, cy, r, closeBadgeBgPaint)
        canvas.drawCircle(cx, cy, r, badgeBorderPaint)
        val d = 3.5f * density
        canvas.drawLine(cx - d, cy - d, cx + d, cy + d, closeCrossPaint)
        canvas.drawLine(cx + d, cy - d, cx - d, cy + d, closeCrossPaint)
    }

    private fun hitTestCloseBadge(vx: Float, vy: Float): SelectionItem? {
        if (!appendMode && selections.size <= 1) return null
        val r = closeBadgeRadiusPx
        val hitR = r + 10f * density
        for (i in selections.lastIndex downTo 0) {
            val item = selections[i]
            bmpToViewMatrix.mapRect(tmpViewRect, item.rectBmp)
            val cx = (tmpViewRect.right + 2f * density).coerceIn(r + 2f, width - r - 2f)
            val cy = (tmpViewRect.top - 2f * density).coerceIn(r + 2f, height - r - 2f)
            if (hypot((vx - cx).toDouble(), (vy - cy).toDouble()) <= hitR) {
                return item
            }
        }
        return null
    }

    private fun hitTestActiveCorner(vx: Float, vy: Float): Pair<SelectionItem, Corner>? {
        val activeId = activeSelectionId ?: return null
        val item = selections.firstOrNull { it.id == activeId } ?: return null
        bmpToViewMatrix.mapRect(tmpViewRect, item.rectBmp)
        val corners = listOf(
            Corner.TOP_LEFT to PointF(tmpViewRect.left, tmpViewRect.top),
            Corner.TOP_RIGHT to PointF(tmpViewRect.right, tmpViewRect.top),
            Corner.BOTTOM_LEFT to PointF(tmpViewRect.left, tmpViewRect.bottom),
            Corner.BOTTOM_RIGHT to PointF(tmpViewRect.right, tmpViewRect.bottom)
        )
        var best: Corner? = null
        var bestDist = Float.MAX_VALUE
        for ((corner, pt) in corners) {
            val d = hypot((vx - pt.x).toDouble(), (vy - pt.y).toDouble()).toFloat()
            if (d <= handleHitSlopPx && d < bestDist) {
                bestDist = d
                best = corner
            }
        }
        return best?.let { item to it }
    }

    private fun hitTestExistingBox(vx: Float, vy: Float): SelectionItem? {
        for (i in selections.lastIndex downTo 0) {
            val item = selections[i]
            bmpToViewMatrix.mapRect(tmpViewRect, item.rectBmp)
            if (tmpViewRect.contains(vx, vy)) {
                return item
            }
        }
        return null
    }

    private fun pointerMidpoint(event: MotionEvent): Pair<Float, Float> {
        var sx = 0f
        var sy = 0f
        val count = event.pointerCount.coerceAtLeast(1)
        for (i in 0 until count) {
            sx += event.getX(i)
            sy += event.getY(i)
        }
        return (sx / count) to (sy / count)
    }

    private fun cancelSingleFingerDraft() {
        when (touchMode) {
            TouchMode.DRAG_NEW_BOX -> draftRectBmp = null
            TouchMode.RESIZE_CORNER -> {
                resizingItem?.rectBmp?.set(resizeOriginalRect)
                resizingItem = null
                resizingCorner = null
            }
            else -> Unit
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val bmp = baseBitmap ?: return false
        scaleDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    cancelSingleFingerDraft()
                    touchMode = TouchMode.ZOOM_PAN
                    val (mx, my) = pointerMidpoint(event)
                    lastPanFocusX = mx
                    lastPanFocusY = my
                    isPanFocusValid = true
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (touchMode == TouchMode.ZOOM_PAN) {
                    isPanFocusValid = false
                }
                return true
            }

            MotionEvent.ACTION_DOWN -> {
                isPanFocusValid = false
                val vx = event.x
                val vy = event.y

                // 1. Delete badge on a multi-selection box
                val closeHit = hitTestCloseBadge(vx, vy)
                if (closeHit != null) {
                    performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    touchMode = TouchMode.NONE
                    onSelectionRemoved?.invoke(closeHit.id)
                    return true
                }

                // 2. Active box corner resize handle
                val cornerHit = hitTestActiveCorner(vx, vy)
                if (cornerHit != null) {
                    val (item, corner) = cornerHit
                    resizingItem = item
                    resizingCorner = corner
                    resizeOriginalRect.set(item.rectBmp)
                    when (corner) {
                        Corner.TOP_LEFT -> resizeFixedBmp.set(item.rectBmp.right, item.rectBmp.bottom)
                        Corner.TOP_RIGHT -> resizeFixedBmp.set(item.rectBmp.left, item.rectBmp.bottom)
                        Corner.BOTTOM_LEFT -> resizeFixedBmp.set(item.rectBmp.right, item.rectBmp.top)
                        Corner.BOTTOM_RIGHT -> resizeFixedBmp.set(item.rectBmp.left, item.rectBmp.top)
                    }
                    touchMode = TouchMode.RESIZE_CORNER
                    return true
                }

                if (!imageDisplayRect.contains(vx, vy)) {
                    touchMode = TouchMode.NONE
                    return true
                }

                downViewPt.set(vx, vy)
                val bmpPt = viewToBitmapPoint(vx, vy, clamp = true)
                downBmpPt.set(bmpPt.x, bmpPt.y)
                touchMode = TouchMode.PENDING_TAP_OR_DRAG
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (touchMode == TouchMode.ZOOM_PAN) {
                    if (event.pointerCount >= 2) {
                        val (mx, my) = pointerMidpoint(event)
                        if (isPanFocusValid) {
                            userPanX += (mx - lastPanFocusX)
                            userPanY += (my - lastPanFocusY)
                            clampPan(bmp)
                            rebuildMatrix()
                            invalidate()
                        }
                        lastPanFocusX = mx
                        lastPanFocusY = my
                        isPanFocusValid = true
                    }
                    return true
                }

                when (touchMode) {
                    TouchMode.RESIZE_CORNER -> {
                        val item = resizingItem ?: return true
                        val pt = viewToBitmapPoint(event.x, event.y, clamp = true)
                        val minBmpSize = (12f * density) / (baseScale * userZoom).coerceAtLeast(0.05f)
                        val left = min(resizeFixedBmp.x, pt.x)
                        val right = max(resizeFixedBmp.x, pt.x)
                        val top = min(resizeFixedBmp.y, pt.y)
                        val bottom = max(resizeFixedBmp.y, pt.y)
                        if (right - left >= minBmpSize && bottom - top >= minBmpSize) {
                            item.rectBmp.set(left, top, right, bottom)
                            invalidate()
                        }
                        return true
                    }

                    TouchMode.PENDING_TAP_OR_DRAG -> {
                        val dist = hypot(
                            (event.x - downViewPt.x).toDouble(),
                            (event.y - downViewPt.y).toDouble()
                        ).toFloat()
                        if (dist >= dragSlopPx) {
                            touchMode = TouchMode.DRAG_NEW_BOX
                            val curBmp = viewToBitmapPoint(event.x, event.y, clamp = true)
                            draftRectBmp = RectF(
                                min(downBmpPt.x, curBmp.x),
                                min(downBmpPt.y, curBmp.y),
                                max(downBmpPt.x, curBmp.x),
                                max(downBmpPt.y, curBmp.y)
                            )
                            invalidate()
                        }
                        return true
                    }

                    TouchMode.DRAG_NEW_BOX -> {
                        val curBmp = viewToBitmapPoint(event.x, event.y, clamp = true)
                        draftRectBmp?.set(
                            min(downBmpPt.x, curBmp.x),
                            min(downBmpPt.y, curBmp.y),
                            max(downBmpPt.x, curBmp.x),
                            max(downBmpPt.y, curBmp.y)
                        )
                        invalidate()
                        return true
                    }

                    else -> return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL
                when (touchMode) {
                    TouchMode.RESIZE_CORNER -> {
                        val item = resizingItem
                        if (item != null) {
                            if (cancelled) {
                                item.rectBmp.set(resizeOriginalRect)
                            } else if (item.rectBmp != resizeOriginalRect) {
                                onSelectionResized?.invoke(item.id, RectF(item.rectBmp))
                            }
                        }
                        resizingItem = null
                        resizingCorner = null
                        invalidate()
                    }

                    TouchMode.DRAG_NEW_BOX -> {
                        val dr = draftRectBmp
                        draftRectBmp = null
                        if (!cancelled && dr != null) {
                            bmpToViewMatrix.mapRect(tmpViewRect, dr)
                            if (tmpViewRect.width() >= 14f * density && tmpViewRect.height() >= 12f * density) {
                                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                                onRegionDrawn?.invoke(RectF(dr))
                            }
                        }
                        invalidate()
                    }

                    TouchMode.PENDING_TAP_OR_DRAG -> {
                        if (!cancelled) {
                            // If tapping another existing box in append mode, focus it so user can drag its handles
                            val boxHit = hitTestExistingBox(downViewPt.x, downViewPt.y)
                            if (boxHit != null && boxHit.id != activeSelectionId && (appendMode || selections.size > 1)) {
                                activeSelectionId = boxHit.id
                                invalidate()
                            } else {
                                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                                triggerTapRipple(downBmpPt)
                                val totalScale = (baseScale * userZoom).coerceAtLeast(0.05f)
                                val maxSnapDistBmp = (36f * density) / totalScale
                                onTapExtract?.invoke(PointF(downBmpPt.x, downBmpPt.y), maxSnapDistBmp)
                            }
                        }
                    }

                    else -> Unit
                }
                touchMode = TouchMode.NONE
                isPanFocusValid = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        scanAnimator?.cancel()
        rippleAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val MIN_ZOOM = 1.0f
        private const val MAX_ZOOM = 5.0f
    }
}
