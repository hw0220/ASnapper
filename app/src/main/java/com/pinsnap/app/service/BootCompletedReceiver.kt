package com.pinsnap.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.pinsnap.app.PinSnapApp

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val supported = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON" ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == Intent.ACTION_USER_UNLOCKED

        if (!supported) return

        val app = PinSnapApp.from(context)
        if (!app.prefs.autoStartOnBoot || !app.hasOverlayPermission()) return

        // Immediate sync + delayed retry for ColorOS / One UI post-boot window service readiness
        app.syncOverlayServices()
        Handler(Looper.getMainLooper()).postDelayed({
            if (app.prefs.autoStartOnBoot && app.hasOverlayPermission()) {
                app.syncOverlayServices()
            }
        }, 3500L)
    }
}
