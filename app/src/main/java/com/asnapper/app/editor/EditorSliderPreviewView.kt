package com.asnapper.app.editor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * Centered live preview overlay shown in the middle of the editable canvas
 * while adjusting stroke thickness, mosaic level, or blur level.
 * Fades out smoothly over 100ms when the user releases the SeekBar.
 */
class EditorSliderPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class PreviewMode {
        STROKE, RECT_STROKE, RECT_FILL, TEXT_SIZE, MOSAIC_LEVEL, BLUR_LEVEL
    }

    private val density = resources.displayMetrics.density

    private var mode: PreviewMode = PreviewMode.STROKE
    private var previewColor: Int = Color.parseColor("#EF4444")
    private var diameterPx: Float = 16f * density
    private var strokeScale: Float = 1.0f
    private var effectLevel: Int = 3
    private var isHighlighter: Boolean = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 15, 23, 42)
        style = Paint.Style.FILL
    }
    private val bgBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(75, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private val shapePaint = Paint(Paint.ANTI_ALIAS_FLAG)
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
        color: Int,
        diameterViewPx: Float,
        scale: Float,
        rectFilled: Boolean
    ) {
        this.previewColor = color
        this.diameterPx = diameterViewPx.coerceIn(4f * density, 68f * density)
        this.strokeScale = scale
        this.isHighlighter = (tool == AnnotationCanvasView.Tool.HIGHLIGHTER)
        this.mode = when {
            tool == AnnotationCanvasView.Tool.TEXT -> PreviewMode.TEXT_SIZE
            tool == AnnotationCanvasView.Tool.RECT && rectFilled -> PreviewMode.RECT_FILL
            tool == AnnotationCanvasView.Tool.RECT -> PreviewMode.RECT_STROKE
            else -> PreviewMode.STROKE
        }
        revealImmediately()
    }

    fun showEffectLevelPreview(isMosaic: Boolean, level: Int) {
        this.effectLevel = level.coerceIn(1, 5)
        this.mode = if (isMosaic) PreviewMode.MOSAIC_LEVEL else PreviewMode.BLUR_LEVEL
        revealImmediately()
    }

    private fun revealImmediately() {
        animate().cancel()
        alpha = 1f
        visibility = VISIBLE
        invalidate()
    }

    /** Fades out over exactly 100ms as requested. */
    fun fadeOut() {
        animate().cancel()
        if (visibility != VISIBLE) return
        animate()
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
                val r = (diameterPx / 2f).coerceIn(2f * density, min(w, h) * 0.36f)
                shapePaint.reset()
                shapePaint.isAntiAlias = true
                shapePaint.style = Paint.Style.FILL
                shapePaint.color = previewColor
                shapePaint.alpha = if (isHighlighter) 130 else 255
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

            PreviewMode.TEXT_SIZE -> {
                val textSz = (16f * density * strokeScale).coerceIn(12f * density, 40f * density)
                shapePaint.reset()
                shapePaint.isAntiAlias = true
                shapePaint.color = previewColor
                shapePaint.textSize = textSz
                shapePaint.textAlign = Paint.Align.CENTER
                shapePaint.typeface = Typeface.DEFAULT_BOLD
                val fm = shapePaint.fontMetrics
                val baseline = cy - (fm.ascent + fm.descent) / 2f
                canvas.drawText("Aa", cx, baseline, shapePaint)
            }

            PreviewMode.MOSAIC_LEVEL -> {
                val gridSize = 46f * density
                val left = cx - gridSize / 2f
                val top = cy - gridSize / 2f - 8f * density
                // Coarser mosaic at higher level: 6x6 (Lv1) down to 2x2 (Lv5)
                val cells = (7 - effectLevel).coerceIn(2, 6)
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
                canvas.drawText("马赛克 ${effectLevel} 级", cx, h - 12f * density, labelPaint)
            }

            PreviewMode.BLUR_LEVEL -> {
                val iconCy = cy - 8f * density
                val maxR = 26f * density
                val innerR = max(5f * density, maxR * (0.28f + effectLevel * 0.13f))
                shapePaint.reset()
                shapePaint.isAntiAlias = true
                shapePaint.style = Paint.Style.FILL
                shapePaint.shader = RadialGradient(
                    cx,
                    iconCy,
                    innerR,
                    intArrayOf(
                        Color.argb(235, 96, 165, 250),
                        Color.argb(145, 96, 165, 250),
                        Color.argb(0, 96, 165, 250)
                    ),
                    floatArrayOf(0f, 0.45f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawCircle(cx, iconCy, innerR, shapePaint)
                shapePaint.shader = null
                canvas.drawText("模糊 ${effectLevel} 级", cx, h - 12f * density, labelPaint)
            }
        }
    }

    companion object {
        const val FADE_OUT_DURATION_MS = 100L
    }
}
