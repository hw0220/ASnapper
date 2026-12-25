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
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Passive global two-finger swipe-down recognizer running inside `system_server`
 * (`PointerEventDispatcher.onInputEvent`).
 *
 * Recognizes a parallel two-finger downward swipe from anywhere on the screen immediately after
 * device boot without any visible floating overlay, while cleanly rejecting 3-finger screenshots,
 * pinch-to-zoom, sideways swipes, single-finger scrolls with accidental palm/second-finger brush,
 * and lockscreen touches.
 */
@SuppressLint("PrivateApi")
internal class TwoFingerSwipeDetector {

    @Volatile
    var enabled: Boolean = ASnapperBridgeProtocol.DEFAULT_TWO_FINGER_ENABLED

    @Volatile
    var swipeDistanceDp: Int = ASnapperBridgeProtocol.DEFAULT_TWO_FINGER_DISTANCE_DP

    @Volatile
    var triggerCount: Int = 0
        private set

    // Single-finger initial tracking (to reject second-finger brush after long single-finger scroll)
    private var firstPointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var firstDownX: Float = 0f
    private var firstDownY: Float = 0f

    // Armed two-finger tracking state
    private var armed: Boolean = false
    private var pointerId1: Int = MotionEvent.INVALID_POINTER_ID
    private var pointerId2: Int = MotionEvent.INVALID_POINTER_ID
    private var startX1: Float = 0f
    private var startY1: Float = 0f
    private var startX2: Float = 0f
    private var startY2: Float = 0f
    private var startSepPx: Float = 0f
    private var armedTimeMs: Long = 0L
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

    fun updateConfig(enabled: Boolean, swipeDistanceDp: Int) {
        this.enabled = enabled
        this.swipeDistanceDp = swipeDistanceDp.coerceIn(
            ASnapperBridgeProtocol.MIN_TWO_FINGER_DISTANCE_DP,
            ASnapperBridgeProtocol.MAX_TWO_FINGER_DISTANCE_DP
        )
        if (!enabled) {
            resetAll()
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
            MotionEvent.ACTION_DOWN -> handleFirstDown(event)
            MotionEvent.ACTION_POINTER_DOWN -> handlePointerDown(event, contextProvider)
            MotionEvent.ACTION_MOVE -> handleMove(event, onTrigger)
            MotionEvent.ACTION_POINTER_UP -> disarm()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> resetAll()
        }
    }

    private fun handleFirstDown(event: MotionEvent) {
        resetAll()
        if (event.pointerCount <= 0) return
        firstPointerId = event.getPointerId(0)
        firstDownX = event.getX(0)
        firstDownY = event.getY(0)
    }

    @Suppress("DEPRECATION")
    private fun handlePointerDown(event: MotionEvent, contextProvider: () -> Context?) {
        // Immediately yield if 3+ fingers touch (e.g. ColorOS native 3-finger screenshot)
        if (event.pointerCount != 2) {
            disarm()
            return
        }
        if (triggeredInCurrentGesture) return

        val ctx = contextProvider() ?: return
        // Skip while keyguard/lockscreen is active to prevent accidental pocket triggers
        try {
            val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            if (km?.isKeyguardLocked == true) return
        } catch (_: Throwable) {
        }

        val density = resolveDensity(ctx)

        // Reject if finger 1 already scrolled far before finger 2 landed
        val firstIdx = event.findPointerIndex(firstPointerId)
        if (firstIdx >= 0) {
            val driftPx = hypot(
                (event.getX(firstIdx) - firstDownX).toDouble(),
                (event.getY(firstIdx) - firstDownY).toDouble()
            ).toFloat()
            if (driftPx > MAX_FIRST_FINGER_DRIFT_DP * density) {
                disarm()
                return
            }
        }

        pointerId1 = event.getPointerId(0)
        pointerId2 = event.getPointerId(1)
        startX1 = event.getX(0)
        startY1 = event.getY(0)
        startX2 = event.getX(1)
        startY2 = event.getY(1)
        startSepPx = hypot((startX2 - startX1).toDouble(), (startY2 - startY1).toDouble()).toFloat()
        armedTimeMs = event.eventTime
        swipeThresholdPx = swipeDistanceDp * density
        armed = true
    }

    private fun handleMove(event: MotionEvent, onTrigger: () -> Unit) {
        if (!armed || triggeredInCurrentGesture) return
        if (event.pointerCount != 2) {
            disarm()
            return
        }

        if (event.eventTime - armedTimeMs > MAX_SWIPE_DURATION_MS) {
            disarm()
            return
        }

        val idx1 = event.findPointerIndex(pointerId1)
        val idx2 = event.findPointerIndex(pointerId2)
        if (idx1 < 0 || idx2 < 0) {
            disarm()
            return
        }

        val curX1 = event.getX(idx1)
        val curY1 = event.getY(idx1)
        val curX2 = event.getX(idx2)
        val curY2 = event.getY(idx2)

        val dx1 = curX1 - startX1
        val dy1 = curY1 - startY1
        val dx2 = curX2 - startX2
        val dy2 = curY2 - startY2

        // Both fingers must travel downward
        if (dy1 <= 0f || dy2 <= 0f) return

        val avgDy = (dy1 + dy2) * 0.5f
        val minDy = min(dy1, dy2)
        if (avgDy < swipeThresholdPx || minDy < swipeThresholdPx * MIN_SINGLE_FINGER_RATIO) {
            return
        }

        // Both fingers must move predominantly downward (reject sideways 2-finger swipes)
        if (abs(dx1) > dy1 * MAX_HORIZONTAL_SLOPE || abs(dx2) > dy2 * MAX_HORIZONTAL_SLOPE) {
            return
        }

        // Reject pinch-to-zoom where finger separation changes significantly during movement
        val curSepPx = hypot((curX2 - curX1).toDouble(), (curY2 - curY1).toDouble()).toFloat()
        if (abs(curSepPx - startSepPx) > avgDy * MAX_PINCH_RATIO) {
            return
        }

        val now = SystemClock.uptimeMillis()
        if (now - lastTriggerUptimeMs < TRIGGER_COOLDOWN_MS) {
            disarm()
            return
        }

        triggeredInCurrentGesture = true
        lastTriggerUptimeMs = now
        triggerCount += 1
        disarm()
        onTrigger()
    }

    @Suppress("DEPRECATION")
    private fun resolveDensity(ctx: Context): Float {
        try {
            val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                display.getRealMetrics(cachedMetrics)
                if (cachedMetrics.density > 0f) {
                    return cachedMetrics.density.coerceAtLeast(1f)
                }
            }
        } catch (_: Throwable) {
        }
        return try {
            ctx.resources.displayMetrics.density.coerceAtLeast(1f)
        } catch (_: Throwable) {
            3f
        }
    }

    private fun disarm() {
        armed = false
        pointerId1 = MotionEvent.INVALID_POINTER_ID
        pointerId2 = MotionEvent.INVALID_POINTER_ID
    }

    private fun resetAll() {
        disarm()
        firstPointerId = MotionEvent.INVALID_POINTER_ID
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
        private const val MAX_FIRST_FINGER_DRIFT_DP = 48f
        private const val MIN_SINGLE_FINGER_RATIO = 0.75f
        private const val MAX_HORIZONTAL_SLOPE = 0.78f
        private const val MAX_PINCH_RATIO = 0.60f
        private const val MAX_SWIPE_DURATION_MS = 950L
        private const val TRIGGER_COOLDOWN_MS = 1200L
    }
}
