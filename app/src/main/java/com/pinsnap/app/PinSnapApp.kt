package com.pinsnap.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.widget.Toast
import com.pinsnap.app.capture.CropOverlayManager
import com.pinsnap.app.data.AppPrefs
import com.pinsnap.app.data.HistoryRepository
import com.pinsnap.app.gesture.EdgeGestureManager
import com.pinsnap.app.pin.FloatingPinManager
import com.pinsnap.app.service.PinSnapForegroundService
import com.pinsnap.app.xposed.LSPosedBridgeClient
import com.pinsnap.app.xposed.LSPosedServiceManager

class PinSnapApp : Application() {

    lateinit var prefs: AppPrefs
        private set
    lateinit var historyRepo: HistoryRepository
        private set
    lateinit var pinManager: FloatingPinManager
        private set
    lateinit var edgeGestureManager: EdgeGestureManager
        private set
    lateinit var cropOverlayManager: CropOverlayManager
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isCapturing = false
    private var lastDisplayRotation = -1

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                notifyDisplayMetricsChanged()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        LSPosedServiceManager.init()
        prefs = AppPrefs(this)
        historyRepo = HistoryRepository(this)
        pinManager = FloatingPinManager(this)
        edgeGestureManager = EdgeGestureManager(this)
        cropOverlayManager = CropOverlayManager(this)

        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        lastDisplayRotation = dm.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: -1
        dm.registerDisplayListener(displayListener, mainHandler)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        notifyDisplayMetricsChanged()
    }

    private fun notifyDisplayMetricsChanged() {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val rot = dm.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: lastDisplayRotation
        lastDisplayRotation = rot

        // Reposition immediately + once more after 180ms once WindowManager settles landscape/portrait bounds
        val apply = {
            edgeGestureManager.onDisplayMetricsChanged()
            pinManager.onDisplayMetricsChanged()
        }
        apply()
        mainHandler.postDelayed(apply, 180L)
    }

    fun hasOverlayPermission(): Boolean = Settings.canDrawOverlays(this)

    fun getLSPosedBridgeInfo(): LSPosedBridgeClient.BridgeInfo? = LSPosedBridgeClient.ping()

    fun isLSPosedReady(): Boolean = LSPosedBridgeClient.isBridgeActive()

    fun dismissNotificationShade() {
        LSPosedBridgeClient.dismissNotificationShadeAsync()
    }

    fun syncOverlayServices() {
        if (!hasOverlayPermission()) {
            edgeGestureManager.hide()
            return
        }
        val needFg = prefs.edgeHandleEnabled || prefs.shakeToCapture || pinManager.pinCount() > 0
        if (needFg) {
            PinSnapForegroundService.start(this)
        }
        if (prefs.edgeHandleEnabled) {
            edgeGestureManager.show()
        } else {
            edgeGestureManager.hide()
        }
        PinSnapForegroundService.updateNotification(this)
    }

    fun triggerScreenshot(extraDelayMs: Long = 0L) {
        if (isCapturing) return
        if (!hasOverlayPermission()) {
            Toast.makeText(this, "请先开启「悬浮窗权限」", Toast.LENGTH_SHORT).show()
            return
        }
        if (!isLSPosedReady()) {
            Toast.makeText(
                this,
                "请先在 LSPosed (API 102+) 中启用本模块，勾选「系统框架 (system)」并重启一次",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val totalDelay = (prefs.captureDelaySec * 1000L) + extraDelayMs
        isCapturing = true

        if (prefs.captureDelaySec > 0) {
            Toast.makeText(this, "${prefs.captureDelaySec} 秒后截屏...", Toast.LENGTH_SHORT).show()
        }

        mainHandler.postDelayed({
            // Hide edge handle (and optionally existing pins) right before taking screenshot
            val hadEdge = edgeGestureManager.isShowing()
            if (hadEdge) edgeGestureManager.setTemporaryHidden(true)
            val hidePins = prefs.hidePinsDuringCapture
            if (hidePins) pinManager.setAllTemporaryHidden(true)

            // Wait 120ms for window compositor to hide our overlays cleanly
            mainHandler.postDelayed({
                LSPosedBridgeClient.captureFullScreen(
                    displayId = Display.DEFAULT_DISPLAY,
                    captureSecureLayers = prefs.captureSecureLayers,
                    onSuccess = { bitmap ->
                        if (hadEdge) edgeGestureManager.setTemporaryHidden(false)
                        if (hidePins) pinManager.setAllTemporaryHidden(false)
                        isCapturing = false
                        handleCapturedBitmap(bitmap)
                    },
                    onError = { msg ->
                        if (hadEdge) edgeGestureManager.setTemporaryHidden(false)
                        if (hidePins) pinManager.setAllTemporaryHidden(false)
                        isCapturing = false
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    }
                )
            }, 120L)
        }, totalDelay)
    }

    private fun handleCapturedBitmap(fullBitmap: Bitmap) {
        if (prefs.areaCropEnabled) {
            cropOverlayManager.show(fullBitmap)
        } else {
            val file = historyRepo.saveToHistory(fullBitmap)
            if (prefs.autoSaveToGallery) {
                historyRepo.saveBitmapToGallery(fullBitmap)
            }
            pinManager.pinBitmap(fullBitmap, file.absolutePath, null)
            syncOverlayServices()
        }
    }

    companion object {
        lateinit var instance: PinSnapApp
            private set

        fun from(context: Context): PinSnapApp = context.applicationContext as PinSnapApp
    }
}
