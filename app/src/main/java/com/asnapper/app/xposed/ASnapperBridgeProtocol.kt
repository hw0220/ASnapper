package com.asnapper.app.xposed

/**
 * Shared Binder wire protocol & RemotePreferences contract between the ASnapper app and the
 * LSPosed API 102 module injected into `system_server`.
 */
object ASnapperBridgeProtocol {
    const val MODULE_PACKAGE = "com.asnapper.app"
    const val FOREGROUND_SERVICE_CLASS = "com.asnapper.app.service.ASnapperForegroundService"
    const val TRAMPOLINE_ACTIVITY_CLASS = "com.asnapper.app.service.CornerCaptureActivity"
    const val ACTION_CORNER_SWIPE_CAPTURE = "com.asnapper.app.ACTION_CORNER_SWIPE_CAPTURE"

    const val WINDOW_SERVICE_NAME = "window"
    const val BRIDGE_DESCRIPTOR = "com.asnapper.app.IASnapperLSPosedBridge"

    /**
     * Custom transaction code within IBinder.FIRST_CALL_TRANSACTION..LAST_CALL_TRANSACTION
     * ('A' 'S' 'N'), guarded by [BRIDGE_DESCRIPTOR] interface token verification so it can
     * never collide with stock or OEM WindowManagerService transactions.
     */
    const val TRANSACTION_CODE = 0x0041534E

    const val PROTOCOL_VERSION = 3

    const val CMD_PING = 1
    const val CMD_CAPTURE = 2
    const val CMD_COLLAPSE_SHADE = 3
    const val CMD_UPDATE_GESTURE_CONFIG = 4
    const val CMD_ACK_CORNER_SWIPE = 5

    const val STATUS_OK = 0
    const val STATUS_ERROR = 1

    const val TRANSFER_HARDWARE_BUFFER = 1
    const val TRANSFER_SHARED_MEMORY = 2

    // Shared RemotePreferences group & RemoteFile fallback (persisted by LSPosed across reboots)
    const val REMOTE_PREFS_GROUP = "asnapper_gesture"
    const val REMOTE_CONFIG_FILE = "asnapper_gesture.cfg"
    const val KEY_CORNER_ENABLED = "corner_swipe_enabled"
    const val KEY_CORNER_MODE = "corner_swipe_mode"
    const val KEY_CORNER_ZONE_DP = "corner_zone_size_dp"
    const val KEY_CORNER_DISTANCE_DP = "corner_swipe_distance_dp"

    const val CORNER_BOTH = 0
    const val CORNER_LEFT = 1
    const val CORNER_RIGHT = 2

    const val DEFAULT_CORNER_ENABLED = true
    const val DEFAULT_CORNER_MODE = CORNER_BOTH
    const val DEFAULT_CORNER_ZONE_DP = 56
    const val DEFAULT_CORNER_DISTANCE_DP = 64

    const val MIN_CORNER_ZONE_DP = 24
    const val MAX_CORNER_ZONE_DP = 120
    const val MIN_CORNER_DISTANCE_DP = 32
    const val MAX_CORNER_DISTANCE_DP = 140
}
