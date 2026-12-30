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

    /** Enable passive global two-finger swipe-down capture from anywhere on screen in system_server. */
    var twoFingerSwipeEnabled: Boolean
        get() = sp.getBoolean(
            ASnapperBridgeProtocol.KEY_TWO_FINGER_ENABLED,
            ASnapperBridgeProtocol.DEFAULT_TWO_FINGER_ENABLED
        )
        set(value) = sp.edit().putBoolean(ASnapperBridgeProtocol.KEY_TWO_FINGER_ENABLED, value).apply()

    /** Minimum two-finger downward swipe distance in dp to trigger capture (40 .. 200). Default 90dp. */
    var twoFingerSwipeDistanceDp: Int
        get() = sp.getInt(
            ASnapperBridgeProtocol.KEY_TWO_FINGER_DISTANCE_DP,
            ASnapperBridgeProtocol.DEFAULT_TWO_FINGER_DISTANCE_DP
        ).coerceIn(
            ASnapperBridgeProtocol.MIN_TWO_FINGER_DISTANCE_DP,
            ASnapperBridgeProtocol.MAX_TWO_FINGER_DISTANCE_DP
        )
        set(value) = sp.edit().putInt(
            ASnapperBridgeProtocol.KEY_TWO_FINGER_DISTANCE_DP,
            value.coerceIn(
                ASnapperBridgeProtocol.MIN_TWO_FINGER_DISTANCE_DP,
                ASnapperBridgeProtocol.MAX_TWO_FINGER_DISTANCE_DP
            )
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

    /** Whether to draw a custom watermark when sharing images. Default false. */
    var shareWatermarkEnabled: Boolean
        get() = sp.getBoolean(KEY_SHARE_WATERMARK_ENABLED, false)
        set(value) = sp.edit().putBoolean(KEY_SHARE_WATERMARK_ENABLED, value).apply()

    /** Share watermark level: 0 = single, 1 = diagonal, 2 = dense. Default 0. */
    var shareWatermarkLevel: Int
        get() = sp.getInt(KEY_SHARE_WATERMARK_LEVEL, WATERMARK_SINGLE)
            .coerceIn(WATERMARK_SINGLE, WATERMARK_DENSE)
        set(value) = sp.edit().putInt(
            KEY_SHARE_WATERMARK_LEVEL,
            value.coerceIn(WATERMARK_SINGLE, WATERMARK_DENSE)
        ).apply()

    /** Custom text rendered on shared images when shareWatermarkEnabled is true. */
    var shareWatermarkText: String
        get() = sp.getString(KEY_SHARE_WATERMARK_TEXT, DEFAULT_WATERMARK_TEXT) ?: DEFAULT_WATERMARK_TEXT
        set(value) = sp.edit().putString(KEY_SHARE_WATERMARK_TEXT, value).apply()

    /** Selected default translator app package for OCR floating capsule (empty = web fallback). */
    var ocrTranslatePackage: String
        get() = sp.getString(KEY_OCR_TRANSLATE_PKG, "") ?: ""
        set(value) = sp.edit().putString(KEY_OCR_TRANSLATE_PKG, value).apply()

    /** Optional exact Activity class name for the selected translator app (zero-popup direct launch). */
    var ocrTranslateActivity: String
        get() = sp.getString(KEY_OCR_TRANSLATE_ACT, "") ?: ""
        set(value) = sp.edit().putString(KEY_OCR_TRANSLATE_ACT, value).apply()

    /** Preferred invocation action for translator app: translate / process_text / send / launch. */
    var ocrTranslateAction: String
        get() = sp.getString(KEY_OCR_TRANSLATE_ACTION, "") ?: ""
        set(value) = sp.edit().putString(KEY_OCR_TRANSLATE_ACTION, value).apply()

    /** Cached display label for the selected default translator app. */
    var ocrTranslateLabel: String
        get() = sp.getString(KEY_OCR_TRANSLATE_LABEL, "") ?: ""
        set(value) = sp.edit().putString(KEY_OCR_TRANSLATE_LABEL, value).apply()

    /** Selected default browser package for OCR search (empty = system default browser). */
    var ocrBrowserPackage: String
        get() = sp.getString(KEY_OCR_BROWSER_PKG, "") ?: ""
        set(value) = sp.edit().putString(KEY_OCR_BROWSER_PKG, value).apply()

    /** Cached display label for the selected default browser. */
    var ocrBrowserLabel: String
        get() = sp.getString(KEY_OCR_BROWSER_LABEL, "") ?: ""
        set(value) = sp.edit().putString(KEY_OCR_BROWSER_LABEL, value).apply()

    companion object {
        const val MIN_HISTORY_MAX = 10
        const val MAX_HISTORY_MAX = 200
        const val DEFAULT_HISTORY_MAX = 30
        const val HISTORY_STEP = 5

        const val WATERMARK_SINGLE = 0
        const val WATERMARK_DIAGONAL = 1
        const val WATERMARK_DENSE = 2
        const val DEFAULT_WATERMARK_TEXT = "ASnapper"

        const val TRANSLATE_ACTION_TRANSLATE = "translate"
        const val TRANSLATE_ACTION_PROCESS_TEXT = "process_text"
        const val TRANSLATE_ACTION_SEND = "send"
        const val TRANSLATE_ACTION_LAUNCH = "launch"

        private const val KEY_AUTO_START_BOOT = "auto_start_boot"
        private const val KEY_AREA_CROP = "area_crop"
        private const val KEY_AUTO_SAVE = "auto_save"
        private const val KEY_CAPTURE_DELAY = "capture_delay"
        private const val KEY_SHAKE_CAPTURE = "shake_capture"
        private const val KEY_HIDE_PINS_CAPTURE = "hide_pins_capture"
        private const val KEY_CAPTURE_SECURE_LAYERS = "capture_secure_layers"
        private const val KEY_HISTORY_MAX_COUNT = "history_max_count"
        private const val KEY_SHARE_WATERMARK_ENABLED = "share_watermark_enabled"
        private const val KEY_SHARE_WATERMARK_LEVEL = "share_watermark_level"
        private const val KEY_SHARE_WATERMARK_TEXT = "share_watermark_text"
        private const val KEY_OCR_TRANSLATE_PKG = "ocr_translate_pkg"
        private const val KEY_OCR_TRANSLATE_ACT = "ocr_translate_act"
        private const val KEY_OCR_TRANSLATE_ACTION = "ocr_translate_action"
        private const val KEY_OCR_TRANSLATE_LABEL = "ocr_translate_label"
        private const val KEY_OCR_BROWSER_PKG = "ocr_browser_pkg"
        private const val KEY_OCR_BROWSER_LABEL = "ocr_browser_label"
    }
}
