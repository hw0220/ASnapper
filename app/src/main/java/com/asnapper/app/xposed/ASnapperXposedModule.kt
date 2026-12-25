package com.asnapper.app.xposed

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.SharedMemory
import android.os.SystemClock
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
import java.io.BufferedReader
import java.io.FileInputStream
import java.io.InputStreamReader
import java.lang.reflect.Method
import java.util.Properties
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * ASnapper Modern Xposed Module Entry (libxposed API 102).
 *
 * Scope: `system` (system_server).
 * - Hooks `WindowManagerService.onTransact` to expose a UID-verified Binder bridge for full-screen
 *   capture (including optional FLAG_SECURE layers), status-bar shade collapse, config sync, and ACK.
 * - Hooks `PointerEventDispatcher.onInputEvent` to recognize bottom-left / bottom-right inward
 *   corner swipes immediately after device boot (zero visible overlay) and pilfers the active
 *   touch stream upon trigger so Launcher Recents / system gestures cancel cleanly.
 * - Includes ColorOS 16/17 (OnePlus / OPPO `OplusAppStartupManager` & `OplusStartupStrategy`)
 *   scoped cold-start bypass + automatic `CornerCaptureActivity` trampoline fallback so corner
 *   swipes reliably wake ASnapper even immediately after reboot or Hans background freeze.
 * - Persists corner-swipe settings via libxposed RemotePreferences + RemoteFile fallback and
 *   supports API 102 Hot Reload.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
class ASnapperXposedModule : XposedModule() {

    @Volatile
    private var moduleGeneration: Int = 1

    @Volatile
    private var systemClassLoader: ClassLoader? = null

    @Volatile
    private var cachedSystemContext: Context? = null

    @Volatile
    private var cachedWms: Any? = null

    @Volatile
    private var cachedInputManager: Any? = null

    private val cornerSwipeDetector = CornerSwipeDetector()

    @Volatile
    private var remotePrefs: SharedPreferences? = null

    @Volatile
    private var remoteConfigLoaded: Boolean = false

    @Volatile
    private var pointerHookInstalled: Boolean = false

    @Volatile
    private var colorOsBypassHookCount: Int = 0

    /** Short window (uptime ms) during which ColorOS startup bypass hooks allow waking ASnapper. */
    @Volatile
    private var cornerWakeDeadlineUptimeMs: Long = 0L

    /** Last uptime ms when ASnapper app acknowledged a corner swipe or invoked capture. */
    @Volatile
    private var lastAppAckUptimeMs: Long = 0L

    @Volatile
    private var lastWakeStatus: String = "待命"

    private val remotePrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { sp, _ ->
        applyRemotePrefs(sp)
    }

