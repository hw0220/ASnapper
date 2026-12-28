package com.asnapper.app.editor

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.asnapper.app.ASnapperApp
import com.asnapper.app.R
import com.asnapper.app.databinding.ActivityImageEditorBinding
import com.asnapper.app.ocr.OcrResultActivity

class ImageEditorActivity : AppCompatActivity() {

    private data class ToolItem(
        val tool: AnnotationCanvasView.Tool,
        val label: String,
        val iconRes: Int
    )

    private data class ToolButtonViews(
        val container: LinearLayout,
        val icon: ImageView,
        val label: TextView
    )

    private data class LevelDotViews(
        val container: LinearLayout,
        val dot: View,
        val label: TextView
    )

    private lateinit var binding: ActivityImageEditorBinding
    private var filePath: String = ""
    private var pinId: String? = null

    // WeCom 7-color palette: Red, Orange, Yellow, Green, WeCom Blue, White, Black
    private val palette = listOf(
        Color.parseColor("#EF4444"),
        Color.parseColor("#F97316"),
        Color.parseColor("#FACC15"),
        Color.parseColor("#22C55E"),
        Color.parseColor("#2F7CF6"),
        Color.parseColor("#FFFFFF"),
        Color.parseColor("#111827")
    )

    private val toolItems = listOf(
        ToolItem(AnnotationCanvasView.Tool.PEN, "画笔", R.drawable.ic_tool_pen),
        ToolItem(AnnotationCanvasView.Tool.ARROW, "箭头", R.drawable.ic_tool_arrow),
        ToolItem(AnnotationCanvasView.Tool.SHAPE, "图形", R.drawable.ic_tool_rect),
        ToolItem(AnnotationCanvasView.Tool.TEXT, "文字", R.drawable.ic_tool_text),
        ToolItem(AnnotationCanvasView.Tool.NUMBER, "序号", R.drawable.ic_tool_number),
        ToolItem(AnnotationCanvasView.Tool.MOSAIC, "马赛克", R.drawable.ic_tool_mosaic)
    )

    private val colorViews = mutableListOf<View>()
    private val toolViews = mutableMapOf<AnnotationCanvasView.Tool, ToolButtonViews>()
    private val mosaicLevelViews = mutableListOf<LevelDotViews>()

    private var strokeProgress: Int = 5 // 0..20 -> 0.5x..2.5x
    private var mosaicLevel: Int = AnnotationCanvasView.DEFAULT_EFFECT_LEVEL // 1..5
    private var blurLevel: Int = AnnotationCanvasView.DEFAULT_EFFECT_LEVEL   // 1..5

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityImageEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.editorRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        filePath = intent.getStringExtra(EXTRA_FILE_PATH) ?: ""
        pinId = intent.getStringExtra(EXTRA_PIN_ID)

        val app = ASnapperApp.from(this)
        app.pinManager.acquireHideToken(HIDE_TOKEN)

        val bitmap = app.historyRepo.loadBitmap(filePath)
        if (bitmap == null) {
            Toast.makeText(this, "图片加载失败", Toast.LENGTH_SHORT).show()
            finishCleanly()
            return
        }

        binding.canvasView.setBitmap(bitmap)
        binding.canvasView.onHistoryChanged = {
            updateUndoRedoButtons()
            refreshNextNumberPreview()
        }
        binding.canvasView.onRequestTextInput = { bmpPoint -> showTextInputDialog(bmpPoint) }
        binding.canvasView.onOutsideDoubleTapUndo = { didUndo ->
            if (didUndo) {
                Toast.makeText(this, "已撤销", Toast.LENGTH_SHORT).show()
            }
        }

