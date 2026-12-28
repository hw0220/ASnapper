package com.asnapper.app.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Renders configurable share-only watermarks onto a copy of a bitmap without mutating the source.
 * Supports three modes:
 *  - [AppPrefs.WATERMARK_SINGLE]: single centered watermark in the middle of the image
 *  - [AppPrefs.WATERMARK_DIAGONAL]: single diagonal line of watermarks running from top-right to bottom-left
 *  - [AppPrefs.WATERMARK_DENSE]: full-canvas angled tiled watermark grid (balanced spacing)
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
                // Single watermark placed dead-center on the image
                val textSize = max(28f, minDim * 0.052f).coerceAtMost(96f)
                textPaint.textSize = textSize
                textPaint.textAlign = Paint.Align.CENTER
                textPaint.color = Color.argb(160, 255, 255, 255)
                strokePaint.textSize = textSize
                strokePaint.textAlign = Paint.Align.CENTER
                strokePaint.strokeWidth = max(2.2f, textSize * 0.08f)
                strokePaint.color = Color.argb(125, 15, 23, 42)

                val fm = textPaint.fontMetrics
                val cx = w / 2f
                val baselineY = h / 2f - (fm.ascent + fm.descent) / 2f

                canvas.drawText(cleanText, cx, baselineY, strokePaint)
                canvas.drawText(cleanText, cx, baselineY, textPaint)
            }

            AppPrefs.WATERMARK_DIAGONAL -> {
                // Single diagonal line connecting top-right (w, 0) to bottom-left (0, h),
                // oriented bottom-left -> top-right so text stays upright and legible.
                val textSize = max(22f, minDim * 0.038f).coerceAtMost(74f)
                textPaint.textSize = textSize
                textPaint.textAlign = Paint.Align.CENTER
                textPaint.color = Color.argb(125, 255, 255, 255)
                strokePaint.textSize = textSize
                strokePaint.textAlign = Paint.Align.CENTER
                strokePaint.strokeWidth = max(1.8f, textSize * 0.075f)
                strokePaint.color = Color.argb(95, 15, 23, 42)

                val textW = textPaint.measureText(cleanText).coerceAtLeast(textSize)
                val stepX = textW + textSize * 1.45f
                val diag = hypot(w.toDouble(), h.toDouble()).toFloat()
                val angleDeg = Math.toDegrees(atan2(-h.toDouble(), w.toDouble())).toFloat()
                val fm = textPaint.fontMetrics
                val baselineOffset = -(fm.ascent + fm.descent) / 2f

                canvas.save()
                canvas.translate(w / 2f, h / 2f)
                canvas.rotate(angleDeg)

                val halfSpan = diag * 0.52f
                val countEachSide = (halfSpan / stepX).toInt() + 1
                for (i in -countEachSide..countEachSide) {
                    val x = i * stepX
                    canvas.drawText(cleanText, x, baselineOffset, strokePaint)
                    canvas.drawText(cleanText, x, baselineOffset, textPaint)
                }
                canvas.restore()
            }

            AppPrefs.WATERMARK_DENSE -> {
                // Full-canvas balanced angled tiled watermark (formerly "斜行水印")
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
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.color = Color.argb(textAlpha, 255, 255, 255)
        strokePaint.textSize = textSize
        strokePaint.textAlign = Paint.Align.LEFT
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
