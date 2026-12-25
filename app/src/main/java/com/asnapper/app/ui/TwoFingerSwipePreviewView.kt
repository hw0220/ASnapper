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
 * Live visual preview for global two-finger swipe-down screenshot trigger.
 * Scales the downward swipe arrows proportionally with [swipeDistanceDp].
 */
class TwoFingerSwipePreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var gestureEnabled: Boolean = ASnapperBridgeProtocol.DEFAULT_TWO_FINGER_ENABLED
    private var swipeDistanceDp: Int = ASnapperBridgeProtocol.DEFAULT_TWO_FINGER_DISTANCE_DP

    private val density = resources.displayMetrics.density
    private val primaryColor = ContextCompat.getColor(context, R.color.primary)
    private val screenRect = RectF()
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

    private val dotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val guideLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        pathEffect = DashPathEffect(floatArrayOf(4f * density, 3.5f * density), 0f)
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 11.5f * density
        color = Color.parseColor("#64748B")
    }

    fun updatePreview(enabled: Boolean, distanceDp: Int) {
        this.gestureEnabled = enabled
        this.swipeDistanceDp = distanceDp.coerceIn(
            ASnapperBridgeProtocol.MIN_TWO_FINGER_DISTANCE_DP,
            ASnapperBridgeProtocol.MAX_TWO_FINGER_DISTANCE_DP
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

        val hint = if (!gestureEnabled) {
            "双指下滑截屏已关闭"
        } else {
            "屏幕任意位置双指下滑 · 触发距离 ${swipeDistanceDp}dp"
        }
        canvas.drawText(hint, screenRect.centerX(), screenRect.top + 19f * density, labelPaint)

        val activeAlpha = if (gestureEnabled) 255 else 95
        dotHaloPaint.color = Color.argb(
            if (gestureEnabled) 48 else 22,
            Color.red(primaryColor),
            Color.green(primaryColor),
            Color.blue(primaryColor)
        )
        dotPaint.color = Color.argb(
            activeAlpha,
            Color.red(primaryColor),
            Color.green(primaryColor),
            Color.blue(primaryColor)
        )
        trackPaint.color = dotPaint.color
        guideLinePaint.color = Color.argb(
            if (gestureEnabled) 110 else 55,
            Color.red(primaryColor),
            Color.green(primaryColor),
            Color.blue(primaryColor)
        )

        val minD = ASnapperBridgeProtocol.MIN_TWO_FINGER_DISTANCE_DP.toFloat()
        val maxD = ASnapperBridgeProtocol.MAX_TWO_FINGER_DISTANCE_DP.toFloat()
        val frac = ((swipeDistanceDp - minD) / (maxD - minD)).coerceIn(0f, 1f)

        val topY = screenRect.top + 36f * density
        val maxArrowLen = (screenRect.bottom - topY - 14f * density).coerceAtLeast(24f * density)
        val minArrowLen = (maxArrowLen * 0.34f).coerceAtLeast(18f * density)
        val arrowLen = minArrowLen + (maxArrowLen - minArrowLen) * frac
        val endY = topY + arrowLen

        val fingerOffset = 28f * density
        val cx = screenRect.centerX()
        val x1 = cx - fingerOffset
        val x2 = cx + fingerOffset

        // Horizontal target threshold dashed line
        canvas.drawLine(x1 - 24f * density, endY, x2 + 24f * density, endY, guideLinePaint)

        // Two finger circles + parallel downward arrows
        for (fx in floatArrayOf(x1, x2)) {
            canvas.drawCircle(fx, topY, 10f * density, dotHaloPaint)
            canvas.drawCircle(fx, topY, 4.5f * density, dotPaint)
            drawDownArrow(canvas, fx, topY + 6f * density, fx, endY)
        }
    }

    private fun drawDownArrow(canvas: Canvas, sx: Float, sy: Float, ex: Float, ey: Float) {
        canvas.drawLine(sx, sy, ex, ey, trackPaint)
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
        canvas.drawPath(arrowPath, trackPaint)
    }
}
