package com.pinsnap.app.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.util.Locale

object OemAutoStartHelper {

    fun isOppoOrOnePlus(): Boolean {
        val brand = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase(Locale.US)
        return brand.contains("oppo") || brand.contains("oneplus") || brand.contains("realme") || brand.contains("oplus")
    }

    fun isSamsung(): Boolean {
        val brand = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase(Locale.US)
        return brand.contains("samsung")
    }

    /**
     * Opens OPPO / OnePlus ColorOS Auto-Start (自启动管理) page, with safe multi-version fallback
     * covering ColorOS 13/14/15 (com.oplus.*) and older ColorOS (com.coloros.*).
     */
    fun openOemAutoStartSettings(context: Context): Boolean {
        val candidates = listOf(
            // ColorOS 13 / 14 / 15 (OnePlus 13, OPPO Find X8, etc.)
            ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.oplus.safecenter", "com.oplus.safecenter.startupapp.StartupAppListActivity"),
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
            ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
            ComponentName("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"),
            ComponentName("com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity")
        )

        for (cn in candidates) {
            try {
                val intent = Intent().apply {
                    component = cn
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                return true
            } catch (_: Exception) {
            }
        }

        // Fallback: open App Details page where ColorOS shows "耗电管理 -> 允许自启动 & 允许后台活动"
        return try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }
}
