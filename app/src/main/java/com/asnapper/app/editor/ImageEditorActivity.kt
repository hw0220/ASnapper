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

    private lateinit var binding: ActivityImageEditorBinding
    private var filePath: String = ""
    private var pinId: String? = null

    private val palette = listOf(
        Color.parseColor("#EF4444"), // Red
        Color.parseColor("#F59E0B"), // Amber/Yellow
        Color.parseColor("#22C55E"), // Green
        Color.parseColor("#3B82F6"), // Blue
        Color.parseColor("#A855F7"), // Purple
        Color.parseColor("#FFFFFF"), // White
        Color.parseColor("#111827")  // Black
    )

    private val toolItems = listOf(
        ToolItem(AnnotationCanvasView.Tool.PEN, "画笔", R.drawable.ic_tool_pen),
        ToolItem(AnnotationCanvasView.Tool.ARROW, "箭头", R.drawable.ic_tool_arrow),
        ToolItem(AnnotationCanvasView.Tool.RECT, "方框", R.drawable.ic_tool_rect),
        ToolItem(AnnotationCanvasView.Tool.OVAL, "圆圈", R.drawable.ic_tool_oval),
        ToolItem(AnnotationCanvasView.Tool.HIGHLIGHTER, "荧光笔", R.drawable.ic_tool_highlighter),
        ToolItem(AnnotationCanvasView.Tool.MOSAIC, "马赛克", R.drawable.ic_tool_mosaic),
        ToolItem(AnnotationCanvasView.Tool.BLUR, "模糊", R.drawable.ic_tool_blur),
        ToolItem(AnnotationCanvasView.Tool.TEXT, "文字", R.drawable.ic_tool_text)
    )

    private val colorViews = mutableListOf<View>()
    private val toolViews = mutableMapOf<AnnotationCanvasView.Tool, ToolButtonViews>()

    private var strokeProgress: Int = 5 // 0..20 -> 0.5x..2.5x
    private var mosaicLevel: Int = AnnotationCanvasView.DEFAULT_EFFECT_LEVEL // 1..5
    private var blurLevel: Int = AnnotationCanvasView.DEFAULT_EFFECT_LEVEL   // 1..5
    private var isSyncingSeekBar: Boolean = false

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
        binding.canvasView.onHistoryChanged = { updateUndoRedoButtons() }
        binding.canvasView.onRequestTextInput = { bmpPoint -> showTextInputDialog(bmpPoint) }
        binding.canvasView.onOutsideDoubleTapUndo = { didUndo ->
            if (didUndo) {
                Toast.makeText(this, "已撤销", Toast.LENGTH_SHORT).show()
            }
        }

        setupTopActions()
        setupColors()
        setupRectFillToggle()
        setupStrokeSeek()
        setupTools()
        updateUndoRedoButtons()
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
        val size = (22 * density).toInt()
        val margin = (5 * density).toInt()

        palette.forEachIndexed { index, colorInt ->
            val v = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginEnd = margin
                }
                setOnClickListener {
                    binding.canvasView.currentColor = colorInt
                    refreshColorSelection(index)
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
                    ((if (selected) 2.8f else 1.4f) * density).toInt(),
                    if (selected) Color.parseColor("#60A5FA") else Color.parseColor("#475569")
                )
            }
            view.scaleX = if (selected) 1.15f else 1.0f
            view.scaleY = if (selected) 1.15f else 1.0f
        }
    }

    private fun setupRectFillToggle() {
        binding.btnRectFill.setOnClickListener {
            binding.canvasView.rectFilled = !binding.canvasView.rectFilled
            refreshRectFillUi()
        }
        refreshRectFillUi()
    }

    private fun refreshRectFillUi() {
        val density = resources.displayMetrics.density
        val filled = binding.canvasView.rectFilled
        binding.btnRectFill.text = if (filled) "填充 ✓" else "填充"
        binding.btnRectFill.setTextColor(if (filled) Color.WHITE else Color.parseColor("#CBD5E1"))
        binding.btnRectFill.setTypeface(null, if (filled) Typeface.BOLD else Typeface.NORMAL)
        binding.btnRectFill.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 14f * density
            setColor(if (filled) Color.parseColor("#2563EB") else Color.parseColor("#334155"))
            if (!filled) {
                setStroke((1f * density).toInt(), Color.parseColor("#475569"))
            }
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
                textSize = 10.5f
                maxLines = 1
                gravity = Gravity.CENTER
            }
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                contentDescription = item.label
                val pH = (12 * density).toInt()
                val pV = (6 * density).toInt()
                setPadding(pH, pV, pH, pV)
                minimumWidth = (54 * density).toInt()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (6 * density).toInt()
                }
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
        val density = resources.displayMetrics.density
        toolViews.forEach { (tool, views) ->
            val active = tool == selected
            val tintColor = if (active) Color.WHITE else Color.parseColor("#CBD5E1")
            views.icon.setColorFilter(tintColor)
            views.label.setTextColor(tintColor)
            views.label.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            views.container.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14f * density
                setColor(if (active) Color.parseColor("#2563EB") else Color.parseColor("#334155"))
            }
        }
        syncControlRowForTool(selected)
    }

    private fun syncControlRowForTool(tool: AnnotationCanvasView.Tool) {
        isSyncingSeekBar = true
        when (tool) {
            AnnotationCanvasView.Tool.MOSAIC -> {
                binding.tvSeekLabel.text = "等级"
                binding.seekStroke.max = AnnotationCanvasView.MAX_EFFECT_LEVEL - AnnotationCanvasView.MIN_EFFECT_LEVEL
                binding.seekStroke.progress = mosaicLevel - AnnotationCanvasView.MIN_EFFECT_LEVEL
                binding.tvSeekValue.text = "${mosaicLevel}级"
                binding.tvSeekValue.visibility = View.VISIBLE
                binding.btnRectFill.visibility = View.GONE
            }
            AnnotationCanvasView.Tool.BLUR -> {
                binding.tvSeekLabel.text = "等级"
                binding.seekStroke.max = AnnotationCanvasView.MAX_EFFECT_LEVEL - AnnotationCanvasView.MIN_EFFECT_LEVEL
                binding.seekStroke.progress = blurLevel - AnnotationCanvasView.MIN_EFFECT_LEVEL
                binding.tvSeekValue.text = "${blurLevel}级"
                binding.tvSeekValue.visibility = View.VISIBLE
                binding.btnRectFill.visibility = View.GONE
            }
            else -> {
                binding.tvSeekLabel.text = "粗细"
                binding.seekStroke.max = 20
                binding.seekStroke.progress = strokeProgress
                binding.tvSeekValue.visibility = View.GONE
                binding.btnRectFill.visibility = if (tool == AnnotationCanvasView.Tool.RECT) View.VISIBLE else View.GONE
            }
        }
        isSyncingSeekBar = false
    }

    private fun showCurrentSliderPreview() {
        val tool = binding.canvasView.currentTool
        when (tool) {
            AnnotationCanvasView.Tool.MOSAIC -> {
                binding.sliderPreview.showEffectLevelPreview(isMosaic = true, level = mosaicLevel)
            }
            AnnotationCanvasView.Tool.BLUR -> {
                binding.sliderPreview.showEffectLevelPreview(isMosaic = false, level = blurLevel)
            }
            else -> {
                binding.sliderPreview.showStrokePreview(
                    tool = tool,
                    color = binding.canvasView.currentColor,
                    diameterViewPx = binding.canvasView.getCurrentPreviewDiameterViewPx(),
                    scale = binding.canvasView.strokeScale,
                    rectFilled = binding.canvasView.rectFilled
                )
            }
        }
    }

    private fun setupStrokeSeek() {
        binding.seekStroke.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (isSyncingSeekBar) return
                when (binding.canvasView.currentTool) {
                    AnnotationCanvasView.Tool.MOSAIC -> {
                        mosaicLevel = AnnotationCanvasView.MIN_EFFECT_LEVEL + progress
                        binding.canvasView.mosaicLevel = mosaicLevel
                        binding.tvSeekValue.text = "${mosaicLevel}级"
                    }
                    AnnotationCanvasView.Tool.BLUR -> {
                        blurLevel = AnnotationCanvasView.MIN_EFFECT_LEVEL + progress
                        binding.canvasView.blurLevel = blurLevel
                        binding.tvSeekValue.text = "${blurLevel}级"
                    }
                    else -> {
                        strokeProgress = progress
                        // 0.5x .. 2.5x
                        binding.canvasView.strokeScale = 0.5f + (progress / 10f)
                    }
                }
                if (fromUser) {
                    showCurrentSliderPreview()
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                showCurrentSliderPreview()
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
