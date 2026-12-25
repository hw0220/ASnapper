package com.asnapper.app.xposed

import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.HotReloadResult
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Manages the `libxposed:service` (API 102) connection between the ASnapper module app and the
 * LSPosed framework for status reporting, `system` scope checks/requests, and API 102 Hot Reload.
 */
object LSPosedServiceManager : XposedServiceHelper.OnServiceListener {

    interface ServiceStateListener {
        fun onServiceStateChanged(service: XposedService?)
    }

    @Volatile
    var service: XposedService? = null
        private set

    @Volatile
    private var registered = false

    private val listeners = CopyOnWriteArraySet<ServiceStateListener>()

    fun init() {
        if (registered) return
        registered = true
        try {
            XposedServiceHelper.registerListener(this)
        } catch (_: Throwable) {
            registered = false
        }
    }

    fun addListener(listener: ServiceStateListener, notifyImmediately: Boolean = true) {
        listeners.add(listener)
        if (notifyImmediately) {
            listener.onServiceStateChanged(service)
        }
    }

    fun removeListener(listener: ServiceStateListener) {
        listeners.remove(listener)
    }

    override fun onServiceBind(service: XposedService) {
        this.service = service
        notifyAllListeners(service)
    }

    override fun onServiceDied(service: XposedService) {
        if (this.service === service) {
            this.service = null
        }
        notifyAllListeners(null)
    }

    private fun notifyAllListeners(current: XposedService?) {
        for (l in listeners) {
            l.onServiceStateChanged(current)
        }
    }

    fun isSystemInScope(): Boolean {
        val svc = service ?: return false
        return try {
            svc.scope.contains(SYSTEM_SCOPE)
        } catch (_: Throwable) {
            false
        }
    }

    fun requestSystemScope(callback: XposedService.OnScopeEventListener): Boolean {
        val svc = service ?: return false
        return try {
            svc.requestScope(listOf(SYSTEM_SCOPE), callback)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun getRunningTargets(): List<HookedTarget> {
        val svc = service ?: return emptyList()
        if (svc.apiVersion < XposedService.API_102) return emptyList()
        return try {
            svc.runningTargets
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun hasStaleTarget(): Boolean = getRunningTargets().any { it.state == HookedTarget.State.STALE }

    fun hotReloadTargets(
        onResult: (HookedTarget, HotReloadResult) -> Unit,
        onUnavailable: (String) -> Unit
    ) {
        val svc = service
        if (svc == null) {
            onUnavailable("未连接到 LSPosed 服务")
            return
        }
        if (svc.apiVersion < XposedService.API_102) {
            onUnavailable("当前框架 API ${svc.apiVersion} 不支持热重载（需要 API 102+）")
            return
        }
        val targets = getRunningTargets()
        if (targets.isEmpty()) {
            onUnavailable("当前没有已注入的运行中目标进程（请先激活模块并重启一次）")
            return
        }
        for (target in targets) {
            try {
                svc.hotReloadModule(target, null) { t, r ->
                    onResult(t, r)
                }
            } catch (t: Throwable) {
                onUnavailable("热重载调用失败：${t.localizedMessage ?: t.javaClass.simpleName}")
            }
        }
    }

    fun syncCornerGesturePrefs(
        enabled: Boolean,
        cornerMode: Int,
        zoneSizeDp: Int,
        swipeDistanceDp: Int
    ): Boolean {
        val svc = service ?: return false
        if ((svc.frameworkProperties and XposedService.PROP_CAP_REMOTE) == 0L) return false
        var anySucceeded = false
        try {
            svc.getRemotePreferences(ASnapperBridgeProtocol.REMOTE_PREFS_GROUP)
                .edit()
                .putBoolean(ASnapperBridgeProtocol.KEY_CORNER_ENABLED, enabled)
                .putInt(ASnapperBridgeProtocol.KEY_CORNER_MODE, cornerMode)
                .putInt(ASnapperBridgeProtocol.KEY_CORNER_ZONE_DP, zoneSizeDp)
                .putInt(ASnapperBridgeProtocol.KEY_CORNER_DISTANCE_DP, swipeDistanceDp)
                .apply()
            anySucceeded = true
        } catch (_: Throwable) {
        }

        // Also mirror to RemoteFile so system_server can always read fresh config across reboots
        // even on Vector/LSPosed API 102 builds where RemotePreferences propagation may lag.
        try {
            svc.openRemoteFile(ASnapperBridgeProtocol.REMOTE_CONFIG_FILE).use { pfd ->
                java.io.FileOutputStream(pfd.fileDescriptor).use { fos ->
                    fos.channel.truncate(0)
                    val payload = buildString {
                        append(ASnapperBridgeProtocol.KEY_CORNER_ENABLED).append('=').append(enabled).append('\n')
                        append(ASnapperBridgeProtocol.KEY_CORNER_MODE).append('=').append(cornerMode).append('\n')
                        append(ASnapperBridgeProtocol.KEY_CORNER_ZONE_DP).append('=').append(zoneSizeDp).append('\n')
                        append(ASnapperBridgeProtocol.KEY_CORNER_DISTANCE_DP).append('=').append(swipeDistanceDp).append('\n')
                    }
                    fos.write(payload.toByteArray(Charsets.UTF_8))
                    fos.flush()
                }
            }
            anySucceeded = true
        } catch (_: Throwable) {
        }
        return anySucceeded
    }

    const val SYSTEM_SCOPE = "system"
}
