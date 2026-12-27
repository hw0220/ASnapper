package com.asnapper.app.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Renders configurable share-only watermarks onto a copy of a bitmap without mutating the source.
 * Supports three density levels:
 *  - [AppPrefs.WATERMARK_SINGLE]: single bottom-right corner watermark
 *  - [AppPrefs.WATERMARK_DIAGONAL]: angled diagonal watermark grid at balanced spacing
 *  - [AppPrefs.WATERMARK_DENSE]: high-density angled full-canvas watermark grid
 */
object WatermarkRenderer {

    fun applyWatermark(source: Bitmap, text: String, level: Int): Bitmap {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) return source

        val out = source.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val w = out.width.toFloat()
        val h = out.height.toFloat()
        val minDim = min(w, h)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            style = Paint.Style.FILL
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
        }

        when (level) {
            AppPrefs.WATERMARK_SINGLE -> {
                val textSize = max(24f, minDim * 0.040f).coerceAtMost(84f)
                textPaint.textSize = textSize
                textPaint.color = Color.argb(175, 255, 255, 255)
                strokePaint.textSize = textSize
                strokePaint.strokeWidth = max(2f, textSize * 0.08f)
                strokePaint.color = Color.argb(135, 15, 23, 42)

                val textW = textPaint.measureText(cleanText)
                val fm = textPaint.fontMetrics
                val margin = max(18f, minDim * 0.035f)
                val x = (w - margin - textW).coerceAtLeast(margin)
                val y = (h - margin - fm.descent).coerceAtLeast(margin - fm.ascent)

                canvas.drawText(cleanText, x, y, strokePaint)
                canvas.drawText(cleanText, x, y, textPaint)
            }

            AppPrefs.WATERMARK_DIAGONAL -> {
                val textSize = max(22f, minDim * 0.036f).coerceAtMost(72f)
                drawTiledWatermark(
                    canvas = canvas,
                    w = w,
                    h = h,
                    text = cleanText,
                    textSize = textSize,
                    textAlpha = 92,
                    strokeAlpha = 72,
                    xGapMultiplier = 2.0f,
                    yStepMultiplier = 4.6f,
                    angleDeg = -30f,
                    textPaint = textPaint,
                    strokePaint = strokePaint
                )
            }

            AppPrefs.WATERMARK_DENSE -> {
                val textSize = max(20f, minDim * 0.032f).coerceAtMost(64f)
                drawTiledWatermark(
                    canvas = canvas,
                    w = w,
                    h = h,
                    text = cleanText,
                    textSize = textSize,
                    textAlpha = 110,
                    strokeAlpha = 86,
                    xGapMultiplier = 0.85f,
                    yStepMultiplier = 2.35f,
                    angleDeg = -30f,
                    textPaint = textPaint,
                    strokePaint = strokePaint
                )
            }
        }
        return out
    }

    private fun drawTiledWatermark(
        canvas: Canvas,
        w: Float,
        h: Float,
        text: String,
        textSize: Float,
        textAlpha: Int,
        strokeAlpha: Int,
        xGapMultiplier: Float,
        yStepMultiplier: Float,
        angleDeg: Float,
        textPaint: Paint,
        strokePaint: Paint
    ) {
        textPaint.textSize = textSize
        textPaint.color = Color.argb(textAlpha, 255, 255, 255)
        strokePaint.textSize = textSize
        strokePaint.strokeWidth = max(1.6f, textSize * 0.07f)
        strokePaint.color = Color.argb(strokeAlpha, 15, 23, 42)

        val textW = textPaint.measureText(text).coerceAtLeast(textSize)
        val stepX = textW + textSize * xGapMultiplier
        val stepY = textSize * yStepMultiplier
        val diag = hypot(w.toDouble(), h.toDouble()).toFloat()

        canvas.save()
        canvas.translate(w / 2f, h / 2f)
        canvas.rotate(angleDeg)

        val startX = -diag * 0.75f
        val endX = diag * 0.75f
        val startY = -diag * 0.75f
        val endY = diag * 0.75f

        var row = 0
        var y = startY
        while (y <= endY) {
            val rowOffset = if (row % 2 == 1) stepX * 0.5f else 0f
            var x = startX - rowOffset
            while (x <= endX) {
                canvas.drawText(text, x, y, strokePaint)
                canvas.drawText(text, x, y, textPaint)
                x += stepX
            }
            y += stepY
            row++
        }
        canvas.restore()
    }
}
