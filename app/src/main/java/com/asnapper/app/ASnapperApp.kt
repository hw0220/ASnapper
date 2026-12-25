package com.asnapper.app

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.widget.Toast
import com.asnapper.app.capture.CropOverlayManager
import com.asnapper.app.data.AppPrefs
import com.asnapper.app.data.HistoryRepository
import com.asnapper.app.pin.FloatingPinManager
import com.asnapper.app.service.ASnapperForegroundService
import com.asnapper.app.xposed.LSPosedBridgeClient
import com.asnapper.app.xposed.LSPosedServiceManager
import io.github.libxposed.service.XposedService

class ASnapperApp : Application() {

    lateinit var prefs: AppPrefs
        private set
    lateinit var historyRepo: HistoryRepository
        private set
    lateinit var pinManager: FloatingPinManager
        private set
    lateinit var cropOverlayManager: CropOverlayManager
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isCapturing = false
    private var lastCornerTriggerUptimeMs = 0L

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                notifyDisplayMetricsChanged()
            }
        }
    }

    private val serviceSyncListener = object : LSPosedServiceManager.ServiceStateListener {
        override fun onServiceStateChanged(service: XposedService?) {
            if (service != null) {
                syncCornerGestureConfig()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = AppPrefs(this)
        historyRepo = HistoryRepository(this)
        pinManager = FloatingPinManager(this)
        cropOverlayManager = CropOverlayManager(this)

        LSPosedServiceManager.init()
        LSPosedServiceManager.addListener(serviceSyncListener, notifyImmediately = true)
        syncCornerGestureConfig()

        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        dm.registerDisplayListener(displayListener, mainHandler)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        notifyDisplayMetricsChanged()
    }

    private fun notifyDisplayMetricsChanged() {
        // Reposition pins immediately + once more after 180ms once WindowManager settles bounds
        val apply = {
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

    /**
     * Persists corner-swipe gesture settings to LSPosed RemotePreferences + RemoteFile (for
     * immediate post-boot activation inside system_server) and pushes them over the Binder bridge.
     */
    fun syncCornerGestureConfig() {
        val enabled = prefs.cornerSwipeEnabled
        val mode = prefs.cornerSwipeMode
        val zoneDp = prefs.cornerZoneSizeDp
        val distDp = prefs.cornerSwipeDistanceDp

        LSPosedServiceManager.syncCornerGesturePrefs(enabled, mode, zoneDp, distDp)
        LSPosedBridgeClient.syncGestureConfig(enabled, mode, zoneDp, distDp)
    }

    fun syncOverlayServices() {
        if (!hasOverlayPermission()) return
        val needFg = prefs.shakeToCapture || pinManager.pinCount() > 0
        if (needFg) {
            ASnapperForegroundService.start(this)
            ASnapperForegroundService.updateNotification(this)
        }
    }

    /**
     * Deduplicated entry point for corner-swipe triggers arriving via either
     * [ASnapperForegroundService] or [com.asnapper.app.service.CornerCaptureActivity].
     */
    fun triggerCornerSwipeCapture(extraDelayMs: Long = 0L) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastCornerTriggerUptimeMs < 900L) return
        lastCornerTriggerUptimeMs = now
        triggerScreenshot(extraDelayMs = extraDelayMs)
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
            val hidePins = prefs.hidePinsDuringCapture && pinManager.pinCount() > 0
            if (hidePins) pinManager.setAllTemporaryHidden(true)

            val settleDelayMs = if (hidePins) 120L else 0L
            mainHandler.postDelayed({
                LSPosedBridgeClient.captureFullScreen(
                    displayId = Display.DEFAULT_DISPLAY,
                    captureSecureLayers = prefs.captureSecureLayers,
                    onSuccess = { bitmap ->
                        if (hidePins) pinManager.setAllTemporaryHidden(false)
                        isCapturing = false
                        handleCapturedBitmap(bitmap)
                    },
                    onError = { msg ->
                        if (hidePins) pinManager.setAllTemporaryHidden(false)
                        isCapturing = false
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    }
                )
            }, settleDelayMs)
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
        lateinit var instance: ASnapperApp
            private set

        fun from(context: Context): ASnapperApp = context.applicationContext as ASnapperApp
    }
}
