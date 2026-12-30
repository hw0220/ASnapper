package com.asnapper.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import com.google.android.material.button.MaterialButton
import com.asnapper.app.ASnapperApp
import com.asnapper.app.BuildConfig
import com.asnapper.app.R
import com.asnapper.app.data.AppPrefs
import com.asnapper.app.data.HistoryItem
import com.asnapper.app.databinding.ActivityMainBinding
import com.asnapper.app.editor.ImageEditorActivity
import com.asnapper.app.ocr.OcrResultActivity
import com.asnapper.app.xposed.ASnapperBridgeProtocol
import com.asnapper.app.xposed.LSPosedBridgeClient
import com.asnapper.app.xposed.LSPosedServiceManager
import io.github.libxposed.service.HotReloadResult
import io.github.libxposed.service.XposedService

class MainActivity : AppCompatActivity(), LSPosedServiceManager.ServiceStateListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var app: ASnapperApp
    private lateinit var historyAdapter: HistoryAdapter

    private val historyListener: () -> Unit = {
        runOnUiThread { refreshHistory() }
    }

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshPermissionUi()
        app.syncOverlayServices()
    }

    private val galleryPickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        app.pinManager.releaseHideToken("gallery_pick")
        if (uri != null) {
            pinImageFromUri(uri)
        }
    }

    private var selectedTabId: Int = R.id.nav_home
    private var historySelectionMode: Boolean = false
    private val selectedHistoryPaths = LinkedHashSet<String>()
    private var currentHistoryItems: List<HistoryItem> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        app = ASnapperApp.from(this)
        binding.tvAppTitle.text = "ASnapper v${BuildConfig.VERSION_NAME}"

        val density = resources.displayMetrics.density
        val padH = (16 * density).toInt()
        val headerPadTop = (14 * density).toInt()
        val headerPadBottom = (10 * density).toInt()
        val contentPadTop = (4 * density).toInt()
        val contentPadBottom = (20 * density).toInt()

        ViewCompat.setOnApplyWindowInsetsListener(binding.mainRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            binding.topHeader.setPadding(
                padH + bars.left,
                headerPadTop + bars.top,
                padH + bars.right,
                headerPadBottom
            )
            binding.mainContent.setPadding(
                padH + bars.left,
                contentPadTop,
                padH + bars.right,
                contentPadBottom
            )
            binding.bottomNav.setPadding(bars.left, 0, bars.right, bars.bottom)
            insets
        }

        setupBottomNavigation(savedInstanceState)
        setupPermissionsClicks()
        setupSettingsUi()
        setupQuickActions()
        setupHistoryList()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_SELECTED_TAB, selectedTabId)
    }

    private fun setupBottomNavigation(savedInstanceState: Bundle?) {
        selectedTabId = savedInstanceState?.getInt(STATE_SELECTED_TAB, R.id.nav_home) ?: R.id.nav_home
        binding.bottomNav.setOnItemSelectedListener { item ->
            switchTab(item.itemId)
            true
        }
        binding.bottomNav.setOnItemReselectedListener {
            binding.mainScroll.smoothScrollTo(0, 0)
        }
        binding.tvTopLspBadge.setOnClickListener {
            handleLspModuleStatusClick()
        }
        binding.bottomNav.selectedItemId = selectedTabId
        switchTab(selectedTabId)
    }

    private fun switchTab(tabId: Int) {
        selectedTabId = tabId
        if (tabId != R.id.nav_history && historySelectionMode) {
            exitHistorySelectionMode()
        }
        binding.pageHome.visibility = if (tabId == R.id.nav_home) View.VISIBLE else View.GONE
        binding.pageGesture.visibility = if (tabId == R.id.nav_gesture) View.VISIBLE else View.GONE
        binding.pageCapture.visibility = if (tabId == R.id.nav_capture) View.VISIBLE else View.GONE
        binding.pageHistory.visibility = if (tabId == R.id.nav_history) View.VISIBLE else View.GONE

        updateHeaderSubtitle()
        binding.mainScroll.scrollTo(0, 0)
    }

    private fun updateHeaderSubtitle() {
        binding.tvHeaderSubtitle.text = when (selectedTabId) {
            R.id.nav_gesture -> "手势 · 双指下滑截屏与滑动距离"
            R.id.nav_capture -> "截屏 · 截屏策略、延时与触发"
            R.id.nav_history -> "记录 · 临时截图历史（上限 ${app.prefs.historyMaxCount} 张）"
            else -> "概览 · 权限状态与快捷截屏"
        }
    }

    override fun onStart() {
        super.onStart()
        LSPosedServiceManager.addListener(this, notifyImmediately = false)
    }

    override fun onStop() {
        LSPosedServiceManager.removeListener(this)
        super.onStop()
    }

    override fun onServiceStateChanged(service: XposedService?) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                refreshPermissionUi()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        app.historyRepo.addChangeListener(historyListener)
        refreshPermissionUi()
        refreshOcrDefaultAppsUi()
        refreshHistory()
        app.syncOverlayServices()
    }

    override fun onPause() {
        super.onPause()
        app.historyRepo.removeChangeListener(historyListener)
    }

    private fun setupQuickActions() {
        binding.btnCaptureNow.setOnClickListener {
            if (!app.hasOverlayPermission() || !app.isLSPosedReady()) {
                Toast.makeText(this, "请先开启「悬浮窗权限」并在 LSPosed (API 102) 中激活模块", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            moveTaskToBack(true)
            app.triggerScreenshot(extraDelayMs = 360L)
        }

        binding.btnPickGallery.setOnClickListener {
            if (!app.hasOverlayPermission()) {
                Toast.makeText(this, "请先开启「悬浮窗权限」", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            app.pinManager.acquireHideToken("gallery_pick")
            galleryPickerLauncher.launch("image/*")
        }
    }

    private fun pinImageFromUri(uri: Uri) {
        try {
            val bitmap = contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream)
            }
            if (bitmap == null) {
                Toast.makeText(this, "无法读取该图片", Toast.LENGTH_SHORT).show()
                return
            }
            val file = app.historyRepo.saveToHistory(bitmap)
            app.pinManager.pinBitmap(bitmap, file.absolutePath, null)
            app.syncOverlayServices()
            Toast.makeText(this, "已贴图到桌面，双击图片可关闭或编辑", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "读取图片失败：${e.localizedMessage}", Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("BatteryLife")
    private fun setupPermissionsClicks() {
        binding.btnOverlayPerm.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        binding.btnLspModuleStatus.setOnClickListener {
            handleLspModuleStatusClick()
        }

        binding.btnNotificationPerm.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        binding.btnBatteryPerm.setOnClickListener {
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: Exception) {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                }
            }
        }
    }

    private fun handleLspModuleStatusClick() {
        val bridgeInfo = app.getLSPosedBridgeInfo()
        val xposedService = LSPosedServiceManager.service

        if (bridgeInfo != null) {
            showLspActiveDialog(bridgeInfo, xposedService)
            return
        }

        if (xposedService != null && !LSPosedServiceManager.isSystemInScope()) {
            val requested = LSPosedServiceManager.requestSystemScope(object : XposedService.OnScopeEventListener {
                override fun onScopeRequestApproved(approved: List<String>) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "已授权 system 作用域，请重启一次设备使系统钩子生效", Toast.LENGTH_LONG).show()
                        refreshPermissionUi()
                    }
                }

                override fun onScopeRequestFailed(message: String) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "作用域申请失败：$message", Toast.LENGTH_LONG).show()
                    }
                }
            })
            if (requested) return
        }

        val guideMsg = if (xposedService != null) {
            "检测到 ${xposedService.frameworkName} (API ${xposedService.apiVersion}) 服务已连接，但 system_server 尚未加载本模块。\n\n" +
                "请确认已勾选「系统框架 (system)」作用域，并重启一次设备即可生效。\n" +
                "首次重启生效后，后续更新本模块将支持 API 102 热重载，无需再次重启。"
        } else {
            "本版本为 LSPosed (libxposed API 102) 模块，无需开启无障碍服务：\n\n" +
                "1. 在支持 libxposed API 102 的 LSPosed 框架中启用 ASnapper；\n" +
                "2. 确保作用域已勾选「系统框架 (system)」；\n" +
                "3. 重启一次设备即可开启系统级免弹窗截屏与受保护页面截屏。"
        }
        AlertDialog.Builder(this)
            .setTitle("LSPosed (API 102) 激活说明")
            .setMessage(guideMsg)
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun showLspActiveDialog(
        bridgeInfo: LSPosedBridgeClient.BridgeInfo,
        xposedService: XposedService?
    ) {
        val targets = LSPosedServiceManager.getRunningTargets()
        val targetsSummary = if (targets.isEmpty()) {
            "system_server (已响应 Binder 桥接)"
        } else {
            targets.joinToString("\n") { "• ${it.processName} (pid=${it.pid}, 状态=${it.state})" }
        }
        val msg = buildString {
            appendLine("模块版本：v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})")
            appendLine("框架：${bridgeInfo.frameworkName} ${bridgeInfo.frameworkVersion} (${bridgeInfo.frameworkVersionCode})")
            appendLine("Xposed API：${bridgeInfo.apiVersion}")
            appendLine("模块运行代数：第 ${bridgeInfo.generation} 代")
            appendLine("截屏通道：${bridgeInfo.lastRoute}")
            appendLine("双指手势钩子：${if (bridgeInfo.pointerHookInstalled) "已挂载 ✓" else "未挂载"}")
            if (bridgeInfo.colorOsBypassHookCount > 0) {
                appendLine("ColorOS 冷启穿透：已挂载 ${bridgeInfo.colorOsBypassHookCount} 项 ✓")
            }
            appendLine("双指触发统计：${bridgeInfo.gestureTriggerCount} 次（${bridgeInfo.lastWakeStatus}）")
            appendLine("当前目标：")
            append(targetsSummary)
        }

        val builder = AlertDialog.Builder(this)
            .setTitle("LSPosed (API 102) 已激活")
            .setMessage(msg)
            .setPositiveButton("确定", null)

        if (xposedService != null && xposedService.apiVersion >= XposedService.API_102 && targets.isNotEmpty()) {
            builder.setNeutralButton("触发热重载 (API 102)") { _, _ ->
                triggerHotReload()
            }
        }
        builder.show()
    }

    private fun triggerHotReload() {
        LSPosedServiceManager.hotReloadTargets(
            onResult = { target, result ->
                runOnUiThread {
                    val statusText = when (result.status) {
                        HotReloadResult.Status.SUCCEEDED -> "热重载成功"
                        HotReloadResult.Status.FAILED -> "热重载失败${result.message?.let { "：$it" } ?: ""}"
                        HotReloadResult.Status.UNSUPPORTED -> "当前目标不支持热重载"
                        HotReloadResult.Status.IN_PROGRESS -> "正在热重载中"
                        HotReloadResult.Status.PROCESS_DIED -> "目标进程已退出"
                    }
                    Toast.makeText(this, "${target.processName}：$statusText", Toast.LENGTH_LONG).show()
                    refreshPermissionUi()
                }
            },
            onUnavailable = { reason ->
                runOnUiThread {
                    Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
                }
            }
        )
    }

    private fun refreshPermissionUi() {
        val overlayOk = app.hasOverlayPermission()
        val bridgeInfo = app.getLSPosedBridgeInfo()
        val xposedService = LSPosedServiceManager.service
        val lspOk = bridgeInfo != null
        val hasStaleTarget = LSPosedServiceManager.hasStaleTarget()

        val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)

        stylePermBadge(binding.btnOverlayPerm, overlayOk)
        stylePermBadge(binding.btnNotificationPerm, notifOk)
        stylePermBadge(binding.btnBatteryPerm, batteryOk)

        // Style LSPosed API 102 badge & dynamic subtitle (both Overview card and fixed Top Header pill)
        when {
            lspOk && hasStaleTarget -> {
                styleCustomBadge(binding.btnLspModuleStatus, "热重载", R.color.primary, R.color.primary_soft)
                styleCustomBadge(binding.tvTopLspBadge, "可热重载", R.color.primary, R.color.primary_soft)
                binding.tvLspModuleSubtitle.text =
                    "${bridgeInfo!!.frameworkName} · API ${bridgeInfo.apiVersion} · 检测到新版本，点击可热重载"
            }
            lspOk -> {
                stylePermBadge(binding.btnLspModuleStatus, true, grantedText = "已激活 ✓")
                stylePermBadge(binding.tvTopLspBadge, true, grantedText = "API ${bridgeInfo!!.apiVersion} ✓")
                binding.tvLspModuleSubtitle.text =
                    "${bridgeInfo.frameworkName} ${bridgeInfo.frameworkVersion} · API ${bridgeInfo.apiVersion} · 第 ${bridgeInfo.generation} 代运行中"
            }
            xposedService != null && !LSPosedServiceManager.isSystemInScope() -> {
                styleCustomBadge(binding.btnLspModuleStatus, "申请作用域", R.color.status_warn, R.color.status_warn_bg)
                styleCustomBadge(binding.tvTopLspBadge, "待授权", R.color.status_warn, R.color.status_warn_bg)
                binding.tvLspModuleSubtitle.text =
                    "${xposedService.frameworkName} (API ${xposedService.apiVersion}) 已连接，点击申请 system 作用域"
            }
            xposedService != null -> {
                styleCustomBadge(binding.btnLspModuleStatus, "待重启", R.color.status_warn, R.color.status_warn_bg)
                styleCustomBadge(binding.tvTopLspBadge, "待重启", R.color.status_warn, R.color.status_warn_bg)
                binding.tvLspModuleSubtitle.text =
                    "${xposedService.frameworkName} (API ${xposedService.apiVersion}) 已勾选 system，重启设备生效"
            }
            else -> {
                styleCustomBadge(binding.btnLspModuleStatus, "未激活", R.color.status_warn, R.color.status_warn_bg)
                styleCustomBadge(binding.tvTopLspBadge, "未激活", R.color.status_warn, R.color.status_warn_bg)
                binding.tvLspModuleSubtitle.text =
                    "免无障碍系统级截屏，请在 LSPosed (API 102+) 启用并勾选 system 作用域"
            }
        }

        binding.lspGuideBox.visibility = if (lspOk) View.GONE else View.VISIBLE
    }

    private fun stylePermBadge(tv: TextView, granted: Boolean, grantedText: String = "已开启 ✓") {
        styleCustomBadge(
            tv,
            if (granted) grantedText else "去开启",
            if (granted) R.color.status_ok else R.color.status_warn,
            if (granted) R.color.status_ok_bg else R.color.status_warn_bg
        )
    }

    private fun styleCustomBadge(tv: TextView, text: String, textColorRes: Int, bgColorRes: Int) {
        val density = resources.displayMetrics.density
        tv.text = text
        tv.setTextColor(ContextCompat.getColor(this, textColorRes))
        tv.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 16f * density
            setColor(ContextCompat.getColor(this@MainActivity, bgColorRes))
        }
    }

    private fun setupSettingsUi() {
        val prefs = app.prefs

        binding.switchAutoBoot.isChecked = prefs.autoStartOnBoot
        binding.switchAutoBoot.setOnCheckedChangeListener { _, checked ->
            prefs.autoStartOnBoot = checked
        }

        setupTwoFingerGestureSettings()
        setupShareWatermarkSettings()
        setupOcrDefaultAppsSettings()

        binding.switchAreaCrop.isChecked = prefs.areaCropEnabled
        binding.switchAreaCrop.setOnCheckedChangeListener { _, checked ->
            prefs.areaCropEnabled = checked
        }

        binding.switchCaptureSecure.isChecked = prefs.captureSecureLayers
        binding.switchCaptureSecure.setOnCheckedChangeListener { _, checked ->
            prefs.captureSecureLayers = checked
        }

        binding.switchShake.isChecked = prefs.shakeToCapture
        binding.switchShake.setOnCheckedChangeListener { _, checked ->
            prefs.shakeToCapture = checked
            app.syncOverlayServices()
        }

        binding.switchAutoSave.isChecked = prefs.autoSaveToGallery
        binding.switchAutoSave.setOnCheckedChangeListener { _, checked ->
            prefs.autoSaveToGallery = checked
        }

        binding.switchHidePins.isChecked = prefs.hidePinsDuringCapture
        binding.switchHidePins.setOnCheckedChangeListener { _, checked ->
            prefs.hidePinsDuringCapture = checked
        }

        binding.btnDelay0.setOnClickListener {
            prefs.captureDelaySec = 0
            refreshDelayButtons()
        }
        binding.btnDelay3.setOnClickListener {
            prefs.captureDelaySec = 3
            refreshDelayButtons()
        }
        binding.btnDelay5.setOnClickListener {
            prefs.captureDelaySec = 5
            refreshDelayButtons()
        }
        refreshDelayButtons()
    }

    private data class AppChoiceItem(
        val packageName: String,
        val activityName: String,
        val action: String,
        val label: String,
        val subtitle: String,
        val icon: android.graphics.drawable.Drawable?
    )

    private fun setupOcrDefaultAppsSettings() {
        val openTranslatePicker = View.OnClickListener { showTranslatorAppPicker() }
        val openBrowserPicker = View.OnClickListener { showBrowserAppPicker() }

        binding.rowOcrTranslateApp.setOnClickListener(openTranslatePicker)
        binding.btnPickOcrTranslate.setOnClickListener(openTranslatePicker)
        binding.rowOcrBrowserApp.setOnClickListener(openBrowserPicker)
        binding.btnPickOcrBrowser.setOnClickListener(openBrowserPicker)

        refreshOcrDefaultAppsUi()
    }

    private fun refreshOcrDefaultAppsUi() {
        val prefs = app.prefs
        val tPkg = prefs.ocrTranslatePackage
        val bPkg = prefs.ocrBrowserPackage

        val tLabel = if (tPkg.isNotEmpty() && isPackageInstalled(tPkg)) {
            prefs.ocrTranslateLabel.ifEmpty { resolveAppLabel(tPkg) }
        } else {
            ""
        }
        val bLabel = if (bPkg.isNotEmpty() && isPackageInstalled(bPkg)) {
            prefs.ocrBrowserLabel.ifEmpty { resolveAppLabel(bPkg) }
        } else {
            ""
        }

        binding.tvOcrTranslateValue.text = if (tLabel.isNotEmpty()) tLabel else "未设置（使用默认浏览器翻译）"
        binding.tvOcrBrowserValue.text = if (bLabel.isNotEmpty()) bLabel else "跟随系统默认浏览器"

        styleCustomBadge(
            binding.btnPickOcrTranslate,
            if (tLabel.isNotEmpty()) "更改" else "选择",
            R.color.primary,
            R.color.primary_soft
        )
        styleCustomBadge(
            binding.btnPickOcrBrowser,
            if (bLabel.isNotEmpty()) "更改" else "选择",
            R.color.primary,
            R.color.primary_soft
        )
    }

    private fun isPackageInstalled(pkg: String): Boolean {
        return try {
            packageManager.getApplicationInfo(pkg, 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun resolveAppLabel(pkg: String): String {
        return try {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(ai).toString()
        } catch (_: Exception) {
            pkg
        }
    }

    private fun showTranslatorAppPicker() {
        val pm = packageManager
        val items = mutableListOf<AppChoiceItem>()
        val seenKeys = HashSet<String>()
        val seenPackages = HashSet<String>()

        items.add(
            AppChoiceItem(
                packageName = "",
                activityName = "",
                action = "",
                label = "未设置（使用默认浏览器网页翻译）",
                subtitle = "点击翻译时直接用默认浏览器打开百度翻译",
                icon = null
            )
        )

        // 1. Dedicated ACTION_TRANSLATE apps
        val translateIntent = Intent("android.intent.action.TRANSLATE").setType("text/plain")
        for (ri in pm.queryIntentActivities(translateIntent, PackageManager.MATCH_ALL)) {
            val pkg = ri.activityInfo?.packageName ?: continue
            val act = ri.activityInfo?.name ?: continue
            if (pkg == packageName) continue
            val key = "$pkg/$act"
            if (!seenKeys.add(key)) continue
            seenPackages.add(pkg)
            val appName = resolveAppLabel(pkg)
            val actLabel = ri.loadLabel(pm)?.toString().orEmpty()
            val display = if (actLabel.isNotEmpty() && actLabel != appName) "$appName · $actLabel" else appName
            items.add(
                AppChoiceItem(
                    packageName = pkg,
                    activityName = act,
                    action = AppPrefs.TRANSLATE_ACTION_TRANSLATE,
                    label = display,
                    subtitle = "支持直接翻译 · $pkg",
                    icon = try { ri.loadIcon(pm) } catch (_: Throwable) { null }
                )
            )
        }

        // 2. Dedicated ACTION_PROCESS_TEXT apps (Google Translate, DeepL, Youdao, Baidu, Eudic, ColorOS, etc.)
        val processIntent = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
        val processCandidates = pm.queryIntentActivities(processIntent, PackageManager.MATCH_ALL)
            .sortedByDescending { ri ->
                val text = "${ri.loadLabel(pm)} ${ri.activityInfo?.packageName}".lowercase()
                if (isTranslateKeyword(text)) 1 else 0
            }
        for (ri in processCandidates) {
            val pkg = ri.activityInfo?.packageName ?: continue
            val act = ri.activityInfo?.name ?: continue
            if (pkg == packageName) continue
            val key = "$pkg/$act"
            if (!seenKeys.add(key)) continue
            seenPackages.add(pkg)
            val appName = resolveAppLabel(pkg)
            val actLabel = ri.loadLabel(pm)?.toString().orEmpty()
            val display = if (actLabel.isNotEmpty() && actLabel != appName) "$appName · $actLabel" else appName
            items.add(
                AppChoiceItem(
                    packageName = pkg,
                    activityName = act,
                    action = AppPrefs.TRANSLATE_ACTION_PROCESS_TEXT,
                    label = display,
                    subtitle = "支持选词直译 · $pkg",
                    icon = try { ri.loadIcon(pm) } catch (_: Throwable) { null }
                )
            )
        }

        // 3. Other installed launcher apps (so user can choose ANY app on device as translator)
        val sendTextPkgs = pm.queryIntentActivities(
            Intent(Intent.ACTION_SEND).setType("text/plain"),
            PackageManager.MATCH_ALL
        ).mapNotNull { it.activityInfo?.packageName }.toSet()

        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val otherApps = pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
            .mapNotNull { ri ->
                val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == packageName || !seenPackages.add(pkg)) return@mapNotNull null
                val label = ri.loadLabel(pm)?.toString().orEmpty().ifEmpty { pkg }
                val action = if (sendTextPkgs.contains(pkg)) {
                    AppPrefs.TRANSLATE_ACTION_SEND
                } else {
                    AppPrefs.TRANSLATE_ACTION_LAUNCH
                }
                val hint = if (action == AppPrefs.TRANSLATE_ACTION_SEND) {
                    "支持文本传入 · $pkg"
                } else {
                    "复制文字并打开 · $pkg"
                }
                AppChoiceItem(
                    packageName = pkg,
                    activityName = "",
                    action = action,
                    label = label,
                    subtitle = hint,
                    icon = try { ri.loadIcon(pm) } catch (_: Throwable) { null }
                )
            }
            .sortedWith(
                compareByDescending<AppChoiceItem> { isTranslateKeyword("${it.label} ${it.packageName}".lowercase()) }
                    .thenBy { it.label.lowercase() }
            )
        items.addAll(otherApps)

        val currentPkg = app.prefs.ocrTranslatePackage
        val currentAct = app.prefs.ocrTranslateActivity
        showAppPickerDialog(
            title = "选择默认翻译软件",
            items = items,
            isSelected = { item ->
                item.packageName == currentPkg && (item.activityName == currentAct || currentAct.isEmpty())
            }
        ) { chosen ->
            app.prefs.ocrTranslatePackage = chosen.packageName
            app.prefs.ocrTranslateActivity = chosen.activityName
            app.prefs.ocrTranslateAction = chosen.action
            app.prefs.ocrTranslateLabel = if (chosen.packageName.isEmpty()) "" else chosen.label
            refreshOcrDefaultAppsUi()
            Toast.makeText(
                this,
                if (chosen.packageName.isEmpty()) "已恢复为默认浏览器翻译" else "默认翻译已设为：${chosen.label}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun isTranslateKeyword(text: String): Boolean {
        return text.contains("翻") || text.contains("译") || text.contains("词典") ||
            text.contains("translate") || text.contains("dict") || text.contains("deepl") ||
            text.contains("youdao") || text.contains("eudic") || text.contains("fanyi") ||
            text.contains("bing") || text.contains("papago")
    }

    private fun showBrowserAppPicker() {
        val pm = packageManager
        val items = mutableListOf<AppChoiceItem>()
        items.add(
            AppChoiceItem(
                packageName = "",
                activityName = "",
                action = "",
                label = "跟随系统默认浏览器",
                subtitle = "自动使用系统默认浏览器打开搜索页",
                icon = null
            )
        )

        val seenPkgs = HashSet<String>()
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.baidu.com"))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        val browsers = pm.queryIntentActivities(probe, PackageManager.MATCH_ALL)
            .mapNotNull { ri ->
                val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == packageName || !seenPkgs.add(pkg)) return@mapNotNull null
                val label = resolveAppLabel(pkg)
                AppChoiceItem(
                    packageName = pkg,
                    activityName = "",
                    action = "",
                    label = label,
                    subtitle = pkg,
                    icon = try { ri.loadIcon(pm) } catch (_: Throwable) { null }
                )
            }
            .sortedBy { it.label.lowercase() }
        items.addAll(browsers)

        val currentPkg = app.prefs.ocrBrowserPackage
        showAppPickerDialog(
            title = "选择默认浏览器",
            items = items,
            isSelected = { item -> item.packageName == currentPkg }
        ) { chosen ->
            app.prefs.ocrBrowserPackage = chosen.packageName
            app.prefs.ocrBrowserLabel = if (chosen.packageName.isEmpty()) "" else chosen.label
            refreshOcrDefaultAppsUi()
            Toast.makeText(
                this,
                if (chosen.packageName.isEmpty()) "已设为跟随系统默认浏览器" else "默认浏览器已设为：${chosen.label}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun showAppPickerDialog(
        title: String,
        items: List<AppChoiceItem>,
        isSelected: (AppChoiceItem) -> Boolean,
        onPicked: (AppChoiceItem) -> Unit
    ) {
        val density = resources.displayMetrics.density
        val adapter = object : android.widget.ArrayAdapter<AppChoiceItem>(this, 0, items) {
            override fun getView(
                position: Int,
                convertView: View?,
                parent: android.view.ViewGroup
            ): View {
                val item = items[position]
                val selected = isSelected(item)
                val row = android.widget.LinearLayout(context).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(
                        (18 * density).toInt(),
                        (11 * density).toInt(),
                        (18 * density).toInt(),
                        (11 * density).toInt()
                    )
                    if (selected) {
                        setBackgroundColor(ContextCompat.getColor(context, R.color.primary_soft))
                    }
                }

                val iconView = android.widget.ImageView(context).apply {
                    val sz = (34 * density).toInt()
                    layoutParams = android.widget.LinearLayout.LayoutParams(sz, sz).apply {
                        marginEnd = (12 * density).toInt()
                    }
                    scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                    if (item.icon != null) {
                        setImageDrawable(item.icon)
                    } else {
                        setImageResource(R.drawable.ic_menu_ocr)
                        setColorFilter(ContextCompat.getColor(context, R.color.primary))
                    }
                }
                row.addView(iconView)

                val textCol = android.widget.LinearLayout(context).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        0,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f
                    )
                }
                val titleTv = TextView(context).apply {
                    text = item.label
                    textSize = 14f
                    setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                    setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                val subTv = TextView(context).apply {
                    text = item.subtitle
                    textSize = 11.5f
                    setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                textCol.addView(titleTv)
                textCol.addView(subTv)
                row.addView(textCol)

                if (selected) {
                    val checkTv = TextView(context).apply {
                        text = "✓"
                        textSize = 16f
                        setTextColor(ContextCompat.getColor(context, R.color.primary))
                        setTypeface(null, android.graphics.Typeface.BOLD)
                        setPadding((8 * density).toInt(), 0, 0, 0)
                    }
                    row.addView(checkTv)
                }
                return row
            }
        }

        AlertDialog.Builder(this)
            .setTitle(title)
            .setAdapter(adapter) { _, which ->
                onPicked(items[which])
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun setupShareWatermarkSettings() {
        val prefs = app.prefs

        binding.switchShareWatermark.isChecked = prefs.shareWatermarkEnabled
        binding.switchShareWatermark.setOnCheckedChangeListener { _, checked ->
            prefs.shareWatermarkEnabled = checked
            refreshShareWatermarkUi()
        }

        binding.btnWatermarkSingle.setOnClickListener {
            prefs.shareWatermarkLevel = AppPrefs.WATERMARK_SINGLE
            refreshShareWatermarkUi()
        }
        binding.btnWatermarkDiagonal.setOnClickListener {
            prefs.shareWatermarkLevel = AppPrefs.WATERMARK_DIAGONAL
            refreshShareWatermarkUi()
        }
        binding.btnWatermarkDense.setOnClickListener {
            prefs.shareWatermarkLevel = AppPrefs.WATERMARK_DENSE
            refreshShareWatermarkUi()
        }

        binding.etWatermarkText.setText(prefs.shareWatermarkText)
        binding.etWatermarkText.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                prefs.shareWatermarkText = s?.toString().orEmpty()
            }
        })

        refreshShareWatermarkUi()
    }

    private fun refreshShareWatermarkUi() {
        val prefs = app.prefs
        val enabled = prefs.shareWatermarkEnabled
        val level = prefs.shareWatermarkLevel

        binding.watermarkOptionsBox.alpha = if (enabled) 1.0f else 0.48f
        binding.btnWatermarkSingle.isEnabled = enabled
        binding.btnWatermarkDiagonal.isEnabled = enabled
        binding.btnWatermarkDense.isEnabled = enabled
        binding.etWatermarkText.isEnabled = enabled

        styleToggleBtn(binding.btnWatermarkSingle, level == AppPrefs.WATERMARK_SINGLE)
        styleToggleBtn(binding.btnWatermarkDiagonal, level == AppPrefs.WATERMARK_DIAGONAL)
        styleToggleBtn(binding.btnWatermarkDense, level == AppPrefs.WATERMARK_DENSE)
    }

    private fun setupTwoFingerGestureSettings() {
        val prefs = app.prefs

        binding.switchTwoFingerSwipe.isChecked = prefs.twoFingerSwipeEnabled
        binding.switchTwoFingerSwipe.setOnCheckedChangeListener { _, checked ->
            prefs.twoFingerSwipeEnabled = checked
            refreshTwoFingerGestureUi()
            app.syncGestureConfig()
        }

        // Minimum two-finger downward swipe distance: 40dp .. 200dp
        val minDist = ASnapperBridgeProtocol.MIN_TWO_FINGER_DISTANCE_DP
        val maxDist = ASnapperBridgeProtocol.MAX_TWO_FINGER_DISTANCE_DP
        binding.seekTwoFingerSwipeDist.max = maxDist - minDist
        binding.seekTwoFingerSwipeDist.progress = (prefs.twoFingerSwipeDistanceDp - minDist).coerceIn(0, maxDist - minDist)
        binding.seekTwoFingerSwipeDist.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val dp = minDist + progress
                prefs.twoFingerSwipeDistanceDp = dp
                refreshTwoFingerGestureUi()
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}

            override fun onStopTrackingTouch(sb: SeekBar?) {
                app.syncGestureConfig()
            }
        })

        refreshTwoFingerGestureUi()
    }

    private fun refreshTwoFingerGestureUi() {
        val prefs = app.prefs
        val enabled = prefs.twoFingerSwipeEnabled
        val distDp = prefs.twoFingerSwipeDistanceDp

        binding.seekTwoFingerSwipeDist.isEnabled = enabled
        binding.twoFingerRangeCard.alpha = if (enabled) 1.0f else 0.48f

        binding.tvTwoFingerSwipeDist.text = "下滑触发距离：${distDp}dp"
        binding.twoFingerSwipePreview.updatePreview(enabled, distDp)
    }

    private fun refreshDelayButtons() {
        val sec = app.prefs.captureDelaySec
        styleToggleBtn(binding.btnDelay0, sec == 0)
        styleToggleBtn(binding.btnDelay3, sec == 3)
        styleToggleBtn(binding.btnDelay5, sec == 5)
    }

    private fun styleToggleBtn(btn: MaterialButton, selected: Boolean) {
        if (selected) {
            btn.setBackgroundColor(ContextCompat.getColor(this, R.color.primary))
            btn.setTextColor(Color.WHITE)
        } else {
            btn.setBackgroundColor(Color.TRANSPARENT)
            btn.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        }
    }

    private fun setupHistoryList() {
        historyAdapter = HistoryAdapter(
            onItemClick = { item ->
                if (historySelectionMode) {
                    toggleHistoryItemSelection(item)
                } else {
                    showHistoryItemDialog(item)
                }
            },
            onItemLongClick = { item ->
                if (!historySelectionMode) {
                    historySelectionMode = true
                    selectedHistoryPaths.clear()
                }
                toggleHistoryItemSelection(item)
            }
        )
        binding.rvHistory.layoutManager = GridLayoutManager(this, 3)
        binding.rvHistory.adapter = historyAdapter

        // Configurable history limit: 10 .. 200 (step 5, default 30)
        val minCount = AppPrefs.MIN_HISTORY_MAX
        val maxCount = AppPrefs.MAX_HISTORY_MAX
        val step = AppPrefs.HISTORY_STEP
        val maxSteps = (maxCount - minCount) / step
        binding.seekHistoryLimit.max = maxSteps
        val initialLimit = app.prefs.historyMaxCount
        binding.seekHistoryLimit.progress = ((initialLimit - minCount) / step).coerceIn(0, maxSteps)
        updateHistoryLimitLabels(initialLimit)

        binding.seekHistoryLimit.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val count = (minCount + progress * step).coerceIn(minCount, maxCount)
                app.prefs.historyMaxCount = count
                updateHistoryLimitLabels(count)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}

            override fun onStopTrackingTouch(sb: SeekBar?) {
                app.historyRepo.pruneToLimit()
                refreshHistory()
            }
        })

        binding.btnSelectHistory.setOnClickListener {
            if (currentHistoryItems.isEmpty()) return@setOnClickListener
            if (historySelectionMode) {
                exitHistorySelectionMode()
            } else {
                historySelectionMode = true
                selectedHistoryPaths.clear()
                refreshHistorySelectionUi()
            }
        }

        binding.btnSelectAllHistory.setOnClickListener {
            if (!historySelectionMode || currentHistoryItems.isEmpty()) return@setOnClickListener
            if (selectedHistoryPaths.size >= currentHistoryItems.size) {
                selectedHistoryPaths.clear()
            } else {
                selectedHistoryPaths.clear()
                currentHistoryItems.forEach { selectedHistoryPaths.add(it.file.absolutePath) }
            }
            refreshHistorySelectionUi()
        }

        binding.btnShareSelectedHistory.setOnClickListener {
            if (selectedHistoryPaths.isEmpty()) return@setOnClickListener
            val toShare = currentHistoryItems
                .filter { selectedHistoryPaths.contains(it.file.absolutePath) }
                .map { it.file }
            if (toShare.isEmpty()) return@setOnClickListener

            val ok = app.historyRepo.shareHistoryItems(toShare)
            if (ok) {
                exitHistorySelectionMode()
            } else {
                Toast.makeText(this, "分享失败，请重试", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnDeleteSelectedHistory.setOnClickListener {
            if (selectedHistoryPaths.isEmpty()) return@setOnClickListener
            val toDelete = currentHistoryItems
                .filter { selectedHistoryPaths.contains(it.file.absolutePath) }
                .map { it.file }
            if (toDelete.isEmpty()) return@setOnClickListener

            AlertDialog.Builder(this)
                .setTitle("删除所选 ${toDelete.size} 张记录？")
                .setMessage("不会影响已保存到系统相册的图片。")
                .setPositiveButton("删除") { _, _ ->
                    val deleted = app.historyRepo.deleteHistoryItems(toDelete)
                    exitHistorySelectionMode()
                    Toast.makeText(this, "已删除 $deleted 张临时记录", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("取消", null)
                .show()
        }

        binding.btnClearHistory.setOnClickListener {
            if (currentHistoryItems.isEmpty()) return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle("清空全部临时截图记录？")
                .setMessage("将清空全部 ${currentHistoryItems.size} 张临时记录，不会影响已保存到系统相册的图片。")
                .setPositiveButton("清空") { _, _ ->
                    exitHistorySelectionMode()
                    app.historyRepo.clearHistory()
                    refreshHistory()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun updateHistoryLimitLabels(limit: Int) {
        binding.tvHistoryLimit.text = "保存上限：${limit} 张（最高 ${AppPrefs.MAX_HISTORY_MAX} 张）"
        binding.tvHistorySubtitle.text = "保留最近 ${limit} 张临时记录，点击可操作，长按或点「选择」可批量分享或删除"
        if (selectedTabId == R.id.nav_history) {
            updateHeaderSubtitle()
        }
        binding.tvHistoryTitle.text = if (currentHistoryItems.isEmpty()) {
            "临时截图记录"
        } else {
            "临时截图记录（${currentHistoryItems.size} / ${limit}）"
        }
    }

    private fun toggleHistoryItemSelection(item: HistoryItem) {
        val path = item.file.absolutePath
        if (!selectedHistoryPaths.add(path)) {
            selectedHistoryPaths.remove(path)
        }
        refreshHistorySelectionUi()
    }

    private fun exitHistorySelectionMode() {
        historySelectionMode = false
        selectedHistoryPaths.clear()
        refreshHistorySelectionUi()
    }

    private fun refreshHistorySelectionUi() {
        val hasItems = currentHistoryItems.isNotEmpty()
        if (!hasItems && historySelectionMode) {
            historySelectionMode = false
            selectedHistoryPaths.clear()
        }

        binding.btnSelectHistory.visibility = if (hasItems) View.VISIBLE else View.GONE
        binding.btnClearHistory.visibility = if (hasItems) View.VISIBLE else View.GONE
        binding.btnSelectHistory.text = if (historySelectionMode) "取消选择" else "选择"

        binding.historySelectionBar.visibility = if (historySelectionMode && hasItems) View.VISIBLE else View.GONE
        val selectedCount = selectedHistoryPaths.size
        binding.tvSelectedCount.text = "已选 $selectedCount 张"
        val allSelected = hasItems && selectedCount >= currentHistoryItems.size
        binding.btnSelectAllHistory.text = if (allSelected) "全不选" else "全选"

        val hasSelection = selectedCount > 0
        binding.btnShareSelectedHistory.isEnabled = hasSelection
        binding.btnShareSelectedHistory.alpha = if (hasSelection) 1.0f else 0.4f
        binding.tvShareSelectedLabel.text = if (hasSelection) "分享所选 ($selectedCount)" else "分享所选"

        binding.btnDeleteSelectedHistory.isEnabled = hasSelection
        binding.btnDeleteSelectedHistory.alpha = if (hasSelection) 1.0f else 0.4f
        binding.tvDeleteSelectedLabel.text = if (hasSelection) "删除所选 ($selectedCount)" else "删除所选"

        historyAdapter.updateSelection(historySelectionMode, selectedHistoryPaths)
    }

    private fun refreshHistory() {
        val list = app.historyRepo.listHistory()
        currentHistoryItems = list
        val validPaths = list.mapTo(HashSet()) { it.file.absolutePath }
        selectedHistoryPaths.retainAll(validPaths)

        historyAdapter.submitList(list)
        val limit = app.prefs.historyMaxCount
        binding.tvHistoryTitle.text = if (list.isEmpty()) {
            "临时截图记录"
        } else {
            "临时截图记录（${list.size} / ${limit}）"
        }
        binding.tvEmptyHistory.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        binding.rvHistory.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        refreshHistorySelectionUi()
    }

    private fun showHistoryItemDialog(item: HistoryItem) {
        val options = arrayOf("重新贴图到屏幕", "编辑标注", "离线提取文字 (OCR)", "分享图片", "复制到剪贴板", "保存到相册", "删除记录")
        AlertDialog.Builder(this)
            .setTitle("截图操作")
            .setItems(options) { _, which ->
                val bmp = app.historyRepo.loadBitmap(item.file.absolutePath)
                when (which) {
                    0 -> {
                        if (!app.hasOverlayPermission()) {
                            Toast.makeText(this, "请先开启悬浮窗权限", Toast.LENGTH_SHORT).show()
                        } else if (bmp != null) {
                            app.pinManager.pinBitmap(bmp, item.file.absolutePath, null)
                            app.syncOverlayServices()
                            Toast.makeText(this, "已重新贴图，拖动四角可缩放，双击可打开菜单", Toast.LENGTH_SHORT).show()
                        }
                    }
                    1 -> ImageEditorActivity.start(this, item.file.absolutePath, pinId = null)
                    2 -> OcrResultActivity.start(this, item.file.absolutePath)
                    3 -> {
                        if (bmp != null) {
                            app.historyRepo.shareBitmap(bmp)
                        }
                    }
                    4 -> {
                        if (bmp != null) {
                            val ok = app.historyRepo.copyBitmapToClipboard(bmp)
                            Toast.makeText(this, if (ok) "已复制到剪贴板" else "复制失败", Toast.LENGTH_SHORT).show()
                        }
                    }
                    5 -> {
                        if (bmp != null) {
                            val ok = app.historyRepo.saveBitmapToGallery(bmp)
                            Toast.makeText(this, if (ok) "已保存到相册 Pictures/ASnapper" else "保存失败", Toast.LENGTH_SHORT).show()
                        }
                    }
                    6 -> app.historyRepo.deleteHistoryItem(item.file)
                }
            }
            .show()
    }

    companion object {
        private const val STATE_SELECTED_TAB = "selected_tab"
    }
}
