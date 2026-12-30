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
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Immersive Live-Text style on-image text selection view:
 * - Softly blurs the non-text background while rendering every detected text region razor-sharp.
 * - Tapping any text selects 1 English word or 1 Chinese word (词语) with translucent blue highlight.
 * - Displays two signature blue teardrop cursor handles at the start and end of the selection;
 *   dragging either handle smoothly expands/shrinks selection character-by-character across words and lines.
 * - Supports direct drag-to-sweep selection on text and two-finger pinch-to-zoom (1x..4x) & pan.
 */
class OcrSelectionCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    data class TextLineBlock(
        val index: Int,
        val rectBmp: RectF,
        var detail: PaddleOcrEngine.RecDetail? = null
    )

    data class CharPos(
        val lineIdx: Int,
        val charIdx: Int
    ) : Comparable<CharPos> {
        override fun compareTo(other: CharPos): Int {
            return if (lineIdx != other.lineIdx) lineIdx.compareTo(other.lineIdx)
            else charIdx.compareTo(other.charIdx)
        }
    }

    private enum class TouchMode {
        NONE, PENDING_TAP_OR_SWEEP, SWEEP_SELECT, DRAG_START_HANDLE, DRAG_END_HANDLE, ZOOM_PAN
    }

    var onTapLine: ((lineIdx: Int, tapBmp: PointF) -> Unit)? = null
    var onRequestRecognizeLine: ((lineIdx: Int) -> Unit)? = null
    var onSelectionChanged: ((hasSelection: Boolean, isDragging: Boolean, selectionViewBounds: RectF?) -> Unit)? = null

    private var sharpBitmap: Bitmap? = null
    private var blurredBitmap: Bitmap? = null
    private var blurBlendAlpha: Float = 0f
    private var blurAnimator: ValueAnimator? = null

    private val lines = mutableListOf<TextLineBlock>()
    private var selStart: CharPos? = null
    private var selEnd: CharPos? = null

    // Cached handle bulb centers in view coordinates for accurate touch hit-testing
    private val startHandleTipView = PointF()
    private val startHandleCenterView = PointF()
    private val endHandleTipView = PointF()
    private val endHandleCenterView = PointF()
    private var handlesVisible = false

    private var baseScale: Float = 1f
    private var baseLeft: Float = 0f
    private var baseTop: Float = 0f
    private var userZoom: Float = 1f
    private var userPanX: Float = 0f
    private var userPanY: Float = 0f

    private val imageDisplayRect = RectF()
    private val bmpToViewMatrix = Matrix()
    private val viewToBmpMatrix = Matrix()
    private val blurredToViewMatrix = Matrix()

    private var touchMode: TouchMode = TouchMode.NONE
    private val downViewPt = PointF()
    private val downBmpPt = PointF()
    private var sweepAnchorPos: CharPos? = null

    private var lastPanFocusX = 0f
    private var lastPanFocusY = 0f
    private var isPanFocusValid = false

    private val density = resources.displayMetrics.density
    private val dragSlopPx = 9f * density
    private val handleRadiusPx = 9.5f * density
    private val handleHitRadiusPx = 28f * density
    private val cutoutCornerPx = 4f * density
    private val cutoutPadPx = 2.5f * density

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private val cutoutStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(40, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 0.8f * density
    }

    private val selectionFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(82, 22, 119, 255)
        style = Paint.Style.FILL
    }

    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1677FF")
        style = Paint.Style.FILL
    }

    private val caretPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1677FF")
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * density
        strokeCap = Paint.Cap.ROUND
    }

    private val handleShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(56, 15, 23, 42)
        style = Paint.Style.FILL
    }

    private val cutoutPath = Path()
    private val handlePath = Path()
    private val tmpRect = RectF()
    private val selectionBoundsView = RectF()

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val bmp = sharpBitmap ?: return false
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
                    rebuildMatrices()
                    invalidate()
                    notifySelectionState(isDragging = true)
                }
                return true
            }
        }
    )

    fun setBitmap(sharp: Bitmap, blurred: Bitmap?) {
        sharpBitmap = sharp
        blurredBitmap = blurred
        lines.clear()
        selStart = null
        selEnd = null
        handlesVisible = false
        blurBlendAlpha = 0f
        userZoom = 1f
        userPanX = 0f
        userPanY = 0f
        updateBaseTransform()
        invalidate()
    }

    fun setBlurredBitmap(blurred: Bitmap) {
        blurredBitmap = blurred
        rebuildMatrices()
        invalidate()
    }

    fun setDetectedBoxes(boxes: List<RectF>) {
        lines.clear()
        boxes.forEachIndexed { idx, rect ->
            lines.add(TextLineBlock(index = idx, rectBmp = RectF(rect)))
        }
        selStart = null
        selEnd = null
        handlesVisible = false

        blurAnimator?.cancel()
        if (lines.isNotEmpty() && blurredBitmap != null) {
            blurAnimator = ValueAnimator.ofFloat(blurBlendAlpha, 1f).apply {
                duration = 260L
                interpolator = DecelerateInterpolator()
                addUpdateListener { va ->
                    blurBlendAlpha = va.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            blurBlendAlpha = 0f
        }
        invalidate()
    }

    fun updateLineDetail(lineIdx: Int, detail: PaddleOcrEngine.RecDetail) {
        val block = lines.getOrNull(lineIdx) ?: return
        block.detail = detail
        if (selStart != null && selEnd != null) {
            // Keep char indices valid once real character count arrives
            selStart = clampCharPos(selStart!!)
            selEnd = clampCharPos(selEnd!!)
            invalidate()
            if (touchMode != TouchMode.DRAG_START_HANDLE &&
                touchMode != TouchMode.DRAG_END_HANDLE &&
                touchMode != TouchMode.SWEEP_SELECT &&
                touchMode != TouchMode.ZOOM_PAN
            ) {
                notifySelectionState(isDragging = false)
            }
        }
    }

    fun getLineBlock(lineIdx: Int): TextLineBlock? = lines.getOrNull(lineIdx)

    fun getLineCount(): Int = lines.size

    fun hasSelection(): Boolean = selStart != null && selEnd != null

    fun setSelection(start: CharPos, end: CharPos) {
        val a = clampCharPos(start)
        val b = clampCharPos(end)
        if (a <= b) {
            selStart = a
            selEnd = b
        } else {
            selStart = b
            selEnd = a
        }
        invalidate()
        notifySelectionState(isDragging = false)
    }

    fun selectAllText() {
        val firstValid = lines.indexOfFirst { it.detail?.chars?.isNotEmpty() == true }
            .takeIf { it >= 0 } ?: if (lines.isNotEmpty()) 0 else return
        val lastValid = lines.indexOfLast { it.detail?.chars?.isNotEmpty() == true }
            .takeIf { it >= 0 } ?: lines.lastIndex
        val lastChar = max(0, (lines[lastValid].detail?.chars?.lastIndex ?: 0))
        setSelection(CharPos(firstValid, 0), CharPos(lastValid, lastChar))
    }

    fun clearSelection() {
        if (selStart != null || selEnd != null) {
            selStart = null
            selEnd = null
            handlesVisible = false
            invalidate()
            onSelectionChanged?.invoke(false, false, null)
        }
    }

    /** Builds the selected text in reading order with automatic Chinese-English spacing. */
    fun getSelectedText(): String {
        val rawStart = selStart ?: return ""
        val rawEnd = selEnd ?: return ""
        val start = minOf(rawStart, rawEnd)
        val end = maxOf(rawStart, rawEnd)
        if (lines.isEmpty()) return ""

        val sLine = start.lineIdx.coerceIn(0, lines.lastIndex)
        val eLine = end.lineIdx.coerceIn(sLine, lines.lastIndex)

        val sb = StringBuilder()
        var prevLineRect: RectF? = null
        var prevChunk = ""

        for (i in sLine..eLine) {
            val block = lines[i]
            val detail = block.detail ?: continue
            if (detail.text.isEmpty() || detail.chars.isEmpty()) continue
            val lastIdx = detail.chars.lastIndex
            val cStart = if (i == sLine) start.charIdx.coerceIn(0, lastIdx) else 0
            val cEnd = if (i == eLine) end.charIdx.coerceIn(cStart, lastIdx) else lastIdx
            if (cStart > cEnd || cEnd >= detail.text.length) continue
            val chunk = detail.text.substring(cStart, cEnd + 1).trim()
            if (chunk.isEmpty()) continue

            if (sb.isNotEmpty()) {
                val pRect = prevLineRect
                val sameVisualRow = pRect != null && run {
                    val overlapY = min(pRect.bottom, block.rectBmp.bottom) - max(pRect.top, block.rectBmp.top)
                    val minH = min(pRect.height(), block.rectBmp.height()).coerceAtLeast(1f)
                    overlapY >= minH * 0.45f
                }
                if (sameVisualRow) {
                    val needSpace = prevChunk.isNotEmpty() &&
                        PaddleOcrEngine.isAsciiAlphaNum(prevChunk.last()) &&
                        PaddleOcrEngine.isAsciiAlphaNum(chunk.first())
                    if (needSpace) sb.append(' ')
                } else {
                    sb.append('\n')
                }
            }
            sb.append(chunk)
            prevLineRect = block.rectBmp
            prevChunk = chunk
        }
        return PaddleOcrEngine.formatCjkLatinSpacing(sb.toString().trim())
    }

    /** Returns line indices currently inside the active selection that haven't been recognized yet. */
    fun getUnrecognizedSelectedLineIndices(): List<Int> {
        val rawStart = selStart ?: return emptyList()
        val rawEnd = selEnd ?: return emptyList()
        val start = minOf(rawStart, rawEnd)
        val end = maxOf(rawStart, rawEnd)
        if (lines.isEmpty()) return emptyList()
        val sLine = start.lineIdx.coerceIn(0, lines.lastIndex)
        val eLine = end.lineIdx.coerceIn(sLine, lines.lastIndex)
        val missing = mutableListOf<Int>()
        for (i in sLine..eLine) {
            if (lines[i].detail == null) missing.add(i)
        }
        return missing
    }

    private fun clampCharPos(pos: CharPos): CharPos {
        if (lines.isEmpty()) return CharPos(0, 0)
        val l = pos.lineIdx.coerceIn(0, lines.lastIndex)
        val maxC = max(0, (lines[l].detail?.chars?.lastIndex ?: 0))
        return CharPos(l, pos.charIdx.coerceIn(0, maxC))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateBaseTransform()
    }

    private fun updateBaseTransform() {
        val bmp = sharpBitmap ?: return
        if (width <= 0 || height <= 0) return

        baseScale = min(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        val drawW = bmp.width * baseScale
        val drawH = bmp.height * baseScale
        baseLeft = (width - drawW) / 2f
        baseTop = (height - drawH) / 2f

        clampPan(bmp)
        rebuildMatrices()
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

    private fun rebuildMatrices() {
        val bmp = sharpBitmap ?: return
        val totalScale = baseScale * userZoom
        val left = baseLeft + userPanX
        val top = baseTop + userPanY

        bmpToViewMatrix.reset()
        bmpToViewMatrix.postScale(totalScale, totalScale)
        bmpToViewMatrix.postTranslate(left, top)
        bmpToViewMatrix.invert(viewToBmpMatrix)

        imageDisplayRect.set(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat())
        bmpToViewMatrix.mapRect(imageDisplayRect)

        blurredBitmap?.let { bb ->
            blurredToViewMatrix.reset()
            blurredToViewMatrix.postScale(
                imageDisplayRect.width() / bb.width.toFloat(),
                imageDisplayRect.height() / bb.height.toFloat()
            )
            blurredToViewMatrix.postTranslate(imageDisplayRect.left, imageDisplayRect.top)
        }
    }

    private fun viewToBitmapPoint(vx: Float, vy: Float, clamp: Boolean = true): PointF {
        val pts = floatArrayOf(vx, vy)
        viewToBmpMatrix.mapPoints(pts)
        val bmp = sharpBitmap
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
        val sharp = sharpBitmap ?: return
        val blurred = blurredBitmap

        // 1. Draw image background (softly blurred once text regions are ready, sharp before)
        canvas.save()
        canvas.clipRect(imageDisplayRect)
        if (blurred != null && lines.isNotEmpty() && blurBlendAlpha > 0.01f) {
            if (blurBlendAlpha < 0.99f) {
                bitmapPaint.alpha = 255
                canvas.drawBitmap(sharp, bmpToViewMatrix, bitmapPaint)
                bitmapPaint.alpha = (blurBlendAlpha * 255).toInt().coerceIn(0, 255)
                canvas.drawBitmap(blurred, blurredToViewMatrix, bitmapPaint)
                bitmapPaint.alpha = 255
            } else {
                bitmapPaint.alpha = 255
                canvas.drawBitmap(blurred, blurredToViewMatrix, bitmapPaint)
            }
        } else {
            bitmapPaint.alpha = 255
            canvas.drawBitmap(sharp, bmpToViewMatrix, bitmapPaint)
        }
        canvas.restore()

        // 2. Punch through razor-sharp original text cutouts on top of the blurred background
        if (blurred != null && lines.isNotEmpty() && blurBlendAlpha > 0.01f) {
            cutoutPath.reset()
            for (block in lines) {
                bmpToViewMatrix.mapRect(tmpRect, block.rectBmp)
                tmpRect.inset(-cutoutPadPx, -cutoutPadPx * 0.7f)
                cutoutPath.addRoundRect(tmpRect, cutoutCornerPx, cutoutCornerPx, Path.Direction.CW)
            }
            canvas.save()
            canvas.clipRect(imageDisplayRect)
            canvas.clipPath(cutoutPath)
            bitmapPaint.alpha = 255
            canvas.drawBitmap(sharp, bmpToViewMatrix, bitmapPaint)
            canvas.restore()

            // Ultra-subtle crisp edge around each sharp text cutout
            canvas.save()
            canvas.clipRect(imageDisplayRect)
            canvas.drawPath(cutoutPath, cutoutStrokePaint)
            canvas.restore()
        }

        // 3. Draw active selection highlight & two blue teardrop cursor handles
        val rawStart = selStart
        val rawEnd = selEnd
        if (rawStart != null && rawEnd != null && lines.isNotEmpty()) {
            val start = minOf(rawStart, rawEnd)
            val end = maxOf(rawStart, rawEnd)
            val sLine = start.lineIdx.coerceIn(0, lines.lastIndex)
            val eLine = end.lineIdx.coerceIn(sLine, lines.lastIndex)

            var firstLeftV = 0f
            var firstTopV = 0f
            var firstBottomV = 0f
            var lastRightV = 0f
            var lastTopV = 0f
            var lastBottomV = 0f
            var hasBounds = false
            selectionBoundsView.setEmpty()

            for (i in sLine..eLine) {
                val block = lines[i]
                val spanRectBmp = computeSelectedSpanRectBmp(block, i, sLine, eLine, start.charIdx, end.charIdx)
                bmpToViewMatrix.mapRect(tmpRect, spanRectBmp)
                tmpRect.inset(-1.5f * density, -1.5f * density)
                canvas.drawRoundRect(tmpRect, 3.5f * density, 3.5f * density, selectionFillPaint)

                if (!hasBounds) {
                    firstLeftV = tmpRect.left
                    firstTopV = tmpRect.top
                    firstBottomV = tmpRect.bottom
                    selectionBoundsView.set(tmpRect)
                    hasBounds = true
                } else {
                    selectionBoundsView.union(tmpRect)
                }
                lastRightV = tmpRect.right
                lastTopV = tmpRect.top
                lastBottomV = tmpRect.bottom
            }

            if (hasBounds) {
                // Caret lines on start & end edges
                canvas.drawLine(firstLeftV, firstTopV, firstLeftV, firstBottomV, caretPaint)
                canvas.drawLine(lastRightV, lastTopV, lastRightV, lastBottomV, caretPaint)

                // Signature blue teardrop handles (matching iOS / ColorOS reference screenshot)
                drawTeardropHandle(canvas, firstLeftV, firstBottomV, isStart = true)
                drawTeardropHandle(canvas, lastRightV, lastBottomV, isStart = false)

                startHandleTipView.set(firstLeftV, firstBottomV)
                startHandleCenterView.set(firstLeftV - handleRadiusPx, firstBottomV + handleRadiusPx)
                endHandleTipView.set(lastRightV, lastBottomV)
                endHandleCenterView.set(lastRightV + handleRadiusPx, lastBottomV + handleRadiusPx)
                handlesVisible = true
            } else {
                handlesVisible = false
            }
        } else {
            handlesVisible = false
        }
    }

    private fun computeSelectedSpanRectBmp(
        block: TextLineBlock,
        lineIdx: Int,
        sLine: Int,
        eLine: Int,
        startCharIdx: Int,
        endCharIdx: Int
    ): RectF {
        val detail = block.detail
        if (detail == null || detail.chars.isEmpty()) {
            return RectF(block.rectBmp)
        }
        val lastIdx = detail.chars.lastIndex
        val cStart = if (lineIdx == sLine) startCharIdx.coerceIn(0, lastIdx) else 0
        val cEnd = if (lineIdx == eLine) endCharIdx.coerceIn(cStart, lastIdx) else lastIdx
        val leftX = detail.chars[cStart].leftX
        val rightX = detail.chars[cEnd].rightX
        return RectF(
            leftX,
            block.rectBmp.top,
            max(rightX, leftX + 2f),
            block.rectBmp.bottom
        )
    }

    /**
     * Draws a crisp blue waterdrop handle whose pointed corner touches `(tipX, tipY)`:
     * - Start handle: pointed top-right corner at `(tipX, tipY)`, bulb hanging down-left.
     * - End handle: pointed top-left corner at `(tipX, tipY)`, bulb hanging down-right.
     */
    private fun drawTeardropHandle(canvas: Canvas, tipX: Float, tipY: Float, isStart: Boolean) {
        val r = handleRadiusPx
        val d = r * 2f
        val rect = if (isStart) {
            RectF(tipX - d, tipY, tipX, tipY + d)
        } else {
            RectF(tipX, tipY, tipX + d, tipY + d)
        }
        val radii = if (isStart) {
            floatArrayOf(r, r, 0f, 0f, r, r, r, r)
        } else {
            floatArrayOf(0f, 0f, r, r, r, r, r, r)
        }
        val shadowRect = RectF(rect).apply { offset(0f, 1.5f * density) }
        handlePath.reset()
        handlePath.addRoundRect(shadowRect, radii, Path.Direction.CW)
        canvas.drawPath(handlePath, handleShadowPaint)

        handlePath.reset()
        handlePath.addRoundRect(rect, radii, Path.Direction.CW)
        canvas.drawPath(handlePath, handlePaint)
    }

    private fun computeCurrentSelectionBoundsView(): RectF? {
        val rawStart = selStart ?: return null
        val rawEnd = selEnd ?: return null
        if (lines.isEmpty()) return null
        val start = minOf(rawStart, rawEnd)
        val end = maxOf(rawStart, rawEnd)
        val sLine = start.lineIdx.coerceIn(0, lines.lastIndex)
        val eLine = end.lineIdx.coerceIn(sLine, lines.lastIndex)
        val out = RectF()
        var first = true
        for (i in sLine..eLine) {
            val spanBmp = computeSelectedSpanRectBmp(lines[i], i, sLine, eLine, start.charIdx, end.charIdx)
            bmpToViewMatrix.mapRect(tmpRect, spanBmp)
            if (first) {
                out.set(tmpRect)
                first = false
            } else {
                out.union(tmpRect)
            }
        }
        return if (first) null else out
    }

    private fun notifySelectionState(isDragging: Boolean) {
        val hasSel = selStart != null && selEnd != null
        val bounds = if (hasSel) computeCurrentSelectionBoundsView() else null
        onSelectionChanged?.invoke(hasSel, isDragging, bounds)
    }

    private fun hitTestLine(bmpPt: PointF, maxDistBmp: Float): Int? {
        var bestIdx: Int? = null
        var bestDist = Float.MAX_VALUE
        for (i in lines.indices) {
            val r = lines[i].rectBmp
            val dx = when {
                bmpPt.x < r.left -> r.left - bmpPt.x
                bmpPt.x > r.right -> bmpPt.x - r.right
                else -> 0f
            }
            val dy = when {
                bmpPt.y < r.top -> r.top - bmpPt.y
                bmpPt.y > r.bottom -> bmpPt.y - r.bottom
                else -> 0f
            }
            val d = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return if (bestIdx != null && bestDist <= maxDistBmp) bestIdx else null
    }

    private fun nearestCharPosForPoint(bmpPt: PointF): CharPos? {
        if (lines.isEmpty()) return null
        // Prioritize vertical proximity first so handle dragging across lines feels natural
        var bestLineIdx = 0
        var bestScore = Float.MAX_VALUE
        for (i in lines.indices) {
            val r = lines[i].rectBmp
            val dy = when {
                bmpPt.y < r.top -> r.top - bmpPt.y
                bmpPt.y > r.bottom -> bmpPt.y - r.bottom
                else -> 0f
            }
            val dx = when {
                bmpPt.x < r.left -> r.left - bmpPt.x
                bmpPt.x > r.right -> bmpPt.x - r.right
                else -> 0f
            }
            val score = dy * 2.4f + dx
            if (score < bestScore) {
                bestScore = score
                bestLineIdx = i
            }
        }

        val block = lines[bestLineIdx]
        val detail = block.detail
        if (detail == null || detail.chars.isEmpty()) {
            onRequestRecognizeLine?.invoke(bestLineIdx)
            return CharPos(bestLineIdx, 0)
        }

        var bestCharIdx = 0
        var minDx = Float.MAX_VALUE
        for (cIdx in detail.chars.indices) {
            val c = detail.chars[cIdx]
            val dx = abs(bmpPt.x - c.centerX)
            if (dx < minDx) {
                minDx = dx
                bestCharIdx = cIdx
            }
        }
        return CharPos(bestLineIdx, bestCharIdx)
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

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val bmp = sharpBitmap ?: return false
        scaleDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    touchMode = TouchMode.ZOOM_PAN
                    val (mx, my) = pointerMidpoint(event)
                    lastPanFocusX = mx
                    lastPanFocusY = my
                    isPanFocusValid = true
                    if (hasSelection()) notifySelectionState(isDragging = true)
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

                // 1. Check start / end teardrop handles first (with generous touch radius)
                if (handlesVisible && selStart != null && selEnd != null) {
                    val dStart = hypot((vx - startHandleCenterView.x).toDouble(), (vy - startHandleCenterView.y).toDouble()).toFloat()
                    val dEnd = hypot((vx - endHandleCenterView.x).toDouble(), (vy - endHandleCenterView.y).toDouble()).toFloat()
                    if (dStart <= handleHitRadiusPx || dEnd <= handleHitRadiusPx) {
                        performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
                        touchMode = if (dStart <= dEnd) TouchMode.DRAG_START_HANDLE else TouchMode.DRAG_END_HANDLE
                        notifySelectionState(isDragging = true)
                        return true
                    }
                }

                downViewPt.set(vx, vy)
                val bmpPt = viewToBitmapPoint(vx, vy, clamp = true)
                downBmpPt.set(bmpPt.x, bmpPt.y)
                sweepAnchorPos = null
                touchMode = TouchMode.PENDING_TAP_OR_SWEEP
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
                            rebuildMatrices()
                            invalidate()
                            if (hasSelection()) notifySelectionState(isDragging = true)
                        }
                        lastPanFocusX = mx
                        lastPanFocusY = my
                        isPanFocusValid = true
                    }
                    return true
                }

                when (touchMode) {
                    TouchMode.DRAG_START_HANDLE, TouchMode.DRAG_END_HANDLE -> {
                        // Offset pointer slightly upward so text above fingertip is accurately targeted
                        val probeBmp = viewToBitmapPoint(event.x, event.y - 14f * density, clamp = true)
                        val newPos = nearestCharPosForPoint(probeBmp) ?: return true
                        if (touchMode == TouchMode.DRAG_START_HANDLE) {
                            val end = selEnd ?: newPos
                            if (newPos <= end) {
                                selStart = newPos
                            } else {
                                selStart = end
                                selEnd = newPos
                                touchMode = TouchMode.DRAG_END_HANDLE
                            }
                        } else {
                            val start = selStart ?: newPos
                            if (newPos >= start) {
                                selEnd = newPos
                            } else {
                                selEnd = start
                                selStart = newPos
                                touchMode = TouchMode.DRAG_START_HANDLE
                            }
                        }
                        invalidate()
                        return true
                    }

                    TouchMode.PENDING_TAP_OR_SWEEP -> {
                        val dist = hypot((event.x - downViewPt.x).toDouble(), (event.y - downViewPt.y).toDouble()).toFloat()
                        if (dist >= dragSlopPx) {
                            val totalScale = (baseScale * userZoom).coerceAtLeast(0.05f)
                            val hitLine = hitTestLine(downBmpPt, (20f * density) / totalScale)
                            if (hitLine != null) {
                                val anchor = nearestCharPosForPoint(downBmpPt)
                                if (anchor != null) {
                                    sweepAnchorPos = anchor
                                    touchMode = TouchMode.SWEEP_SELECT
                                    val curBmp = viewToBitmapPoint(event.x, event.y, clamp = true)
                                    val curPos = nearestCharPosForPoint(curBmp) ?: anchor
                                    selStart = minOf(anchor, curPos)
                                    selEnd = maxOf(anchor, curPos)
                                    invalidate()
                                    notifySelectionState(isDragging = true)
                                }
                            } else {
                                touchMode = TouchMode.NONE
                            }
                        }
                        return true
                    }

                    TouchMode.SWEEP_SELECT -> {
                        val anchor = sweepAnchorPos ?: return true
                        val curBmp = viewToBitmapPoint(event.x, event.y, clamp = true)
                        val curPos = nearestCharPosForPoint(curBmp) ?: return true
                        selStart = minOf(anchor, curPos)
                        selEnd = maxOf(anchor, curPos)
                        invalidate()
                        return true
                    }

                    else -> return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL
                when (touchMode) {
                    TouchMode.DRAG_START_HANDLE, TouchMode.DRAG_END_HANDLE, TouchMode.SWEEP_SELECT, TouchMode.ZOOM_PAN -> {
                        if (hasSelection()) {
                            notifySelectionState(isDragging = false)
                        }
                    }

                    TouchMode.PENDING_TAP_OR_SWEEP -> {
                        if (!cancelled) {
                            val totalScale = (baseScale * userZoom).coerceAtLeast(0.05f)
                            val hitLine = hitTestLine(downBmpPt, (18f * density) / totalScale)
                            if (hitLine != null) {
                                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                                onTapLine?.invoke(hitLine, PointF(downBmpPt.x, downBmpPt.y))
                            } else {
                                clearSelection()
                            }
                        }
                    }

                    else -> Unit
                }
                touchMode = TouchMode.NONE
                sweepAnchorPos = null
                isPanFocusValid = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        blurAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val MIN_ZOOM = 1.0f
        private const val MAX_ZOOM = 4.0f
    }
}
