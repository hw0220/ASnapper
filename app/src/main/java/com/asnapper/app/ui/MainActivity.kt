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
import android.widget.LinearLayout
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
import com.asnapper.app.R
import com.asnapper.app.data.AppPrefs
import com.asnapper.app.data.HistoryItem
import com.asnapper.app.databinding.ActivityMainBinding
import com.asnapper.app.editor.ImageEditorActivity
import com.asnapper.app.ocr.OcrResultActivity
import com.asnapper.app.xposed.LSPosedBridgeClient
import com.asnapper.app.xposed.LSPosedServiceManager
import io.github.libxposed.service.HotReloadResult
import io.github.libxposed.service.XposedService

class MainActivity : AppCompatActivity(), LSPosedServiceManager.ServiceStateListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var app: ASnapperApp
    private lateinit var historyAdapter: HistoryAdapter

    private val edgePalette = listOf(
        Color.parseColor("#2563EB"), // Blue
        Color.parseColor("#06B6D4"), // Cyan
        Color.parseColor("#22C55E"), // Green
        Color.parseColor("#F59E0B"), // Amber
        Color.parseColor("#EF4444"), // Red
        Color.parseColor("#EC4899"), // Pink
        Color.parseColor("#A855F7"), // Purple
        Color.parseColor("#FFFFFF"), // White
        Color.parseColor("#1E293B")  // Dark Slate
    )
    private val edgeColorViews = mutableListOf<View>()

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        app = ASnapperApp.from(this)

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
        binding.pageHome.visibility = if (tabId == R.id.nav_home) View.VISIBLE else View.GONE
        binding.pageGesture.visibility = if (tabId == R.id.nav_gesture) View.VISIBLE else View.GONE
        binding.pageCapture.visibility = if (tabId == R.id.nav_capture) View.VISIBLE else View.GONE
        binding.pageHistory.visibility = if (tabId == R.id.nav_history) View.VISIBLE else View.GONE

        binding.tvHeaderSubtitle.text = when (tabId) {
            R.id.nav_gesture -> "手势 · 悬浮手势条外观与交互"
            R.id.nav_capture -> "截屏 · 截屏策略、延时与触发"
            R.id.nav_history -> "记录 · 临时截图历史（最近 30 张）"
            else -> "概览 · 权限状态与快捷截屏"
        }
        binding.mainScroll.scrollTo(0, 0)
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
            appendLine("框架：${bridgeInfo.frameworkName} ${bridgeInfo.frameworkVersion} (${bridgeInfo.frameworkVersionCode})")
            appendLine("Xposed API：${bridgeInfo.apiVersion}")
            appendLine("模块运行代数：第 ${bridgeInfo.generation} 代")
            appendLine("截屏通道：${bridgeInfo.lastRoute}")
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

        binding.switchEdgeHandle.isChecked = prefs.edgeHandleEnabled
        binding.switchEdgeHandle.setOnCheckedChangeListener { _, checked ->
            prefs.edgeHandleEnabled = checked
            app.syncOverlayServices()
        }

        binding.btnTriggerTap.setOnClickListener {
            prefs.edgeTriggerMode = AppPrefs.TRIGGER_TAP
            refreshTriggerModeButtons()
        }
        binding.btnTriggerSwipe.setOnClickListener {
            prefs.edgeTriggerMode = AppPrefs.TRIGGER_SWIPE
            refreshTriggerModeButtons()
        }
        binding.btnTriggerBoth.setOnClickListener {
            prefs.edgeTriggerMode = AppPrefs.TRIGGER_BOTH
            refreshTriggerModeButtons()
        }
        refreshTriggerModeButtons()

        binding.switchIdleFade.isChecked = prefs.edgeIdleFadeEnabled
        binding.switchIdleFade.setOnCheckedChangeListener { _, checked ->
            prefs.edgeIdleFadeEnabled = checked
            app.edgeGestureManager.wakeUp()
        }

        binding.btnSideLeft.setOnClickListener {
            prefs.edgeHandleXFraction = 0.0f
            app.edgeGestureManager.updateLayoutFromPrefs()
            Toast.makeText(this, "已归位到屏幕左侧（长按可拖到任意位置）", Toast.LENGTH_SHORT).show()
        }
        binding.btnSideCenter.setOnClickListener {
            prefs.edgeHandleXFraction = 0.5f
            prefs.edgeHandleYFraction = 0.5f
            app.edgeGestureManager.updateLayoutFromPrefs()
            Toast.makeText(this, "已移至屏幕中央（长按可拖到任意位置）", Toast.LENGTH_SHORT).show()
        }
        binding.btnSideRight.setOnClickListener {
            prefs.edgeHandleXFraction = 1.0f
            app.edgeGestureManager.updateLayoutFromPrefs()
            Toast.makeText(this, "已归位到屏幕右侧（长按可拖到任意位置）", Toast.LENGTH_SHORT).show()
        }

        setupEdgeColorPicker()
        setupEdgeSizeSliders()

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

    private fun setupEdgeColorPicker() {
        val density = resources.displayMetrics.density
        val size = (30 * density).toInt()
        val margin = (8 * density).toInt()
        binding.edgeColorContainer.removeAllViews()
        edgeColorViews.clear()

        edgePalette.forEachIndexed { index, colorInt ->
            val v = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginEnd = margin
                }
                setOnClickListener {
                    app.prefs.edgeHandleColor = colorInt
                    app.edgeGestureManager.updateLayoutFromPrefs()
                    refreshEdgeColorSelection(colorInt)
                }
            }
            edgeColorViews.add(v)
            binding.edgeColorContainer.addView(v)
        }
        refreshEdgeColorSelection(app.prefs.edgeHandleColor)
    }

    private fun refreshEdgeColorSelection(selectedColor: Int) {
        val density = resources.displayMetrics.density
        edgeColorViews.forEachIndexed { i, view ->
            val colorInt = edgePalette[i]
            val selected = colorInt == selectedColor
            val isWhite = colorInt == Color.WHITE
            view.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(colorInt)
                setStroke(
                    ((if (selected) 3.2f else 1.2f) * density).toInt(),
                    when {
                        selected -> Color.parseColor("#2563EB")
                        isWhite -> Color.parseColor("#94A3B8")
                        else -> Color.parseColor("#CBD5E1")
                    }
                )
            }
            view.scaleX = if (selected) 1.16f else 1.0f
            view.scaleY = if (selected) 1.16f else 1.0f
        }
    }

    private fun setupEdgeSizeSliders() {
        val prefs = app.prefs

        // Length: 36dp .. 160dp (max = 124)
        binding.seekEdgeLength.progress = (prefs.edgeHandleHeightDp - 36).coerceIn(0, 124)
        binding.tvEdgeLength.text = "长度：${prefs.edgeHandleHeightDp}dp"
        binding.seekEdgeLength.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val dp = 36 + progress
                prefs.edgeHandleHeightDp = dp
                binding.tvEdgeLength.text = "长度：${dp}dp"
                app.edgeGestureManager.updateLayoutFromPrefs()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        // Width/Thickness: 4dp .. 32dp (max = 28)
        binding.seekEdgeWidth.progress = (prefs.edgeHandleWidthDp - 4).coerceIn(0, 28)
        binding.tvEdgeWidth.text = "粗细：${prefs.edgeHandleWidthDp}dp"
        binding.seekEdgeWidth.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val dp = 4 + progress
                prefs.edgeHandleWidthDp = dp
                binding.tvEdgeWidth.text = "粗细：${dp}dp"
                app.edgeGestureManager.updateLayoutFromPrefs()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        // Active transparency: 0% .. 80%
        binding.seekActiveTrans.progress = prefs.edgeActiveTransparencyPct.coerceIn(0, 80)
        binding.tvActiveTrans.text = "显示透明度：${prefs.edgeActiveTransparencyPct}%"
        binding.seekActiveTrans.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                prefs.edgeActiveTransparencyPct = progress
                binding.tvActiveTrans.text = "显示透明度：${progress}%"
                app.edgeGestureManager.previewAlpha((100 - progress) / 100f)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                app.edgeGestureManager.wakeUp()
            }
        })

        // Idle transparency: 0% .. 100% (100% = completely invisible until touched near handle)
        binding.seekIdleTrans.progress = prefs.edgeIdleTransparencyPct.coerceIn(0, 100)
        binding.tvIdleTrans.text = "闲置透明度：${prefs.edgeIdleTransparencyPct}%"
        binding.seekIdleTrans.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                prefs.edgeIdleTransparencyPct = progress
                binding.tvIdleTrans.text = "闲置透明度：${progress}%"
                app.edgeGestureManager.previewAlpha((100 - progress) / 100f)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                app.edgeGestureManager.wakeUp()
            }
        })

        // Idle delay seconds: 1s .. 60s (max = 59)
        binding.seekIdleDelay.progress = (prefs.edgeIdleDelaySec - 1).coerceIn(0, 59)
        binding.tvIdleDelay.text = "变透明时间：${prefs.edgeIdleDelaySec}秒"
        binding.seekIdleDelay.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val sec = 1 + progress
                prefs.edgeIdleDelaySec = sec
                binding.tvIdleDelay.text = "变透明时间：${sec}秒"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                app.edgeGestureManager.wakeUp()
            }
        })
    }

    private fun refreshTriggerModeButtons() {
        val mode = app.prefs.edgeTriggerMode
        styleToggleBtn(binding.btnTriggerTap, mode == AppPrefs.TRIGGER_TAP)
        styleToggleBtn(binding.btnTriggerSwipe, mode == AppPrefs.TRIGGER_SWIPE)
        styleToggleBtn(binding.btnTriggerBoth, mode == AppPrefs.TRIGGER_BOTH)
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
        historyAdapter = HistoryAdapter { item -> showHistoryItemDialog(item) }
        binding.rvHistory.layoutManager = GridLayoutManager(this, 3)
        binding.rvHistory.adapter = historyAdapter

        binding.btnClearHistory.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("清空临时截图记录？")
                .setMessage("不会影响已保存到系统相册的图片。")
                .setPositiveButton("清空") { _, _ ->
                    app.historyRepo.clearHistory()
                    refreshHistory()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun refreshHistory() {
        val list = app.historyRepo.listHistory()
        historyAdapter.submitList(list)
        binding.tvHistoryTitle.text = if (list.isEmpty()) {
            "临时截图记录（点击可操作）"
        } else {
            "临时截图记录（${list.size} 张）"
        }
        binding.tvEmptyHistory.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        binding.rvHistory.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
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
