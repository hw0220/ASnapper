package com.asnapper.app.xposed

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Binder
import android.os.Bundle
import android.os.Parcel
import android.os.SharedMemory
import android.os.UserHandle
import android.system.OsConstants
import android.util.Log
import android.view.Display
import android.view.InputEvent
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.lang.reflect.Method
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * ASnapper Modern Xposed Module Entry (libxposed API 102).
 *
 * Scope: `system` (system_server).
 * - Hooks `WindowManagerService.onTransact` to expose a UID-verified Binder bridge for full-screen
 *   capture (including optional FLAG_SECURE layers), status-bar shade collapse, and live config sync.
 * - Hooks `PointerEventDispatcher.onInputEvent` to recognize bottom-left / bottom-right inward
 *   corner swipes immediately after device boot (zero visible overlay, wakes ASnapper on demand).
 * - Persists corner-swipe settings via libxposed RemotePreferences and supports API 102 Hot Reload.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
class ASnapperXposedModule : XposedModule() {

    @Volatile
    private var moduleGeneration: Int = 1

    @Volatile
    private var systemClassLoader: ClassLoader? = null

    @Volatile
    private var cachedSystemContext: Context? = null

    private val cornerSwipeDetector = CornerSwipeDetector()

    @Volatile
    private var remotePrefs: SharedPreferences? = null

    private val remotePrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { sp, _ ->
        applyRemotePrefs(sp)
    }

    @Volatile
    private var triggerExecutor: ExecutorService? = null

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        if (!param.isSystemServer) {
            // Only operate inside system_server; detach immediately from any other process (API 102).
            detach()
            return
        }
        ensureTriggerExecutor()
        initRemotePreferences()
        log(
            Log.INFO,
            TAG,
            "ASnapper loaded in system_server: framework=$frameworkName $frameworkVersion($frameworkVersionCode), api=$apiVersion"
        )
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        systemClassLoader = param.classLoader
        installWmsTransactHook(param.classLoader)
        installPointerEventHook(param.classLoader)
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        // Unregister external listener & stop module-owned threads before retiring this generation.
        try {
            remotePrefs?.unregisterOnSharedPreferenceChangeListener(remotePrefsListener)
        } catch (_: Throwable) {
        }
        remotePrefs = null

        try {
            triggerExecutor?.shutdownNow()
        } catch (_: Throwable) {
        }
        triggerExecutor = null

        val state = Bundle().apply {
            putInt(STATE_GENERATION, moduleGeneration)
            putBoolean(ASnapperBridgeProtocol.KEY_CORNER_ENABLED, cornerSwipeDetector.enabled)
            putInt(ASnapperBridgeProtocol.KEY_CORNER_MODE, cornerSwipeDetector.cornerMode)
            putInt(ASnapperBridgeProtocol.KEY_CORNER_ZONE_DP, cornerSwipeDetector.zoneSizeDp)
            putInt(ASnapperBridgeProtocol.KEY_CORNER_DISTANCE_DP, cornerSwipeDetector.swipeDistanceDp)
        }
        param.setSavedInstanceState(state)
        log(Log.INFO, TAG, "ASnapper hot-reloading from generation $moduleGeneration")
        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        if (!param.isSystemServer) {
            param.oldHookHandles.forEach { it.unhook() }
            detach()
            return
        }

        ensureTriggerExecutor()

        val prevState = param.savedInstanceState as? Bundle
        moduleGeneration = (prevState?.getInt(STATE_GENERATION, 1) ?: 1) + 1
        if (prevState != null) {
            cornerSwipeDetector.updateConfig(
                enabled = prevState.getBoolean(
                    ASnapperBridgeProtocol.KEY_CORNER_ENABLED,
                    ASnapperBridgeProtocol.DEFAULT_CORNER_ENABLED
                ),
                cornerMode = prevState.getInt(
                    ASnapperBridgeProtocol.KEY_CORNER_MODE,
                    ASnapperBridgeProtocol.DEFAULT_CORNER_MODE
                ),
                zoneSizeDp = prevState.getInt(
                    ASnapperBridgeProtocol.KEY_CORNER_ZONE_DP,
                    ASnapperBridgeProtocol.DEFAULT_CORNER_ZONE_DP
                ),
                swipeDistanceDp = prevState.getInt(
                    ASnapperBridgeProtocol.KEY_CORNER_DISTANCE_DP,
                    ASnapperBridgeProtocol.DEFAULT_CORNER_DISTANCE_DP
                )
            )
        }
        initRemotePreferences()

