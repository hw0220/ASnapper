package com.pinsnap.app.gesture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import com.pinsnap.app.PinSnapApp
import com.pinsnap.app.data.AppPrefs
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class EdgeGestureManager(private val context: Context) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var rootView: FrameLayout? = null
    private var pillView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var isDraggingPosition = false
    private var isFaded = false
    private var lastAppliedScreenW = 0
    private var lastAppliedScreenH = 0

    private val fadeOutRunnable = Runnable {
        val pill = pillView ?: return@Runnable
        val prefs = PinSnapApp.from(context).prefs
        if (!prefs.edgeIdleFadeEnabled || isDraggingPosition) return@Runnable
        isFaded = true
        pill.animate().cancel()
        pill.animate()
            .alpha(currentIdleAlpha())
            .setDuration(420L)
            .start()
    }

    private fun currentActiveAlpha(): Float {
        val transPct = PinSnapApp.from(context).prefs.edgeActiveTransparencyPct
        return ((100 - transPct) / 100f).coerceIn(0.20f, 1.0f)
    }

    private fun currentIdleAlpha(): Float {
        val transPct = PinSnapApp.from(context).prefs.edgeIdleTransparencyPct
        return ((100 - transPct) / 100f).coerceIn(0.0f, 1.0f)
    }

    private fun currentIdleDelayMs(): Long {
        return PinSnapApp.from(context).prefs.edgeIdleDelaySec * 1000L
    }

    fun isShowing(): Boolean = rootView != null

    fun setTemporaryHidden(hidden: Boolean) {
        rootView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
    }

    /**
     * Temporarily previews a specific alpha while the user drags a transparency slider in settings.
     */
    fun previewAlpha(alpha: Float) {
        val pill = pillView ?: return
        mainHandler.removeCallbacks(fadeOutRunnable)
        pill.animate().cancel()
        pill.alpha = alpha.coerceIn(0f, 1f)
    }

    /**
     * Brings the handle to active visibility and restarts the idle fade countdown.
     * Triggered ONLY when touching/swiping in the handle's own vicinity or adjusting its settings.
     */
    fun wakeUp() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            performWakeUpOnMain()
        } else {
            mainHandler.post { performWakeUpOnMain() }
        }
    }

    private fun performWakeUpOnMain() {
        val pill = pillView ?: return
        val prefs = PinSnapApp.from(context).prefs
        val targetActive = currentActiveAlpha()
        mainHandler.removeCallbacks(fadeOutRunnable)
        isFaded = false
        pill.animate().cancel()
        if (abs(pill.alpha - targetActive) > 0.02f) {
            pill.animate()
                .alpha(targetActive)
                .setDuration(180L)
                .start()
        } else {
            pill.alpha = targetActive
        }
        if (prefs.edgeIdleFadeEnabled && !isDraggingPosition) {
            mainHandler.postDelayed(fadeOutRunnable, currentIdleDelayMs())
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        val app = PinSnapApp.from(context)
        if (!app.hasOverlayPermission()) return
        if (rootView != null) {
            updateLayoutFromPrefs()
            return
        }

        val density = context.resources.displayMetrics.density
        val prefs = app.prefs

        val pill = View(context).apply {
            alpha = currentActiveAlpha()
        }
        pillView = pill

        val container = object : FrameLayout(context) {
            override fun onConfigurationChanged(newConfig: android.content.res.Configuration?) {
                super.onConfigurationChanged(newConfig)
                mainHandler.post { onDisplayMetricsChanged() }
                mainHandler.postDelayed({ onDisplayMetricsChanged() }, 180L)
            }
        }.apply {
            addView(pill)
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                // Exclude only the handle's own small region from system back gesture
                v.systemGestureExclusionRects = listOf(Rect(0, 0, v.width, v.height))
            }
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        applyVisualsAndPosition(container, pill, lp, density)

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var triggeredGesture = false
        val swipeThresholdPx = 28 * density
        val touchSlopPx = 10 * density

        val longPressRunnable = Runnable {
            isDraggingPosition = true
            mainHandler.removeCallbacks(fadeOutRunnable)
            vibrateLight()
            pill.animate().cancel()
            pill.alpha = 1.0f
            pill.scaleX = 1.25f
            pill.scaleY = 1.10f
        }

        container.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    performWakeUpOnMain()
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    isDraggingPosition = false
                    triggeredGesture = false
                    mainHandler.postDelayed(longPressRunnable, 320L)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (isDraggingPosition) {
                        val maxX = (currentScreenWidth() - lp.width).coerceAtLeast(0)
                        val maxY = (currentScreenHeight() - lp.height).coerceAtLeast(0)
                        lp.x = (startX + dx.roundToInt()).coerceIn(0, maxX)
                        lp.y = (startY + dy.roundToInt()).coerceIn(0, maxY)
                        try {
                            windowManager.updateViewLayout(container, lp)
                        } catch (_: Exception) {
                        }
                    } else if (!triggeredGesture) {
                        val mode = prefs.edgeTriggerMode
                        val swipeEnabled = (mode == AppPrefs.TRIGGER_SWIPE || mode == AppPrefs.TRIGGER_BOTH)
                        val xFrac = prefs.edgeHandleXFraction
                        val swipeMatched = swipeEnabled && when {
                            xFrac >= 0.88f -> (-dx > swipeThresholdPx && abs(dx) > abs(dy) * 0.7f)
                            xFrac <= 0.12f -> (dx > swipeThresholdPx && abs(dx) > abs(dy) * 0.7f)
                            else -> hypot(dx.toDouble(), dy.toDouble()) > swipeThresholdPx
                        }
                        if (swipeMatched) {
                            mainHandler.removeCallbacks(longPressRunnable)
                            triggeredGesture = true
                            vibrateLight()
                            app.triggerScreenshot()
                        } else if (abs(dx) > touchSlopPx || abs(dy) > touchSlopPx) {
                            mainHandler.removeCallbacks(longPressRunnable)
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (isDraggingPosition) {
                        isDraggingPosition = false
                        pill.scaleX = 1f
                        pill.scaleY = 1f
                        pill.alpha = currentActiveAlpha()

                        val availW = (currentScreenWidth() - lp.width).coerceAtLeast(1).toFloat()
                        val topSafe = statusBarTopInset()
                        val bottomSafe = navBarBottomInset()
                        val usableH = (currentScreenHeight() - topSafe - bottomSafe - lp.height).coerceAtLeast(1).toFloat()
                        val newXFrac = (lp.x / availW).coerceIn(0f, 1f)
                        val newYFrac = ((lp.y - topSafe) / usableH).coerceIn(0.04f, 0.94f)
                        prefs.edgeHandleXFraction = newXFrac
                        prefs.edgeHandleYFraction = newYFrac
                        applyVisualsAndPosition(container, pill, lp, density)
                        try {
                            windowManager.updateViewLayout(container, lp)
                        } catch (_: Exception) {
                        }
                        performWakeUpOnMain()
                    } else if (!triggeredGesture && event.actionMasked == MotionEvent.ACTION_UP) {
                        val dx = abs(event.rawX - downRawX)
                        val dy = abs(event.rawY - downRawY)
                        val mode = prefs.edgeTriggerMode
                        val tapEnabled = (mode == AppPrefs.TRIGGER_TAP || mode == AppPrefs.TRIGGER_BOTH)
                        if (dx < touchSlopPx && dy < touchSlopPx && tapEnabled) {
                            vibrateLight()
                            app.triggerScreenshot()
                        }
                        performWakeUpOnMain()
                    } else {
                        performWakeUpOnMain()
                    }
                    true
                }

                else -> false
            }
        }

        try {
            windowManager.addView(container, lp)
            rootView = container
            layoutParams = lp
            performWakeUpOnMain()
        } catch (_: Exception) {
        }
    }

    /**
     * Keeps the edge handle anchored to its exact relative position (e.g., right edge stays on right edge)
     * whenever the phone rotates between Portrait and Landscape — WITHOUT waking it up if already faded.
     */
    fun onDisplayMetricsChanged() {
        val container = rootView ?: return
        val pill = pillView ?: return
        val lp = layoutParams ?: return
        val sw = currentScreenWidth()
        val sh = currentScreenHeight()
        if (sw <= 0 || sh <= 0) return
        if (sw == lastAppliedScreenW && sh == lastAppliedScreenH) return

        val density = context.resources.displayMetrics.density
        applyVisualsAndPosition(container, pill, lp, density)
        try {
            windowManager.updateViewLayout(container, lp)
        } catch (_: Exception) {
        }
    }

    fun updateLayoutFromPrefs() {
        val container = rootView ?: return
        val pill = pillView ?: return
        val lp = layoutParams ?: return
        val density = context.resources.displayMetrics.density

        applyVisualsAndPosition(container, pill, lp, density)
        try {
            windowManager.updateViewLayout(container, lp)
        } catch (_: Exception) {
        }
        performWakeUpOnMain()
    }

    private fun applyVisualsAndPosition(
        container: FrameLayout,
        pill: View,
        lp: WindowManager.LayoutParams,
        density: Float
    ) {
        val prefs = PinSnapApp.from(context).prefs
        val visualW = (prefs.edgeHandleWidthDp * density).roundToInt().coerceAtLeast(4)
        val visualH = (prefs.edgeHandleHeightDp * density).roundToInt().coerceAtLeast(24)

        // Comfortable nearby wake-up & touch zone strictly around the handle itself
        val touchW = max(visualW + (22 * density).roundToInt(), (36 * density).roundToInt())
        val touchH = max(visualH + (26 * density).roundToInt(), (50 * density).roundToInt())

        val colorInt = prefs.edgeHandleColor
        val isVeryLightColor = Color.luminance(colorInt) > 0.78f
        val strokeColor = if (isVeryLightColor) Color.argb(180, 30, 41, 59) else Color.argb(210, 255, 255, 255)

        pill.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(colorInt)
            cornerRadius = min(visualW, visualH) / 2f
            setStroke((1.2f * density).roundToInt().coerceAtLeast(1), strokeColor)
        }

        val xFrac = prefs.edgeHandleXFraction
        val pillGravity = when {
            xFrac >= 0.92f -> Gravity.END or Gravity.CENTER_VERTICAL
            xFrac <= 0.08f -> Gravity.START or Gravity.CENTER_VERTICAL
            else -> Gravity.CENTER
        }
        val edgeInset = (2 * density).roundToInt()
        pill.layoutParams = FrameLayout.LayoutParams(visualW, visualH, pillGravity).apply {
            marginStart = if (xFrac <= 0.08f) edgeInset else 0
            marginEnd = if (xFrac >= 0.92f) edgeInset else 0
        }

        lp.width = touchW
        lp.height = touchH

        val sw = currentScreenWidth()
        val sh = currentScreenHeight()
        lastAppliedScreenW = sw
        lastAppliedScreenH = sh

        val availW = (sw - touchW).coerceAtLeast(0)
        val topSafe = statusBarTopInset()
        val bottomSafe = navBarBottomInset()
        val usableH = (sh - topSafe - bottomSafe - touchH).coerceAtLeast(0)
        lp.x = (availW * xFrac).roundToInt().coerceIn(0, availW)
        lp.y = (topSafe + usableH * prefs.edgeHandleYFraction).roundToInt().coerceIn(topSafe, topSafe + usableH)
    }

    private fun statusBarTopInset(): Int {
        return try {
            windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout())
                .top
        } catch (_: Exception) {
            0
        }
    }

    private fun navBarBottomInset(): Int {
        return try {
            windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
                .bottom
        } catch (_: Exception) {
            0
        }
    }

    fun hide() {
        mainHandler.removeCallbacks(fadeOutRunnable)
        val view = rootView ?: return
        try {
            windowManager.removeView(view)
        } catch (_: Exception) {
        }
        rootView = null
        pillView = null
        layoutParams = null
        isFaded = false
        isDraggingPosition = false
    }

    private fun currentScreenHeight(): Int = windowManager.currentWindowMetrics.bounds.height()
    private fun currentScreenWidth(): Int = windowManager.currentWindowMetrics.bounds.width()

    private fun vibrateLight() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
            } else {
                @Suppress("DEPRECATION")
                val v = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                v.vibrate(VibrationEffect.createOneShot(18, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } catch (_: Exception) {
        }
    }
}
