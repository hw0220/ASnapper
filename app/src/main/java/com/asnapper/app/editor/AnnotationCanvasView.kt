package com.asnapper.app.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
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
 * Interactive annotation canvas supporting:
 *  - ARROW (solid / hollow), SHAPE (rect / oval + shared fill), PEN (normal / 3-opacity highlighter),
 *    TEXT (white outer glyph stroke + bottom-right drag-to-scale), MOSAIC (1-5 level box-drag), NUMBER (auto-increment + reset-to-1)
 *  - 2nd Edit State: tapping an existing movable annotation shows a centered light-blue indicator line
 *    (no dashed boxes), allows dragging, live color/stroke/expansion edits, and trash-can deletion.
 *    Exits only when tapping blank/non-editable space, switching to another tool, or deleting.
 *  - Two-finger pinch-to-zoom (1x..5x) & pan, double-tap outside editable area -> Undo.
 */
class AnnotationCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Tool {
        ARROW, SHAPE, PEN, TEXT, MOSAIC, NUMBER
    }

    enum class ArrowStyle {
        SOLID, HOLLOW
    }

    enum class ShapeKind {
        RECT, OVAL
    }

    enum class PenMode {
        NORMAL, HIGHLIGHTER
    }

    sealed class Action {
        data class PenStroke(
            var penMode: PenMode,
            val points: MutableList<PointF>,
            var color: Int,
            var strokeWidthBmp: Float,
            var strokeLevel: Int,
            var alpha: Int = 255,
            var highlighterAlphaLevel: Int = 2
        ) : Action()

        data class Arrow(
            var style: ArrowStyle,
            val start: PointF,
            var end: PointF,
            var color: Int,
            var strokeWidthBmp: Float,
            var strokeLevel: Int
        ) : Action()

        data class Shape(
            var kind: ShapeKind,
            var filled: Boolean,
            val start: PointF,
            var end: PointF,
            var color: Int,
            var strokeWidthBmp: Float,
            var strokeLevel: Int
        ) : Action()

        data class TextLabel(
            val text: String,
            val position: PointF,
            var color: Int,
            var textSizeBmp: Float,
            var strokeLevel: Int,
            var hasWhiteStroke: Boolean
        ) : Action()

        data class MosaicRect(
            val start: PointF,
            var end: PointF,
            var level: Int
        ) : Action()

        data class NumberBadge(
            val number: Int,
            val center: PointF,
            var color: Int,
            var radiusBmp: Float,
            var strokeLevel: Int
        ) : Action()
    }

    private data class ActionStyleSnapshot(
        val color: Int = 0,
        val sizeBmp: Float = 0f,
        val strokeLevel: Int = DEFAULT_STROKE_LEVEL,
        val arrowStyle: ArrowStyle = ArrowStyle.SOLID,
        val shapeKind: ShapeKind = ShapeKind.RECT,
        val shapeFilled: Boolean = false,
        val penMode: PenMode = PenMode.NORMAL,
        val penAlpha: Int = 255,
        val highlighterAlphaLevel: Int = 2,
        val textWhiteStroke: Boolean = true,
        val mosaicLevel: Int = DEFAULT_MOSAIC_LEVEL
    )

    private sealed class HistoryOp {
        data class Add(
            val action: Action,
            val prevNextNumber: Int,
            val prevResetNumber: Boolean,
            val newNextNumber: Int
        ) : HistoryOp()

        data class Delete(val action: Action, val index: Int) : HistoryOp()
        data class Move(val action: Action, val dx: Float, val dy: Float) : HistoryOp()
        data class Modify(
            val action: Action,
            val before: ActionStyleSnapshot,
            val after: ActionStyleSnapshot
        ) : HistoryOp()

        data class ResizeText(
            val label: Action.TextLabel,
            val oldSize: Float,
            val oldPosY: Float,
            val newSize: Float,
            val newPosY: Float
        ) : HistoryOp()
    }

    private enum class InteractionMode {
        NONE, DRAW, MOVE_ACTION, RESIZE_TEXT, ZOOM_PAN, OUTSIDE, EXIT_SECOND_EDIT
    }

    var currentTool: Tool = Tool.ARROW
    var currentColor: Int = Color.parseColor("#F43F3E")
    var strokeLevel: Int = DEFAULT_STROKE_LEVEL // 1 .. 5
    var arrowStyle: ArrowStyle = ArrowStyle.SOLID
    var shapeKind: ShapeKind = ShapeKind.RECT
    var shapeFilled: Boolean = false
    var penMode: PenMode = PenMode.NORMAL
    var highlighterAlphaLevel: Int = 2 // 1=淡, 2=中, 3=浓
    var textWhiteStrokeEnabled: Boolean = true
    var mosaicLevel: Int = DEFAULT_MOSAIC_LEVEL // 1 .. 5

    /** When enabled, the next placed NumberBadge starts counting from 1 and increments from there. */
    var resetNumberEnabled: Boolean = false
    private var nextNumberValue: Int = 1

    var onHistoryChanged: (() -> Unit)? = null
    var onRequestTextInput: ((PointF) -> Unit)? = null
    var onOutsideDoubleTapUndo: ((Boolean) -> Unit)? = null
    var onCanvasTouchStart: (() -> Unit)? = null
    var onSelectionChanged: ((Action?) -> Unit)? = null
    var onNumberStateChanged: (() -> Unit)? = null
    var onToolStateChanged: (() -> Unit)? = null

    val hasSelectedAction: Boolean
        get() = selectedAction != null

    private var baseBitmap: Bitmap? = null
    private val mosaicBitmaps = mutableMapOf<Int, Bitmap>()
    private val mosaicShaders = mutableMapOf<Int, BitmapShader>()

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
    private var lastCreatedAction: Action? = null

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
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        typeface = Typeface.DEFAULT_BOLD
    }

    private val mosaicPreviewFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 148, 163, 184)
        style = Paint.Style.FILL
    }

    private val mosaicPreviewBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 226, 232, 240)
        style = Paint.Style.STROKE
    }

    private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
    }

    private val imageBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(52, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }

    // Light-blue centerline indicator for 2nd Edit State (replaces dashed bounding box)
    private val editCenterHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(125, 15, 23, 42)
        style = Paint.Style.STROKE
        strokeWidth = 4.0f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val editCenterLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val editCenterDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.FILL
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
        releaseMosaicBitmaps()
        baseBitmap = bitmap
        actions.clear()
        undoStack.clear()
        redoStack.clear()
        activeAction = null
        selectedAction = null
        lastCreatedAction = null
        nextNumberValue = 1
        resetNumberEnabled = false
        userZoom = 1f
        userPanX = 0f
        userPanY = 0f
        getMosaicShader(mosaicLevel)
        updateBaseTransform()
        invalidate()
        onSelectionChanged?.invoke(null)
        onHistoryChanged?.invoke()
    }

    private fun releaseMosaicBitmaps() {
        mosaicBitmaps.values.forEach { if (!it.isRecycled) it.recycle() }
        mosaicBitmaps.clear()
        mosaicShaders.clear()
    }

    private fun getMosaicShader(level: Int): BitmapShader? {
        val clamped = level.coerceIn(MIN_LEVEL, MAX_LEVEL)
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

    fun strokeScaleForLevel(level: Int = strokeLevel): Float = when (level.coerceIn(MIN_LEVEL, MAX_LEVEL)) {
        1 -> 0.55f
        2 -> 0.90f
        3 -> 1.30f
        4 -> 1.80f
        else -> 2.40f
    }

    fun highlighterAlphaForLevel(level: Int = highlighterAlphaLevel): Int = when (level.coerceIn(1, 3)) {
        1 -> 72
        2 -> 120
        else -> 178
    }

    fun clearSelection() {
        if (selectedAction != null) {
            selectedAction = null
            lastCreatedAction = null
            invalidate()
            onSelectionChanged?.invoke(null)
        }
    }

    /** Switches active tool; clears selection and prior last-created target when switching to a different tool. */
    fun selectTool(tool: Tool) {
        if (currentTool != tool) {
            if (selectedAction != null) {
                clearSelection()
            }
            lastCreatedAction = null
            currentTool = tool
        }
    }

    /** Deletes the currently selected annotation (undoable) and exits 2nd Edit State. */
    fun deleteSelectedAction(): Boolean {
        val target = selectedAction ?: return false
        val idx = actions.indexOf(target)
        if (idx < 0) {
            clearSelection()
            return false
        }
        actions.removeAt(idx)
        undoStack.add(HistoryOp.Delete(target, idx))
        redoStack.clear()
        selectedAction = null
        if (lastCreatedAction === target) {
            lastCreatedAction = null
        }
        invalidate()
        onSelectionChanged?.invoke(null)
        onHistoryChanged?.invoke()
        return true
    }

    // ==================== Live 2nd-Edit & Latest-Annotation Mutations (Undoable) ====================

    private fun actionMatchesTool(action: Action, tool: Tool): Boolean = when (action) {
        is Action.Arrow -> tool == Tool.ARROW
        is Action.Shape -> tool == Tool.SHAPE
        is Action.PenStroke -> tool == Tool.PEN
        is Action.TextLabel -> tool == Tool.TEXT
        is Action.MosaicRect -> tool == Tool.MOSAIC
        is Action.NumberBadge -> tool == Tool.NUMBER
    }

    /**
     * Resolves the annotation currently being edited:
     * 1) Explicit 2nd-Edit selection (`selectedAction`), or
     * 2) Most recently created annotation (`lastCreatedAction`) when no new annotation has been started yet
     *    and the user is still on the matching tool.
     */
    private fun activeMutationTarget(): Action? {
        val sel = selectedAction
        if (sel != null && actions.contains(sel)) return sel
        val last = lastCreatedAction
        if (last != null && actions.contains(last) && actionMatchesTool(last, currentTool)) {
            return last
        }
        return null
    }

    private fun captureSnapshot(action: Action): ActionStyleSnapshot = when (action) {
        is Action.PenStroke -> ActionStyleSnapshot(
            color = action.color,
            sizeBmp = action.strokeWidthBmp,
            strokeLevel = action.strokeLevel,
            penMode = action.penMode,
            penAlpha = action.alpha,
            highlighterAlphaLevel = action.highlighterAlphaLevel
        )
        is Action.Arrow -> ActionStyleSnapshot(
            color = action.color,
            sizeBmp = action.strokeWidthBmp,
            strokeLevel = action.strokeLevel,
            arrowStyle = action.style
        )
        is Action.Shape -> ActionStyleSnapshot(
            color = action.color,
            sizeBmp = action.strokeWidthBmp,
            strokeLevel = action.strokeLevel,
            shapeKind = action.kind,
            shapeFilled = action.filled
        )
        is Action.TextLabel -> ActionStyleSnapshot(
            color = action.color,
            sizeBmp = action.textSizeBmp,
            strokeLevel = action.strokeLevel,
            textWhiteStroke = action.hasWhiteStroke
        )
        is Action.NumberBadge -> ActionStyleSnapshot(
            color = action.color,
            sizeBmp = action.radiusBmp,
            strokeLevel = action.strokeLevel
        )
        is Action.MosaicRect -> ActionStyleSnapshot(
            mosaicLevel = action.level
        )
    }

    private fun applySnapshot(action: Action, snap: ActionStyleSnapshot) {
        when (action) {
            is Action.PenStroke -> {
                action.color = snap.color
                action.strokeWidthBmp = snap.sizeBmp
                action.strokeLevel = snap.strokeLevel
                action.penMode = snap.penMode
                action.alpha = snap.penAlpha
                action.highlighterAlphaLevel = snap.highlighterAlphaLevel
            }
            is Action.Arrow -> {
                action.color = snap.color
                action.strokeWidthBmp = snap.sizeBmp
                action.strokeLevel = snap.strokeLevel
                action.style = snap.arrowStyle
            }
            is Action.Shape -> {
                action.color = snap.color
                action.strokeWidthBmp = snap.sizeBmp
                action.strokeLevel = snap.strokeLevel
                action.kind = snap.shapeKind
                action.filled = snap.shapeFilled
            }
            is Action.TextLabel -> {
                action.color = snap.color
                action.textSizeBmp = snap.sizeBmp
                action.strokeLevel = snap.strokeLevel
                action.hasWhiteStroke = snap.textWhiteStroke
            }
            is Action.NumberBadge -> {
                action.color = snap.color
                action.radiusBmp = snap.sizeBmp
                action.strokeLevel = snap.strokeLevel
            }
            is Action.MosaicRect -> {
                action.level = snap.mosaicLevel
            }
        }
    }

    private fun mutateTarget(block: (Action) -> Unit) {
        val target = activeMutationTarget() ?: return
        val before = captureSnapshot(target)
        block(target)
        val after = captureSnapshot(target)
        if (before != after) {
            undoStack.add(HistoryOp.Modify(target, before, after))
            redoStack.clear()
            invalidate()
            onHistoryChanged?.invoke()
        }
    }

    fun applyColor(color: Int) {
        currentColor = color
        mutateTarget { sel ->
            when (sel) {
                is Action.PenStroke -> sel.color = color
                is Action.Arrow -> sel.color = color
                is Action.Shape -> sel.color = color
                is Action.TextLabel -> sel.color = color
                is Action.NumberBadge -> sel.color = color
                is Action.MosaicRect -> Unit
            }
        }
    }

    fun applyStrokeLevel(level: Int) {
        val clamped = level.coerceIn(MIN_LEVEL, MAX_LEVEL)
        strokeLevel = clamped
        val bmp = baseBitmap ?: return
        val scale = strokeScaleForLevel(clamped)
        val unit = max(6f, min(bmp.width, bmp.height) * 0.009f)
        mutateTarget { sel ->
            when (sel) {
                is Action.PenStroke -> {
                    sel.strokeLevel = clamped
                    sel.strokeWidthBmp = if (sel.penMode == PenMode.HIGHLIGHTER) {
                        unit * 3.0f * scale
                    } else {
                        unit * scale
                    }
                }
                is Action.Arrow -> {
                    sel.strokeLevel = clamped
                    sel.strokeWidthBmp = unit * scale
                }
                is Action.Shape -> {
                    sel.strokeLevel = clamped
                    sel.strokeWidthBmp = unit * scale
                }
                is Action.TextLabel -> {
                    sel.strokeLevel = clamped
                    sel.textSizeBmp = max(28f, min(bmp.width, bmp.height) * 0.042f) * scale
                }
                is Action.NumberBadge -> {
                    sel.strokeLevel = clamped
                    sel.radiusBmp = max(20f, min(bmp.width, bmp.height) * 0.028f) * scale
                }
                is Action.MosaicRect -> Unit
            }
        }
    }

    fun applyArrowStyle(style: ArrowStyle) {
        arrowStyle = style
        mutateTarget { sel ->
            if (sel is Action.Arrow) sel.style = style
        }
    }

    fun applyShapeKind(kind: ShapeKind) {
        shapeKind = kind
        mutateTarget { sel ->
            if (sel is Action.Shape) sel.kind = kind
        }
    }

    fun applyShapeFilled(filled: Boolean) {
        shapeFilled = filled
        mutateTarget { sel ->
            if (sel is Action.Shape) sel.filled = filled
        }
    }

    fun applyPenMode(mode: PenMode) {
        penMode = mode
        val bmp = baseBitmap
        val unit = if (bmp != null) max(6f, min(bmp.width, bmp.height) * 0.009f) else 10f
        mutateTarget { sel ->
            if (sel is Action.PenStroke) {
                sel.penMode = mode
                if (mode == PenMode.HIGHLIGHTER) {
                    sel.highlighterAlphaLevel = highlighterAlphaLevel
                    sel.alpha = highlighterAlphaForLevel(highlighterAlphaLevel)
                } else {
                    sel.alpha = 255
                }
                val scale = strokeScaleForLevel(sel.strokeLevel)
                sel.strokeWidthBmp = if (mode == PenMode.HIGHLIGHTER) {
                    unit * 3.0f * scale
                } else {
                    unit * scale
                }
            }
        }
    }

    fun applyHighlighterAlphaLevel(level: Int) {
        val clamped = level.coerceIn(1, 3)
        penMode = PenMode.HIGHLIGHTER
        highlighterAlphaLevel = clamped
        val bmp = baseBitmap
        val unit = if (bmp != null) max(6f, min(bmp.width, bmp.height) * 0.009f) else 10f
        mutateTarget { sel ->
            if (sel is Action.PenStroke) {
                sel.penMode = PenMode.HIGHLIGHTER
                sel.highlighterAlphaLevel = clamped
                sel.alpha = highlighterAlphaForLevel(clamped)
                sel.strokeWidthBmp = unit * 3.0f * strokeScaleForLevel(sel.strokeLevel)
            }
        }
    }

    fun applyTextWhiteStroke(enabled: Boolean) {
        textWhiteStrokeEnabled = enabled
        mutateTarget { sel ->
            if (sel is Action.TextLabel) sel.hasWhiteStroke = enabled
        }
    }

    fun applyMosaicLevel(level: Int) {
        val clamped = level.coerceIn(MIN_LEVEL, MAX_LEVEL)
        mosaicLevel = clamped
        mutateTarget { sel ->
            if (sel is Action.MosaicRect) sel.level = clamped
        }
    }

    private fun syncToolStateFromSelected(action: Action) {
        when (action) {
            is Action.Arrow -> {
                currentTool = Tool.ARROW
                currentColor = action.color
                strokeLevel = action.strokeLevel
                arrowStyle = action.style
            }
            is Action.Shape -> {
                currentTool = Tool.SHAPE
                currentColor = action.color
                strokeLevel = action.strokeLevel
                shapeKind = action.kind
                shapeFilled = action.filled
            }
            is Action.PenStroke -> {
                currentTool = Tool.PEN
                penMode = action.penMode
                if (action.penMode == PenMode.HIGHLIGHTER) {
                    highlighterAlphaLevel = action.highlighterAlphaLevel
                }
                currentColor = action.color
                strokeLevel = action.strokeLevel
            }
            is Action.TextLabel -> {
                currentTool = Tool.TEXT
                currentColor = action.color
                strokeLevel = action.strokeLevel
                textWhiteStrokeEnabled = action.hasWhiteStroke
            }
            is Action.NumberBadge -> {
                currentTool = Tool.NUMBER
                currentColor = action.color
                strokeLevel = action.strokeLevel
            }
            is Action.MosaicRect -> {
                currentTool = Tool.MOSAIC
                mosaicLevel = action.level
            }
        }
    }

    fun addTextAnnotation(text: String, bmpPoint: PointF) {
        val bmp = baseBitmap ?: return
        val baseSize = max(28f, min(bmp.width, bmp.height) * 0.042f) * strokeScaleForLevel()
        val label = Action.TextLabel(
            text = text,
            position = PointF(bmpPoint.x, bmpPoint.y),
            color = currentColor,
            textSizeBmp = baseSize,
            strokeLevel = strokeLevel,
            hasWhiteStroke = textWhiteStrokeEnabled
        )
        actions.add(label)
        lastCreatedAction = label
        undoStack.add(HistoryOp.Add(label, nextNumberValue, resetNumberEnabled, nextNumberValue))
        redoStack.clear()
        invalidate()
        onHistoryChanged?.invoke()
    }

    private fun addNumberBadge(bmpPoint: PointF) {
        val bmp = baseBitmap ?: return
        val radius = max(20f, min(bmp.width, bmp.height) * 0.028f) * strokeScaleForLevel()
        val prevNext = nextNumberValue
        val prevReset = resetNumberEnabled
        val assigned = if (resetNumberEnabled) 1 else nextNumberValue
        nextNumberValue = assigned + 1
        resetNumberEnabled = false

        val badge = Action.NumberBadge(
            number = assigned,
            center = PointF(bmpPoint.x, bmpPoint.y),
            color = currentColor,
            radiusBmp = radius,
            strokeLevel = strokeLevel
        )
        actions.add(badge)
        lastCreatedAction = badge
        undoStack.add(HistoryOp.Add(badge, prevNext, prevReset, nextNumberValue))
        redoStack.clear()
        invalidate()
        onNumberStateChanged?.invoke()
        onHistoryChanged?.invoke()
    }

    fun canUndo(): Boolean = undoStack.isNotEmpty()
    fun canRedo(): Boolean = redoStack.isNotEmpty()

    fun undo(): Boolean {
        if (undoStack.isEmpty()) return false
        val op = undoStack.removeAt(undoStack.lastIndex)
        var selectionCleared = false
        var toolStateSynced = false
        when (op) {
            is HistoryOp.Add -> {
                actions.remove(op.action)
                if (selectedAction === op.action) {
                    selectedAction = null
                    selectionCleared = true
                }
                if (lastCreatedAction === op.action) {
                    lastCreatedAction = null
                }
                nextNumberValue = op.prevNextNumber
                resetNumberEnabled = op.prevResetNumber
                onNumberStateChanged?.invoke()
            }
            is HistoryOp.Delete -> {
                val insertAt = op.index.coerceIn(0, actions.size)
                actions.add(insertAt, op.action)
            }
            is HistoryOp.Move -> {
                translateAction(op.action, -op.dx, -op.dy)
            }
            is HistoryOp.Modify -> {
                applySnapshot(op.action, op.before)
                if (selectedAction === op.action) {
                    syncToolStateFromSelected(op.action)
                    onSelectionChanged?.invoke(op.action)
                } else if (lastCreatedAction === op.action) {
                    syncToolStateFromSelected(op.action)
                    toolStateSynced = true
                }
            }
            is HistoryOp.ResizeText -> {
                op.label.textSizeBmp = op.oldSize
                op.label.position.y = op.oldPosY
            }
        }
        redoStack.add(op)
        invalidate()
        if (selectionCleared) onSelectionChanged?.invoke(null)
        if (toolStateSynced) onToolStateChanged?.invoke()
        onHistoryChanged?.invoke()
        return true
    }

    fun redo(): Boolean {
        if (redoStack.isEmpty()) return false
        val op = redoStack.removeAt(redoStack.lastIndex)
        var selectionCleared = false
        var toolStateSynced = false
        when (op) {
            is HistoryOp.Add -> {
                actions.add(op.action)
                if (actionMatchesTool(op.action, currentTool)) {
                    lastCreatedAction = op.action
                }
                nextNumberValue = op.newNextNumber
                if (op.action is Action.NumberBadge) {
                    resetNumberEnabled = false
                }
                onNumberStateChanged?.invoke()
            }
            is HistoryOp.Delete -> {
                actions.remove(op.action)
                if (selectedAction === op.action) {
                    selectedAction = null
                    selectionCleared = true
                }
                if (lastCreatedAction === op.action) {
                    lastCreatedAction = null
                }
            }
            is HistoryOp.Move -> {
                translateAction(op.action, op.dx, op.dy)
            }
            is HistoryOp.Modify -> {
                applySnapshot(op.action, op.after)
                if (selectedAction === op.action) {
                    syncToolStateFromSelected(op.action)
                    onSelectionChanged?.invoke(op.action)
                } else if (lastCreatedAction === op.action) {
                    syncToolStateFromSelected(op.action)
                    toolStateSynced = true
                }
            }
            is HistoryOp.ResizeText -> {
                op.label.textSizeBmp = op.newSize
                op.label.position.y = op.newPosY
            }
        }
        undoStack.add(op)
        invalidate()
        if (selectionCleared) onSelectionChanged?.invoke(null)
        if (toolStateSynced) onToolStateChanged?.invoke()
        onHistoryChanged?.invoke()
        return true
    }

    fun renderFinalBitmap(): Bitmap? {
        val src = baseBitmap ?: return null
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        actions.forEach { drawActionOnBitmapCanvas(canvas, it, isActivePreview = false) }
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
        val scale = strokeScaleForLevel()
        return if (currentTool == Tool.PEN && penMode == PenMode.HIGHLIGHTER) {
            unit * 3.0f * scale
        } else {
            unit * scale
        }
    }

    private fun isCurrentToolMovable(): Boolean {
        if (currentTool == Tool.MOSAIC) return false
        if (currentTool == Tool.PEN && penMode == PenMode.HIGHLIGHTER) return false
        return true
    }

    private fun isActionMovable(action: Action): Boolean = when (action) {
        is Action.MosaicRect -> false
        is Action.PenStroke -> action.penMode == PenMode.NORMAL
        else -> true
    }

    private fun translateAction(action: Action, dx: Float, dy: Float) {
        when (action) {
            is Action.PenStroke -> {
                for (p in action.points) {
                    p.x += dx
                    p.y += dy
                }
            }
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
            is Action.MosaicRect -> Unit
        }
    }

    private fun getTextBoundsBmp(label: Action.TextLabel): RectF {
        drawPaint.reset()
        drawPaint.isAntiAlias = true
        drawPaint.textSize = label.textSizeBmp
        drawPaint.typeface = Typeface.DEFAULT_BOLD
        val textW = drawPaint.measureText(label.text)
        val fm = drawPaint.fontMetrics
        val padX = label.textSizeBmp * 0.24f
        val padY = label.textSizeBmp * 0.16f
        return RectF(
            label.position.x - padX,
            label.position.y + fm.ascent - padY,
            label.position.x + textW + padX,
            label.position.y + fm.descent + padY
        )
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
                val tol = max(hitSlopBmp, action.strokeWidthBmp * 1.1f)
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
                when (action.kind) {
                    ShapeKind.RECT -> {
                        val outer = RectF(rect).apply { inset(-tol, -tol) }
                        if (!outer.contains(pt.x, pt.y)) return false
                        if (action.filled || isSelected) return true
                        val inner = RectF(rect).apply { inset(tol, tol) }
                        if (inner.width() <= 0f || inner.height() <= 0f) return true
                        !inner.contains(pt.x, pt.y)
                    }
                    ShapeKind.OVAL -> {
                        val rx = (rect.width() / 2f).coerceAtLeast(1f)
                        val ry = (rect.height() / 2f).coerceAtLeast(1f)
                        val cx = rect.centerX()
                        val cy = rect.centerY()
                        val nx = (pt.x - cx) / (rx + tol)
                        val ny = (pt.y - cy) / (ry + tol)
                        if (nx * nx + ny * ny > 1f) return false
                        if (action.filled || isSelected) return true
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
                if (action.penMode != PenMode.NORMAL || action.points.isEmpty()) return false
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
            is Action.MosaicRect -> false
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
            drawActionOnBitmapCanvas(canvas, action, isActivePreview = false)
        }
        activeAction?.let { drawActionOnBitmapCanvas(canvas, it, isActivePreview = true) }
        canvas.restore()

        canvas.drawRect(imageDisplayRect, imageBorderPaint)

        // 2nd Edit State visual: light-blue centerline inside the selected annotation (NO dashed box)
        val sel = selectedAction
        if (sel != null && actions.contains(sel)) {
            drawSecondEditCenterLine(canvas, sel)
        }

        // Bottom-right resize handle for text annotations (no dashed box)
        val viewRect = RectF()
        for (action in actions) {
            if (action is Action.TextLabel) {
                val bmpRect = getTextBoundsBmp(action)
                bmpToViewMatrix.mapRect(viewRect, bmpRect)
                drawTextResizeHandle(canvas, viewRect.right, viewRect.bottom, action === selectedAction)
            }
        }
    }

    /**
     * Draws a crisp light-blue centerline along the geometric center of the selected annotation
     * to indicate active 2nd Edit State (move / recolor / resize / change style / delete).
     */
    private fun drawSecondEditCenterLine(canvas: Canvas, action: Action) {
        when (action) {
            is Action.PenStroke -> {
                if (action.points.isEmpty()) return
                val viewPath = Path()
                val bmpPath = drawPolylinePath(action.points)
                bmpPath.transform(bmpToViewMatrix, viewPath)
                canvas.drawPath(viewPath, editCenterHaloPaint)
                canvas.drawPath(viewPath, editCenterLinePaint)
            }

            is Action.Arrow -> {
                val pts = floatArrayOf(action.start.x, action.start.y, action.end.x, action.end.y)
                bmpToViewMatrix.mapPoints(pts)
                canvas.drawLine(pts[0], pts[1], pts[2], pts[3], editCenterHaloPaint)
                canvas.drawLine(pts[0], pts[1], pts[2], pts[3], editCenterLinePaint)
                val dotR = 3.5f * density
                canvas.drawCircle(pts[0], pts[1], dotR, editCenterDotPaint)
                canvas.drawCircle(pts[2], pts[3], dotR, editCenterDotPaint)
            }

            is Action.Shape -> {
                val bmpRect = RectF(
                    min(action.start.x, action.end.x),
                    min(action.start.y, action.end.y),
                    max(action.start.x, action.end.x),
                    max(action.start.y, action.end.y)
                )
                val viewRect = RectF()
                bmpToViewMatrix.mapRect(viewRect, bmpRect)
                if (action.filled) {
                    val insetX = min(viewRect.width() * 0.18f, 16f * density)
                    val cy = viewRect.centerY()
                    val x1 = (viewRect.left + insetX).coerceAtMost(viewRect.centerX())
                    val x2 = (viewRect.right - insetX).coerceAtLeast(viewRect.centerX())
                    canvas.drawLine(x1, cy, x2, cy, editCenterHaloPaint)
                    canvas.drawLine(x1, cy, x2, cy, editCenterLinePaint)
                    canvas.drawCircle(viewRect.centerX(), cy, 3.5f * density, editCenterDotPaint)
                } else {
                    when (action.kind) {
                        ShapeKind.RECT -> {
                            canvas.drawRect(viewRect, editCenterHaloPaint)
                            canvas.drawRect(viewRect, editCenterLinePaint)
                        }
                        ShapeKind.OVAL -> {
                            canvas.drawOval(viewRect, editCenterHaloPaint)
                            canvas.drawOval(viewRect, editCenterLinePaint)
                        }
                    }
                }
            }

            is Action.TextLabel -> {
                val bmpRect = getTextBoundsBmp(action)
                val viewRect = RectF()
                bmpToViewMatrix.mapRect(viewRect, bmpRect)
                val cy = viewRect.centerY()
                canvas.drawLine(viewRect.left, cy, viewRect.right, cy, editCenterHaloPaint)
                canvas.drawLine(viewRect.left, cy, viewRect.right, cy, editCenterLinePaint)
            }

            is Action.NumberBadge -> {
                val pt = floatArrayOf(action.center.x, action.center.y)
                bmpToViewMatrix.mapPoints(pt)
                val viewR = action.radiusBmp * (baseScale * userZoom)
                val ringR = (viewR * 0.78f).coerceAtLeast(4f * density)
                canvas.drawCircle(pt[0], pt[1], ringR, editCenterHaloPaint)
                canvas.drawCircle(pt[0], pt[1], ringR, editCenterLinePaint)
            }

            is Action.MosaicRect -> Unit
        }
    }

    private fun drawTextResizeHandle(canvas: Canvas, cx: Float, cy: Float, highlighted: Boolean) {
        val r = 11f * density
        textHandleBgPaint.color = if (highlighted) Color.parseColor("#38BDF8") else Color.parseColor("#475569")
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

    private fun drawActionOnBitmapCanvas(canvas: Canvas, action: Action, isActivePreview: Boolean) {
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
                drawPaint.alpha = action.alpha
                canvas.drawPath(drawPolylinePath(action.points), drawPaint)
            }

            is Action.Arrow -> {
                drawArrow(canvas, action.style, action.start, action.end, action.strokeWidthBmp, action.color)
            }

            is Action.Shape -> {
                drawPaint.reset()
                drawPaint.isAntiAlias = true
                drawPaint.strokeCap = Paint.Cap.ROUND
                drawPaint.strokeJoin = Paint.Join.ROUND
                drawPaint.strokeWidth = action.strokeWidthBmp
                drawPaint.color = action.color
                drawPaint.style = if (action.filled) Paint.Style.FILL else Paint.Style.STROKE

                val rect = RectF(
                    min(action.start.x, action.end.x),
                    min(action.start.y, action.end.y),
                    max(action.start.x, action.end.x),
                    max(action.start.y, action.end.y)
                )
                when (action.kind) {
                    ShapeKind.RECT -> canvas.drawRect(rect, drawPaint)
                    ShapeKind.OVAL -> canvas.drawOval(rect, drawPaint)
                }
            }

            is Action.TextLabel -> {
                drawPaint.reset()
                drawPaint.isAntiAlias = true
                drawPaint.color = action.color
                drawPaint.textSize = action.textSizeBmp
                drawPaint.typeface = Typeface.DEFAULT_BOLD
                drawPaint.style = Paint.Style.FILL

                if (action.hasWhiteStroke) {
                    textOutlinePaint.textSize = action.textSizeBmp
                    textOutlinePaint.strokeWidth = max(4f, action.textSizeBmp * 0.16f)
                    textOutlinePaint.color = Color.WHITE
                    canvas.drawText(action.text, action.position.x, action.position.y, textOutlinePaint)
                }
                canvas.drawText(action.text, action.position.x, action.position.y, drawPaint)
            }

            is Action.MosaicRect -> {
                val rect = RectF(
                    min(action.start.x, action.end.x),
                    min(action.start.y, action.end.y),
                    max(action.start.x, action.end.x),
                    max(action.start.y, action.end.y)
                )
                if (rect.width() <= 1f || rect.height() <= 1f) return
                if (isActivePreview) {
                    val totalScale = (baseScale * userZoom).coerceAtLeast(0.05f)
                    mosaicPreviewBorderPaint.strokeWidth = (1.5f * density) / totalScale
                    canvas.drawRect(rect, mosaicPreviewFillPaint)
                    canvas.drawRect(rect, mosaicPreviewBorderPaint)
                } else {
                    drawPaint.reset()
                    drawPaint.isAntiAlias = false
                    drawPaint.style = Paint.Style.FILL
                    drawPaint.shader = getMosaicShader(action.level)
                    canvas.drawRect(rect, drawPaint)
                    drawPaint.shader = null
                }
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

    private fun drawArrow(
        canvas: Canvas,
        style: ArrowStyle,
        start: PointF,
        end: PointF,
        strokeWidth: Float,
        color: Int
    ) {
        val dx = end.x - start.x
        val dy = end.y - start.y
        val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (len < 4f) return

        val ux = dx / len
        val uy = dy / len
        val px = -uy
        val py = ux

        val headLen = min(len * 0.58f, max(strokeWidth * 4.2f, 28f))
        val headHalfW = headLen * 0.52f
        val neckHalfW = max(strokeWidth * 0.62f, headHalfW * 0.34f)
        val tailHalfW = max(strokeWidth * 0.22f, 1.5f)

        val neckX = end.x - ux * (headLen * 0.78f)
        val neckY = end.y - uy * (headLen * 0.78f)
        val barbBaseX = end.x - ux * headLen
        val barbBaseY = end.y - uy * headLen

        val arrowPath = Path().apply {
            moveTo(start.x + px * tailHalfW, start.y + py * tailHalfW)
            lineTo(neckX + px * neckHalfW, neckY + py * neckHalfW)
            lineTo(barbBaseX + px * headHalfW, barbBaseY + py * headHalfW)
            lineTo(end.x, end.y)
            lineTo(barbBaseX - px * headHalfW, barbBaseY - py * headHalfW)
            lineTo(neckX - px * neckHalfW, neckY - py * neckHalfW)
            lineTo(start.x - px * tailHalfW, start.y - py * tailHalfW)
            close()
        }

        drawPaint.reset()
        drawPaint.isAntiAlias = true
        drawPaint.color = color
        drawPaint.strokeJoin = Paint.Join.ROUND
        drawPaint.strokeCap = Paint.Cap.ROUND

        if (style == ArrowStyle.SOLID) {
            drawPaint.style = Paint.Style.FILL
            canvas.drawPath(arrowPath, drawPaint)
        } else {
            drawPaint.style = Paint.Style.STROKE
            drawPaint.strokeWidth = max(2.5f, strokeWidth * 0.42f)
            canvas.drawPath(arrowPath, drawPaint)
        }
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
                onCanvasTouchStart?.invoke()
                isPanFocusValid = false
                val vx = event.x
                val vy = event.y

                // 1. Text bottom-right resize handle
                if (isCurrentToolMovable() || selectedAction is Action.TextLabel) {
                    val resizeTarget = hitTestTextResizeHandle(vx, vy)
                    if (resizeTarget != null) {
                        val changed = selectedAction !== resizeTarget
                        selectedAction = resizeTarget
                        syncToolStateFromSelected(resizeTarget)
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
                        if (changed) onSelectionChanged?.invoke(resizeTarget)
                        return true
                    }
                }

                // 2. Outside editable image area -> exits 2nd Edit State cleanly; double-tap triggers undo
                if (!imageDisplayRect.contains(vx, vy)) {
                    clearSelection()
                    mode = InteractionMode.OUTSIDE
                    return true
                }

                val pt = viewToBitmapPoint(vx, vy, clampToBitmap = true)

                // 3. Hit-test existing movable annotations -> enter / stay in 2nd Edit State
                if (isCurrentToolMovable() || selectedAction != null) {
                    val hit = hitTestMovableAction(pt)
                    if (hit != null) {
                        val changed = selectedAction !== hit
                        selectedAction = hit
                        syncToolStateFromSelected(hit)
                        lastMoveBmp.set(pt.x, pt.y)
                        moveAccumDx = 0f
                        moveAccumDy = 0f
                        mode = InteractionMode.MOVE_ACTION
                        invalidate()
                        if (changed) onSelectionChanged?.invoke(hit)
                        return true
                    }
                }

                // 4. Blank space inside editable area while in 2nd Edit State -> exit 2nd Edit State & return without drawing
                if (selectedAction != null) {
                    clearSelection()
                    mode = InteractionMode.EXIT_SECOND_EDIT
                    return true
                }

                // 5. Normal drawing / placing mode
                when (currentTool) {
                    Tool.TEXT -> {
                        mode = InteractionMode.NONE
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
                    Tool.ARROW -> Action.Arrow(arrowStyle, PointF(pt.x, pt.y), PointF(pt.x, pt.y), currentColor, sw, strokeLevel)
                    Tool.SHAPE -> Action.Shape(shapeKind, shapeFilled, PointF(pt.x, pt.y), PointF(pt.x, pt.y), currentColor, sw, strokeLevel)
                    Tool.PEN -> {
                        val alpha = if (penMode == PenMode.HIGHLIGHTER) highlighterAlphaForLevel() else 255
                        Action.PenStroke(penMode, mutableListOf(pt), currentColor, sw, strokeLevel, alpha, highlighterAlphaLevel)
                    }
                    Tool.MOSAIC -> Action.MosaicRect(PointF(pt.x, pt.y), PointF(pt.x, pt.y), mosaicLevel)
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
                            is Action.Arrow -> {
                                act.end = pt
                                invalidate()
                            }
                            is Action.Shape -> {
                                act.end = pt
                                invalidate()
                            }
                            is Action.MosaicRect -> {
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
                            val shouldCommit = when (act) {
                                is Action.MosaicRect -> abs(act.end.x - act.start.x) > 4f && abs(act.end.y - act.start.y) > 4f
                                is Action.Arrow -> hypot((act.end.x - act.start.x).toDouble(), (act.end.y - act.start.y).toDouble()) > 6.0
                                is Action.Shape -> abs(act.end.x - act.start.x) > 4f || abs(act.end.y - act.start.y) > 4f
                                else -> true
                            }
                            if (shouldCommit) {
                                actions.add(act)
                                lastCreatedAction = act
                                undoStack.add(HistoryOp.Add(act, nextNumberValue, resetNumberEnabled, nextNumberValue))
                                redoStack.clear()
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
        releaseMosaicBitmaps()
        super.onDetachedFromWindow()
    }

    companion object {
        const val MIN_LEVEL = 1
        const val MAX_LEVEL = 5
        const val DEFAULT_STROKE_LEVEL = 2
        const val DEFAULT_MOSAIC_LEVEL = 3
        private const val MIN_ZOOM = 1.0f
        private const val MAX_ZOOM = 5.0f
    }
}
