package com.asnapper.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.asnapper.app.R
import com.asnapper.app.xposed.ASnapperBridgeProtocol
import kotlin.math.cos
import kotlin.math.sin

/**
 * Live visual preview of the bottom-left / bottom-right corner trigger zones and inward swipe
 * trajectory. Scales proportionally with [zoneSizeDp] and [swipeDistanceDp].
 */
class CornerSwipePreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var cornerEnabled: Boolean = ASnapperBridgeProtocol.DEFAULT_CORNER_ENABLED
    private var cornerMode: Int = ASnapperBridgeProtocol.DEFAULT_CORNER_MODE
    private var zoneSizeDp: Int = ASnapperBridgeProtocol.DEFAULT_CORNER_ZONE_DP
    private var swipeDistanceDp: Int = ASnapperBridgeProtocol.DEFAULT_CORNER_DISTANCE_DP

    private val density = resources.displayMetrics.density
    private val primaryColor = ContextCompat.getColor(context, R.color.primary)
    private val screenRect = RectF()
    private val zoneRect = RectF()
    private val arrowPath = Path()

    private val screenFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#F8FAFC")
    }

    private val screenBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        color = Color.parseColor("#CBD5E1")
    }

    private val navPillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#94A3B8")
    }

    private val zoneFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val zoneStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        pathEffect = DashPathEffect(floatArrayOf(5f * density, 3.5f * density), 0f)
    }

    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 11.5f * density
        color = Color.parseColor("#64748B")
    }

    fun updatePreview(enabled: Boolean, mode: Int, zoneDp: Int, distanceDp: Int) {
        this.cornerEnabled = enabled
        this.cornerMode = mode
        this.zoneSizeDp = zoneDp.coerceIn(
            ASnapperBridgeProtocol.MIN_CORNER_ZONE_DP,
            ASnapperBridgeProtocol.MAX_CORNER_ZONE_DP
        )
        this.swipeDistanceDp = distanceDp.coerceIn(
            ASnapperBridgeProtocol.MIN_CORNER_DISTANCE_DP,
            ASnapperBridgeProtocol.MAX_CORNER_DISTANCE_DP
        )
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padH = 8f * density
        val padV = 6f * density
        val radius = 16f * density

        screenRect.set(padH, padV, w - padH, h - padV)
        canvas.drawRoundRect(screenRect, radius, radius, screenFillPaint)
        canvas.drawRoundRect(screenRect, radius, radius, screenBorderPaint)

        // Subtle bottom gesture home pill to orient the user
        val pillW = (screenRect.width() * 0.24f).coerceAtMost(72f * density)
        val pillH = 3.2f * density
        val pillCx = screenRect.centerX()
        val pillBottom = screenRect.bottom - 7f * density
        canvas.drawRoundRect(
            pillCx - pillW / 2f,
            pillBottom - pillH,
            pillCx + pillW / 2f,
            pillBottom,
            pillH,
            pillH,
            navPillPaint
        )

        val innerW = screenRect.width()
        val innerH = screenRect.height()
        // Map 360dp logical phone width onto the preview frame width
        val scale = innerW / 360f
        val zonePx = (zoneSizeDp * scale).coerceIn(14f * density, minOf(innerW * 0.44f, innerH * 0.78f))
        val swipePx = (swipeDistanceDp * scale).coerceIn(18f * density, minOf(innerW * 0.48f, innerH * 0.82f))

        val activeAlpha = if (cornerEnabled) 255 else 95
        zoneFillPaint.color = Color.argb(
            if (cornerEnabled) 46 else 22,
            Color.red(primaryColor),
            Color.green(primaryColor),
            Color.blue(primaryColor)
        )
        zoneStrokePaint.color = Color.argb(
            if (cornerEnabled) 210 else 90,
            Color.red(primaryColor),
            Color.green(primaryColor),
            Color.blue(primaryColor)
        )
        arrowPaint.color = Color.argb(
            activeAlpha,
            Color.red(primaryColor),
            Color.green(primaryColor),
            Color.blue(primaryColor)
        )

        val showLeft = cornerMode == ASnapperBridgeProtocol.CORNER_BOTH ||
            cornerMode == ASnapperBridgeProtocol.CORNER_LEFT
        val showRight = cornerMode == ASnapperBridgeProtocol.CORNER_BOTH ||
            cornerMode == ASnapperBridgeProtocol.CORNER_RIGHT

        canvas.save()
        val clipPath = Path().apply {
            addRoundRect(screenRect, radius, radius, Path.Direction.CW)
        }
        canvas.clipPath(clipPath)

        if (showLeft) {
            zoneRect.set(
                screenRect.left,
                screenRect.bottom - zonePx,
                screenRect.left + zonePx,
                screenRect.bottom
            )
            canvas.drawRect(zoneRect, zoneFillPaint)
            canvas.drawRect(zoneRect, zoneStrokePaint)

            val startX = screenRect.left + zonePx * 0.28f
            val startY = screenRect.bottom - zonePx * 0.28f
            val dx = (swipePx * 0.707f).coerceAtMost(screenRect.right - startX - 10f * density)
            val dy = (swipePx * 0.707f).coerceAtMost(startY - screenRect.top - 10f * density)
            drawInwardArrow(canvas, startX, startY, startX + dx, startY - dy)
        }

        if (showRight) {
            zoneRect.set(
                screenRect.right - zonePx,
                screenRect.bottom - zonePx,
                screenRect.right,
                screenRect.bottom
            )
            canvas.drawRect(zoneRect, zoneFillPaint)
            canvas.drawRect(zoneRect, zoneStrokePaint)

            val startX = screenRect.right - zonePx * 0.28f
            val startY = screenRect.bottom - zonePx * 0.28f
            val dx = (swipePx * 0.707f).coerceAtMost(startX - screenRect.left - 10f * density)
            val dy = (swipePx * 0.707f).coerceAtMost(startY - screenRect.top - 10f * density)
            drawInwardArrow(canvas, startX, startY, startX - dx, startY - dy)
        }

        canvas.restore()

        val hint = if (!cornerEnabled) {
            "底角内滑已关闭"
        } else {
            "屏幕底部示意 · 范围 ${zoneSizeDp}dp / 距离 ${swipeDistanceDp}dp"
        }
        canvas.drawText(hint, screenRect.centerX(), screenRect.top + 20f * density, labelPaint)
    }

    private fun drawInwardArrow(canvas: Canvas, sx: Float, sy: Float, ex: Float, ey: Float) {
        canvas.drawLine(sx, sy, ex, ey, arrowPaint)
        val angle = kotlin.math.atan2((ey - sy).toDouble(), (ex - sx).toDouble())
        val headLen = 7.5f * density
        val spread = Math.toRadians(30.0)
        arrowPath.reset()
        arrowPath.moveTo(
            (ex - headLen * cos(angle - spread)).toFloat(),
            (ey - headLen * sin(angle - spread)).toFloat()
        )
        arrowPath.lineTo(ex, ey)
        arrowPath.lineTo(
            (ex - headLen * cos(angle + spread)).toFloat(),
            (ey - headLen * sin(angle + spread)).toFloat()
        )
        canvas.drawPath(arrowPath, arrowPaint)
    }
}
