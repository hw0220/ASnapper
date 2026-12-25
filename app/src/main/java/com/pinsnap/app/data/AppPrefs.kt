package com.pinsnap.app.data

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color

class AppPrefs(context: Context) {
    private val sp: SharedPreferences =
        context.getSharedPreferences("pinsnap_prefs", Context.MODE_PRIVATE)

    var autoStartOnBoot: Boolean
        get() = sp.getBoolean(KEY_AUTO_START_BOOT, true)
        set(value) = sp.edit().putBoolean(KEY_AUTO_START_BOOT, value).apply()

    var edgeHandleEnabled: Boolean
        get() = sp.getBoolean(KEY_EDGE_ENABLED, true)
        set(value) = sp.edit().putBoolean(KEY_EDGE_ENABLED, value).apply()

    /** Horizontal position across available screen width (0.0f = left edge .. 1.0f = right edge). */
    var edgeHandleXFraction: Float
        get() = sp.getFloat(KEY_EDGE_X_FRACTION, 1.0f)
        set(value) = sp.edit().putFloat(KEY_EDGE_X_FRACTION, value.coerceIn(0f, 1f)).apply()

    /** Vertical position across available screen height (0.04f .. 0.94f). Default 0.68f avoids Samsung Edge Panel. */
    var edgeHandleYFraction: Float
        get() = sp.getFloat(KEY_EDGE_Y_FRACTION, 0.68f)
        set(value) = sp.edit().putFloat(KEY_EDGE_Y_FRACTION, value.coerceIn(0.04f, 0.94f)).apply()

    /** Handle length in dp (36 .. 160). */
    var edgeHandleHeightDp: Int
        get() = sp.getInt(KEY_EDGE_HEIGHT_DP, 76)
        set(value) = sp.edit().putInt(KEY_EDGE_HEIGHT_DP, value.coerceIn(36, 160)).apply()

    /** Handle thickness/width in dp (4 .. 32). */
    var edgeHandleWidthDp: Int
        get() = sp.getInt(KEY_EDGE_WIDTH_DP, 8)
        set(value) = sp.edit().putInt(KEY_EDGE_WIDTH_DP, value.coerceIn(4, 32)).apply()

    /** Custom ARGB color for the handle. */
    var edgeHandleColor: Int
        get() = sp.getInt(KEY_EDGE_COLOR, Color.parseColor("#2563EB"))
        set(value) = sp.edit().putInt(KEY_EDGE_COLOR, value).apply()

    /** Fade handle after inactivity. */
    var edgeIdleFadeEnabled: Boolean
        get() = sp.getBoolean(KEY_EDGE_IDLE_FADE, true)
        set(value) = sp.edit().putBoolean(KEY_EDGE_IDLE_FADE, value).apply()

    /** Active transparency percentage (0 = opaque .. 80 = 80% transparent). Default 12%. */
    var edgeActiveTransparencyPct: Int
        get() = sp.getInt(KEY_EDGE_ACTIVE_TRANS, 12)
        set(value) = sp.edit().putInt(KEY_EDGE_ACTIVE_TRANS, value.coerceIn(0, 80)).apply()

    /** Idle transparency percentage (0 = opaque .. 100 = completely invisible). Default 80%. */
    var edgeIdleTransparencyPct: Int
        get() = sp.getInt(KEY_EDGE_IDLE_TRANS, 80)
        set(value) = sp.edit().putInt(KEY_EDGE_IDLE_TRANS, value.coerceIn(0, 100)).apply()

    /** Seconds of inactivity before fading to idle transparency (1 .. 60). Default 10s. */
    var edgeIdleDelaySec: Int
        get() = sp.getInt(KEY_EDGE_IDLE_DELAY_SEC, 10)
        set(value) = sp.edit().putInt(KEY_EDGE_IDLE_DELAY_SEC, value.coerceIn(1, 60)).apply()

