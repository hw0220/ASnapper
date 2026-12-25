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
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.asnapper.app.ASnapperApp
import com.asnapper.app.databinding.ActivityImageEditorBinding
import com.asnapper.app.ocr.OcrResultActivity

class ImageEditorActivity : AppCompatActivity() {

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
        AnnotationCanvasView.Tool.PEN to "画笔",
        AnnotationCanvasView.Tool.ARROW to "箭头",
        AnnotationCanvasView.Tool.RECT to "方框",
        AnnotationCanvasView.Tool.OVAL to "圆圈",
        AnnotationCanvasView.Tool.HIGHLIGHTER to "荧光笔",
        AnnotationCanvasView.Tool.MOSAIC to "马赛克",
        AnnotationCanvasView.Tool.BLUR to "模糊",
        AnnotationCanvasView.Tool.TEXT to "文字"
    )

    private val colorViews = mutableListOf<View>()
    private val toolViews = mutableMapOf<AnnotationCanvasView.Tool, TextView>()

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
        app.edgeGestureManager.setTemporaryHidden(true)

        val bitmap = app.historyRepo.loadBitmap(filePath)
        if (bitmap == null) {
            Toast.makeText(this, "图片加载失败", Toast.LENGTH_SHORT).show()
            finishCleanly()
            return
        }

        binding.canvasView.setBitmap(bitmap)
        binding.canvasView.onHistoryChanged = { updateUndoRedoButtons() }
        binding.canvasView.onRequestTextInput = { bmpPoint -> showTextInputDialog(bmpPoint) }

        setupTopActions()
        setupColors()
        setupTools()
        setupStrokeSeek()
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
        val size = (26 * density).toInt()
        val margin = (6 * density).toInt()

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
                    ((if (selected) 3f else 1.5f) * density).toInt(),
                    if (selected) Color.parseColor("#60A5FA") else Color.parseColor("#475569")
                )
            }
            view.scaleX = if (selected) 1.15f else 1.0f
            view.scaleY = if (selected) 1.15f else 1.0f
        }
    }

    private fun setupTools() {
        val density = resources.displayMetrics.density
        toolItems.forEach { (tool, label) ->
            val tv = TextView(this).apply {
                text = label
                textSize = 13.5f
                gravity = Gravity.CENTER
                val pH = (14 * density).toInt()
                val pV = (8 * density).toInt()
                setPadding(pH, pV, pH, pV)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (6 * density).toInt()
                }
                setOnClickListener {
                    binding.canvasView.currentTool = tool
                    refreshToolSelection(tool)
                }
            }
            toolViews[tool] = tv
            binding.toolContainer.addView(tv)
        }
        refreshToolSelection(AnnotationCanvasView.Tool.PEN)
    }

    private fun refreshToolSelection(selected: AnnotationCanvasView.Tool) {
        val density = resources.displayMetrics.density
        toolViews.forEach { (tool, tv) ->
            val active = tool == selected
            tv.setTextColor(if (active) Color.WHITE else Color.parseColor("#94A3B8"))
            tv.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            tv.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 18f * density
                setColor(if (active) Color.parseColor("#2563EB") else Color.parseColor("#334155"))
            }
        }
    }

    private fun setupStrokeSeek() {
        binding.seekStroke.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                // 0.5x .. 2.5x
                binding.canvasView.strokeScale = 0.5f + (progress / 10f)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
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
        app.edgeGestureManager.setTemporaryHidden(false)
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