    @Volatile
    private var triggerExecutor: ScheduledExecutorService? = null

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        if (!param.isSystemServer) {
            // Only operate inside system_server; detach immediately from any other process (API 102).
            detach()
            return
        }
        ensureTriggerExecutor()
        initRemoteConfig()
        log(
            Log.INFO,
            TAG,
            "ASnapper loaded in system_server: framework=$frameworkName $frameworkVersion($frameworkVersionCode), api=$apiVersion"
        )
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        systemClassLoader = param.classLoader
        if (!remoteConfigLoaded) {
            initRemoteConfig()
        }
        installWmsTransactHook(param.classLoader)
        installPointerEventHook(param.classLoader)
        installColorOsStartupBypassHooks(param.classLoader)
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
            remoteConfigLoaded = true
        }
        initRemoteConfig()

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
                        pointerHookInstalled = true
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
            installColorOsStartupBypassHooks(cl)
        }
        log(
            Log.INFO,
            TAG,
            "ASnapper hot-reloaded to generation $moduleGeneration (wms=$replacedWms, pointer=$replacedPointer, coloros=$colorOsBypassHookCount)"
        )
    }

    private fun ensureTriggerExecutor() {
        if (triggerExecutor == null || triggerExecutor?.isShutdown == true) {
            triggerExecutor = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "ASnapper-CornerTrigger").apply { isDaemon = true }
            }
        }
    }

    /**
     * Loads corner-swipe config from both RemotePreferences and RemoteFile (the RemoteFile path
     * works around Vector API 102 issue #1083 where system_server RemotePreferences listeners may
     * miss updates).
     */
    private fun initRemoteConfig() {
        if ((frameworkProperties and XposedInterface.PROP_CAP_REMOTE) == 0L) return

        try {
            val sp = getRemotePreferences(ASnapperBridgeProtocol.REMOTE_PREFS_GROUP)
            remotePrefs = sp
            if (sp.contains(ASnapperBridgeProtocol.KEY_CORNER_ENABLED) ||
                sp.contains(ASnapperBridgeProtocol.KEY_CORNER_MODE) ||
                sp.contains(ASnapperBridgeProtocol.KEY_CORNER_ZONE_DP) ||
                sp.contains(ASnapperBridgeProtocol.KEY_CORNER_DISTANCE_DP)
            ) {
                applyRemotePrefs(sp)
                remoteConfigLoaded = true
            }
            sp.registerOnSharedPreferenceChangeListener(remotePrefsListener)
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "RemotePreferences unavailable, trying RemoteFile fallback", t)
        }

        // Also read RemoteFile (more reliable on Vector/LSPosed API 102 across reboots)
        if (loadConfigFromRemoteFile()) {
            remoteConfigLoaded = true
        }
    }

    private fun loadConfigFromRemoteFile(): Boolean {
        if ((frameworkProperties and XposedInterface.PROP_CAP_REMOTE) == 0L) return false
        return try {
            openRemoteFile(ASnapperBridgeProtocol.REMOTE_CONFIG_FILE).use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { fis ->
                    val props = Properties()
                    BufferedReader(InputStreamReader(fis, Charsets.UTF_8)).use { reader ->
                        props.load(reader)
                    }
                    if (props.isEmpty) return false
                    val enabled = props.getProperty(ASnapperBridgeProtocol.KEY_CORNER_ENABLED)
                        ?.toBooleanStrictOrNull()
                        ?: ASnapperBridgeProtocol.DEFAULT_CORNER_ENABLED
                    val mode = props.getProperty(ASnapperBridgeProtocol.KEY_CORNER_MODE)
                        ?.toIntOrNull()
                        ?: ASnapperBridgeProtocol.DEFAULT_CORNER_MODE
                    val zoneDp = props.getProperty(ASnapperBridgeProtocol.KEY_CORNER_ZONE_DP)
                        ?.toIntOrNull()
                        ?: ASnapperBridgeProtocol.DEFAULT_CORNER_ZONE_DP
                    val distDp = props.getProperty(ASnapperBridgeProtocol.KEY_CORNER_DISTANCE_DP)
                        ?.toIntOrNull()
                        ?: ASnapperBridgeProtocol.DEFAULT_CORNER_DISTANCE_DP
                    cornerSwipeDetector.updateConfig(enabled, mode, zoneDp, distDp)
                    true
                }
            }
        } catch (_: Throwable) {
            false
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
            pointerHookInstalled = true
            log(
                Log.INFO,
                TAG,
                "Installed corner-swipe pointer hook on $POINTER_DISPATCHER_CLASS_NAME#onInputEvent (gen=$moduleGeneration)"
            )
        } catch (t: Throwable) {
            pointerHookInstalled = false
            log(Log.ERROR, TAG, "Failed to install PointerEventDispatcher hook", t)
        }
    }

    /**
     * ColorOS 15/16/17 (OnePlus / OPPO `oplus-services.jar`) surgical cold-start bypass hooks.
     *
     * On ColorOS 17 (OnePlus 13), `OplusAppStartupManager` intercepts cold-starting third-party
     * Services/Activities before the app has ever been opened after reboot (silently returning
     * null from `startForegroundServiceAsUser`). These hooks ONLY activate for `com.asnapper.app`
     * during the brief 6-second wake window right after a real bottom-corner inward swipe.
     * On non-ColorOS devices, these classes do not exist and this method is a silent no-op.
     */
    private fun installColorOsStartupBypassHooks(classLoader: ClassLoader) {
        var installed = 0
        var idx = 0

        // 1. OplusAppStartupManager: service & activity cold-start gates
        try {
            val startupMgrClass = Class.forName(CLASS_OPLUS_APP_STARTUP_MANAGER, false, classLoader)
            for (method in startupMgrClass.declaredMethods) {
                val ret = method.returnType
                if (ret != Boolean::class.javaPrimitiveType && ret != Boolean::class.javaObjectType) continue

                val allowReturn: Boolean? = when (method.name) {
                    "isAllowStartFromStartService",
                    "isAllowStartFromBindService" -> true
                    "shouldPreventStartService",
                    "shouldPreventStartActivity" -> false
                    // Per verified ColorOS 17 (SDK 37+) notes, shouldPreventStartProcess only checks
                    // forged process records on SDK 37+; only hook it on ColorOS 16 and earlier.
                    "shouldPreventStartProcess" -> if (Build.VERSION.SDK_INT < 37) false else null
                    else -> null
                }
                if (allowReturn == null) continue

                try {
                    hook(method)
                        .setId("${HOOK_ID_COLOROS_PREFIX}${idx++}")
                        .setPriority(XposedInterface.PRIORITY_DEFAULT)
                        .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                        .intercept(createColorOsGateBypassHooker(allowReturn))
                    installed++
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
            // Non-ColorOS ROM; ignore.
        }

        // 2. OplusAppStartupManager$OplusStartupStrategy#isAppClassifyRestricted (Intent overloads only)
        try {
            val strategyClass = Class.forName(CLASS_OPLUS_STARTUP_STRATEGY, false, classLoader)
            for (method in strategyClass.declaredMethods) {
                if (method.name != "isAppClassifyRestricted") continue
                val ret = method.returnType
                if (ret != Boolean::class.javaPrimitiveType && ret != Boolean::class.javaObjectType) continue
                // Skip ColorOS 17's (int, String, String, Long) lookup overload that has no Intent.
                if (!method.parameterTypes.contains(Intent::class.java)) continue

                try {
                    hook(method)
                        .setId("${HOOK_ID_COLOROS_PREFIX}${idx++}")
                        .setPriority(XposedInterface.PRIORITY_DEFAULT)
                        .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                        .intercept(createColorOsGateBypassHooker(false))
                    installed++
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }

        // 3. Optional MaliciousRestrictPolicy#shouldPreventServiceByMaliciousCheck
        try {
            val maliciousClass = Class.forName(CLASS_OPLUS_MALICIOUS_POLICY, false, classLoader)
            for (method in maliciousClass.declaredMethods) {
                if (method.name != "shouldPreventServiceByMaliciousCheck") continue
                val ret = method.returnType
                if (ret != Boolean::class.javaPrimitiveType && ret != Boolean::class.javaObjectType) continue

                try {
                    hook(method)
                        .setId("${HOOK_ID_COLOROS_PREFIX}${idx++}")
                        .setPriority(XposedInterface.PRIORITY_DEFAULT)
                        .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                        .intercept(createColorOsGateBypassHooker(false))
                    installed++
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }

        colorOsBypassHookCount = installed
        if (installed > 0) {
            log(Log.INFO, TAG, "Installed $installed ColorOS startup bypass hook(s) for ASnapper wake window")
        }
    }

    private fun createColorOsGateBypassHooker(bypassResult: Boolean): XposedInterface.Hooker =
        XposedInterface.Hooker { chain ->
            if (isWithinCornerWakeWindow() && argsTargetASnapper(chain.args)) {
                return@Hooker bypassResult
            }
            chain.proceed()
        }

    private fun isWithinCornerWakeWindow(): Boolean =
        SystemClock.uptimeMillis() <= cornerWakeDeadlineUptimeMs

    private fun argsTargetASnapper(args: List<Any?>): Boolean {
        for (arg in args) {
            when (arg) {
                is Intent -> {
                    val cmpPkg = arg.component?.packageName
                    if (cmpPkg == ASnapperBridgeProtocol.MODULE_PACKAGE ||
                        arg.`package` == ASnapperBridgeProtocol.MODULE_PACKAGE ||
                        arg.action == ASnapperBridgeProtocol.ACTION_CORNER_SWIPE_CAPTURE
                    ) {
                        return true
                    }
                }
                is String -> {
                    if (arg == ASnapperBridgeProtocol.MODULE_PACKAGE) return true
                }
                is ComponentName -> {
                    if (arg.packageName == ASnapperBridgeProtocol.MODULE_PACKAGE) return true
                }
                else -> {
                    if (arg != null && arg.javaClass.name.endsWith("ProcessRecord")) {
                        try {
                            val nameField = arg.javaClass.getField("processName")
                            if (nameField.get(arg) == ASnapperBridgeProtocol.MODULE_PACKAGE) {
                                return true
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }
        return false
    }

    private fun createPointerEventHooker(): XposedInterface.Hooker = XposedInterface.Hooker { chain ->
        val inputEvent = chain.getArg(0) as? InputEvent
        if (inputEvent != null) {
            try {
                cornerSwipeDetector.onInputEvent(
                    event = inputEvent,
                    contextProvider = { resolveSystemContext() },
                    onTrigger = {
                        pilferPointerEventDispatcher(chain.thisObject)
                        dispatchCornerSwipeCaptureAsync()
                    }
                )
            } catch (_: Throwable) {
            }
        }
        chain.proceed()
    }

    /**
     * Immediately pilfers the in-flight pointer stream on `PointerEventDispatcher`'s input monitor
     * channel so Android's `InputDispatcher` delivers `ACTION_CANCEL` to Launcher's Recents /
     * Overview gesture monitor, assistant corner monitors, and underlying apps.
     */
    private fun pilferPointerEventDispatcher(dispatcher: Any?) {
        if (dispatcher == null) return
        val identity = Binder.clearCallingIdentity()
        try {
            val token = extractInputChannelToken(dispatcher) ?: return
            val inputMgr = resolveInputManager() ?: return
            val pilferMethod = inputMgr.javaClass.getMethod("pilferPointers", IBinder::class.java)
            pilferMethod.invoke(inputMgr, token)
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "pilferPointers failed: ${t.message}")
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun extractInputChannelToken(dispatcher: Any): IBinder? {
        // 1. Try InputEventReceiver#getToken()
        var cur: Class<*>? = dispatcher.javaClass
        while (cur != null && cur != Any::class.java) {
            try {
                val m = cur.getDeclaredMethod("getToken")
                m.isAccessible = true
                val tok = m.invoke(dispatcher) as? IBinder
                if (tok != null) return tok
            } catch (_: Throwable) {
            }
            cur = cur.superclass
        }
        // 2. Fallback: InputEventReceiver#mInputChannel.getToken()
        cur = dispatcher.javaClass
        while (cur != null && cur != Any::class.java) {
            try {
                val f = cur.getDeclaredField("mInputChannel")
                f.isAccessible = true
                val channel = f.get(dispatcher)
                if (channel != null) {
                    val tok = channel.javaClass.getMethod("getToken").invoke(channel) as? IBinder
                    if (tok != null) return tok
                }
            } catch (_: Throwable) {
            }
            cur = cur.superclass
        }
        return null
    }

    private fun resolveInputManager(): Any? {
        cachedInputManager?.let { return it }
        // 1. Direct in-process InputManagerService via WindowManagerService.mInputManager
        val wms = cachedWms
        if (wms != null) {
            var cur: Class<*>? = wms.javaClass
            while (cur != null && cur != Any::class.java) {
                try {
                    val f = cur.getDeclaredField("mInputManager")
                    f.isAccessible = true
                    val ims = f.get(wms)
                    if (ims != null) {
                        cachedInputManager = ims
                        return ims
                    }
                } catch (_: Throwable) {
                }
                cur = cur.superclass
            }
        }
        // 2. Fallback: IInputManager service via ServiceManager
        return try {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "input") as? IBinder
                ?: return null
            val stub = Class.forName("android.hardware.input.IInputManager\$Stub")
            val im = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            if (im != null) cachedInputManager = im
            im
        } catch (_: Throwable) {
            null
        }
    }

    private fun dispatchCornerSwipeCaptureAsync() {
        val exec = triggerExecutor ?: return
        try {
            exec.execute {
                // Lazily refresh config from RemoteFile if boot load was too early
                if (!remoteConfigLoaded) {
                    if (loadConfigFromRemoteFile()) {
                        remoteConfigLoaded = true
                        if (!cornerSwipeDetector.enabled) {
                            lastWakeStatus = "配置为已关闭"
                            return@execute
                        }
                    }
                }

                val ctx = resolveSystemContext()
                if (ctx == null) {
                    lastWakeStatus = "系统Context不可用"
                    log(Log.WARN, TAG, "Corner swipe triggered but system Context is unavailable")
                    return@execute
                }

                val dispatchUptime = SystemClock.uptimeMillis()
                cornerWakeDeadlineUptimeMs = dispatchUptime + WAKE_WINDOW_MS

                val identity = Binder.clearCallingIdentity()
                try {
                    val userHandle = resolveCurrentUserHandle()
                    // Best-effort unfreeze & temporary FGS power allowlist before waking ASnapper
                    prepareTargetAppForWakeup(ctx, userHandle)

                    val serviceIntent = Intent(ASnapperBridgeProtocol.ACTION_CORNER_SWIPE_CAPTURE).apply {
                        component = ComponentName(
                            ASnapperBridgeProtocol.MODULE_PACKAGE,
                            ASnapperBridgeProtocol.FOREGROUND_SERVICE_CLASS
                        )
                        addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                    }

                    val startedComponent = startForegroundServiceForCurrentUser(ctx, serviceIntent, userHandle)
                    if (startedComponent != null) {
                        lastWakeStatus = "服务唤醒中"
                        // Watchdog: if ColorOS/Hans still deferred or dropped service start (or FGS
                        // failed in cold background), launch zero-flicker CornerCaptureActivity.
                        exec.schedule({
                            if (lastAppAckUptimeMs < dispatchUptime) {
                                val retryId = Binder.clearCallingIdentity()
                                try {
                                    cornerWakeDeadlineUptimeMs = SystemClock.uptimeMillis() + WAKE_WINDOW_MS
                                    val ok = startTrampolineActivityForCurrentUser(ctx, userHandle)
                                    lastWakeStatus = if (ok) "冷启动通道唤醒成功" else "冷启动通道唤醒失败"
                                    log(
                                        Log.INFO,
                                        TAG,
                                        "Service did not ACK within ${FALLBACK_ACK_TIMEOUT_MS}ms; trampoline fallback ok=$ok"
                                    )
                                } catch (t: Throwable) {
                                    lastWakeStatus = "冷启动异常:${t.javaClass.simpleName}"
                                    log(Log.ERROR, TAG, "Trampoline fallback failed", t)
                                } finally {
                                    Binder.restoreCallingIdentity(retryId)
                                }
                            } else {
                                lastWakeStatus = "服务直连唤醒成功"
                            }
                        }, FALLBACK_ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    } else {
                        // ColorOS OplusAppStartupManager silently returned null or service call failed;
                        // immediately wake via zero-flicker trampoline Activity.
                        val ok = startTrampolineActivityForCurrentUser(ctx, userHandle)
                        lastWakeStatus = if (ok) "冷启动通道立即唤醒成功" else "唤醒失败"
                        log(
                            Log.INFO,
                            TAG,
                            "startForegroundService returned null; immediate trampoline activity ok=$ok"
                        )
                    }
                } catch (t: Throwable) {
                    lastWakeStatus = "唤醒异常:${t.javaClass.simpleName}"
                    log(Log.ERROR, TAG, "Failed to wake ASnapper on corner swipe", t)
                } finally {
                    Binder.restoreCallingIdentity(identity)
                }
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * Best-effort pre-wakeup preparation inside `system_server`:
     * 1) Grants a short temporary power-save / FGS allowlist to `com.asnapper.app` so Android 15–17
     *    permits background FGS start.
     * 2) Requests ColorOS `OplusHansManager` to unfreeze `com.asnapper.app` if frozen.
     */
    private fun prepareTargetAppForWakeup(ctx: Context, userHandle: UserHandle) {
        val userId = resolveUserId(userHandle)
        val appUid = try {
            val pm = ctx.packageManager
            val appInfo = pm.getApplicationInfo(ASnapperBridgeProtocol.MODULE_PACKAGE, 0)
            appInfo.uid
        } catch (_: Throwable) {
            -1
        }

        // 1. Add short DeviceIdle temp allowlist via LocalServices (if available)
        try {
            val localServices = Class.forName("com.android.server.LocalServices", false, systemClassLoader)
            val deviceIdleClass = Class.forName("com.android.server.DeviceIdleInternal", false, systemClassLoader)
            val deviceIdle = localServices.getMethod("getService", Class::class.java)
                .invoke(null, deviceIdleClass)
            if (deviceIdle != null) {
                // Try addPowerSaveTempWhitelistApp(int callingUid, String packageName, long durationMs, int userId, boolean sync, int reasonCode, String reason)
                val methods = deviceIdleClass.methods.filter { it.name == "addPowerSaveTempWhitelistApp" }
                for (m in methods) {
                    val p = m.parameterTypes
                    if (p.size == 7 &&
                        p[0] == Int::class.javaPrimitiveType &&
                        p[1] == String::class.java &&
                        p[2] == Long::class.javaPrimitiveType &&
                        p[3] == Int::class.javaPrimitiveType &&
                        p[4] == Boolean::class.javaPrimitiveType &&
                        p[5] == Int::class.javaPrimitiveType &&
                        p[6] == String::class.java
                    ) {
                        m.invoke(
                            deviceIdle,
                            android.os.Process.SYSTEM_UID,
                            ASnapperBridgeProtocol.MODULE_PACKAGE,
                            10_000L,
                            userId,
                            false,
                            305, // REASON_OTHER / shell-equivalent system trigger
                            "asnapper_corner_swipe"
                        )
                        break
                    }
                }
            }
        } catch (_: Throwable) {
        }

        // 2. Best-effort ColorOS OplusHansManager unfreeze
        if (appUid > 0) {
            try {
                val hansClass = Class.forName(CLASS_OPLUS_HANS_MANAGER, false, systemClassLoader)
                val hansInstance = hansClass.getMethod("getInstance").invoke(null)
                if (hansInstance != null) {
                    val unfreezeMethod = hansClass.methods.firstOrNull { m ->
                        (m.name == "unfreezeForNotification" || m.name == "unfreezeIfNeed" || m.name == "hansUnfreeze") &&
                            m.parameterTypes.size == 2 &&
                            m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                            m.parameterTypes[1] == String::class.java
                    }
                    unfreezeMethod?.invoke(hansInstance, appUid, "asnapper_corner_swipe")
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun startForegroundServiceForCurrentUser(
        ctx: Context,
        intent: Intent,
        userHandle: UserHandle
    ): ComponentName? {
        try {
            val startFgsAsUser = Context::class.java.getMethod(
                "startForegroundServiceAsUser",
                Intent::class.java,
                UserHandle::class.java
            )
            return startFgsAsUser.invoke(ctx, intent, userHandle) as? ComponentName
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "startForegroundServiceAsUser failed, trying startForegroundService", t)
        }
        return try {
            ctx.startForegroundService(intent)
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "startForegroundService failed", t)
            null
        }
    }

    private fun startTrampolineActivityForCurrentUser(ctx: Context, userHandle: UserHandle): Boolean {
        val intent = Intent(ASnapperBridgeProtocol.ACTION_CORNER_SWIPE_CAPTURE).apply {
            component = ComponentName(
                ASnapperBridgeProtocol.MODULE_PACKAGE,
                ASnapperBridgeProtocol.TRAMPOLINE_ACTIVITY_CLASS
            )
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                    Intent.FLAG_ACTIVITY_NO_USER_ACTION or
                    Intent.FLAG_INCLUDE_STOPPED_PACKAGES
            )
        }

        val optionsBundle = try {
            val opts = ActivityOptions.makeBasic()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                try {
                    opts.splashScreenStyle = 0 // SPLASH_SCREEN_STYLE_EMPTY
                } catch (_: Throwable) {
                }
            }
            opts.toBundle()
        } catch (_: Throwable) {
            null
        }

        try {
            if (optionsBundle != null) {
                val m = Context::class.java.getMethod(
                    "startActivityAsUser",
                    Intent::class.java,
                    Bundle::class.java,
                    UserHandle::class.java
                )
                m.invoke(ctx, intent, optionsBundle, userHandle)
                return true
            }
        } catch (_: Throwable) {
        }

        try {
            val m = Context::class.java.getMethod(
                "startActivityAsUser",
                Intent::class.java,
                UserHandle::class.java
            )
            m.invoke(ctx, intent, userHandle)
            return true
        } catch (_: Throwable) {
        }

        return try {
            ctx.startActivity(intent)
            true
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "startTrampolineActivity failed", t)
            false
        }
    }

    private fun resolveCurrentUserHandle(): UserHandle {
        val currentUserId = try {
            val amClass = Class.forName("android.app.ActivityManager")
            amClass.getMethod("getCurrentUser").invoke(null) as? Int ?: 0
        } catch (_: Throwable) {
            0
        }
        return try {
            UserHandle::class.java
                .getMethod("of", Int::class.javaPrimitiveType)
                .invoke(null, currentUserId) as UserHandle
        } catch (_: Throwable) {
            android.os.Process.myUserHandle()
        }
    }

    private fun resolveUserId(userHandle: UserHandle): Int {
        return try {
            UserHandle::class.java.getMethod("getIdentifier").invoke(userHandle) as? Int ?: 0
        } catch (_: Throwable) {
            0
        }
    }

    private fun resolveSystemContext(): Context? {
        cachedSystemContext?.let { return it }
        val ctx = try {
            val atClass = Class.forName("android.app.ActivityThread")
            val at = atClass.getMethod("currentActivityThread").invoke(null)
            (atClass.getMethod("getSystemContext").invoke(at) as? Context)
                ?: (atClass.getMethod("getSystemUiContext").invoke(at) as? Context)
        } catch (_: Throwable) {
            null
        }
        if (ctx != null) {
            cachedSystemContext = ctx
        }
        return ctx
    }

    private fun createWmsTransactHooker(): XposedInterface.Hooker = XposedInterface.Hooker { chain ->
        // Capture WindowManagerService instance & mContext once on the earliest boot transaction so
        // CornerSwipeDetector and pilferPointers work immediately after boot before the app opens.
        if (cachedWms == null || cachedSystemContext == null) {
            val wmsObj = chain.thisObject
            if (wmsObj != null && wmsObj.javaClass.name.contains("WindowManagerService")) {
                if (cachedWms == null) cachedWms = wmsObj
                if (cachedSystemContext == null) {
                    extractWmsContext(wmsObj)?.let { cachedSystemContext = it }
                }
            }
        }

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
                    lastAppAckUptimeMs = SystemClock.uptimeMillis()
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
                    remoteConfigLoaded = true
                    reply.writeNoException()
                    reply.writeInt(ASnapperBridgeProtocol.STATUS_OK)
                }
                ASnapperBridgeProtocol.CMD_ACK_CORNER_SWIPE -> {
                    lastAppAckUptimeMs = SystemClock.uptimeMillis()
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
        reply.writeInt(if (pointerHookInstalled) 1 else 0)
        reply.writeInt(colorOsBypassHookCount)
        reply.writeInt(cornerSwipeDetector.triggerCount)
        reply.writeString(lastWakeStatus)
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
        private const val CLASS_OPLUS_APP_STARTUP_MANAGER = "com.android.server.am.OplusAppStartupManager"
        private const val CLASS_OPLUS_STARTUP_STRATEGY =
            "com.android.server.am.OplusAppStartupManager\$OplusStartupStrategy"
        private const val CLASS_OPLUS_MALICIOUS_POLICY = "com.android.server.am.MaliciousRestrictPolicy"
        private const val CLASS_OPLUS_HANS_MANAGER = "com.android.server.am.OplusHansManager"

        private const val HOOK_ID_WMS_TRANSACT = "asnapper_wms_transact"
        private const val HOOK_ID_POINTER_EVENT = "asnapper_pointer_event"
        private const val HOOK_ID_COLOROS_PREFIX = "asnapper_coloros_"
        private const val STATE_GENERATION = "generation"

        private const val WAKE_WINDOW_MS = 6_000L
        private const val FALLBACK_ACK_TIMEOUT_MS = 450L
    }
}