    /**
     * Edge handle trigger mode:
     * 0 = TRIGGER_BOTH (点击和滑动，默认)
     * 1 = TRIGGER_TAP (仅点击)
     * 2 = TRIGGER_SWIPE (仅滑动)
     */
    var edgeTriggerMode: Int
        get() {
            if (sp.contains(KEY_EDGE_TRIGGER_MODE)) {
                return sp.getInt(KEY_EDGE_TRIGGER_MODE, TRIGGER_BOTH).coerceIn(0, 2)
            }
            // Migrate legacy boolean cleanly
            return if (sp.getBoolean(KEY_EDGE_TAP, true)) TRIGGER_BOTH else TRIGGER_SWIPE
        }
        set(value) = sp.edit().putInt(KEY_EDGE_TRIGGER_MODE, value.coerceIn(0, 2)).apply()

    var areaCropEnabled: Boolean
        get() = sp.getBoolean(KEY_AREA_CROP, true)
        set(value) = sp.edit().putBoolean(KEY_AREA_CROP, value).apply()

    var autoSaveToGallery: Boolean
        get() = sp.getBoolean(KEY_AUTO_SAVE, false)
        set(value) = sp.edit().putBoolean(KEY_AUTO_SAVE, value).apply()

    var captureDelaySec: Int
        get() = sp.getInt(KEY_CAPTURE_DELAY, 0)
        set(value) = sp.edit().putInt(KEY_CAPTURE_DELAY, value).apply()

    var shakeToCapture: Boolean
        get() = sp.getBoolean(KEY_SHAKE_CAPTURE, false)
        set(value) = sp.edit().putBoolean(KEY_SHAKE_CAPTURE, value).apply()

    var hidePinsDuringCapture: Boolean
        get() = sp.getBoolean(KEY_HIDE_PINS_CAPTURE, false)
        set(value) = sp.edit().putBoolean(KEY_HIDE_PINS_CAPTURE, value).apply()

    /** Allow capturing FLAG_SECURE protected windows via LSPosed system_server hook. Default true. */
    var captureSecureLayers: Boolean
        get() = sp.getBoolean(KEY_CAPTURE_SECURE_LAYERS, true)
        set(value) = sp.edit().putBoolean(KEY_CAPTURE_SECURE_LAYERS, value).apply()

    companion object {
        const val TRIGGER_BOTH = 0
        const val TRIGGER_TAP = 1
        const val TRIGGER_SWIPE = 2

        private const val KEY_AUTO_START_BOOT = "auto_start_boot"
        private const val KEY_EDGE_ENABLED = "edge_enabled"
        private const val KEY_EDGE_X_FRACTION = "edge_x_fraction"
        private const val KEY_EDGE_Y_FRACTION = "edge_y_fraction"
        private const val KEY_EDGE_HEIGHT_DP = "edge_height_dp"
        private const val KEY_EDGE_WIDTH_DP = "edge_width_dp"
        private const val KEY_EDGE_COLOR = "edge_color"
        private const val KEY_EDGE_IDLE_FADE = "edge_idle_fade"
        private const val KEY_EDGE_ACTIVE_TRANS = "edge_active_trans_pct"
        private const val KEY_EDGE_IDLE_TRANS = "edge_idle_trans_pct"
        private const val KEY_EDGE_IDLE_DELAY_SEC = "edge_idle_delay_sec"
        private const val KEY_EDGE_TAP = "edge_tap"
        private const val KEY_EDGE_TRIGGER_MODE = "edge_trigger_mode"
        private const val KEY_AREA_CROP = "area_crop"
        private const val KEY_AUTO_SAVE = "auto_save"
        private const val KEY_CAPTURE_DELAY = "capture_delay"
        private const val KEY_SHAKE_CAPTURE = "shake_capture"
        private const val KEY_HIDE_PINS_CAPTURE = "hide_pins_capture"
        private const val KEY_CAPTURE_SECURE_LAYERS = "capture_secure_layers"
    }
}
