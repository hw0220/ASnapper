package com.pinsnap.app.xposed

/**
 * Shared Binder wire protocol between the PinSnap app and the LSPosed API 102 module
 * injected into `system_server` (`WindowManagerService.onTransact`).
 */
object PinSnapBridgeProtocol {
    const val MODULE_PACKAGE = "com.pinsnap.app"
    const val WINDOW_SERVICE_NAME = "window"
    const val BRIDGE_DESCRIPTOR = "com.pinsnap.app.IPinSnapLSPosedBridge"

    /**
     * Custom transaction code within IBinder.FIRST_CALL_TRANSACTION..LAST_CALL_TRANSACTION
     * ('P' 'S' 'N'), guarded by [BRIDGE_DESCRIPTOR] interface token verification so it can
     * never collide with stock or OEM WindowManagerService transactions.
     */
    const val TRANSACTION_CODE = 0x0050534E

    const val PROTOCOL_VERSION = 1

    const val CMD_PING = 1
    const val CMD_CAPTURE = 2
    const val CMD_COLLAPSE_SHADE = 3

    const val STATUS_OK = 0
    const val STATUS_ERROR = 1

    const val TRANSFER_HARDWARE_BUFFER = 1
    const val TRANSFER_SHARED_MEMORY = 2
}
