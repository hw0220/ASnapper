package com.asnapper.app.xposed

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.IInterface
import android.os.Looper
import android.os.Parcel
import android.os.Parcelable
import android.os.SharedMemory
import android.view.Display
import java.util.concurrent.Executors

/**
 * Client-side Binder bridge from the ASnapper app process to [ASnapperXposedModule]
 * running inside `system_server`.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
object LSPosedBridgeClient {

    data class BridgeInfo(
        val protocolVersion: Int,
        val apiVersion: Int,
        val generation: Int,
        val frameworkName: String,
        val frameworkVersion: String,
        val frameworkVersionCode: Long,
        val lastRoute: String,
        val pointerHookInstalled: Boolean = false,
        val colorOsBypassHookCount: Int = 0,
        val cornerTriggerCount: Int = 0,
        val lastWakeStatus: String = "旧版协议（建议热重载）"
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ASnapper-LSPosedBridge").apply { isDaemon = true }
    }

    @Volatile
    private var cachedWmBinder: IBinder? = null

    private fun getWindowServiceBinder(): IBinder? {
        cachedWmBinder?.takeIf { it.isBinderAlive }?.let { return it }

        val binder = try {
            val sm = Class.forName("android.os.ServiceManager")
            sm.getMethod("getService", String::class.java)
                .invoke(null, ASnapperBridgeProtocol.WINDOW_SERVICE_NAME) as? IBinder
        } catch (_: Throwable) {
            null
        } ?: try {
            val wmg = Class.forName("android.view.WindowManagerGlobal")
            val wm = wmg.getMethod("getWindowManagerService").invoke(null) as? IInterface
            wm?.asBinder()
        } catch (_: Throwable) {
            null
        }

        if (binder != null) {
            cachedWmBinder = binder
        }
        return binder
    }

    /**
     * Synchronously probes the `system_server` hook. Returns [BridgeInfo] when our LSPosed
     * API 102 module is actively injected in `system_server`, or `null` otherwise.
     */
    fun ping(): BridgeInfo? {
        val binder = getWindowServiceBinder() ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(ASnapperBridgeProtocol.BRIDGE_DESCRIPTOR)
            data.writeInt(ASnapperBridgeProtocol.CMD_PING)
            val handled = binder.transact(ASnapperBridgeProtocol.TRANSACTION_CODE, data, reply, 0)
            if (!handled) return null
            reply.readException()
            val protocolVersion = reply.readInt()
            if (protocolVersion < 2 || protocolVersion > ASnapperBridgeProtocol.PROTOCOL_VERSION) return null
            val apiVersion = reply.readInt()
            val generation = reply.readInt()
            val frameworkName = reply.readString().orEmpty()
            val frameworkVersion = reply.readString().orEmpty()
            val frameworkVersionCode = reply.readLong()
            val lastRoute = reply.readString().orEmpty()

            var pointerHook = false
            var colorOsHooks = 0
            var cornerTriggers = 0
            var wakeStatus = "旧版协议（建议热重载）"
            if (protocolVersion >= 3 && reply.dataAvail() > 0) {
                pointerHook = reply.readInt() != 0
                colorOsHooks = reply.readInt()
                cornerTriggers = reply.readInt()
                wakeStatus = reply.readString().orEmpty().ifEmpty { "待命" }
            }

            BridgeInfo(
                protocolVersion = protocolVersion,
                apiVersion = apiVersion,
                generation = generation,
                frameworkName = frameworkName,
                frameworkVersion = frameworkVersion,
                frameworkVersionCode = frameworkVersionCode,
                lastRoute = lastRoute,
                pointerHookInstalled = pointerHook,
                colorOsBypassHookCount = colorOsHooks,
                cornerTriggerCount = cornerTriggers,
                lastWakeStatus = wakeStatus
            )
        } catch (_: Throwable) {
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun isBridgeActive(): Boolean = ping() != null

    /**
     * Requests `system_server` to collapse the notification shade / Quick Settings panel.
     */
    fun dismissNotificationShadeAsync() {
        ioExecutor.execute {
            val binder = getWindowServiceBinder() ?: return@execute
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(ASnapperBridgeProtocol.BRIDGE_DESCRIPTOR)
                data.writeInt(ASnapperBridgeProtocol.CMD_COLLAPSE_SHADE)
                binder.transact(ASnapperBridgeProtocol.TRANSACTION_CODE, data, reply, 0)
                reply.readException()
            } catch (_: Throwable) {
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    /**
     * Notifies `system_server` that the ASnapper app received the corner-swipe wakeup, cancelling
     * the trampoline Activity fallback timer.
     */
    fun ackCornerSwipeAsync() {
        ioExecutor.execute {
            val binder = getWindowServiceBinder() ?: return@execute
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(ASnapperBridgeProtocol.BRIDGE_DESCRIPTOR)
                data.writeInt(ASnapperBridgeProtocol.CMD_ACK_CORNER_SWIPE)
                binder.transact(ASnapperBridgeProtocol.TRANSACTION_CODE, data, reply, 0)
                reply.readException()
            } catch (_: Throwable) {
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    /**
     * Pushes the latest bottom-corner inward swipe settings directly to `system_server`
     * so changes take effect immediately without waiting for RemotePreferences propagation.
     */
    fun syncGestureConfig(
        enabled: Boolean,
        cornerMode: Int,
        zoneSizeDp: Int,
        swipeDistanceDp: Int
    ) {
        ioExecutor.execute {
            val binder = getWindowServiceBinder() ?: return@execute
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(ASnapperBridgeProtocol.BRIDGE_DESCRIPTOR)
                data.writeInt(ASnapperBridgeProtocol.CMD_UPDATE_GESTURE_CONFIG)
                data.writeInt(if (enabled) 1 else 0)
                data.writeInt(cornerMode)
                data.writeInt(zoneSizeDp)
                data.writeInt(swipeDistanceDp)
                binder.transact(ASnapperBridgeProtocol.TRANSACTION_CODE, data, reply, 0)
                reply.readException()
            } catch (_: Throwable) {
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    /**
     * Captures the full display asynchronously via the LSPosed `system_server` bridge and delivers
     * a software ARGB_8888 [Bitmap] on the main thread.
     */
    fun captureFullScreen(
        displayId: Int = Display.DEFAULT_DISPLAY,
        captureSecureLayers: Boolean = true,
        onSuccess: (Bitmap) -> Unit,
        onError: (String) -> Unit
    ) {
        ioExecutor.execute {
            val binder = getWindowServiceBinder()
            if (binder == null) {
                mainHandler.post { onError("无法连接到系统窗口服务 (WindowManagerService)") }
                return@execute
            }

            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(ASnapperBridgeProtocol.BRIDGE_DESCRIPTOR)
                data.writeInt(ASnapperBridgeProtocol.CMD_CAPTURE)
                data.writeInt(displayId)
                data.writeInt(if (captureSecureLayers) 1 else 0)

                val handled = binder.transact(ASnapperBridgeProtocol.TRANSACTION_CODE, data, reply, 0)
                if (!handled) {
                    mainHandler.post {
                        onError("LSPosed 模块未在 system_server 中激活，请在 LSPosed 中启用并重启一次")
                    }
                    return@execute
                }

                reply.readException()
                val status = reply.readInt()
                if (status != ASnapperBridgeProtocol.STATUS_OK) {
                    val errMsg = reply.readString() ?: "系统截屏失败（未知原因）"
                    mainHandler.post { onError(errMsg) }
                    return@execute
                }

                val bitmap = when (val transferType = reply.readInt()) {
                    ASnapperBridgeProtocol.TRANSFER_HARDWARE_BUFFER -> decodeHardwareBuffer(reply)
                    ASnapperBridgeProtocol.TRANSFER_SHARED_MEMORY -> decodeSharedMemory(reply)
                    else -> null
                }

                if (bitmap == null) {
                    mainHandler.post { onError("截图缓冲区转换失败，请重试") }
                } else {
                    mainHandler.post { onSuccess(bitmap) }
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    onError("LSPosed 截屏调用异常：${t.localizedMessage ?: t.javaClass.simpleName}")
                }
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    private fun decodeHardwareBuffer(reply: Parcel): Bitmap? {
        val hwBuf = readParcelableCompat(reply, HardwareBuffer::class.java) ?: return null
        val colorSpaceId = reply.readInt()
        return try {
            val colorSpace = resolveColorSpace(colorSpaceId)
            val hwBitmap = Bitmap.wrapHardwareBuffer(hwBuf, colorSpace) ?: return null
            try {
                hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
            } finally {
                hwBitmap.recycle()
            }
        } finally {
            try {
                hwBuf.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun decodeSharedMemory(reply: Parcel): Bitmap? {
        val shm = readParcelableCompat(reply, SharedMemory::class.java) ?: return null
        val width = reply.readInt()
        val height = reply.readInt()
        if (width <= 0 || height <= 0) {
            shm.close()
            return null
        }
        return try {
            val mapping = shm.mapReadOnly()
            try {
                val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bmp.copyPixelsFromBuffer(mapping)
                bmp
            } finally {
                SharedMemory.unmap(mapping)
            }
        } finally {
            try {
                shm.close()
            } catch (_: Throwable) {
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun <T : Parcelable> readParcelableCompat(parcel: Parcel, clazz: Class<T>): T? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            parcel.readParcelable(clazz.classLoader, clazz)
        } else {
            parcel.readParcelable(clazz.classLoader)
        }
    }

    private fun resolveColorSpace(colorSpaceId: Int): ColorSpace {
        for (named in ColorSpace.Named.values()) {
            val cs = ColorSpace.get(named)
            if (cs.id == colorSpaceId) {
                return cs
            }
        }
        return ColorSpace.get(ColorSpace.Named.SRGB)
    }
}
