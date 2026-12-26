package com.asnapper.app.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.asnapper.app.ASnapperApp
import com.asnapper.app.R
import com.asnapper.app.editor.ImageEditorActivity
import com.asnapper.app.ocr.OcrResultActivity
import com.asnapper.app.ui.HistoryPickerActivity

class CropOverlayManager(private val context: Context) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var overlayView: FrameLayout? = null

    fun show(screenshot: Bitmap) {
        dismiss()
        val app = ASnapperApp.from(context)
        app.pinManager.acquireHideToken(HIDE_TOKEN)
        val density = context.resources.displayMetrics.density

        val root = object : FrameLayout(context) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismiss()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            isFocusableInTouchMode = true
        }

        val actionBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_pin_toolbar)
            val padH = (8 * density).toInt()
            val padV = (6 * density).toInt()
            setPadding(padH, padV, padH, padV)
            elevation = 10 * density
        }

        var fullScreenIcon: ImageView? = null
        var fullScreenLabel: TextView? = null
        lateinit var cropView: CropSelectionView
        fun syncFullScreenButton() {
            val isFs = cropView.isFullScreenActive
            fullScreenIcon?.setImageResource(
                if (isFs) R.drawable.ic_menu_restore_crop else R.drawable.ic_menu_fullscreen
            )
            fullScreenLabel?.text = if (isFs) "返回" else "全屏"
        }
        cropView = CropSelectionView(
            context = context,
            screenshot = screenshot,
            onSelectionChanged = { rect ->
                syncFullScreenButton()
                repositionBar(actionBar, rect, root.width, root.height, density)
            },
            onDoubleTapInsideCancel = {
                dismiss()
            }
        )

        fun extractCropped(): Pair<Bitmap, Rect> {
            val rect = cropView.getCropRectInBitmap()
            val cropped = Bitmap.createBitmap(
                screenshot,
                rect.left,
                rect.top,
                rect.width().coerceAtLeast(1),
                rect.height().coerceAtLeast(1)
            )
            return cropped to rect
        }

        fun makeActionButton(
            iconRes: Int,
            label: String,
            highlight: Boolean = false,
            onClick: () -> Unit
        ): Triple<LinearLayout, ImageView, TextView> {
            val tintColor = if (highlight) Color.parseColor("#60A5FA") else Color.WHITE
            val iconSize = (20 * density).toInt()
            val iv = ImageView(context).apply {
                setImageResource(iconRes)
                setColorFilter(tintColor)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val tv = TextView(context).apply {
                text = label
                textSize = 10.5f
                maxLines = 1
                gravity = Gravity.CENTER
                setTextColor(tintColor)
                if (highlight) setTypeface(null, Typeface.BOLD)
            }
            val container = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                contentDescription = label
                val pH = (9 * density).toInt()
                val pV = (4 * density).toInt()
                setPadding(pH, pV, pH, pV)
                addView(iv, LinearLayout.LayoutParams(iconSize, iconSize))
                addView(
                    tv,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = (2 * density).toInt()
                    }
                )
                setOnClickListener { onClick() }
            }
            return Triple(container, iv, tv)
        }

        val (fsContainer, fsIv, fsTv) = makeActionButton(R.drawable.ic_menu_fullscreen, "全屏") {
            cropView.toggleFullScreen()
        }
        fullScreenIcon = fsIv
        fullScreenLabel = fsTv
        actionBar.addView(fsContainer)
        actionBar.addView(makeActionButton(R.drawable.ic_menu_share, "分享") {
            val (cropped, _) = extractCropped()
            val app = ASnapperApp.from(context)
            app.historyRepo.saveToHistory(cropped)
            dismiss()
            app.historyRepo.shareBitmap(cropped)
        }.first)
        actionBar.addView(makeActionButton(R.drawable.ic_menu_ocr, "提字") {
            val (cropped, _) = extractCropped()
            val app = ASnapperApp.from(context)
            val file = app.historyRepo.saveToHistory(cropped)
            dismiss()
            OcrResultActivity.start(context, file.absolutePath)
        }.first)
        actionBar.addView(makeActionButton(R.drawable.ic_menu_edit, "编辑") {
            val (cropped, _) = extractCropped()
            val app = ASnapperApp.from(context)
            val file = app.historyRepo.saveToHistory(cropped)
            dismiss()
            ImageEditorActivity.start(context, file.absolutePath, pinId = null)
        }.first)
        actionBar.addView(makeActionButton(R.drawable.ic_menu_history, "历史") {
            dismiss()
            HistoryPickerActivity.start(context, pinId = null)
        }.first)
        actionBar.addView(makeActionButton(R.drawable.ic_menu_pin, "贴图", highlight = true) {
            val (cropped, _) = extractCropped()
            val screenRect = RectF(cropView.selectionRect)
            val app = ASnapperApp.from(context)
            val file = app.historyRepo.saveToHistory(cropped)
            if (app.prefs.autoSaveToGallery) {
                app.historyRepo.saveBitmapToGallery(cropped)
            }
            dismiss()
            app.pinManager.pinBitmap(cropped, file.absolutePath, screenRect)
            app.syncOverlayServices()
        }.first)

        // Top hint banner
        val hintBanner = TextView(context).apply {
            text = "拖动框选区域 · 双击选区内取消 · 点「贴图」置顶"
            textSize = 12.5f
            setTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.bg_pin_toolbar)
            setPadding((14 * density).toInt(), (7 * density).toInt(), (14 * density).toInt(), (7 * density).toInt())
        }

        root.addView(
            cropView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        val topInset = try {
            windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout())
                .top
        } catch (_: Exception) {
            (40 * density).toInt()
        }

        root.addView(
            hintBanner,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = topInset + (10 * density).toInt()
            }
        )
        root.addView(
            actionBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            )
        )

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        try {
            windowManager.addView(root, lp)
            overlayView = root
            root.requestFocus()
            root.post {
                repositionBar(actionBar, cropView.selectionRect, root.width, root.height, density)
            }
        } catch (e: Exception) {
            Toast.makeText(context, "无法打开选区浮层：${e.localizedMessage}", Toast.LENGTH_SHORT).show()
            dismiss()
        }
    }

    private fun repositionBar(bar: View, rect: RectF, rootW: Int, rootH: Int, density: Float) {
        if (rootW <= 0 || rootH <= 0) return
        bar.measure(
            View.MeasureSpec.makeMeasureSpec(rootW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(rootH, View.MeasureSpec.AT_MOST)
        )
        val bw = bar.measuredWidth
        val bh = bar.measuredHeight
        val margin = (14 * density)
        val navBottom = try {
            windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
                .bottom.toFloat()
        } catch (_: Exception) {
            (32 * density)
        }
        val topSafe = try {
            windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout())
                .top.toFloat() + (54 * density)
        } catch (_: Exception) {
            (88 * density)
        }
        val bottomMargin = navBottom + (20 * density)

        val x = (rect.centerX() - bw / 2f).coerceIn(margin, (rootW - bw - margin).coerceAtLeast(margin))
        val y = when {
            rect.bottom + bh + margin < rootH - bottomMargin -> rect.bottom + margin
            rect.top - bh - margin > topSafe -> rect.top - bh - margin
            else -> (rootH - bh - bottomMargin).coerceAtLeast(topSafe)
        }
        bar.translationX = x
        bar.translationY = y
    }

    fun dismiss() {
        overlayView?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
            }
        }
        overlayView = null
        val app = ASnapperApp.from(context)
        app.pinManager.releaseHideToken(HIDE_TOKEN)
    }

    companion object {
        private const val HIDE_TOKEN = "crop_overlay"
    }
}