        setupTopActions()
        setupColors()
        setupShapeSubBar()
        setupTextSubBar()
        setupMosaicSubBar()
        setupStrokeSeek()
        setupTools()
        updateUndoRedoButtons()
        refreshNextNumberPreview()
    }

    private fun setupTopActions() {
        val app = ASnapperApp.from(this)
        binding.btnCancel.setOnClickListener { finishCleanly() }
        binding.btnUndo.setOnClickListener { binding.canvasView.undo() }
        binding.btnRedo.setOnClickListener { binding.canvasView.redo() }

        binding.btnOcr.setOnClickListener {
            val rendered = binding.canvasView.renderFinalBitmap() ?: return@setOnClickListener
            val saved = app.historyRepo.saveToHistory(rendered, overwritePath = filePath)
            OcrResultActivity.start(this, saved.absolutePath)
        }

        binding.btnShare.setOnClickListener {
            val rendered = binding.canvasView.renderFinalBitmap() ?: return@setOnClickListener
            app.historyRepo.saveToHistory(rendered, overwritePath = filePath)
            app.historyRepo.shareBitmap(rendered)
        }

        binding.btnCopy.setOnClickListener {
            val rendered = binding.canvasView.renderFinalBitmap() ?: return@setOnClickListener
            val ok = app.historyRepo.copyBitmapToClipboard(rendered)
            Toast.makeText(this, if (ok) "已复制到剪贴板" else "复制失败", Toast.LENGTH_SHORT).show()
        }

        binding.btnSave.setOnClickListener {
            val rendered = binding.canvasView.renderFinalBitmap() ?: return@setOnClickListener
            val ok = app.historyRepo.saveBitmapToGallery(rendered)
            Toast.makeText(this, if (ok) "已保存到相册 Pictures/ASnapper" else "保存失败", Toast.LENGTH_SHORT).show()
        }

        binding.btnDonePin.setOnClickListener {
            val rendered = binding.canvasView.renderFinalBitmap() ?: return@setOnClickListener
            val saved = app.historyRepo.saveToHistory(rendered, overwritePath = filePath)
            val existingPinId = pinId
            if (existingPinId != null && app.pinManager.updatePinBitmap(existingPinId, rendered, saved.absolutePath)) {
                Toast.makeText(this, "已更新悬浮贴图", Toast.LENGTH_SHORT).show()
            } else {
                app.pinManager.pinBitmap(rendered, saved.absolutePath, null)
                app.syncOverlayServices()
            }
            finishCleanly()
        }
    }

    private fun setupColors() {
        val density = resources.displayMetrics.density
        val size = (20 * density).toInt()
        val margin = (5 * density).toInt()

        palette.forEachIndexed { index, colorInt ->
            val v = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginEnd = if (index == palette.lastIndex) 0 else margin
                }
                setOnClickListener {
                    binding.canvasView.currentColor = colorInt
                    refreshColorSelection(index)
                    refreshNextNumberPreview()
                }
            }
            colorViews.add(v)
            binding.colorContainer.addView(v)
        }
        refreshColorSelection(0)
    }

    private fun refreshColorSelection(selectedIndex: Int) {
        val density = resources.displayMetrics.density
        colorViews.forEachIndexed { i, view ->
            val selected = i == selectedIndex
            view.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(palette[i])
                setStroke(
                    ((if (selected) 2.5f else 1.2f) * density).toInt(),
                    if (selected) Color.WHITE else Color.parseColor("#475569")
                )
            }
            view.scaleX = if (selected) 1.18f else 1.0f
            view.scaleY = if (selected) 1.18f else 1.0f
        }
    }

    private fun setupShapeSubBar() {
        binding.btnShapeRectOutline.setOnClickListener {
            binding.canvasView.shapeMode = AnnotationCanvasView.ShapeMode.RECT_OUTLINE
            refreshShapeSubBarUi()
        }
        binding.btnShapeRectFill.setOnClickListener {
            binding.canvasView.shapeMode = AnnotationCanvasView.ShapeMode.RECT_FILL
            refreshShapeSubBarUi()
        }
        binding.btnShapeOval.setOnClickListener {
            binding.canvasView.shapeMode = AnnotationCanvasView.ShapeMode.OVAL
            refreshShapeSubBarUi()
        }
        refreshShapeSubBarUi()
    }

    private fun refreshShapeSubBarUi() {
        val mode = binding.canvasView.shapeMode
        styleShapePill(
            binding.btnShapeRectOutline,
            binding.ivShapeRectOutline,
            binding.tvShapeRectOutline,
            mode == AnnotationCanvasView.ShapeMode.RECT_OUTLINE
        )
        styleShapePill(
            binding.btnShapeRectFill,
            binding.ivShapeRectFill,
            binding.tvShapeRectFill,
            mode == AnnotationCanvasView.ShapeMode.RECT_FILL
        )
        styleShapePill(
            binding.btnShapeOval,
            binding.ivShapeOval,
            binding.tvShapeOval,
            mode == AnnotationCanvasView.ShapeMode.OVAL
        )
    }

    private fun styleShapePill(container: LinearLayout, icon: ImageView, label: TextView, active: Boolean) {
        val density = resources.displayMetrics.density
        val fg = if (active) Color.WHITE else Color.parseColor("#CBD5E1")
        icon.setColorFilter(fg)
        label.setTextColor(fg)
        label.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        container.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 10f * density
            setColor(if (active) WECOM_BLUE else Color.parseColor("#232B3A"))
        }
    }

    private fun setupTextSubBar() {
        binding.btnTextBgToggle.setOnClickListener {
            binding.canvasView.textBackgroundEnabled = !binding.canvasView.textBackgroundEnabled
            refreshTextSubBarUi()
        }
        refreshTextSubBarUi()
    }

    private fun refreshTextSubBarUi() {
        val density = resources.displayMetrics.density
        val on = binding.canvasView.textBackgroundEnabled
        binding.btnTextBgToggle.text = if (on) "文字底色：开" else "文字底色：关"
        binding.btnTextBgToggle.setTextColor(if (on) Color.WHITE else Color.parseColor("#CBD5E1"))
        binding.btnTextBgToggle.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 10f * density
            setColor(if (on) WECOM_BLUE else Color.parseColor("#232B3A"))
        }
    }

    private fun refreshNextNumberPreview() {
        val density = resources.displayMetrics.density
        val next = binding.canvasView.getNextNumber()
        val color = binding.canvasView.currentColor
        val lum = (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) / 255.0
        binding.tvNextNumberPreview.text = "下一序号：$next"
        binding.tvNextNumberPreview.setTextColor(if (lum > 0.72) Color.parseColor("#0F172A") else Color.WHITE)
        binding.tvNextNumberPreview.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 14f * density
            setColor(color)
            setStroke((1.2f * density).toInt(), Color.argb(180, 255, 255, 255))
        }
    }

    private fun setupMosaicSubBar() {
        val density = resources.displayMetrics.density
        binding.mosaicSegmentBox.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 10f * density
            setColor(Color.parseColor("#232B3A"))
        }

        binding.btnMosaicPixel.setOnClickListener {
            binding.canvasView.mosaicMode = AnnotationCanvasView.MosaicMode.PIXEL
            refreshMosaicSubBarUi()
            binding.sliderPreview.showEffectLevelPreview(isMosaic = true, level = mosaicLevel)
            binding.sliderPreview.fadeOutDelayed()
        }
        binding.btnMosaicBlur.setOnClickListener {
            binding.canvasView.mosaicMode = AnnotationCanvasView.MosaicMode.BLUR
            refreshMosaicSubBarUi()
            binding.sliderPreview.showEffectLevelPreview(isMosaic = false, level = blurLevel)
            binding.sliderPreview.fadeOutDelayed()
        }

        // 5 clickable growing level dots (1 .. 5) matching WeCom UI design
        binding.mosaicLevelContainer.removeAllViews()
        mosaicLevelViews.clear()
        for (level in AnnotationCanvasView.MIN_EFFECT_LEVEL..AnnotationCanvasView.MAX_EFFECT_LEVEL) {
            val dotDiameter = ((6 + level * 2.2f) * density).toInt()
            val dot = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dotDiameter, dotDiameter)
            }
            val tv = TextView(this).apply {
                text = level.toString()
                textSize = 9.5f
                gravity = Gravity.CENTER
            }
            val dotHolder = LinearLayout(this).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (18 * density).toInt()
                )
                addView(dot)
            }
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setPadding((2 * density).toInt(), (2 * density).toInt(), (2 * density).toInt(), (2 * density).toInt())
                addView(dotHolder)
                addView(tv)
                setOnClickListener {
                    val isPixel = binding.canvasView.mosaicMode == AnnotationCanvasView.MosaicMode.PIXEL
                    if (isPixel) {
                        mosaicLevel = level
                        binding.canvasView.mosaicLevel = level
                    } else {
                        blurLevel = level
                        binding.canvasView.blurLevel = level
                    }
                    refreshMosaicSubBarUi()
                    binding.sliderPreview.showEffectLevelPreview(isMosaic = isPixel, level = level)
                    binding.sliderPreview.fadeOutDelayed()
                }
            }
            mosaicLevelViews.add(LevelDotViews(item, dot, tv))
            binding.mosaicLevelContainer.addView(item)
        }
        refreshMosaicSubBarUi()
    }

    private fun refreshMosaicSubBarUi() {
        val density = resources.displayMetrics.density
        val isPixel = binding.canvasView.mosaicMode == AnnotationCanvasView.MosaicMode.PIXEL
        val activeLevel = if (isPixel) mosaicLevel else blurLevel

        styleSegmentButton(binding.btnMosaicPixel, isPixel)
        styleSegmentButton(binding.btnMosaicBlur, !isPixel)

        mosaicLevelViews.forEachIndexed { idx, views ->
            val level = idx + AnnotationCanvasView.MIN_EFFECT_LEVEL
            val active = level == activeLevel
            views.dot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (active) WECOM_BLUE else Color.parseColor("#64748B"))
                if (active) {
                    setStroke((1.5f * density).toInt(), Color.WHITE)
                }
            }
            views.label.setTextColor(if (active) WECOM_BLUE else Color.parseColor("#94A3B8"))
            views.label.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun styleSegmentButton(tv: TextView, active: Boolean) {
        val density = resources.displayMetrics.density
        tv.setTextColor(if (active) Color.WHITE else Color.parseColor("#94A3B8"))
        tv.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        tv.background = if (active) {
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 8f * density
                setColor(WECOM_BLUE)
            }
        } else {
            null
        }
    }

    private fun setupTools() {
        val density = resources.displayMetrics.density
        val iconSize = (19 * density).toInt()
        toolItems.forEach { item ->
            val iv = ImageView(this).apply {
                setImageResource(item.iconRes)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val tv = TextView(this).apply {
                text = item.label
                textSize = 10f
                maxLines = 1
                gravity = Gravity.CENTER
            }
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                contentDescription = item.label
                setPadding((2 * density).toInt(), (4 * density).toInt(), (2 * density).toInt(), (4 * density).toInt())
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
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
                setOnClickListener {
                    binding.canvasView.currentTool = item.tool
                    refreshToolSelection(item.tool)
                }
            }
            toolViews[item.tool] = ToolButtonViews(container, iv, tv)
            binding.toolContainer.addView(container)
        }
        refreshToolSelection(AnnotationCanvasView.Tool.PEN)
    }

    private fun refreshToolSelection(selected: AnnotationCanvasView.Tool) {
        toolViews.forEach { (tool, views) ->
            val active = tool == selected
            val tint = if (active) WECOM_BLUE else Color.parseColor("#CBD5E1")
            views.icon.setColorFilter(tint)
            views.label.setTextColor(tint)
            views.label.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        }
        syncSubBarsForTool(selected)
    }

    private fun syncSubBarsForTool(tool: AnnotationCanvasView.Tool) {
        val isMosaic = tool == AnnotationCanvasView.Tool.MOSAIC
        binding.mosaicSubRow.visibility = if (isMosaic) View.VISIBLE else View.GONE
        binding.colorAndStrokeRow.visibility = if (isMosaic) View.GONE else View.VISIBLE

        binding.shapeModeRow.visibility = if (tool == AnnotationCanvasView.Tool.SHAPE) View.VISIBLE else View.GONE
        binding.textOptionRow.visibility = if (tool == AnnotationCanvasView.Tool.TEXT) View.VISIBLE else View.GONE
        binding.numberOptionRow.visibility = if (tool == AnnotationCanvasView.Tool.NUMBER) View.VISIBLE else View.GONE

        binding.tvSeekLabel.text = when (tool) {
            AnnotationCanvasView.Tool.TEXT -> "字号"
            AnnotationCanvasView.Tool.NUMBER -> "大小"
            else -> "粗细"
        }
        if (tool == AnnotationCanvasView.Tool.NUMBER) {
            refreshNextNumberPreview()
        }
    }

    private fun showCurrentStrokePreview() {
        val tool = binding.canvasView.currentTool
        binding.sliderPreview.showStrokePreview(
            tool = tool,
            shapeMode = binding.canvasView.shapeMode,
            color = binding.canvasView.currentColor,
            diameterViewPx = binding.canvasView.getCurrentPreviewDiameterViewPx(),
            scale = binding.canvasView.strokeScale,
            nextBadgeNumber = binding.canvasView.getNextNumber()
        )
    }

    private fun setupStrokeSeek() {
        binding.seekStroke.max = 20
        binding.seekStroke.progress = strokeProgress
        binding.seekStroke.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                strokeProgress = progress
                binding.canvasView.strokeScale = 0.5f + (progress / 10f)
                if (fromUser) {
                    showCurrentStrokePreview()
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                showCurrentStrokePreview()
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                binding.sliderPreview.fadeOut()
            }
        })
    }

    private fun updateUndoRedoButtons() {
        binding.btnUndo.alpha = if (binding.canvasView.canUndo()) 1f else 0.35f
        binding.btnRedo.alpha = if (binding.canvasView.canRedo()) 1f else 0.35f
    }

    private fun showTextInputDialog(bmpPoint: PointF) {
        val input = EditText(this).apply {
            hint = "输入批注文字..."
            setSingleLine(false)
            maxLines = 3
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val wrapper = LinearLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(this)
            .setTitle("添加文字批注")
            .setView(wrapper)
            .setPositiveButton("添加") { _, _ ->
                val text = input.text?.toString()?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    binding.canvasView.addTextAnnotation(text, bmpPoint)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun finishCleanly() {
        if (isTaskRoot) {
            finishAndRemoveTask()
        } else {
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        finishCleanly()
    }

    override fun onDestroy() {
        val app = ASnapperApp.from(this)
        app.pinManager.releaseHideToken(HIDE_TOKEN)
        super.onDestroy()
    }

    companion object {
        private val WECOM_BLUE = Color.parseColor("#2F7CF6")
        private const val EXTRA_FILE_PATH = "extra_file_path"
        private const val EXTRA_PIN_ID = "extra_pin_id"
        private const val HIDE_TOKEN = "image_editor"

        fun start(context: Context, filePath: String, pinId: String?) {
            val intent = Intent(context, ImageEditorActivity::class.java).apply {
                putExtra(EXTRA_FILE_PATH, filePath)
                if (pinId != null) putExtra(EXTRA_PIN_ID, pinId)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            }
            context.startActivity(intent)
        }
    }
}
