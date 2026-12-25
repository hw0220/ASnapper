package com.pinsnap.app.xposed

import android.content.Context
import android.graphics.Bitmap
import android.os.Binder
import android.os.Bundle
import android.os.Parcel
import android.os.SharedMemory
import android.system.OsConstants
import android.util.Log
import android.view.Display
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.lang.reflect.Method

/**
 * PinSnap Modern Xposed Module Entry (libxposed API 102).
 *
 * Scope: `system` (system_server).
 * - Exposes a UID-verified Binder bridge on `WindowManagerService.onTransact` so the PinSnap app
 *   can capture full-screen frames (including optional FLAG_SECURE layers) and collapse the status
 *   bar shade without requiring an AccessibilityService.
 * - Supports libxposed API 102 Hot Reload (`onHotReloading` / `onHotReloaded` + atomic
 *   `HookHandle.replaceHook`) so module updates apply to `system_server` without rebooting.
 */
class PinSnapXposedModule : XposedModule() {

    @Volatile
    private var moduleGeneration: Int = 1

    @Volatile
    private var systemClassLoader: ClassLoader? = null

    @Volatile
    private var wmsHookHandle: XposedInterface.HookHandle? = null

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        if (!param.isSystemServer) {
            // Only operate inside system_server; detach immediately from any other process (API 102).
            detach()
            return
        }
        log(
            Log.INFO,
            TAG,
            "PinSnap loaded in system_server: framework=$frameworkName $frameworkVersion($frameworkVersionCode), api=$apiVersion"
        )
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        systemClassLoader = param.classLoader
        installWmsTransactHook(param.classLoader, oldHandle = null)
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        // Transfer only classloader-neutral primitive state to the next module generation.
        val state = Bundle().apply {
            putInt(STATE_GENERATION, moduleGeneration)
        }
        param.setSavedInstanceState(state)
        log(Log.INFO, TAG, "PinSnap hot-reloading from generation $moduleGeneration")
        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        if (!param.isSystemServer) {
            param.oldHookHandles.forEach { it.unhook() }
            detach()
            return
        }

        val prevState = param.savedInstanceState as? Bundle
        val prevGen = prevState?.getInt(STATE_GENERATION, 1) ?: 1
        moduleGeneration = prevGen + 1

        var replaced = false
        for (oldHandle in param.oldHookHandles) {
            if (oldHandle.id == HOOK_ID_WMS_TRANSACT) {
                try {
                    val targetClass = oldHandle.executable.declaringClass
                    systemClassLoader = targetClass.classLoader
                    wmsHookHandle = oldHandle.replaceHook(createWmsTransactHooker())
                    replaced = true
                    log(
                        Log.INFO,
                        TAG,
                        "PinSnap hot-reloaded to generation $moduleGeneration (atomic replaceHook)"
                    )
                } catch (t: Throwable) {
                    log(Log.ERROR, TAG, "Failed to replace WMS hook during hot reload", t)
                    oldHandle.unhook()
                }
            } else {
                oldHandle.unhook()
            }
        }