        var replacedWms = false
        var replacedPointer = false
        for (oldHandle in param.oldHookHandles) {
            when (oldHandle.id) {
                HOOK_ID_WMS_TRANSACT -> {
                    try {
                        systemClassLoader = oldHandle.executable.declaringClass.classLoader
                        oldHandle.replaceHook(createWmsTransactHooker())
                        replacedWms = true
                    } catch (t: Throwable) {
                        log(Log.ERROR, TAG, "Failed to replace WMS hook during hot reload", t)
                        oldHandle.unhook()
                    }
                }
                HOOK_ID_POINTER_EVENT -> {
                    try {
                        if (systemClassLoader == null) {
                            systemClassLoader = oldHandle.executable.declaringClass.classLoader
                        }
                        oldHandle.replaceHook(createPointerEventHooker())
                        replacedPointer = true
                    } catch (t: Throwable) {
                        log(Log.ERROR, TAG, "Failed to replace PointerEvent hook during hot reload", t)
                        oldHandle.unhook()
                    }
                }
                else -> oldHandle.unhook()
            }
        }

        val cl = systemClassLoader ?: Thread.currentThread().contextClassLoader
        if (cl != null) {
            if (!replacedWms) installWmsTransactHook(cl)
            if (!replacedPointer) installPointerEventHook(cl)
        }
        log(
            Log.INFO,
            TAG,
            "ASnapper hot-reloaded to generation $moduleGeneration (wms=$replacedWms, pointer=$replacedPointer)"
        )
    }

    private fun ensureTriggerExecutor() {
        if (triggerExecutor == null || triggerExecutor?.isShutdown == true) {
            triggerExecutor = Executors.newSingleThreadExecutor { r ->
                Thread(r, "ASnapper-CornerTrigger").apply { isDaemon = true }
            }
        }
    }

    private fun initRemotePreferences() {
        if ((frameworkProperties and XposedInterface.PROP_CAP_REMOTE) == 0L) return
        try {
            val sp = getRemotePreferences(ASnapperBridgeProtocol.REMOTE_PREFS_GROUP)
            remotePrefs = sp
            applyRemotePrefs(sp)
            sp.registerOnSharedPreferenceChangeListener(remotePrefsListener)
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "RemotePreferences unavailable, will rely on Binder config sync", t)
        }
    }

    private fun applyRemotePrefs(sp: SharedPreferences) {
        try {
            cornerSwipeDetector.updateConfig(
                enabled = sp.getBoolean(
                    ASnapperBridgeProtocol.KEY_CORNER_ENABLED,
                    ASnapperBridgeProtocol.DEFAULT_CORNER_ENABLED
                ),
                cornerMode = sp.getInt(
                    ASnapperBridgeProtocol.KEY_CORNER_MODE,
                    ASnapperBridgeProtocol.DEFAULT_CORNER_MODE
                ),
                zoneSizeDp = sp.getInt(
                    ASnapperBridgeProtocol.KEY_CORNER_ZONE_DP,
                    ASnapperBridgeProtocol.DEFAULT_CORNER_ZONE_DP
                ),
                swipeDistanceDp = sp.getInt(
                    ASnapperBridgeProtocol.KEY_CORNER_DISTANCE_DP,
                    ASnapperBridgeProtocol.DEFAULT_CORNER_DISTANCE_DP
                )
            )
        } catch (_: Throwable) {
        }
    }

    private fun installWmsTransactHook(classLoader: ClassLoader) {
        try {
            val wmsClass = Class.forName(WMS_CLASS_NAME, false, classLoader)
            val onTransact = findOnTransactMethod(wmsClass)
            if (onTransact == null) {
                log(Log.ERROR, TAG, "Could not locate WindowManagerService.onTransact")
                return
            }

            hook(onTransact)
                .setId(HOOK_ID_WMS_TRANSACT)
                .setPriority(XposedInterface.PRIORITY_HIGHEST)
                .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                .intercept(createWmsTransactHooker())
            log(
                Log.INFO,
                TAG,
                "Installed WMS transact bridge hook on ${onTransact.declaringClass.name}#onTransact (gen=$moduleGeneration)"
            )
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "Failed to install WMS transact bridge hook", t)
        }
    }

    private fun installPointerEventHook(classLoader: ClassLoader) {
        try {
            val dispatcherClass = Class.forName(POINTER_DISPATCHER_CLASS_NAME, false, classLoader)
            val onInputEvent = dispatcherClass.getDeclaredMethod("onInputEvent", InputEvent::class.java)
            hook(onInputEvent)
                .setId(HOOK_ID_POINTER_EVENT)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                .intercept(createPointerEventHooker())
            log(
                Log.INFO,
                TAG,
                "Installed corner-swipe pointer hook on $POINTER_DISPATCHER_CLASS_NAME#onInputEvent (gen=$moduleGeneration)"
            )
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "Failed to install PointerEventDispatcher hook", t)
        }
    }

    private fun createPointerEventHooker(): XposedInterface.Hooker = XposedInterface.Hooker { chain ->
        val inputEvent = chain.getArg(0) as? InputEvent
        if (inputEvent != null) {
            try {
                cornerSwipeDetector.onInputEvent(
                    event = inputEvent,
                    contextProvider = { resolveSystemContext() },
                    onTrigger = { dispatchCornerSwipeCaptureAsync() }
                )
            } catch (_: Throwable) {
            }
        }
        chain.proceed()
    }

    private fun dispatchCornerSwipeCaptureAsync() {
        val exec = triggerExecutor ?: return
        try {
            exec.execute {
                val ctx = resolveSystemContext()
                if (ctx == null) {
                    log(Log.WARN, TAG, "Corner swipe triggered but system Context is unavailable")
                    return@execute
                }
                val identity = Binder.clearCallingIdentity()
                try {
                    val intent = Intent(ASnapperBridgeProtocol.ACTION_CORNER_SWIPE_CAPTURE).apply {
                        component = ComponentName(
                            ASnapperBridgeProtocol.MODULE_PACKAGE,
                            ASnapperBridgeProtocol.FOREGROUND_SERVICE_CLASS
                        )
                    }
                    startForegroundServiceForCurrentUser(ctx, intent)
                } catch (t: Throwable) {
                    log(Log.ERROR, TAG, "Failed to wake ASnapperForegroundService on corner swipe", t)
                } finally {
                    Binder.restoreCallingIdentity(identity)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun startForegroundServiceForCurrentUser(ctx: Context, intent: Intent) {
        try {
            val amClass = Class.forName("android.app.ActivityManager")
            val currentUserId = amClass.getMethod("getCurrentUser").invoke(null) as? Int ?: 0
            val userHandle = UserHandle::class.java
                .getMethod("of", Int::class.javaPrimitiveType)
                .invoke(null, currentUserId) as UserHandle
            val startFgsAsUser = Context::class.java.getMethod(
                "startForegroundServiceAsUser",
                Intent::class.java,
                UserHandle::class.java
            )
            startFgsAsUser.invoke(ctx, intent, userHandle)
            return
        } catch (_: Throwable) {
        }
        ctx.startForegroundService(intent)
    }

    private fun resolveSystemContext(): Context? {
        cachedSystemContext?.let { return it }
        val ctx = try {
            val atClass = Class.forName("android.app.ActivityThread")
            val at = atClass.getMethod("currentActivityThread").invoke(null)
            atClass.getMethod("getSystemContext").invoke(at) as? Context
        } catch (_: Throwable) {
            null
        }
        if (ctx != null) {
            cachedSystemContext = ctx
        }
        return ctx
    }

    private fun createWmsTransactHooker(): XposedInterface.Hooker = XposedInterface.Hooker { chain ->
        val code = chain.getArg(0) as? Int
        if (code != ASnapperBridgeProtocol.TRANSACTION_CODE) {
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
            data.enforceInterface(ASnapperBridgeProtocol.BRIDGE_DESCRIPTOR)
        } catch (_: SecurityException) {
            // Not our descriptor; rewind parcel and pass through untouched.
            data.setDataPosition(originalPos)
            return@Hooker chain.proceed()
        }

        val callingUid = Binder.getCallingUid()
        val context = extractWmsContext(wms)?.also { cachedSystemContext = it } ?: resolveSystemContext()
        if (!isAuthorizedCaller(context, callingUid)) {
            log(Log.WARN, TAG, "Rejected unauthorized ASnapper bridge call from uid=$callingUid")
            reply.writeNoException()
            reply.writeInt(ASnapperBridgeProtocol.STATUS_ERROR)
            reply.writeString("Unauthorized caller uid=$callingUid")
            return@Hooker true
        }

        val cmd = data.readInt()
        val identity = Binder.clearCallingIdentity()
        try {
            when (cmd) {
                ASnapperBridgeProtocol.CMD_PING -> handlePing(reply)
                ASnapperBridgeProtocol.CMD_CAPTURE -> {
                    val displayId = data.readInt()
                    val captureSecure = data.readInt() != 0
                    handleCapture(wms, context, displayId, captureSecure, reply)
                }
                ASnapperBridgeProtocol.CMD_COLLAPSE_SHADE -> handleCollapseShade(wms, reply)
                ASnapperBridgeProtocol.CMD_UPDATE_GESTURE_CONFIG -> {
                    val enabled = data.readInt() != 0
                    val mode = data.readInt()
                    val zoneDp = data.readInt()
                    val distDp = data.readInt()
                    cornerSwipeDetector.updateConfig(enabled, mode, zoneDp, distDp)
                    reply.writeNoException()
                    reply.writeInt(ASnapperBridgeProtocol.STATUS_OK)
                }
                else -> {
                    reply.writeNoException()
                    reply.writeInt(ASnapperBridgeProtocol.STATUS_ERROR)
                    reply.writeString("Unknown bridge command: $cmd")
                }
            }
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "Bridge command $cmd failed", t)
            reply.setDataPosition(0)
            reply.writeNoException()
            reply.writeInt(ASnapperBridgeProtocol.STATUS_ERROR)
            reply.writeString(t.message ?: t.javaClass.simpleName)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
        true
    }

    private fun handlePing(reply: Parcel) {
        reply.writeNoException()
        reply.writeInt(ASnapperBridgeProtocol.PROTOCOL_VERSION)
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
                    reply.writeInt(ASnapperBridgeProtocol.STATUS_OK)
                    reply.writeInt(ASnapperBridgeProtocol.TRANSFER_HARDWARE_BUFFER)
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
                    shm = SharedMemory.create("asnapper_cap", byteCount)
                    val mapping = shm.mapReadWrite()
                    try {
                        bmp.copyPixelsToBuffer(mapping)
                    } finally {
                        SharedMemory.unmap(mapping)
                    }
                    shm.setProtect(OsConstants.PROT_READ)

                    reply.writeNoException()
                    reply.writeInt(ASnapperBridgeProtocol.STATUS_OK)
                    reply.writeInt(ASnapperBridgeProtocol.TRANSFER_SHARED_MEMORY)
                    reply.writeParcelable(shm, 0)
                    reply.writeInt(bmp.width)
                    reply.writeInt(bmp.height)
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
                reply.writeInt(ASnapperBridgeProtocol.STATUS_ERROR)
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
            pkgs.any { it == ASnapperBridgeProtocol.MODULE_PACKAGE }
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
        private const val TAG = "ASnapperXposed"
        private const val WMS_CLASS_NAME = "com.android.server.wm.WindowManagerService"
        private const val POINTER_DISPATCHER_CLASS_NAME = "com.android.server.wm.PointerEventDispatcher"
        private const val HOOK_ID_WMS_TRANSACT = "asnapper_wms_transact"
        private const val HOOK_ID_POINTER_EVENT = "asnapper_pointer_event"
        private const val STATE_GENERATION = "generation"
    }
}
