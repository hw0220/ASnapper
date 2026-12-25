package com.asnapper.app.service

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.asnapper.app.ASnapperApp
import com.asnapper.app.xposed.LSPosedBridgeClient

/**
 * Zero-flicker translucent trampoline Activity invoked exclusively by `system_server`
 * (`ASnapperXposedModule`) when cold-waking ASnapper after reboot or ColorOS Hans freeze.
 *
 * On OnePlus / ColorOS 16–17, `OplusAppStartupManager` and Android 15–17 background-FGS rules
 * can block or silently drop `startForegroundServiceAsUser` before the app has ever been opened
 * after reboot. Launching a non-exported trampoline Activity from `system_server` bypasses the
 * cold-service startup gate, unfreezes the app in `OplusHansManager`, clears `FLAG_STOPPED`,
 * triggers the screenshot cleanly, and immediately finishes without visual flash or Recents entry.
 */
class CornerCaptureActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LSPosedBridgeClient.ackCornerSwipeAsync()

        val app = ASnapperApp.from(this)
        vibrateLight()
        app.syncCornerGestureConfig()
        app.triggerCornerSwipeCapture(extraDelayMs = 120L)

        finish()
        disableTransitions()
    }

    @Suppress("DEPRECATION")
    private fun disableTransitions() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
                overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
            } else {
                overridePendingTransition(0, 0)
            }
        } catch (_: Throwable) {
        }
    }

    private fun vibrateLight() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                v.vibrate(VibrationEffect.createOneShot(18, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } catch (_: Exception) {
        }
    }
}
