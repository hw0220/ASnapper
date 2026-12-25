package com.asnapper.app.pin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import com.asnapper.app.service.ASnapperForegroundService
import java.util.UUID

class FloatingPinManager(private val context: Context) {

    private val pins = LinkedHashMap<String, PinnedWindowController>()
    private val hideTokens = LinkedHashSet<String>()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun pinBitmap(bitmap: Bitmap, filePath: String, initialScreenRect: RectF? = null): String {
        val pinId = UUID.randomUUID().toString()
        val controller = PinnedWindowController(
            context = context,
            pinId = pinId,
            initialBitmap = bitmap,
            initialFilePath = filePath,
            initialScreenRect = initialScreenRect,
            onClosed = { id ->
                pins.remove(id)
                ASnapperForegroundService.updateNotification(context)
            },
            onStateChanged = {
                ASnapperForegroundService.updateNotification(context)
            }
        )
        pins[pinId] = controller
        controller.show()
        if (hideTokens.isNotEmpty()) {
            controller.setTemporaryHidden(true)
        }
        ASnapperForegroundService.updateNotification(context)
        return pinId
    }

    fun updatePinBitmap(pinId: String, newBitmap: Bitmap, newFilePath: String): Boolean {
        val controller = pins[pinId] ?: return false
        controller.updateImage(newBitmap, newFilePath)
        return true
    }

    fun pinCount(): Int = pins.size

    fun lockedPinCount(): Int = pins.values.count { it.isLocked }

    fun dockedPinCount(): Int = pins.values.count { it.isDocked }

    fun isTemporarilyHidden(): Boolean = hideTokens.isNotEmpty()

    fun dockAllPins() {
        val run = {
            pins.values.forEach { controller ->
                if (!controller.isDocked) {
                    controller.dockToEdge()
                }
            }
            ASnapperForegroundService.updateNotification(context)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run() else mainHandler.post(run)
    }

    fun showAllPins() {
        val run = {
            hideTokens.clear()
            applyVisibilityState()
            pins.values.forEach { controller ->
                if (controller.isDocked) {
                    controller.undockFromEdge()
                }
            }
            ASnapperForegroundService.updateNotification(context)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run() else mainHandler.post(run)
    }

    fun unlockAllPins() {
        pins.values.forEach { it.setLocked(false) }
        ASnapperForegroundService.updateNotification(context)
    }

    fun closeAllPins() {
        val copy = pins.values.toList()
        pins.clear()
        copy.forEach { it.dismiss(notifyCallback = false) }
        ASnapperForegroundService.updateNotification(context)
    }

    fun onDisplayMetricsChanged() {
        pins.values.forEach { it.onDisplayMetricsChanged() }
    }

    /**
     * Temporarily hides all floating pins while a modal UI (History / Editor / OCR / Crop / Gallery) is open.
     * Uses reference tokens so nested modal flows never prematurely show pins.
     */
    fun acquireHideToken(token: String) {
        val run = {
            hideTokens.add(token)
            applyVisibilityState()
            ASnapperForegroundService.updateNotification(context)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run() else mainHandler.post(run)
    }

    fun releaseHideToken(token: String) {
        val run = {
            hideTokens.remove(token)
            applyVisibilityState()
            ASnapperForegroundService.updateNotification(context)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run() else mainHandler.post(run)
    }

    fun setAllTemporaryHidden(hidden: Boolean) {
        if (hidden) {
            acquireHideToken("capture")
        } else {
            releaseHideToken("capture")
        }
    }

    private fun applyVisibilityState() {
        val shouldHide = hideTokens.isNotEmpty()
        pins.values.forEach { it.setTemporaryHidden(shouldHide) }
    }
}
