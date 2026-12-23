package com.pinsnap.app.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import com.pinsnap.app.PinSnapApp

class ScreenshotAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        PinSnapApp.from(this).syncOverlayServices()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Deliberately empty: never wake the edge handle or interfere with other apps.
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) {
            instance = null
        }
    }

    fun dismissNotificationShade() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            try {
                performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            } catch (_: Exception) {
            }
        }
    }

    fun captureFullScreen(
        onSuccess: (Bitmap) -> Unit,
        onError: (String) -> Unit
    ) {
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        val colorSpace = screenshot.colorSpace
                        try {
                            val hwBitmap = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
                            if (hwBitmap == null) {
                                onError("截屏转换失败，请重试")
                                return
                            }
                            val softBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                            hwBitmap.recycle()
                            if (softBitmap == null) {
                                onError("内存不足，无法生成截图")
                                return
                            }
                            onSuccess(softBitmap)
                        } catch (e: Exception) {
                            onError("截屏异常：${e.localizedMessage ?: "未知错误"}")
                        } finally {
                            buffer.close()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        val reason = when (errorCode) {
                            ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "截屏太频繁，请稍等1秒再试"
                            ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "当前页面受隐私保护（如银行/密码界面），系统禁止截屏"
                            ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "无障碍截屏权限未就绪，请重新开关服务"
                            else -> "截屏失败 (错误码 $errorCode)"
                        }
                        onError(reason)
                    }
                }
            )
        } catch (e: Exception) {
            onError("调用截屏失败：${e.localizedMessage ?: "未知错误"}")
        }
    }

    companion object {
        @Volatile
        var instance: ScreenshotAccessibilityService? = null
            private set
    }
}
