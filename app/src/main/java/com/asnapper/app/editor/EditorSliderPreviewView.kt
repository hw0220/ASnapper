package com.asnapper.app.editor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * Centered live preview overlay shown in the middle of the editable canvas
 * while selecting stroke thickness, highlighter opacity, or mosaic intensity.
 * Fades out smoothly over 100ms.
 */
class EditorSliderPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class PreviewMode {
        STROKE, RECT_STROKE, RECT_FILL, OVAL_STROKE, OVAL_FILL, TEXT_SIZE, NUMBER_BADGE, MOSAIC_LEVEL
    }

    private val density = resources.displayMetrics.density

    private var mode: PreviewMode = PreviewMode.STROKE
    private var previewColor: Int = Color.parseColor("#F43F3E")
    private var diameterPx: Float = 16f * density
    private var strokeScale: Float = 1.0f
    private var previewAlpha: Int = 255
    private var textWhiteStroke: Boolean = true
    private var mosaicLevel: Int = 3
    private var nextNumber: Int = 1

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(225, 22, 22, 24)
        style = Paint.Style.FILL
    }
    private val bgBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(75, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private val shapePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val whiteTextOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val contrastRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11.5f * density
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    fun showStrokePreview(
        tool: AnnotationCanvasView.Tool,
        shapeKind: AnnotationCanvasView.ShapeKind,
        shapeFilled: Boolean,
        color: Int,
        diameterViewPx: Float,
        scale: Float,
        alpha: Int = 255,
        textWhiteStroke: Boolean = true,
        nextBadgeNumber: Int = 1
    ) {
        this.previewColor = color
        this.diameterPx = diameterViewPx.coerceIn(4f * density, 64f * density)
        this.strokeScale = scale
        this.previewAlpha = alpha
        this.textWhiteStroke = textWhiteStroke
        this.nextNumber = nextBadgeNumber
        this.mode = when (tool) {
            AnnotationCanvasView.Tool.TEXT -> PreviewMode.TEXT_SIZE
            AnnotationCanvasView.Tool.NUMBER -> PreviewMode.NUMBER_BADGE
            AnnotationCanvasView.Tool.SHAPE -> when {
                shapeKind == AnnotationCanvasView.ShapeKind.RECT && shapeFilled -> PreviewMode.RECT_FILL
                shapeKind == AnnotationCanvasView.ShapeKind.RECT -> PreviewMode.RECT_STROKE
                shapeFilled -> PreviewMode.OVAL_FILL
                else -> PreviewMode.OVAL_STROKE
            }
            else -> PreviewMode.STROKE
        }
        revealImmediately()
    }

    fun showMosaicLevelPreview(level: Int) {
        this.mosaicLevel = level.coerceIn(1, 5)
        this.mode = PreviewMode.MOSAIC_LEVEL
        revealImmediately()
    }

    private fun revealImmediately() {
        animate().cancel()
        alpha = 1f
        visibility = VISIBLE
        invalidate()
    }

    /** Fades out over exactly 100ms after a brief display dwell. */
    fun fadeOutDelayed(delayMs: Long = 380L) {
        animate().cancel()
        if (visibility != VISIBLE) return
        animate()
            .setStartDelay(delayMs)
            .alpha(0f)
            .setDuration(FADE_OUT_DURATION_MS)
            .withEndAction {
                visibility = GONE
                alpha = 1f
            }
            .start()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val pad = 2f * density
        val cardRect = RectF(pad, pad, w - pad, h - pad)
        val corner = 22f * density
        canvas.drawRoundRect(cardRect, corner, corner, bgPaint)
        canvas.drawRoundRect(cardRect, corner, corner, bgBorderPaint)

        val cx = w / 2f
        val cy = h / 2f

        when (mode) {
            PreviewMode.STROKE -> {
                val r = (diameterPx / 2f).coerceIn(2f * density, min(w, h) * 0.34f)
                shapePaint.reset()
                shapePaint.isAntiAlias = true
                shapePaint.style = Paint.Style.FILL
                shapePaint.color = previewColor
                shapePaint.alpha = previewAlpha
                canvas.drawCircle(cx, cy, r, shapePaint)
                canvas.drawCircle(cx, cy, r + 0.8f * density, contrastRingPaint)
            }

            PreviewMode.RECT_STROKE -> {
                val boxHalf = min(w, h) * 0.24f
                val sw = (diameterPx * 0.65f).coerceIn(2f * density, 14f * density)
                shapePaint.reset()
                shapePaint.isAntiAlias = true
                shapePaint.style = Paint.Style.STROKE
                shapePaint.strokeWidth = sw
                shapePaint.color = previewColor
                canvas.drawRect(cx - boxHalf, cy - boxHalf, cx + boxHalf, cy + boxHalf, shapePaint)
            }

            PreviewMode.RECT_FILL -> {
                val boxHalf = (min(w, h) * 0.18f + (strokeScale - 0.5f) * 6f * density)
                    .coerceIn(14f * density, min(w, h) * 0.30f)
                shapePaint.reset()
                shapePaint.isAntiAlias = true
                shapePaint.style = Paint.Style.FILL
                shapePaint.color = previewColor
                canvas.drawRect(cx - boxHalf, cy - boxHalf, cx + boxHalf, cy + boxHalf, shapePaint)
                canvas.drawRect(cx - boxHalf, cy - boxHalf, cx + boxHalf, cy + boxHalf, contrastRingPaint)
            }

            PreviewMode.OVAL_STROKE -> {
                val r = min(w, h) * 0.25f
                val sw = (diameterPx * 0.65f).coerceIn(2f * density, 14f * density)
                shapePaint.reset()
                shapePaint.isAntiAlias = true
                shapePaint.style = Paint.Style.STROKE
                shapePaint.strokeWidth = sw
                shapePaint.color = previewColor
                canvas.drawCircle(cx, cy, r, shapePaint)
            }

            PreviewMode.OVAL_FILL -> {
                val r = (min(w, h) * 0.18f + (strokeScale - 0.5f) * 6f * density)
                    .coerceIn(14f * density, min(w, h) * 0.30f)
                shapePaint.reset()
                shapePaint.isAntiAlias = true
                shapePaint.style = Paint.Style.FILL
                shapePaint.color = previewColor
                canvas.drawCircle(cx, cy, r, shapePaint)
                canvas.drawCircle(cx, cy, r, contrastRingPaint)
            }

            PreviewMode.TEXT_SIZE -> {
                val textSz = (16f * density * strokeScale).coerceIn(12f * density, 38f * density)
                shapePaint.reset()
                shapePaint.isAntiAlias = true
                shapePaint.color = previewColor
                shapePaint.textSize = textSz
                shapePaint.textAlign = Paint.Align.CENTER
                shapePaint.typeface = Typeface.DEFAULT_BOLD
                val fm = shapePaint.fontMetrics
                val baseline = cy - (fm.ascent + fm.descent) / 2f
                if (textWhiteStroke) {
                    whiteTextOutlinePaint.textSize = textSz
                    whiteTextOutlinePaint.strokeWidth = (textSz * 0.16f).coerceAtLeast(2.5f * density)
                    canvas.drawText("Aa", cx, baseline, whiteTextOutlinePaint)
                }
                canvas.drawText("Aa", cx, baseline, shapePaint)
            }

            PreviewMode.NUMBER_BADGE -> {
                val r = (13f * density * strokeScale).coerceIn(10f * density, 28f * density)
                shapePaint.reset()
                shapePaint.isAntiAlias = true
                shapePaint.style = Paint.Style.FILL
                shapePaint.color = previewColor
                canvas.drawCircle(cx, cy, r, shapePaint)
                canvas.drawCircle(cx, cy, r, contrastRingPaint)

                val lum = (0.299 * Color.red(previewColor) + 0.587 * Color.green(previewColor) + 0.114 * Color.blue(previewColor)) / 255.0
                shapePaint.color = if (lum > 0.72) Color.parseColor("#0F172A") else Color.WHITE
                shapePaint.textSize = r * 1.15f
                shapePaint.textAlign = Paint.Align.CENTER
                shapePaint.typeface = Typeface.DEFAULT_BOLD
                val fm = shapePaint.fontMetrics
                val baseline = cy - (fm.ascent + fm.descent) / 2f
                canvas.drawText(nextNumber.toString(), cx, baseline, shapePaint)
            }

            PreviewMode.MOSAIC_LEVEL -> {
                val gridSize = 46f * density
                val left = cx - gridSize / 2f
                val top = cy - gridSize / 2f - 8f * density
                val cells = (7 - mosaicLevel).coerceIn(2, 6)
                val cellSize = gridSize / cells
                shapePaint.reset()
                shapePaint.isAntiAlias = false
                shapePaint.style = Paint.Style.FILL
                for (r in 0 until cells) {
                    for (c in 0 until cells) {
                        val dark = (r + c) % 2 == 0
                        shapePaint.color = if (dark) Color.parseColor("#E2E8F0") else Color.parseColor("#64748B")
                        canvas.drawRect(
                            left + c * cellSize,
                            top + r * cellSize,
                            left + (c + 1) * cellSize,
                            top + (r + 1) * cellSize,
                            shapePaint
                        )
                    }
                }
                canvas.drawRect(left, top, left + gridSize, top + gridSize, contrastRingPaint)
                canvas.drawText("马赛克 ${mosaicLevel} 级", cx, h - 12f * density, labelPaint)
            }
        }
    }

    companion object {
        const val FADE_OUT_DURATION_MS = 100L
    }
}
