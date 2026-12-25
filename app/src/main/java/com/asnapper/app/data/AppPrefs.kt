package com.asnapper.app.data

import android.content.Context
import android.content.SharedPreferences
import com.asnapper.app.xposed.ASnapperBridgeProtocol

class AppPrefs(context: Context) {
    private val sp: SharedPreferences =
        context.getSharedPreferences("asnapper_prefs", Context.MODE_PRIVATE)

    var autoStartOnBoot: Boolean
        get() = sp.getBoolean(KEY_AUTO_START_BOOT, true)
        set(value) = sp.edit().putBoolean(KEY_AUTO_START_BOOT, value).apply()

    /** Enable passive bottom-left / bottom-right inward corner swipe capture in system_server. */
    var cornerSwipeEnabled: Boolean
        get() = sp.getBoolean(
            ASnapperBridgeProtocol.KEY_CORNER_ENABLED,
            ASnapperBridgeProtocol.DEFAULT_CORNER_ENABLED
        )
        set(value) = sp.edit().putBoolean(ASnapperBridgeProtocol.KEY_CORNER_ENABLED, value).apply()

    /**
     * Active bottom corner mode:
     * 0 = CORNER_BOTH (左下角和右下角，默认)
     * 1 = CORNER_LEFT (仅左下角)
     * 2 = CORNER_RIGHT (仅右下角)
     */
    var cornerSwipeMode: Int
        get() = sp.getInt(
            ASnapperBridgeProtocol.KEY_CORNER_MODE,
            ASnapperBridgeProtocol.DEFAULT_CORNER_MODE
        ).coerceIn(ASnapperBridgeProtocol.CORNER_BOTH, ASnapperBridgeProtocol.CORNER_RIGHT)
        set(value) = sp.edit().putInt(
            ASnapperBridgeProtocol.KEY_CORNER_MODE,
            value.coerceIn(ASnapperBridgeProtocol.CORNER_BOTH, ASnapperBridgeProtocol.CORNER_RIGHT)
        ).apply()

    /** Bottom corner trigger zone width/height in dp (24 .. 120). Default 56dp. */
    var cornerZoneSizeDp: Int
        get() = sp.getInt(
            ASnapperBridgeProtocol.KEY_CORNER_ZONE_DP,
            ASnapperBridgeProtocol.DEFAULT_CORNER_ZONE_DP
        ).coerceIn(ASnapperBridgeProtocol.MIN_CORNER_ZONE_DP, ASnapperBridgeProtocol.MAX_CORNER_ZONE_DP)
        set(value) = sp.edit().putInt(
            ASnapperBridgeProtocol.KEY_CORNER_ZONE_DP,
            value.coerceIn(ASnapperBridgeProtocol.MIN_CORNER_ZONE_DP, ASnapperBridgeProtocol.MAX_CORNER_ZONE_DP)
        ).apply()

    /** Minimum diagonal inward swipe distance in dp to trigger capture (32 .. 140). Default 64dp. */
    var cornerSwipeDistanceDp: Int
        get() = sp.getInt(
            ASnapperBridgeProtocol.KEY_CORNER_DISTANCE_DP,
            ASnapperBridgeProtocol.DEFAULT_CORNER_DISTANCE_DP
        ).coerceIn(ASnapperBridgeProtocol.MIN_CORNER_DISTANCE_DP, ASnapperBridgeProtocol.MAX_CORNER_DISTANCE_DP)
        set(value) = sp.edit().putInt(
            ASnapperBridgeProtocol.KEY_CORNER_DISTANCE_DP,
            value.coerceIn(ASnapperBridgeProtocol.MIN_CORNER_DISTANCE_DP, ASnapperBridgeProtocol.MAX_CORNER_DISTANCE_DP)
        ).apply()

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

    /** Maximum number of temporary screenshot history records kept on disk (10 .. 200). Default 30. */
    var historyMaxCount: Int
        get() = sp.getInt(KEY_HISTORY_MAX_COUNT, DEFAULT_HISTORY_MAX)
            .coerceIn(MIN_HISTORY_MAX, MAX_HISTORY_MAX)
        set(value) = sp.edit().putInt(
            KEY_HISTORY_MAX_COUNT,
            value.coerceIn(MIN_HISTORY_MAX, MAX_HISTORY_MAX)
        ).apply()

    companion object {
        const val CORNER_BOTH = ASnapperBridgeProtocol.CORNER_BOTH
        const val CORNER_LEFT = ASnapperBridgeProtocol.CORNER_LEFT
        const val CORNER_RIGHT = ASnapperBridgeProtocol.CORNER_RIGHT

        const val MIN_HISTORY_MAX = 10
        const val MAX_HISTORY_MAX = 200
        const val DEFAULT_HISTORY_MAX = 30
        const val HISTORY_STEP = 5

        private const val KEY_AUTO_START_BOOT = "auto_start_boot"
        private const val KEY_AREA_CROP = "area_crop"
        private const val KEY_AUTO_SAVE = "auto_save"
        private const val KEY_CAPTURE_DELAY = "capture_delay"
        private const val KEY_SHAKE_CAPTURE = "shake_capture"
        private const val KEY_HIDE_PINS_CAPTURE = "hide_pins_capture"
        private const val KEY_CAPTURE_SECURE_LAYERS = "capture_secure_layers"
        private const val KEY_HISTORY_MAX_COUNT = "history_max_count"
    }
}