        if (!replaced) {
            val cl = systemClassLoader ?: Thread.currentThread().contextClassLoader
            if (cl != null) {
                installWmsTransactHook(cl, oldHandle = null)
            }
        }
    }

    private fun installWmsTransactHook(
        classLoader: ClassLoader,
        oldHandle: XposedInterface.HookHandle?
    ) {
        try {
            val wmsClass = Class.forName(WMS_CLASS_NAME, false, classLoader)
            val onTransact = findOnTransactMethod(wmsClass)
            if (onTransact == null) {
                log(Log.ERROR, TAG, "Could not locate WindowManagerService.onTransact")
                return
            }

            val hooker = createWmsTransactHooker()
            wmsHookHandle = if (oldHandle != null) {
                oldHandle.replaceHook(hooker)
            } else {
                hook(onTransact)
                    .setId(HOOK_ID_WMS_TRANSACT)
                    .setPriority(XposedInterface.PRIORITY_HIGHEST)
                    .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                    .intercept(hooker)
            }
            log(
                Log.INFO,
                TAG,
                "Installed WMS transact bridge hook on ${onTransact.declaringClass.name}#onTransact (gen=$moduleGeneration)"
            )
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "Failed to install WMS transact bridge hook", t)
        }
    }

    private fun createWmsTransactHooker(): XposedInterface.Hooker = XposedInterface.Hooker { chain ->
        val code = chain.getArg(0) as? Int
        if (code != PinSnapBridgeProtocol.TRANSACTION_CODE) {
            return@Hooker chain.proceed()
        }

        val wms = chain.thisObject ?: return@Hooker chain.proceed()
        if (!wms.javaClass.name.contains("WindowManagerService")) {
            return@Hooker chain.proceed()
        }

        val data = chain.getArg(1) as? Parcel ?: return@Hooker chain.proceed()
        val reply = chain.getArg(2) as? Parcel ?: return@Hooker chain.proceed()

        val originalPos = data.dataPosition()
        try {
            data.enforceInterface(PinSnapBridgeProtocol.BRIDGE_DESCRIPTOR)
        } catch (_: SecurityException) {
            // Not our descriptor; rewind parcel and pass through untouched.
            data.setDataPosition(originalPos)
            return@Hooker chain.proceed()
        }

        val callingUid = Binder.getCallingUid()
        val context = extractWmsContext(wms)
        if (!isAuthorizedCaller(context, callingUid)) {
            log(Log.WARN, TAG, "Rejected unauthorized PinSnap bridge call from uid=$callingUid")
            reply.writeNoException()
            reply.writeInt(PinSnapBridgeProtocol.STATUS_ERROR)
            reply.writeString("Unauthorized caller uid=$callingUid")
            return@Hooker true
        }

        val cmd = data.readInt()
        val identity = Binder.clearCallingIdentity()
        try {
            when (cmd) {
                PinSnapBridgeProtocol.CMD_PING -> handlePing(reply)
                PinSnapBridgeProtocol.CMD_CAPTURE -> {
                    val displayId = data.readInt()
                    val captureSecure = data.readInt() != 0
                    handleCapture(wms, context, displayId, captureSecure, reply)
                }
                PinSnapBridgeProtocol.CMD_COLLAPSE_SHADE -> handleCollapseShade(wms, reply)
                else -> {
                    reply.writeNoException()
                    reply.writeInt(PinSnapBridgeProtocol.STATUS_ERROR)
                    reply.writeString("Unknown bridge command: $cmd")
                }
            }
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "Bridge command $cmd failed", t)
            reply.setDataPosition(0)
            reply.writeNoException()
            reply.writeInt(PinSnapBridgeProtocol.STATUS_ERROR)
            reply.writeString(t.message ?: t.javaClass.simpleName)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
        true
    }

    private fun handlePing(reply: Parcel) {
        reply.writeNoException()
        reply.writeInt(PinSnapBridgeProtocol.PROTOCOL_VERSION)
        reply.writeInt(apiVersion)
        reply.writeInt(moduleGeneration)
        reply.writeString(frameworkName)
        reply.writeString(frameworkVersion)
        reply.writeLong(frameworkVersionCode)
        reply.writeString(SystemScreenCapturer.lastSucceededRoute)
    }

    private fun handleCapture(
        wms: Any,
        context: Context?,
        displayId: Int,
        captureSecure: Boolean,
        reply: Parcel
    ) {
        val targetDisplayId = if (displayId >= 0) displayId else Display.DEFAULT_DISPLAY
        val output = SystemScreenCapturer.captureDisplay(
            wms = wms,
            context = context,
            displayId = targetDisplayId,
            captureSecureLayers = captureSecure
        )

        when (output) {
            is SystemScreenCapturer.CaptureOutput.HardwareBufferResult -> {
                try {
                    reply.writeNoException()
                    reply.writeInt(PinSnapBridgeProtocol.STATUS_OK)
                    reply.writeInt(PinSnapBridgeProtocol.TRANSFER_HARDWARE_BUFFER)
                    reply.writeParcelable(output.buffer, 0)
                    reply.writeInt(output.colorSpaceId)
                } finally {
                    try {
                        output.buffer.close()
                    } catch (_: Throwable) {
                    }
                }
            }

            is SystemScreenCapturer.CaptureOutput.BitmapResult -> {
                val bmp = if (output.bitmap.config == Bitmap.Config.ARGB_8888) {
                    output.bitmap
                } else {
                    output.bitmap.copy(Bitmap.Config.ARGB_8888, false).also {
                        output.bitmap.recycle()
                    }
                }
                var shm: SharedMemory? = null
                try {
                    val byteCount = bmp.allocationByteCount
                    shm = SharedMemory.create("pinsnap_cap", byteCount)
                    val mapping = shm.mapReadWrite()
                    try {
                        bmp.copyPixelsToBuffer(mapping)
                    } finally {
                        SharedMemory.unmap(mapping)
                    }
                    shm.setProtect(OsConstants.PROT_READ)

                    reply.writeNoException()
                    reply.writeInt(PinSnapBridgeProtocol.STATUS_OK)
                    reply.writeInt(PinSnapBridgeProtocol.TRANSFER_SHARED_MEMORY)
                    reply.writeParcelable(shm, 0)
                    reply.writeInt(bmp.width)
                    reply.writeInt(bmp.height)
                    reply.writeInt(bmp.rowBytes)
                } finally {
                    try {
                        shm?.close()
                    } catch (_: Throwable) {
                    }
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }

            is SystemScreenCapturer.CaptureOutput.ErrorResult -> {
                reply.writeNoException()
                reply.writeInt(PinSnapBridgeProtocol.STATUS_ERROR)
                reply.writeString(output.message)
            }
        }
    }

    private fun handleCollapseShade(wms: Any, reply: Parcel) {
        val cl = systemClassLoader ?: wms.javaClass.classLoader ?: ClassLoader.getSystemClassLoader()
        val ok = SystemScreenCapturer.collapseNotificationShade(cl)
        reply.writeNoException()
        reply.writeInt(if (ok) 1 else 0)
    }

    private fun isAuthorizedCaller(context: Context?, callingUid: Int): Boolean {
        val identity = Binder.clearCallingIdentity()
        return try {
            val pm = context?.packageManager ?: return false
            val pkgs = pm.getPackagesForUid(callingUid) ?: return false
            pkgs.any { it == PinSnapBridgeProtocol.MODULE_PACKAGE }
        } catch (_: Throwable) {
            false
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun extractWmsContext(wms: Any): Context? {
        var cur: Class<*>? = wms.javaClass
        while (cur != null && cur != Any::class.java) {
            try {
                val field = cur.getDeclaredField("mContext")
                field.isAccessible = true
                val ctx = field.get(wms) as? Context
                if (ctx != null) return ctx
            } catch (_: Throwable) {
            }
            cur = cur.superclass
        }
        return null
    }

    private fun findOnTransactMethod(startClass: Class<*>): Method? {
        var cur: Class<*>? = startClass
        while (cur != null && cur != Any::class.java) {
            try {
                return cur.getDeclaredMethod(
                    "onTransact",
                    Int::class.javaPrimitiveType,
                    Parcel::class.java,
                    Parcel::class.java,
                    Int::class.javaPrimitiveType
                )
            } catch (_: NoSuchMethodException) {
                cur = cur.superclass
            }
        }
        return null
    }

    companion object {
        private const val TAG = "PinSnapXposed"
        private const val WMS_CLASS_NAME = "com.android.server.wm.WindowManagerService"
        private const val HOOK_ID_WMS_TRANSACT = "pinsnap_wms_transact"
        private const val STATE_GENERATION = "generation"
    }
}
