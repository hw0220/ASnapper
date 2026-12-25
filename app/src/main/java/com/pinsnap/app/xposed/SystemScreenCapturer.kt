package com.pinsnap.app.xposed

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.Point
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.IBinder
import android.os.OutcomeReceiver
import android.view.Display
import android.view.Surface
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Multi-version Android (API 30..36+) system_server screenshot & status-bar helper.
 * Runs exclusively inside `system_server` under cleared calling identity (SYSTEM_UID).
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
internal object SystemScreenCapturer {

    sealed class CaptureOutput {
        data class HardwareBufferResult(
            val buffer: HardwareBuffer,
            val colorSpaceId: Int,
            val route: String
        ) : CaptureOutput()

        data class BitmapResult(
            val bitmap: Bitmap,
            val route: String
        ) : CaptureOutput()

        data class ErrorResult(val message: String) : CaptureOutput()
    }

    @Volatile
    var lastSucceededRoute: String = "auto"
        private set

    fun captureDisplay(
        wms: Any,
        context: Context?,
        displayId: Int,
        captureSecureLayers: Boolean
    ): CaptureOutput {
        val errors = mutableListOf<String>()

        // Route 1: Android 14–16+ WindowManagerService.captureDisplay (handles rotation & logical bounds natively)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                val res = captureViaWms(wms, displayId, captureSecureLayers)
                if (res != null) {
                    lastSucceededRoute = res.route
                    return res
                }
            } catch (t: Throwable) {
                errors.add("WMS: ${rootMessage(t)}")
            }
        }

        // Route 2: Android 16+ ScreenCaptureInternal.captureDisplay(DisplayCaptureArgs)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                val res = captureViaScreenCaptureClass(
                    className = "android.window.ScreenCaptureInternal",
                    captureSecureLayers = captureSecureLayers
                )
                if (res != null) {
                    lastSucceededRoute = res.route
                    return res
                }
            } catch (t: Throwable) {
                errors.add("ScreenCaptureInternal: ${rootMessage(t)}")
            }
        }

        // Route 3: Android 14–16 android.window.ScreenCapture.captureDisplay(DisplayCaptureArgs)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                val res = captureViaScreenCaptureClass(
                    className = "android.window.ScreenCapture",
                    captureSecureLayers = captureSecureLayers
                )
                if (res != null) {
                    lastSucceededRoute = res.route
                    return res
                }
            } catch (t: Throwable) {
                errors.add("ScreenCapture: ${rootMessage(t)}")
            }
        }

        // Route 4: Android 16 QPR2 / 17+ async ScreenCapture.capture(ScreenCaptureParams, Executor, OutcomeReceiver)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                val res = captureViaAsyncReadback(displayId, captureSecureLayers)
                if (res != null) {
                    lastSucceededRoute = res.route
                    return res
                }
            } catch (t: Throwable) {
                errors.add("ScreenCapture.capture: ${rootMessage(t)}")
            }
        }

        // Route 5: Android 12–13 SurfaceControl.captureDisplay(DisplayCaptureArgs)
        try {
            val res = captureViaSurfaceControlArgs(captureSecureLayers)
            if (res != null) {
                lastSucceededRoute = res.route
                return res
            }
        } catch (t: Throwable) {
            errors.add("SurfaceControl.captureDisplay: ${rootMessage(t)}")
        }

        // Route 6: Android 11 SurfaceControl.screenshotToBuffer* / screenshot
        try {
            val res = captureViaAndroid11SurfaceControl(context, displayId, captureSecureLayers)
            if (res != null) {
                when (res) {
                    is CaptureOutput.HardwareBufferResult -> lastSucceededRoute = res.route
                    is CaptureOutput.BitmapResult -> lastSucceededRoute = res.route
                    is CaptureOutput.ErrorResult -> Unit
                }
                return res
            }
        } catch (t: Throwable) {
            errors.add("SurfaceControl.screenshot: ${rootMessage(t)}")
        }

        return CaptureOutput.ErrorResult(
            "系统截屏失败（所有通道均不可用）：${errors.joinToString(" | ")}"
        )
    }

    /**
     * Collapses the notification shade / Quick Settings panel directly inside `system_server`.
     */
    fun collapseNotificationShade(systemClassLoader: ClassLoader): Boolean {
        // Preferred: LocalServices.getService(StatusBarManagerInternal).collapsePanels()
        try {
            val localServices = Class.forName("com.android.server.LocalServices", false, systemClassLoader)
            val sbInternal = Class.forName(
                "com.android.server.statusbar.StatusBarManagerInternal",
                false,
                systemClassLoader
            )
            val service = localServices.getMethod("getService", Class::class.java).invoke(null, sbInternal)
            if (service != null) {
                val collapse = findMethod(service.javaClass, "collapsePanels")
                if (collapse != null) {
                    collapse.invoke(service)
                    return true
                }
            }
        } catch (_: Throwable) {
        }

        // Fallback: ServiceManager.getService("statusbar") -> IStatusBarService.collapsePanels()
        try {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "statusbar") as? IBinder
                ?: return false
            val stub = Class.forName("com.android.internal.statusbar.IStatusBarService\$Stub")
            val iface = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return false
            val collapse = findMethod(iface.javaClass, "collapsePanels") ?: return false
            collapse.invoke(iface)
            return true
        } catch (_: Throwable) {
            return false
        }
    }

    // ------------------------------------------------------------------ Route 1: WMS.captureDisplay

    private fun captureViaWms(
        wms: Any,
        displayId: Int,
        captureSecureLayers: Boolean
    ): CaptureOutput.HardwareBufferResult? {
        val screenCaptureClass = tryLoadClass("android.window.ScreenCapture")
            ?: tryLoadClass("android.window.ScreenCaptureInternal")
            ?: return null
        val baseName = screenCaptureClass.name

        val argsClass = Class.forName("$baseName\$CaptureArgs")
        val builderClass = Class.forName("$baseName\$CaptureArgs\$Builder")
        val listenerClass = Class.forName("$baseName\$ScreenCaptureListener")

        val builder = builderClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        invokeOptional(builder, "setDisplayId", displayId)
        invokeOptional(builder, "setCaptureSecureLayers", captureSecureLayers)
        invokeOptional(builder, "setAllowProtected", captureSecureLayers)
        invokeOptional(builder, "setUid", -1L)
        val args = invokeOptional(builder, "build") ?: return null

        val syncListener = screenCaptureClass.getMethod("createSyncCaptureListener").invoke(null)
            ?: return null

        val entry = wms.javaClass.methods.firstOrNull { m ->
            m.name == "captureDisplay" &&
                m.parameterTypes.size in 2..3 &&
                m.parameterTypes.all { p ->
                    p == Int::class.javaPrimitiveType ||
                        p.isAssignableFrom(argsClass) ||
                        p.isAssignableFrom(listenerClass)
                }
        } ?: return null

        val callArgs = entry.parameterTypes.map { p ->
            when {
                p == Int::class.javaPrimitiveType -> displayId
                p.isAssignableFrom(listenerClass) -> syncListener
                else -> args
            }
        }.toTypedArray()

        entry.invoke(wms, *callArgs)

        val screenshotBuffer = syncListener.javaClass.getMethod("getBuffer").invoke(syncListener)
            ?: return null
        return extractHardwareBuffer(screenshotBuffer, "WMS.captureDisplay")
    }

    // ------------------------------------------------------------------ Route 2 & 3: ScreenCapture(Internal)

    private fun captureViaScreenCaptureClass(
        className: String,
        captureSecureLayers: Boolean
    ): CaptureOutput.HardwareBufferResult? {
        val scClass = tryLoadClass(className) ?: return null
        val argsClass = tryLoadClass("$className\$DisplayCaptureArgs") ?: return null
        val builderClass = tryLoadClass("$className\$DisplayCaptureArgs\$Builder") ?: return null

        val token = getPrimaryDisplayToken() ?: return null
        val builder = builderClass.getDeclaredConstructor(IBinder::class.java)
            .apply { isAccessible = true }
            .newInstance(token)
        invokeOptional(builder, "setCaptureSecureLayers", captureSecureLayers)
        invokeOptional(builder, "setAllowProtected", captureSecureLayers)
        val args = invokeOptional(builder, "build") ?: return null

        val captureMethod = scClass.getDeclaredMethod("captureDisplay", argsClass)
            .apply { isAccessible = true }
        val screenshotBuffer = captureMethod.invoke(null, args) ?: return null
        return extractHardwareBuffer(screenshotBuffer, "${scClass.simpleName}.captureDisplay")
    }

    // ------------------------------------------------------------------ Route 4: Android 16 QPR2 / 17+ async readback

    @SuppressLint("NewApi")
    private fun captureViaAsyncReadback(
        displayId: Int,
        captureSecureLayers: Boolean
    ): CaptureOutput.HardwareBufferResult? {
        val scClass = tryLoadClass("android.window.ScreenCapture") ?: return null
        val paramsClass = tryLoadClass("android.window.ScreenCapture\$ScreenCaptureParams") ?: return null
        val builderClass = tryLoadClass("android.window.ScreenCapture\$ScreenCaptureParams\$Builder") ?: return null

        val builder = builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(displayId)
        invokeOptional(builder, "setCaptureSecureLayers", captureSecureLayers)
        invokeOptional(builder, "setAllowProtected", captureSecureLayers)
        val params = builderClass.getMethod("build").invoke(builder) ?: return null

        val captureMethod = scClass.getMethod(
            "capture",
            paramsClass,
            Executor::class.java,
            OutcomeReceiver::class.java
        )

        val resultHolder = arrayOfNulls<Any>(1)
        val errorHolder = arrayOfNulls<Throwable>(1)
        val latch = CountDownLatch(1)

        val receiver = object : OutcomeReceiver<Any, Throwable> {
            override fun onResult(result: Any) {
                resultHolder[0] = result
                latch.countDown()
            }

            override fun onError(error: Throwable) {
                errorHolder[0] = error
                latch.countDown()
            }
        }

        captureMethod.invoke(null, params, Executor { it.run() }, receiver)
        if (!latch.await(5, TimeUnit.SECONDS)) {
            error("readback timed out")
        }
        errorHolder[0]?.let { throw it }
        val result = resultHolder[0] ?: return null
        return extractHardwareBuffer(result, "ScreenCapture.capture")
    }

    // ------------------------------------------------------------------ Route 5: Android 12–13 SurfaceControl.captureDisplay

    private fun captureViaSurfaceControlArgs(
        captureSecureLayers: Boolean
    ): CaptureOutput.HardwareBufferResult? {
        val scClass = Class.forName("android.view.SurfaceControl")
        val argsClass = tryLoadClass("android.view.SurfaceControl\$DisplayCaptureArgs") ?: return null
        val builderClass = tryLoadClass("android.view.SurfaceControl\$DisplayCaptureArgs\$Builder") ?: return null
        val token = getPrimaryDisplayToken() ?: return null

        val builder = builderClass.getDeclaredConstructor(IBinder::class.java)
            .apply { isAccessible = true }
            .newInstance(token)
        invokeOptional(builder, "setCaptureSecureLayers", captureSecureLayers)
        invokeOptional(builder, "setAllowProtected", captureSecureLayers)
        invokeOptional(builder, "setSecureLayersAllowed", captureSecureLayers)
        val args = invokeOptional(builder, "build") ?: return null

        val captureMethod = scClass.getDeclaredMethod("captureDisplay", argsClass)
            .apply { isAccessible = true }
        val screenshotBuffer = captureMethod.invoke(null, args) ?: return null
        return extractHardwareBuffer(screenshotBuffer, "SurfaceControl.captureDisplay")
    }

    // ------------------------------------------------------------------ Route 6: Android 11 SurfaceControl.screenshot*

    private fun captureViaAndroid11SurfaceControl(
        context: Context?,
        displayId: Int,
        captureSecureLayers: Boolean
    ): CaptureOutput? {
        val scClass = Class.forName("android.view.SurfaceControl")
        val token = getPrimaryDisplayToken()

        val sizeAndRot = resolveDisplaySizeAndRotation(context, displayId)
        val w = sizeAndRot[0]
        val h = sizeAndRot[1]
        val rot = sizeAndRot[2]

        if (token != null) {
            val methodNames = if (captureSecureLayers) {
                listOf("screenshotToBufferWithSecureLayersUnsafe", "screenshotToBuffer")
            } else {
                listOf("screenshotToBuffer")
            }
            for (name in methodNames) {
                try {
                    val m = scClass.getDeclaredMethod(
                        name,
                        IBinder::class.java,
                        Rect::class.java,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        Boolean::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType
                    ).apply { isAccessible = true }
                    val sgb = m.invoke(null, token, Rect(), w, h, false, rot) ?: continue
                    val extracted = extractHardwareBuffer(sgb, "SurfaceControl.$name")
                    if (extracted != null) return extracted
                } catch (_: Throwable) {
                }
            }
        }

        // Final fallback: SurfaceControl.screenshot(Rect, int, int, int) -> Bitmap
        val m = scClass.getDeclaredMethod(
            "screenshot",
            Rect::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType
        ).apply { isAccessible = true }
        val bmp = m.invoke(null, Rect(), w, h, rot) as? Bitmap ?: return null
        return CaptureOutput.BitmapResult(bmp, "SurfaceControl.screenshot")
    }

    // ------------------------------------------------------------------ Helpers

    private fun extractHardwareBuffer(
        screenshotObj: Any,
        route: String
    ): CaptureOutput.HardwareBufferResult? {
        val cls = screenshotObj.javaClass
        val hwBuf = (tryInvokeNoArg(screenshotObj, "getHardwareBuffer")
            ?: tryInvokeNoArg(screenshotObj, "getGraphicBuffer")?.let { gb ->
                // Android 11 GraphicBuffer -> HardwareBuffer
                HardwareBuffer::class.java
                    .getDeclaredMethod("createFromGraphicBuffer", gb.javaClass)
                    .apply { isAccessible = true }
                    .invoke(null, gb)
            }) as? HardwareBuffer ?: return null

        val colorSpace = tryInvokeNoArg(screenshotObj, "getColorSpace") as? ColorSpace
        val colorSpaceId = colorSpace?.id ?: ColorSpace.Named.SRGB.ordinal
        return CaptureOutput.HardwareBufferResult(hwBuf, colorSpaceId, route)
    }

    private fun getPrimaryDisplayToken(): IBinder? {
        // Android 14–16+: com.android.server.display.DisplayControl
        try {
            val dc = Class.forName("com.android.server.display.DisplayControl")
            val ids = dc.getMethod("getPhysicalDisplayIds").invoke(null) as? LongArray
            if (ids != null && ids.isNotEmpty()) {
                val token = dc.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
                    .invoke(null, ids[0]) as? IBinder
                if (token != null) return token
            }
        } catch (_: Throwable) {
        }

        // Android 11–13: SurfaceControl.getInternalDisplayToken() / getPhysicalDisplayIds()
        try {
            val sc = Class.forName("android.view.SurfaceControl")
            try {
                val token = sc.getMethod("getInternalDisplayToken").invoke(null) as? IBinder
                if (token != null) return token
            } catch (_: Throwable) {
            }
            try {
                val ids = sc.getMethod("getPhysicalDisplayIds").invoke(null) as? LongArray
                if (ids != null && ids.isNotEmpty()) {
                    val token = sc.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
                        .invoke(null, ids[0]) as? IBinder
                    if (token != null) return token
                }
            } catch (_: Throwable) {
            }
        } catch (_: Throwable) {
        }

        return null
    }

    @Suppress("DEPRECATION")
    private fun resolveDisplaySizeAndRotation(context: Context?, displayId: Int): IntArray {
        try {
            val dm = context?.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val display = dm?.getDisplay(displayId) ?: dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                val size = Point()
                display.getRealSize(size)
                return intArrayOf(size.x, size.y, display.rotation)
            }
        } catch (_: Throwable) {
        }
        return intArrayOf(0, 0, Surface.ROTATION_0)
    }

    private fun tryLoadClass(name: String): Class<*>? = try {
        Class.forName(name)
    } catch (_: Throwable) {
        null
    }

    private fun tryInvokeNoArg(target: Any, methodName: String): Any? = try {
        val m = target.javaClass.getMethod(methodName)
        m.isAccessible = true
        m.invoke(target)
    } catch (_: Throwable) {
        null
    }

    private fun invokeOptional(target: Any, name: String, vararg args: Any?): Any? {
        val m = findMethod(target.javaClass, name, *args) ?: return null
        return try {
            m.isAccessible = true
            m.invoke(target, *args)
        } catch (_: Throwable) {
            null
        }
    }

    private fun findMethod(cls: Class<*>, name: String, vararg args: Any?): Method? {
        for (m in cls.methods) {
            if (m.name != name || m.parameterTypes.size != args.size) continue
            var ok = true
            for (i in args.indices) {
                val p = m.parameterTypes[i]
                val a = args[i]
                ok = when {
                    a == null -> !p.isPrimitive
                    p.isPrimitive -> boxedType(p) == a.javaClass
                    else -> p.isAssignableFrom(a.javaClass)
                }
                if (!ok) break
            }
            if (ok) return m
        }
        return null
    }

    private fun boxedType(primitive: Class<*>): Class<*>? = when (primitive) {
        Int::class.javaPrimitiveType -> Integer::class.java
        Long::class.javaPrimitiveType -> java.lang.Long::class.java
        Boolean::class.javaPrimitiveType -> java.lang.Boolean::class.java
        Float::class.javaPrimitiveType -> java.lang.Float::class.java
        else -> null
    }

    private fun rootMessage(t: Throwable): String {
        var cur: Throwable = t
        var depth = 0
        while (cur.cause != null && cur.cause !== cur && depth < 6) {
            cur = cur.cause!!
            depth++
        }
        return "${cur.javaClass.simpleName}: ${cur.message ?: ""}"
    }
}
