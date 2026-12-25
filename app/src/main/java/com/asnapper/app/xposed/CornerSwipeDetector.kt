package com.asnapper.app.xposed

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import java.lang.reflect.Method
import kotlin.math.hypot

/**
 * Passive global bottom-left / bottom-right inward corner-swipe recognizer running inside
 * `system_server` (`PointerEventDispatcher.onInputEvent`).
 *
 * Works immediately after device boot without any visible floating overlay and without requiring
 * the ASnapper app process to be started beforehand.
 */
@SuppressLint("PrivateApi")
internal class CornerSwipeDetector {

    @Volatile
    var enabled: Boolean = ASnapperBridgeProtocol.DEFAULT_CORNER_ENABLED

    @Volatile
    var cornerMode: Int = ASnapperBridgeProtocol.DEFAULT_CORNER_MODE

    @Volatile
    var zoneSizeDp: Int = ASnapperBridgeProtocol.DEFAULT_CORNER_ZONE_DP

    @Volatile
    var swipeDistanceDp: Int = ASnapperBridgeProtocol.DEFAULT_CORNER_DISTANCE_DP

    @Volatile
    var triggerCount: Int = 0
        private set

    private var trackingCorner: Int = CORNER_NONE
    private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var downTimeMs: Long = 0L
    private var swipeThresholdPx: Float = 0f
    private var triggeredInCurrentGesture: Boolean = false
    private var lastTriggerUptimeMs: Long = 0L

    private val cachedMetrics = DisplayMetrics()

    private val getDisplayIdMethod: Method? by lazy {
        try {
            InputEvent::class.java.getMethod("getDisplayId")
        } catch (_: Throwable) {
            null
        }
    }

    fun updateConfig(enabled: Boolean, cornerMode: Int, zoneSizeDp: Int, swipeDistanceDp: Int) {
        this.enabled = enabled
        this.cornerMode = cornerMode.coerceIn(
            ASnapperBridgeProtocol.CORNER_BOTH,
            ASnapperBridgeProtocol.CORNER_RIGHT
        )
        this.zoneSizeDp = zoneSizeDp.coerceIn(
            ASnapperBridgeProtocol.MIN_CORNER_ZONE_DP,
            ASnapperBridgeProtocol.MAX_CORNER_ZONE_DP
        )
        this.swipeDistanceDp = swipeDistanceDp.coerceIn(
            ASnapperBridgeProtocol.MIN_CORNER_DISTANCE_DP,
            ASnapperBridgeProtocol.MAX_CORNER_DISTANCE_DP
        )
        if (!enabled) {
            resetTracking()
        }
    }

