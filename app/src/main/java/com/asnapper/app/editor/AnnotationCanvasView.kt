package com.asnapper.app.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Enterprise WeChat (WeCom) inspired interactive annotation canvas:
 *  - 6 streamlined tools: PEN, ARROW, SHAPE (outline rect / filled rect / oval), TEXT, NUMBER, MOSAIC (pixel / blur)
 *  - Drag-to-move for PEN, ARROW, SHAPE, TEXT, and NUMBER (excluded for MOSAIC / BLUR)
 *  - Bottom-right drag handle on TEXT annotations for smooth scaling
 *  - Two-finger pinch-to-zoom (1x..5x) and pan
 *  - Double-tap outside editable image area to trigger Undo
 */
class AnnotationCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Tool {
        PEN, ARROW, SHAPE, TEXT, NUMBER, MOSAIC
    }

    enum class ShapeMode {
        RECT_OUTLINE, RECT_FILL, OVAL
    }

    enum class MosaicMode {
        PIXEL, BLUR
    }

    sealed class Action {
        data class PenStroke(
            val points: MutableList<PointF>,
            val color: Int,
            val strokeWidthBmp: Float
        ) : Action()

        data class EffectStroke(
            val mode: MosaicMode,
            val points: MutableList<PointF>,
            val strokeWidthBmp: Float,
            val level: Int
        ) : Action()

        data class Arrow(
            val start: PointF,
            var end: PointF,
            val color: Int,
            val strokeWidthBmp: Float
        ) : Action()

        data class Shape(
            val shapeMode: ShapeMode,
            val start: PointF,
            var end: PointF,
            val color: Int,
            val strokeWidthBmp: Float
        ) : Action()

        data class TextLabel(
            val text: String,
            val position: PointF,
            val color: Int,
            var textSizeBmp: Float,
            var hasBackground: Boolean
        ) : Action()

        data class NumberBadge(
            val number: Int,
            val center: PointF,
            val color: Int,
            val radiusBmp: Float
        ) : Action()
    }

    private sealed class HistoryOp {
        data class Add(val action: Action) : HistoryOp()
        data class Move(val action: Action, val dx: Float, val dy: Float) : HistoryOp()
        data class ResizeText(
            val label: Action.TextLabel,
            val oldSize: Float,
            val oldPosY: Float,
            val newSize: Float,
            val newPosY: Float
        ) : HistoryOp()
    }

    private enum class InteractionMode {
        NONE, DRAW, MOVE_ACTION, RESIZE_TEXT, ZOOM_PAN, OUTSIDE
    }

    var currentTool: Tool = Tool.PEN
        set(value) {
            field = value
            if (!isToolMovable(value)) {
                selectedAction = null
                invalidate()
            }
        }
    var currentColor: Int = Color.parseColor("#EF4444")
    var strokeScale: Float = 1.0f // 0.5 .. 2.5
    var shapeMode: ShapeMode = ShapeMode.RECT_OUTLINE
    var mosaicMode: MosaicMode = MosaicMode.PIXEL
    var mosaicLevel: Int = DEFAULT_EFFECT_LEVEL // 1 .. 5
    var blurLevel: Int = DEFAULT_EFFECT_LEVEL   // 1 .. 5
    var textBackgroundEnabled: Boolean = true
        set(value) {
            field = value
            val sel = selectedAction as? Action.TextLabel
            if (sel != null) {
                sel.hasBackground = value
                invalidate()
            }
        }

    var onHistoryChanged: (() -> Unit)? = null
    var onRequestTextInput: ((PointF) -> Unit)? = null
    var onOutsideDoubleTapUndo: ((Boolean) -> Unit)? = null

    private var baseBitmap: Bitmap? = null
    private val mosaicBitmaps = mutableMapOf<Int, Bitmap>()
    private val mosaicShaders = mutableMapOf<Int, BitmapShader>()
    private val blurBitmaps = mutableMapOf<Int, Bitmap>()
    private val blurShaders = mutableMapOf<Int, BitmapShader>()

    private var baseScale: Float = 1f
    private var baseLeft: Float = 0f
    private var baseTop: Float = 0f
    private var userZoom: Float = 1f
    private var userPanX: Float = 0f
    private var userPanY: Float = 0f

    private val imageDisplayRect = RectF()
    private val bmpToViewMatrix = Matrix()
    private val viewToBmpMatrix = Matrix()

    private val actions = mutableListOf<Action>()
    private val undoStack = mutableListOf<HistoryOp>()
    private val redoStack = mutableListOf<HistoryOp>()
    private var activeAction: Action? = null
    private var selectedAction: Action? = null

    private var mode: InteractionMode = InteractionMode.NONE
    private val lastMoveBmp = PointF()
    private var moveAccumDx = 0f
    private var moveAccumDy = 0f

    private var resizingText: Action.TextLabel? = null
    private var resizeAnchorX = 0f
    private var resizeAnchorY = 0f
    private var resizeStartDist = 1f
    private var resizeStartSize = 32f
    private var resizeStartPosY = 0f
    private var resizeStartTopOffsetRatio = 0f

    private var lastPanFocusX = 0f
    private var lastPanFocusY = 0f
    private var isPanFocusValid = false

    private val density = resources.displayMetrics.density

    private val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val textOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        typeface = Typeface.DEFAULT_BOLD
    }

    private val textBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(185, 15, 23, 42)
        style = Paint.Style.FILL
    }

    private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
    }

    private val imageBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(56, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }

    private val selectionFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2F7CF6")
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 4f * density), 0f)
    }

    private val textHandleBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2F7CF6")
        style = Paint.Style.FILL
    }

    private val textHandleBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
    }

    private val textHandleIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 1.7f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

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

    private val outsideDoubleTapDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!imageDisplayRect.contains(e.x, e.y)) {
                    val didUndo = undo()
                    if (didUndo) {
                        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    }
                    onOutsideDoubleTapUndo?.invoke(didUndo)
                    return true
                }
                return false
            }
        }
    )

    fun setBitmap(bitmap: Bitmap) {
        releaseEffectBitmaps()
        baseBitmap = bitmap
        actions.clear()
        undoStack.clear()
        redoStack.clear()
        activeAction = null
        selectedAction = null
        userZoom = 1f
        userPanX = 0f
        userPanY = 0f
        getMosaicShader(mosaicLevel)
        getBlurShader(blurLevel)
        updateBaseTransform()
        invalidate()
        onHistoryChanged?.invoke()
    }

    private fun releaseEffectBitmaps() {
        mosaicBitmaps.values.forEach { if (!it.isRecycled) it.recycle() }
        mosaicBitmaps.clear()
        mosaicShaders.clear()
        blurBitmaps.values.forEach { if (!it.isRecycled) it.recycle() }
        blurBitmaps.clear()
        blurShaders.clear()
    }

    private fun getMosaicShader(level: Int): BitmapShader? {
        val clamped = level.coerceIn(MIN_EFFECT_LEVEL, MAX_EFFECT_LEVEL)
        mosaicShaders[clamped]?.let { return it }
        val src = baseBitmap ?: return null
        val w = src.width.coerceAtLeast(1)
        val h = src.height.coerceAtLeast(1)
        val minDim = min(w, h)
        val block = when (clamped) {
            1 -> max(6, minDim / 64)
            2 -> max(10, minDim / 46)
            3 -> max(16, minDim / 32)
            4 -> max(24, minDim / 22)
            else -> max(36, minDim / 14)
        }
        val mw = (w / block).coerceAtLeast(2)
        val mh = (h / block).coerceAtLeast(2)
        val small = Bitmap.createScaledBitmap(src, mw, mh, false)
        val full = Bitmap.createScaledBitmap(small, w, h, false)
        if (small !== full) small.recycle()
        val shader = BitmapShader(full, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        mosaicBitmaps[clamped] = full
        mosaicShaders[clamped] = shader
        return shader
    }

    private fun getBlurShader(level: Int): BitmapShader? {
        val clamped = level.coerceIn(MIN_EFFECT_LEVEL, MAX_EFFECT_LEVEL)
        blurShaders[clamped]?.let { return it }
        val src = baseBitmap ?: return null
        val w = src.width.coerceAtLeast(1)
        val h = src.height.coerceAtLeast(1)
        val (div, passes) = when (clamped) {
            1 -> 6 to 1
            2 -> 10 to 2
            3 -> 16 to 2
            4 -> 24 to 3
            else -> 36 to 3
        }
        var current = Bitmap.createScaledBitmap(
            src,
            (w / div).coerceAtLeast(4),
            (h / div).coerceAtLeast(4),
            true
        )
        repeat(passes - 1) {
            val nextW = (current.width * 2 / 3).coerceAtLeast(3)
            val nextH = (current.height * 2 / 3).coerceAtLeast(3)
            val down = Bitmap.createScaledBitmap(current, nextW, nextH, true)
            if (down !== current) current.recycle()
            val up = Bitmap.createScaledBitmap(
                down,
                (w / div).coerceAtLeast(4),
                (h / div).coerceAtLeast(4),
                true
            )
            if (up !== down) down.recycle()
            current = up
        }
        val full = Bitmap.createScaledBitmap(current, w, h, true)
        if (current !== full) current.recycle()
        val shader = BitmapShader(full, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        blurBitmaps[clamped] = full
        blurShaders[clamped] = shader
        return shader
    }

    fun getNextNumber(): Int {
        val maxNum = actions.filterIsInstance<Action.NumberBadge>().maxOfOrNull { it.number } ?: 0
        return maxNum + 1
    }

    fun addTextAnnotation(text: String, bmpPoint: PointF) {
        val bmp = baseBitmap ?: return
        val baseSize = max(28f, min(bmp.width, bmp.height) * 0.042f) * strokeScale
        val label = Action.TextLabel(
            text = text,
            position = PointF(bmpPoint.x, bmpPoint.y),
            color = currentColor,
            textSizeBmp = baseSize,
            hasBackground = textBackgroundEnabled
        )
        actions.add(label)
        undoStack.add(HistoryOp.Add(label))
        redoStack.clear()
        selectedAction = label
        invalidate()
        onHistoryChanged?.invoke()
    }

    private fun addNumberBadge(bmpPoint: PointF) {
        val bmp = baseBitmap ?: return
        val radius = max(20f, min(bmp.width, bmp.height) * 0.028f) * strokeScale
        val badge = Action.NumberBadge(
            number = getNextNumber(),
            center = PointF(bmpPoint.x, bmpPoint.y),
            color = currentColor,
            radiusBmp = radius
        )
        actions.add(badge)
        undoStack.add(HistoryOp.Add(badge))
        redoStack.clear()
        selectedAction = badge
        invalidate()
        onHistoryChanged?.invoke()
    }

    fun getCurrentPreviewDiameterViewPx(): Float {
        val totalScale = baseScale * userZoom
        return (baseStrokeWidthInBitmap() * totalScale).coerceIn(4f * density, 72f * density)
    }

    fun canUndo(): Boolean = undoStack.isNotEmpty()
    fun canRedo(): Boolean = redoStack.isNotEmpty()

    fun undo(): Boolean {
        if (undoStack.isEmpty()) return false
        val op = undoStack.removeAt(undoStack.lastIndex)
        when (op) {
            is HistoryOp.Add -> {
                actions.remove(op.action)
                if (selectedAction === op.action) selectedAction = null
            }
            is HistoryOp.Move -> {
                translateAction(op.action, -op.dx, -op.dy)
            }
            is HistoryOp.ResizeText -> {
                op.label.textSizeBmp = op.oldSize
                op.label.position.y = op.oldPosY
            }
        }
        redoStack.add(op)
        invalidate()
        onHistoryChanged?.invoke()
        return true
    }

    fun redo(): Boolean {
        if (redoStack.isEmpty()) return false
        val op = redoStack.removeAt(redoStack.lastIndex)
        when (op) {
            is HistoryOp.Add -> {
                actions.add(op.action)
                if (isActionMovable(op.action)) selectedAction = op.action
            }
            is HistoryOp.Move -> {
                translateAction(op.action, op.dx, op.dy)
            }
            is HistoryOp.ResizeText -> {
                op.label.textSizeBmp = op.newSize
                op.label.position.y = op.newPosY
            }
        }
        undoStack.add(op)
        invalidate()
        onHistoryChanged?.invoke()
        return true
    }

    fun renderFinalBitmap(): Bitmap? {
        val src = baseBitmap ?: return null
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        actions.forEach { drawActionOnBitmapCanvas(canvas, it) }
        return out
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateBaseTransform()
    }

    private fun updateBaseTransform() {
        val bmp = baseBitmap ?: return
        if (width <= 0 || height <= 0) return

        val pad = 20f * density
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

    private fun viewToBitmapPoint(vx: Float, vy: Float, clampToBitmap: Boolean = true): PointF {
        val pts = floatArrayOf(vx, vy)
        viewToBmpMatrix.mapPoints(pts)
        val bmp = baseBitmap
        return if (clampToBitmap && bmp != null) {
            PointF(
                pts[0].coerceIn(0f, bmp.width.toFloat()),
                pts[1].coerceIn(0f, bmp.height.toFloat())
            )
        } else {
            PointF(pts[0], pts[1])
        }
    }

    private fun baseStrokeWidthInBitmap(): Float {
        val bmp = baseBitmap ?: return 10f
        val unit = max(6f, min(bmp.width, bmp.height) * 0.009f)
        return when (currentTool) {
            Tool.MOSAIC -> unit * 4.4f
            else -> unit * strokeScale
        }
    }

    private fun isToolMovable(tool: Tool): Boolean = tool != Tool.MOSAIC

    private fun isActionMovable(action: Action): Boolean = action !is Action.EffectStroke

    private fun translateAction(action: Action, dx: Float, dy: Float) {
        when (action) {
            is Action.PenStroke -> {
                for (p in action.points) {
                    p.x += dx
                    p.y += dy
                }
            }
            is Action.EffectStroke -> Unit
            is Action.Arrow -> {
                action.start.x += dx
                action.start.y += dy
                action.end.x += dx
                action.end.y += dy
            }
            is Action.Shape -> {
                action.start.x += dx
                action.start.y += dy
                action.end.x += dx
                action.end.y += dy
            }
            is Action.TextLabel -> {
                action.position.x += dx
                action.position.y += dy
            }
            is Action.NumberBadge -> {
                action.center.x += dx
                action.center.y += dy
            }
        }
    }

    private fun getTextBoundsBmp(label: Action.TextLabel): RectF {
        drawPaint.reset()
        drawPaint.isAntiAlias = true
        drawPaint.textSize = label.textSizeBmp
        drawPaint.typeface = Typeface.DEFAULT_BOLD
        val textW = drawPaint.measureText(label.text)
        val fm = drawPaint.fontMetrics
        val padX = label.textSizeBmp * 0.35f
        val padY = label.textSizeBmp * 0.22f
        return RectF(
            label.position.x - padX,
            label.position.y + fm.ascent - padY,
            label.position.x + textW + padX,
            label.position.y + fm.descent + padY
        )
    }

    private fun getActionBoundsBmp(action: Action): RectF? {
        return when (action) {
            is Action.PenStroke -> {
                if (action.points.isEmpty()) return null
                var minX = Float.MAX_VALUE
                var minY = Float.MAX_VALUE
                var maxX = -Float.MAX_VALUE
                var maxY = -Float.MAX_VALUE
                for (p in action.points) {
                    if (p.x < minX) minX = p.x
                    if (p.y < minY) minY = p.y
                    if (p.x > maxX) maxX = p.x
                    if (p.y > maxY) maxY = p.y
                }
                val half = action.strokeWidthBmp / 2f
                RectF(minX - half, minY - half, maxX + half, maxY + half)
            }
            is Action.EffectStroke -> null
            is Action.Arrow -> {
                val half = action.strokeWidthBmp
                RectF(
                    min(action.start.x, action.end.x) - half,
                    min(action.start.y, action.end.y) - half,
                    max(action.start.x, action.end.x) + half,
                    max(action.start.y, action.end.y) + half
                )
            }
            is Action.Shape -> {
                val half = if (action.shapeMode == ShapeMode.RECT_FILL) 0f else action.strokeWidthBmp / 2f
                RectF(
                    min(action.start.x, action.end.x) - half,
                    min(action.start.y, action.end.y) - half,
                    max(action.start.x, action.end.x) + half,
                    max(action.start.y, action.end.y) + half
                )
            }
            is Action.TextLabel -> getTextBoundsBmp(action)
            is Action.NumberBadge -> RectF(
                action.center.x - action.radiusBmp,
                action.center.y - action.radiusBmp,
                action.center.x + action.radiusBmp,
                action.center.y + action.radiusBmp
            )
        }
    }

    private fun hitTestTextResizeHandle(vx: Float, vy: Float): Action.TextLabel? {
        val hitRadius = 22f * density
        val viewRect = RectF()
        val ordered = buildList {
            (selectedAction as? Action.TextLabel)?.let { add(it) }
            for (i in actions.lastIndex downTo 0) {
                val a = actions[i]
                if (a is Action.TextLabel && a !== selectedAction) add(a)
            }
        }
        for (label in ordered) {
            val bmpRect = getTextBoundsBmp(label)
            bmpToViewMatrix.mapRect(viewRect, bmpRect)
            val dist = hypot((vx - viewRect.right).toDouble(), (vy - viewRect.bottom).toDouble()).toFloat()
            if (dist <= hitRadius) {
                return label
            }
        }
        return null
    }

    private fun hitTestMovableAction(bmpPt: PointF): Action? {
        val totalScale = (baseScale * userZoom).coerceAtLeast(0.01f)
        val hitSlopBmp = (14f * density) / totalScale

        val candidates = buildList {
            selectedAction?.let { if (isActionMovable(it) && actions.contains(it)) add(it) }
            for (i in actions.lastIndex downTo 0) {
                val a = actions[i]
                if (isActionMovable(a) && a !== selectedAction) add(a)
            }
        }
        for (action in candidates) {
            if (isPointHittingAction(action, bmpPt, hitSlopBmp, isSelected = action === selectedAction)) {
                return action
            }
        }
        return null
    }

    private fun isPointHittingAction(
        action: Action,
        pt: PointF,
        hitSlopBmp: Float,
        isSelected: Boolean
    ): Boolean {
        return when (action) {
            is Action.TextLabel -> {
                val r = getTextBoundsBmp(action)
                r.inset(-hitSlopBmp * 0.6f, -hitSlopBmp * 0.6f)
                r.contains(pt.x, pt.y)
            }
            is Action.NumberBadge -> {
                val dist = hypot((pt.x - action.center.x).toDouble(), (pt.y - action.center.y).toDouble()).toFloat()
                dist <= action.radiusBmp + hitSlopBmp * 0.65f
            }
            is Action.Arrow -> {
                val tol = max(hitSlopBmp, action.strokeWidthBmp * 0.7f)
                distancePointToSegment(pt.x, pt.y, action.start.x, action.start.y, action.end.x, action.end.y) <= tol
            }
            is Action.Shape -> {
                val rect = RectF(
                    min(action.start.x, action.end.x),
                    min(action.start.y, action.end.y),
                    max(action.start.x, action.end.x),
                    max(action.start.y, action.end.y)
                )
                val tol = max(hitSlopBmp, action.strokeWidthBmp * 0.65f)
                when (action.shapeMode) {
                    ShapeMode.RECT_FILL -> {
                        val outer = RectF(rect).apply { inset(-tol * 0.6f, -tol * 0.6f) }
                        outer.contains(pt.x, pt.y)
                    }
                    ShapeMode.RECT_OUTLINE -> {
                        val outer = RectF(rect).apply { inset(-tol, -tol) }
                        if (!outer.contains(pt.x, pt.y)) return false
                        if (isSelected) return true
                        val inner = RectF(rect).apply { inset(tol, tol) }
                        if (inner.width() <= 0f || inner.height() <= 0f) return true
                        !inner.contains(pt.x, pt.y)
                    }
                    ShapeMode.OVAL -> {
                        val rx = (rect.width() / 2f).coerceAtLeast(1f)
                        val ry = (rect.height() / 2f).coerceAtLeast(1f)
                        val cx = rect.centerX()
                        val cy = rect.centerY()
                        val nx = (pt.x - cx) / (rx + tol)
                        val ny = (pt.y - cy) / (ry + tol)
                        if (nx * nx + ny * ny > 1f) return false
                        if (isSelected) return true
                        val irx = (rx - tol).coerceAtLeast(0f)
                        val iry = (ry - tol).coerceAtLeast(0f)
                        if (irx <= 1f || iry <= 1f) return true
                        val inx = (pt.x - cx) / irx
                        val iny = (pt.y - cy) / iry
                        (inx * inx + iny * iny) >= 1f
                    }
                }
            }
            is Action.PenStroke -> {
                if (action.points.isEmpty()) return false
                val tol = max(hitSlopBmp, action.strokeWidthBmp * 0.65f)
                if (action.points.size == 1) {
                    val p = action.points[0]
                    return hypot((pt.x - p.x).toDouble(), (pt.y - p.y).toDouble()) <= tol
                }
                for (i in 1 until action.points.size) {
                    val a = action.points[i - 1]
                    val b = action.points[i]
                    if (distancePointToSegment(pt.x, pt.y, a.x, a.y, b.x, b.y) <= tol) {
                        return true
                    }
                }
                false
            }
            is Action.EffectStroke -> false
        }
    }

    private fun distancePointToSegment(
        px: Float,
        py: Float,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float
    ): Float {
        val dx = x2 - x1
        val dy = y2 - y1
        val lenSq = dx * dx + dy * dy
        if (lenSq <= 0.0001f) {
            return hypot((px - x1).toDouble(), (py - y1).toDouble()).toFloat()
        }
        val t = (((px - x1) * dx + (py - y1) * dy) / lenSq).coerceIn(0f, 1f)
        val projX = x1 + t * dx
        val projY = y1 + t * dy
        return hypot((px - projX).toDouble(), (py - projY).toDouble()).toFloat()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = baseBitmap ?: return

        canvas.save()
        canvas.clipRect(imageDisplayRect)
        canvas.concat(bmpToViewMatrix)
        canvas.drawBitmap(bmp, 0f, 0f, null)

        for (action in actions) {
            drawActionOnBitmapCanvas(canvas, action)
        }
        activeAction?.let { drawActionOnBitmapCanvas(canvas, it) }
        canvas.restore()

        // Subtle boundary frame separating editable image area from outer double-tap undo zone
        canvas.drawRect(imageDisplayRect, imageBorderPaint)

        // Selection frame for movable non-text selected item
        val sel = selectedAction
        if (sel != null && sel !is Action.TextLabel && actions.contains(sel)) {
            getActionBoundsBmp(sel)?.let { bmpBounds ->
                val viewBounds = RectF()
                bmpToViewMatrix.mapRect(viewBounds, bmpBounds)
                viewBounds.inset(-5f * density, -5f * density)
                canvas.drawRoundRect(viewBounds, 6f * density, 6f * density, selectionFramePaint)
            }
        }

        // Draw bottom-right resize handles for text annotations (visible during editing only)
        val viewRect = RectF()
        for (action in actions) {
            if (action is Action.TextLabel) {
                val bmpRect = getTextBoundsBmp(action)
                bmpToViewMatrix.mapRect(viewRect, bmpRect)
                val isSelected = action === selectedAction
                selectionFramePaint.color = if (isSelected) Color.parseColor("#2F7CF6") else Color.argb(145, 255, 255, 255)
                canvas.drawRoundRect(viewRect, 4f * density, 4f * density, selectionFramePaint)
                drawTextResizeHandle(canvas, viewRect.right, viewRect.bottom, isSelected)
            }
        }
        selectionFramePaint.color = Color.parseColor("#2F7CF6")
    }

    private fun drawTextResizeHandle(canvas: Canvas, cx: Float, cy: Float, highlighted: Boolean) {
        val r = 11f * density
        textHandleBgPaint.color = if (highlighted) Color.parseColor("#2F7CF6") else Color.parseColor("#475569")
        canvas.drawCircle(cx, cy, r, textHandleBgPaint)
        canvas.drawCircle(cx, cy, r, textHandleBorderPaint)

        val d = 4.2f * density
        val a = 2.6f * density
        canvas.drawLine(cx - d, cy - d, cx + d, cy + d, textHandleIconPaint)
        canvas.drawLine(cx + d, cy + d, cx + d - a, cy + d, textHandleIconPaint)
        canvas.drawLine(cx + d, cy + d, cx + d, cy + d - a, textHandleIconPaint)
        canvas.drawLine(cx - d, cy - d, cx - d + a, cy - d, textHandleIconPaint)
        canvas.drawLine(cx - d, cy - d, cx - d, cy - d + a, textHandleIconPaint)
    }

    private fun drawPolylinePath(points: List<PointF>): Path {
        val path = Path()
        val first = points[0]
        path.moveTo(first.x, first.y)
        if (points.size == 1) {
            path.lineTo(first.x + 0.5f, first.y + 0.5f)
        } else {
            for (i in 1 until points.size) {
                val prev = points[i - 1]
                val curr = points[i]
                val midX = (prev.x + curr.x) / 2f
                val midY = (prev.y + curr.y) / 2f
                path.quadTo(prev.x, prev.y, midX, midY)
            }
            val last = points.last()
            path.lineTo(last.x, last.y)
        }
        return path
    }

    private fun drawActionOnBitmapCanvas(canvas: Canvas, action: Action) {
        when (action) {
            is Action.PenStroke -> {
                if (action.points.isEmpty()) return
                drawPaint.reset()
                drawPaint.isAntiAlias = true
                drawPaint.style = Paint.Style.STROKE
                drawPaint.strokeCap = Paint.Cap.ROUND
                drawPaint.strokeJoin = Paint.Join.ROUND
                drawPaint.strokeWidth = action.strokeWidthBmp
                drawPaint.color = action.color
                canvas.drawPath(drawPolylinePath(action.points), drawPaint)
            }

            is Action.EffectStroke -> {
                if (action.points.isEmpty()) return
                drawPaint.reset()
                drawPaint.isAntiAlias = true
                drawPaint.style = Paint.Style.STROKE
                drawPaint.strokeCap = Paint.Cap.ROUND
                drawPaint.strokeJoin = Paint.Join.ROUND
                drawPaint.strokeWidth = action.strokeWidthBmp
                drawPaint.shader = when (action.mode) {
                    MosaicMode.PIXEL -> getMosaicShader(action.level)
                    MosaicMode.BLUR -> getBlurShader(action.level)
                }
                canvas.drawPath(drawPolylinePath(action.points), drawPaint)
                drawPaint.shader = null
            }

            is Action.Arrow -> {
                drawArrow(canvas, action.start, action.end, action.strokeWidthBmp, action.color)
            }

            is Action.Shape -> {
                drawPaint.reset()
                drawPaint.isAntiAlias = true
                drawPaint.strokeCap = Paint.Cap.ROUND
                drawPaint.strokeJoin = Paint.Join.ROUND
                drawPaint.strokeWidth = action.strokeWidthBmp
                drawPaint.color = action.color

                val rect = RectF(
                    min(action.start.x, action.end.x),
                    min(action.start.y, action.end.y),
                    max(action.start.x, action.end.x),
                    max(action.start.y, action.end.y)
                )
                when (action.shapeMode) {
                    ShapeMode.RECT_OUTLINE -> {
                        drawPaint.style = Paint.Style.STROKE
                        canvas.drawRect(rect, drawPaint)
                    }
                    ShapeMode.RECT_FILL -> {
                        drawPaint.style = Paint.Style.FILL
                        canvas.drawRect(rect, drawPaint)
                    }
                    ShapeMode.OVAL -> {
                        drawPaint.style = Paint.Style.STROKE
                        canvas.drawOval(rect, drawPaint)
                    }
                }
            }

            is Action.TextLabel -> {
                drawPaint.reset()
                drawPaint.isAntiAlias = true
                drawPaint.color = action.color
                drawPaint.textSize = action.textSizeBmp
                drawPaint.typeface = Typeface.DEFAULT_BOLD
                drawPaint.style = Paint.Style.FILL

                if (action.hasBackground) {
                    val textW = drawPaint.measureText(action.text)
                    val fm = drawPaint.fontMetrics
                    val padX = action.textSizeBmp * 0.35f
                    val padY = action.textSizeBmp * 0.22f
                    val bgRect = RectF(
                        action.position.x - padX,
                        action.position.y + fm.ascent - padY,
                        action.position.x + textW + padX,
                        action.position.y + fm.descent + padY
                    )
                    canvas.drawRoundRect(bgRect, action.textSizeBmp * 0.25f, action.textSizeBmp * 0.25f, textBgPaint)
                } else {
                    textOutlinePaint.textSize = action.textSizeBmp
                    textOutlinePaint.strokeWidth = max(2f, action.textSizeBmp * 0.10f)
                    textOutlinePaint.color = if (isLightColor(action.color)) Color.argb(200, 15, 23, 42) else Color.argb(200, 255, 255, 255)
                    canvas.drawText(action.text, action.position.x, action.position.y, textOutlinePaint)
                }
                canvas.drawText(action.text, action.position.x, action.position.y, drawPaint)
            }

            is Action.NumberBadge -> {
                val r = action.radiusBmp
                drawPaint.reset()
                drawPaint.isAntiAlias = true
                drawPaint.style = Paint.Style.FILL
                drawPaint.color = action.color
                canvas.drawCircle(action.center.x, action.center.y, r, drawPaint)

                badgeStrokePaint.strokeWidth = max(2f, r * 0.13f)
                badgeStrokePaint.color = if (isLightColor(action.color)) Color.parseColor("#334155") else Color.WHITE
                canvas.drawCircle(action.center.x, action.center.y, r, badgeStrokePaint)

                drawPaint.color = if (isLightColor(action.color)) Color.parseColor("#0F172A") else Color.WHITE
                drawPaint.textAlign = Paint.Align.CENTER
                drawPaint.typeface = Typeface.DEFAULT_BOLD
                val numStr = action.number.toString()
                drawPaint.textSize = if (numStr.length >= 2) r * 1.05f else r * 1.25f
                val fm = drawPaint.fontMetrics
                val baseline = action.center.y - (fm.ascent + fm.descent) / 2f
                canvas.drawText(numStr, action.center.x, baseline, drawPaint)
            }
        }
    }

    private fun isLightColor(color: Int): Boolean {
        val luminance = (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) / 255.0
        return luminance > 0.72
    }

    private fun drawArrow(canvas: Canvas, start: PointF, end: PointF, strokeWidth: Float, color: Int) {
        drawPaint.reset()
        drawPaint.isAntiAlias = true
        drawPaint.color = color
        drawPaint.strokeWidth = strokeWidth
        drawPaint.style = Paint.Style.STROKE
        drawPaint.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(start.x, start.y, end.x, end.y, drawPaint)

        val angle = atan2((end.y - start.y).toDouble(), (end.x - start.x).toDouble())
        val headLength = max(strokeWidth * 4.2f, 26f)
        val spread = Math.toRadians(28.0)

        val x1 = (end.x - headLength * cos(angle - spread)).toFloat()
        val y1 = (end.y - headLength * sin(angle - spread)).toFloat()
        val x2 = (end.x - headLength * cos(angle + spread)).toFloat()
        val y2 = (end.y - headLength * sin(angle + spread)).toFloat()

        val headPath = Path().apply {
            moveTo(end.x, end.y)
            lineTo(x1, y1)
            lineTo(x2, y2)
            close()
        }
        drawPaint.style = Paint.Style.FILL
        canvas.drawPath(headPath, drawPaint)
    }

    private fun cancelActiveSingleFingerOperation() {
        when (mode) {
            InteractionMode.DRAW -> activeAction = null
            InteractionMode.MOVE_ACTION -> {
                selectedAction?.let {
                    if (moveAccumDx != 0f || moveAccumDy != 0f) {
                        translateAction(it, -moveAccumDx, -moveAccumDy)
                    }
                }
                moveAccumDx = 0f
                moveAccumDy = 0f
            }
            InteractionMode.RESIZE_TEXT -> {
                resizingText?.let {
                    it.textSizeBmp = resizeStartSize
                    it.position.y = resizeStartPosY
                }
                resizingText = null
            }
            else -> Unit
        }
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
        val bmp = baseBitmap ?: return false

        scaleDetector.onTouchEvent(event)
        if (event.pointerCount == 1 && mode != InteractionMode.ZOOM_PAN) {
            outsideDoubleTapDetector.onTouchEvent(event)
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    cancelActiveSingleFingerOperation()
                    mode = InteractionMode.ZOOM_PAN
                    val (mx, my) = pointerMidpoint(event)
                    lastPanFocusX = mx
                    lastPanFocusY = my
                    isPanFocusValid = true
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (mode == InteractionMode.ZOOM_PAN) {
                    isPanFocusValid = false
                }
                return true
            }

            MotionEvent.ACTION_DOWN -> {
                isPanFocusValid = false
                val vx = event.x
                val vy = event.y

                // 1. Text bottom-right resize handle
                if (isToolMovable(currentTool)) {
                    val resizeTarget = hitTestTextResizeHandle(vx, vy)
                    if (resizeTarget != null) {
                        selectedAction = resizeTarget
                        resizingText = resizeTarget
                        val bounds = getTextBoundsBmp(resizeTarget)
                        resizeAnchorX = bounds.left
                        resizeAnchorY = bounds.top
                        resizeStartSize = resizeTarget.textSizeBmp
                        resizeStartPosY = resizeTarget.position.y
                        resizeStartTopOffsetRatio = (resizeTarget.position.y - bounds.top) / resizeStartSize.coerceAtLeast(1f)
                        val pt = viewToBitmapPoint(vx, vy, clampToBitmap = false)
                        resizeStartDist = hypot(
                            (pt.x - resizeAnchorX).toDouble(),
                            (pt.y - resizeAnchorY).toDouble()
                        ).toFloat().coerceAtLeast(12f)
                        mode = InteractionMode.RESIZE_TEXT
                        invalidate()
                        return true
                    }
                }

                // 2. Outside editable image area -> allow double-tap undo
                if (!imageDisplayRect.contains(vx, vy)) {
                    if (selectedAction != null) {
                        selectedAction = null
                        invalidate()
                    }
                    mode = InteractionMode.OUTSIDE
                    return true
                }

                val pt = viewToBitmapPoint(vx, vy, clampToBitmap = true)

                // 3. Hit-test existing movable annotations
                if (isToolMovable(currentTool)) {
                    val hit = hitTestMovableAction(pt)
                    if (hit != null) {
                        selectedAction = hit
                        lastMoveBmp.set(pt.x, pt.y)
                        moveAccumDx = 0f
                        moveAccumDy = 0f
                        mode = InteractionMode.MOVE_ACTION
                        invalidate()
                        return true
                    }
                }

                // 4. Empty area inside editable image
                selectedAction = null
                when (currentTool) {
                    Tool.TEXT -> {
                        mode = InteractionMode.NONE
                        invalidate()
                        onRequestTextInput?.invoke(pt)
                        return true
                    }
                    Tool.NUMBER -> {
                        mode = InteractionMode.NONE
                        addNumberBadge(pt)
                        return true
                    }
                    else -> Unit
                }

                val sw = baseStrokeWidthInBitmap()
                activeAction = when (currentTool) {
                    Tool.PEN -> Action.PenStroke(mutableListOf(pt), currentColor, sw)
                    Tool.ARROW -> Action.Arrow(PointF(pt.x, pt.y), PointF(pt.x, pt.y), currentColor, sw)
                    Tool.SHAPE -> Action.Shape(shapeMode, PointF(pt.x, pt.y), PointF(pt.x, pt.y), currentColor, sw)
                    Tool.MOSAIC -> {
                        val lvl = if (mosaicMode == MosaicMode.PIXEL) mosaicLevel else blurLevel
                        Action.EffectStroke(mosaicMode, mutableListOf(pt), sw, lvl)
                    }
                    Tool.TEXT, Tool.NUMBER -> null
                }
                mode = InteractionMode.DRAW
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (mode == InteractionMode.ZOOM_PAN) {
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

                when (mode) {
                    InteractionMode.RESIZE_TEXT -> {
                        val target = resizingText ?: return true
                        val pt = viewToBitmapPoint(event.x, event.y, clampToBitmap = false)
                        val curDist = hypot(
                            (pt.x - resizeAnchorX).toDouble(),
                            (pt.y - resizeAnchorY).toDouble()
                        ).toFloat().coerceAtLeast(10f)
                        val minSize = max(18f, min(bmp.width, bmp.height) * 0.022f)
                        val maxSize = max(120f, min(bmp.width, bmp.height) * 0.36f)
                        val newSize = (resizeStartSize * (curDist / resizeStartDist)).coerceIn(minSize, maxSize)
                        target.textSizeBmp = newSize
                        target.position.y = resizeAnchorY + newSize * resizeStartTopOffsetRatio
                        invalidate()
                        return true
                    }

                    InteractionMode.MOVE_ACTION -> {
                        val target = selectedAction ?: return true
                        val pt = viewToBitmapPoint(event.x, event.y, clampToBitmap = false)
                        val dx = pt.x - lastMoveBmp.x
                        val dy = pt.y - lastMoveBmp.y
                        if (dx != 0f || dy != 0f) {
                            translateAction(target, dx, dy)
                            moveAccumDx += dx
                            moveAccumDy += dy
                            lastMoveBmp.set(pt.x, pt.y)
                            invalidate()
                        }
                        return true
                    }

                    InteractionMode.DRAW -> {
                        val pt = viewToBitmapPoint(event.x, event.y, clampToBitmap = true)
                        when (val act = activeAction) {
                            is Action.PenStroke -> {
                                act.points.add(pt)
                                invalidate()
                            }
                            is Action.EffectStroke -> {
                                act.points.add(pt)
                                invalidate()
                            }
                            is Action.Arrow -> {
                                act.end = pt
                                invalidate()
                            }
                            is Action.Shape -> {
                                act.end = pt
                                invalidate()
                            }
                            else -> Unit
                        }
                        return true
                    }

                    else -> return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                when (mode) {
                    InteractionMode.DRAW -> {
                        activeAction?.let { act ->
                            actions.add(act)
                            undoStack.add(HistoryOp.Add(act))
                            redoStack.clear()
                            if (isActionMovable(act)) {
                                selectedAction = act
                            }
                            activeAction = null
                            invalidate()
                            onHistoryChanged?.invoke()
                        }
                    }
                    InteractionMode.MOVE_ACTION -> {
                        val target = selectedAction
                        if (target != null && hypot(moveAccumDx.toDouble(), moveAccumDy.toDouble()) > 1.0) {
                            undoStack.add(HistoryOp.Move(target, moveAccumDx, moveAccumDy))
                            redoStack.clear()
                            onHistoryChanged?.invoke()
                        }
                        moveAccumDx = 0f
                        moveAccumDy = 0f
                    }
                    InteractionMode.RESIZE_TEXT -> {
                        val target = resizingText
                        if (target != null && abs(target.textSizeBmp - resizeStartSize) > 0.5f) {
                            undoStack.add(
                                HistoryOp.ResizeText(
                                    label = target,
                                    oldSize = resizeStartSize,
                                    oldPosY = resizeStartPosY,
                                    newSize = target.textSizeBmp,
                                    newPosY = target.position.y
                                )
                            )
                            redoStack.clear()
                            onHistoryChanged?.invoke()
                        }
                        resizingText = null
                    }
                    else -> Unit
                }
                mode = InteractionMode.NONE
                isPanFocusValid = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        releaseEffectBitmaps()
        super.onDetachedFromWindow()
    }

    companion object {
        const val MIN_EFFECT_LEVEL = 1
        const val MAX_EFFECT_LEVEL = 5
        const val DEFAULT_EFFECT_LEVEL = 3
        private const val MIN_ZOOM = 1.0f
        private const val MAX_ZOOM = 5.0f
    }
}
