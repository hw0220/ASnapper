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
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

class AnnotationCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Tool {
        PEN, ARROW, RECT, OVAL, HIGHLIGHTER, MOSAIC, BLUR, TEXT
    }

    sealed class Action {
        data class Stroke(
            val tool: Tool,
            val points: MutableList<PointF>,
            val color: Int,
            val strokeWidthBmp: Float
        ) : Action()

        data class Shape(
            val tool: Tool,
            val start: PointF,
            var end: PointF,
            val color: Int,
            val strokeWidthBmp: Float
        ) : Action()

        data class TextLabel(
            val text: String,
            val position: PointF,
            val color: Int,
            val textSizeBmp: Float
        ) : Action()
    }

    var currentTool: Tool = Tool.PEN
    var currentColor: Int = Color.parseColor("#EF4444")
    var strokeScale: Float = 1.0f // 0.5 .. 2.5

    var onHistoryChanged: (() -> Unit)? = null
    var onRequestTextInput: ((PointF) -> Unit)? = null

    private var baseBitmap: Bitmap? = null
    private var mosaicBitmap: Bitmap? = null
    private var blurBitmap: Bitmap? = null
    private var mosaicShader: BitmapShader? = null
    private var blurShader: BitmapShader? = null

    private val imageDisplayRect = RectF()
    private val bmpToViewMatrix = Matrix()
    private val viewToBmpMatrix = Matrix()

    private val actions = mutableListOf<Action>()
    private val redoStack = mutableListOf<Action>()
    private var activeAction: Action? = null

    private val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val textBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 15, 23, 42)
        style = Paint.Style.FILL
    }

    fun setBitmap(bitmap: Bitmap) {
        baseBitmap = bitmap
        actions.clear()
        redoStack.clear()
        activeAction = null
        prepareEffectBitmaps(bitmap)
        updateTransform()
        invalidate()
        onHistoryChanged?.invoke()
    }

    private fun prepareEffectBitmaps(src: Bitmap) {
        val w = src.width.coerceAtLeast(1)
        val h = src.height.coerceAtLeast(1)

        // Mosaic: downsample aggressively then upscale with nearest-neighbor (filter=false)
        val block = max(12, min(w, h) / 36)
        val mw = (w / block).coerceAtLeast(2)
        val mh = (h / block).coerceAtLeast(2)
        val smallMosaic = Bitmap.createScaledBitmap(src, mw, mh, false)
        val fullMosaic = Bitmap.createScaledBitmap(smallMosaic, w, h, false)
        if (smallMosaic !== fullMosaic) smallMosaic.recycle()
        mosaicBitmap = fullMosaic
        mosaicShader = BitmapShader(fullMosaic, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)

        // Soft Blur: two-pass smooth downsample & bilinear upscale
        val bw = (w / 14).coerceAtLeast(4)
        val bh = (h / 14).coerceAtLeast(4)
        val pass1 = Bitmap.createScaledBitmap(src, bw, bh, true)
        val pass2 = Bitmap.createScaledBitmap(pass1, (bw / 2).coerceAtLeast(3), (bh / 2).coerceAtLeast(3), true)
        val fullBlur = Bitmap.createScaledBitmap(pass2, w, h, true)
        pass1.recycle()
        pass2.recycle()
        blurBitmap = fullBlur
        blurShader = BitmapShader(fullBlur, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    }

    fun addTextAnnotation(text: String, bmpPoint: PointF) {
        val bmp = baseBitmap ?: return
        val baseSize = max(28f, min(bmp.width, bmp.height) * 0.042f) * strokeScale
        actions.add(Action.TextLabel(text, bmpPoint, currentColor, baseSize))
        redoStack.clear()
        invalidate()
        onHistoryChanged?.invoke()
    }

    fun canUndo(): Boolean = actions.isNotEmpty()
    fun canRedo(): Boolean = redoStack.isNotEmpty()

    fun undo() {
        if (actions.isNotEmpty()) {
            redoStack.add(actions.removeAt(actions.lastIndex))
            invalidate()
            onHistoryChanged?.invoke()
        }
    }

    fun redo() {
        if (redoStack.isNotEmpty()) {
            actions.add(redoStack.removeAt(redoStack.lastIndex))
            invalidate()
            onHistoryChanged?.invoke()
        }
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
        updateTransform()
    }

    private fun updateTransform() {
        val bmp = baseBitmap ?: return
        if (width <= 0 || height <= 0) return

        val pad = 16f * resources.displayMetrics.density
        val availW = (width - pad * 2).coerceAtLeast(1f)
        val availH = (height - pad * 2).coerceAtLeast(1f)
        val scale = min(availW / bmp.width, availH / bmp.height)
        val drawW = bmp.width * scale
        val drawH = bmp.height * scale
        val left = (width - drawW) / 2f
        val top = (height - drawH) / 2f

        imageDisplayRect.set(left, top, left + drawW, top + drawH)
        bmpToViewMatrix.reset()
        bmpToViewMatrix.postScale(scale, scale)
        bmpToViewMatrix.postTranslate(left, top)
        bmpToViewMatrix.invert(viewToBmpMatrix)
    }

    private fun viewToBitmapPoint(vx: Float, vy: Float): PointF {
        val pts = floatArrayOf(vx, vy)
        viewToBmpMatrix.mapPoints(pts)
        val bmp = baseBitmap
        return if (bmp != null) {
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
            Tool.HIGHLIGHTER -> unit * 3.4f * strokeScale
            Tool.MOSAIC, Tool.BLUR -> unit * 4.2f * strokeScale
            else -> unit * strokeScale
        }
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
    }

    private fun drawActionOnBitmapCanvas(canvas: Canvas, action: Action) {
        when (action) {
            is Action.Stroke -> {
                if (action.points.isEmpty()) return
                drawPaint.reset()
                drawPaint.isAntiAlias = true
                drawPaint.style = Paint.Style.STROKE
                drawPaint.strokeCap = Paint.Cap.ROUND
                drawPaint.strokeJoin = Paint.Join.ROUND
                drawPaint.strokeWidth = action.strokeWidthBmp

                when (action.tool) {
                    Tool.MOSAIC -> {
                        drawPaint.shader = mosaicShader
                        drawPaint.alpha = 255
                    }
                    Tool.BLUR -> {
                        drawPaint.shader = blurShader
                        drawPaint.alpha = 255
                    }
                    Tool.HIGHLIGHTER -> {
                        drawPaint.shader = null
                        drawPaint.color = action.color
                        drawPaint.alpha = 110
                    }
                    else -> {
                        drawPaint.shader = null
                        drawPaint.color = action.color
                        drawPaint.alpha = 255
                    }
                }

                val path = Path()
                val first = action.points[0]
                path.moveTo(first.x, first.y)
                if (action.points.size == 1) {
                    path.lineTo(first.x + 0.5f, first.y + 0.5f)
                } else {
                    for (i in 1 until action.points.size) {
                        val prev = action.points[i - 1]
                        val curr = action.points[i]
                        val midX = (prev.x + curr.x) / 2f
                        val midY = (prev.y + curr.y) / 2f
                        path.quadTo(prev.x, prev.y, midX, midY)
                    }
                    val last = action.points.last()
                    path.lineTo(last.x, last.y)
                }
                canvas.drawPath(path, drawPaint)
            }

            is Action.Shape -> {
                drawPaint.reset()
                drawPaint.isAntiAlias = true
                drawPaint.style = Paint.Style.STROKE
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
                when (action.tool) {
                    Tool.RECT -> canvas.drawRect(rect, drawPaint)
                    Tool.OVAL -> canvas.drawOval(rect, drawPaint)
                    Tool.ARROW -> drawArrow(canvas, action.start, action.end, action.strokeWidthBmp, action.color)
                    else -> Unit
                }
            }

            is Action.TextLabel -> {
                drawPaint.reset()
                drawPaint.isAntiAlias = true
                drawPaint.color = action.color
                drawPaint.textSize = action.textSizeBmp
                drawPaint.typeface = Typeface.DEFAULT_BOLD
                drawPaint.style = Paint.Style.FILL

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
                canvas.drawText(action.text, action.position.x, action.position.y, drawPaint)
            }
        }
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

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (baseBitmap == null) return false
        val pt = viewToBitmapPoint(event.x, event.y)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (currentTool == Tool.TEXT) {
                    onRequestTextInput?.invoke(pt)
                    return true
                }
                val sw = baseStrokeWidthInBitmap()
                activeAction = when (currentTool) {
                    Tool.PEN, Tool.HIGHLIGHTER, Tool.MOSAIC, Tool.BLUR ->
                        Action.Stroke(currentTool, mutableListOf(pt), currentColor, sw)
                    Tool.ARROW, Tool.RECT, Tool.OVAL ->
                        Action.Shape(currentTool, pt, pt, currentColor, sw)
                    Tool.TEXT -> null
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                when (val act = activeAction) {
                    is Action.Stroke -> {
                        act.points.add(pt)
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

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activeAction?.let {
                    actions.add(it)
                    redoStack.clear()
                    activeAction = null
                    invalidate()
                    onHistoryChanged?.invoke()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