    fun onInputEvent(event: InputEvent, contextProvider: () -> Context?, onTrigger: () -> Unit) {
        if (!enabled) return
        if (event !is MotionEvent) return
        if ((event.source and InputDevice.SOURCE_CLASS_POINTER) == 0) return

        // Ignore secondary / virtual displays if displayId is available
        val displayId = resolveDisplayId(event)
        if (displayId != Display.DEFAULT_DISPLAY) return

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> handleDown(event, contextProvider)
            MotionEvent.ACTION_POINTER_DOWN -> resetTracking()
            MotionEvent.ACTION_MOVE -> handleMove(event, onTrigger)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> resetTracking()
        }
    }

    @Suppress("DEPRECATION")
    private fun handleDown(event: MotionEvent, contextProvider: () -> Context?) {
        resetTracking()

        val ctx = contextProvider() ?: return
        // Skip while keyguard/lockscreen is active to prevent accidental pocket triggers
        try {
            val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            if (km?.isKeyguardLocked == true) return
        } catch (_: Throwable) {
        }

        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return

        var screenW = 0f
        var screenH = 0f
        var density = 0f
        try {
            display.getRealMetrics(cachedMetrics)
            screenW = cachedMetrics.widthPixels.toFloat()
            screenH = cachedMetrics.heightPixels.toFloat()
            density = cachedMetrics.density
        } catch (_: Throwable) {
        }

        if (screenW <= 0f || screenH <= 0f) {
            try {
                val mode = display.mode
                screenW = mode.physicalWidth.toFloat()
                screenH = mode.physicalHeight.toFloat()
            } catch (_: Throwable) {
            }
        }
        if (density <= 0f) {
            density = try {
                ctx.resources.displayMetrics.density
            } catch (_: Throwable) {
                3f
            }
        }
        density = density.coerceAtLeast(1f)
        if (screenW <= 0f || screenH <= 0f) return

        val zonePx = (zoneSizeDp * density).coerceAtMost(minOf(screenW, screenH) * 0.45f)
        val x = if (event.pointerCount > 0) event.getX(0) else event.rawX
        val y = if (event.pointerCount > 0) event.getY(0) else event.rawY

        val mode = cornerMode
        val allowLeft = mode == ASnapperBridgeProtocol.CORNER_BOTH || mode == ASnapperBridgeProtocol.CORNER_LEFT
        val allowRight = mode == ASnapperBridgeProtocol.CORNER_BOTH || mode == ASnapperBridgeProtocol.CORNER_RIGHT

        val matchedCorner = when {
            allowLeft && x <= zonePx && y >= screenH - zonePx -> CORNER_LEFT_ACTIVE
            allowRight && x >= screenW - zonePx && y >= screenH - zonePx -> CORNER_RIGHT_ACTIVE
            else -> CORNER_NONE
        }

        if (matchedCorner != CORNER_NONE) {
            trackingCorner = matchedCorner
            activePointerId = event.getPointerId(0)
            downX = x
            downY = y
            downTimeMs = event.eventTime
            swipeThresholdPx = swipeDistanceDp * density
            triggeredInCurrentGesture = false
        }
    }

    private fun handleMove(event: MotionEvent, onTrigger: () -> Unit) {
        val corner = trackingCorner
        if (corner == CORNER_NONE || triggeredInCurrentGesture) return

        val pointerIndex = event.findPointerIndex(activePointerId)
        if (pointerIndex < 0) {
            resetTracking()
            return
        }

        // Ignore slow drags; corner swipe must be a crisp inward gesture
        if (event.eventTime - downTimeMs > MAX_SWIPE_DURATION_MS) {
            resetTracking()
            return
        }

        val curX = event.getX(pointerIndex)
        val curY = event.getY(pointerIndex)

        val inwardX = if (corner == CORNER_LEFT_ACTIVE) {
            curX - downX
        } else {
            downX - curX
        }
        val upwardY = downY - curY

        if (inwardX <= 0f || upwardY <= 0f) return

        val dist = hypot(inwardX.toDouble(), upwardY.toDouble()).toFloat()
        if (dist < swipeThresholdPx) return

        // Require crisp inward diagonal trajectory (~13°..61° from horizontal):
        // - inwardX >= dist * 0.48f cleanly rejects steep bottom-up Recents / Home swipes (>61°)
        // - upwardY >= dist * 0.22f cleanly rejects flat horizontal edge-back / nav-bar swipes (<13°)
        if (inwardX < dist * MIN_INWARD_RATIO || upwardY < dist * MIN_UPWARD_RATIO) {
            return
        }

        val now = SystemClock.uptimeMillis()
        if (now - lastTriggerUptimeMs < TRIGGER_COOLDOWN_MS) {
            resetTracking()
            return
        }

        triggeredInCurrentGesture = true
        lastTriggerUptimeMs = now
        triggerCount += 1
        resetTracking()
        onTrigger()
    }

    private fun resetTracking() {
        trackingCorner = CORNER_NONE
        activePointerId = MotionEvent.INVALID_POINTER_ID
        triggeredInCurrentGesture = false
    }

    private fun resolveDisplayId(event: MotionEvent): Int {
        val method = getDisplayIdMethod ?: return Display.DEFAULT_DISPLAY
        return try {
            (method.invoke(event) as? Int) ?: Display.DEFAULT_DISPLAY
        } catch (_: Throwable) {
            Display.DEFAULT_DISPLAY
        }
    }

    companion object {
        private const val CORNER_NONE = 0
        private const val CORNER_LEFT_ACTIVE = 1
        private const val CORNER_RIGHT_ACTIVE = 2

        private const val MIN_INWARD_RATIO = 0.48f
        private const val MIN_UPWARD_RATIO = 0.22f
        private const val MAX_SWIPE_DURATION_MS = 850L
        private const val TRIGGER_COOLDOWN_MS = 1200L
    }
}
