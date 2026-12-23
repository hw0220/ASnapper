package com.pinsnap.app.ui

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
import com.pinsnap.app.PinSnapApp
import com.pinsnap.app.R
import com.pinsnap.app.data.AppPrefs
import com.pinsnap.app.data.HistoryItem
import com.pinsnap.app.databinding.ActivityMainBinding
import com.pinsnap.app.editor.ImageEditorActivity
import com.pinsnap.app.ocr.OcrResultActivity

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var app: PinSnapApp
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        app = PinSnapApp.from(this)

        // Edge-to-edge WindowInsets adaptation for Android 15 / ColorOS 15 (OnePlus 13 2K) & One UI
        val basePadH = (16 * resources.displayMetrics.density).toInt()
        val basePadTop = (14 * resources.displayMetrics.density).toInt()
        val basePadBottom = (28 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.mainScroll) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            binding.mainContent.setPadding(
                basePadH + bars.left,
                basePadTop + bars.top,
                basePadH + bars.right,
                basePadBottom + bars.bottom
            )
            insets
        }

        setupPermissionsClicks()
        setupSettingsUi()
        setupQuickActions()
        setupHistoryList()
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
            if (!app.hasOverlayPermission() || !app.isAccessibilityReady()) {
                Toast.makeText(this, "请先开启上方的「悬浮窗」和「无障碍」两项权限", Toast.LENGTH_SHORT).show()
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

        binding.btnAccessibilityPerm.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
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

        binding.btnAutoStartPerm.setOnClickListener {
            val ok = OemAutoStartHelper.openOemAutoStartSettings(this)
            if (ok) {
                Toast.makeText(this, "请开启「允许自启动」及「允许后台活动」", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "请前往系统设置 → 应用管理中允许自启动", Toast.LENGTH_LONG).show()
            }
        }

        binding.btnOpenAppInfo.setOnClickListener {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        }
    }

    private fun refreshPermissionUi() {
        val overlayOk = app.hasOverlayPermission()
        val a11yOk = app.isAccessibilityReady()
        val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)

        stylePermBadge(binding.btnOverlayPerm, overlayOk)
        stylePermBadge(binding.btnAccessibilityPerm, a11yOk)
        stylePermBadge(binding.btnNotificationPerm, notifOk)
        stylePermBadge(binding.btnBatteryPerm, batteryOk)

        // Style OEM auto-start shortcut button
        val density = resources.displayMetrics.density
        binding.btnAutoStartPerm.setTextColor(ContextCompat.getColor(this, R.color.primary))
        binding.btnAutoStartPerm.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 16f * density
            setColor(ContextCompat.getColor(this@MainActivity, R.color.primary_soft))
        }

        if (OemAutoStartHelper.isOppoOrOnePlus()) {
            binding.tvOemTipText.text =
                "一加 / OPPO (ColorOS) 重启自启必看：① 点击上方第 5 项开启「允许自启动」，并在应用信息 → 耗电管理中开启「允许后台活动 / 允许完全后台行为」；② 若开启无障碍提示「受限设置」，点下方打开应用信息 → 右上角「⋮」→ 允许受限设置。"
            binding.samsungTipBox.visibility = View.VISIBLE
        } else if (OemAutoStartHelper.isSamsung()) {
            binding.tvOemTipText.text =
                "三星手机提示：如果开启无障碍时显示「受限设置」，请点下方打开应用信息 → 点右上角「⋮」→ 选择「允许受限设置」，再回来开启无障碍即可。"
            binding.samsungTipBox.visibility = if (a11yOk) View.GONE else View.VISIBLE
        } else {
            binding.samsungTipBox.visibility = if (a11yOk) View.GONE else View.VISIBLE
        }
    }

    private fun stylePermBadge(tv: TextView, granted: Boolean) {
        val density = resources.displayMetrics.density
        tv.text = if (granted) "已开启 ✓" else "去开启"
        tv.setTextColor(
            ContextCompat.getColor(this, if (granted) R.color.status_ok else R.color.status_warn)
        )
        tv.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 16f * density
            setColor(
                ContextCompat.getColor(this@MainActivity, if (granted) R.color.status_ok_bg else R.color.status_warn_bg)
            )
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
                            Toast.makeText(this, if (ok) "已保存到相册 Pictures/PinSnap" else "保存失败", Toast.LENGTH_SHORT).show()
                        }
                    }
                    6 -> app.historyRepo.deleteHistoryItem(item.file)
                }
            }
            .show()
    }
}
