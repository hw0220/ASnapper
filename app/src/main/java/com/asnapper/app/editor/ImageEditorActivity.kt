package com.asnapper.app.editor

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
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

    private enum class UpperBarState {
        COLLAPSED, COLOR_EXPANDED, STROKE_EXPANDED
    }

    private lateinit var binding: ActivityImageEditorBinding
    private var filePath: String = ""
    private var pinId: String? = null

    // 5 signature colors matching reference image 2: Red, Yellow, Sky Blue, White, Black
    private val palette = listOf(
        Color.parseColor("#F43F3E"),
        Color.parseColor("#FACC15"),
        Color.parseColor("#1EA7FF"),
        Color.parseColor("#FFFFFF"),
        Color.parseColor("#111111")
    )

    private var upperState: UpperBarState = UpperBarState.COLLAPSED
    private var expandedBottomTool: AnnotationCanvasView.Tool? = null

    private val density by lazy { resources.displayMetrics.density }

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
        binding.canvasView.currentTool = AnnotationCanvasView.Tool.ARROW
        binding.canvasView.currentColor = palette[0]
        binding.canvasView.strokeLevel = AnnotationCanvasView.DEFAULT_STROKE_LEVEL
        binding.canvasView.onHistoryChanged = { updateUndoRedoButtons() }
        binding.canvasView.onRequestTextInput = { bmpPoint -> showTextInputDialog(bmpPoint) }
        binding.canvasView.onOutsideDoubleTapUndo = { didUndo ->
            if (didUndo) {
                Toast.makeText(this, "已撤销", Toast.LENGTH_SHORT).show()
            }
        }
        binding.canvasView.onCanvasTouchStart = {
            if (upperState != UpperBarState.COLLAPSED || expandedBottomTool != null) {
                upperState = UpperBarState.COLLAPSED
                expandedBottomTool = null
                renderUpperAttrRow()
                renderBottomToolRow()
            }
        }

        setupTopActions()
        renderUpperAttrRow()
        renderBottomToolRow()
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

    // ==================== Row 1: Unified Color + Stroke Collapsible Bar ====================

    private fun renderUpperAttrRow() {
        val row = binding.upperAttrRow
        row.removeAllViews()
        val circlePx = (36 * density).toInt()

        when (upperState) {
            UpperBarState.COLLAPSED -> {
                row.gravity = Gravity.CENTER
                val colorBtn = makeColorDotView(
                    color = binding.canvasView.currentColor,
                    sizePx = circlePx,
                    ringWhite = true
                ) {
                    upperState = UpperBarState.COLOR_EXPANDED
                    expandedBottomTool = null
                    renderUpperAttrRow()
                    renderBottomToolRow()
                }
                val spacer = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams((54 * density).toInt(), 1)
                }
                val strokeBtn = makeStrokeDotView(
                    level = binding.canvasView.strokeLevel,
                    sizePx = circlePx,
                    ringWhite = false
                ) {
                    upperState = UpperBarState.STROKE_EXPANDED
                    expandedBottomTool = null
                    renderUpperAttrRow()
                    renderBottomToolRow()
                }
                row.addView(colorBtn)
                row.addView(spacer)
                row.addView(strokeBtn)
            }

            UpperBarState.COLOR_EXPANDED -> {
                row.gravity = Gravity.CENTER_VERTICAL
                val colorsGroup = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                palette.forEach { colorInt ->
                    val selected = binding.canvasView.currentColor == colorInt
                    val holder = FrameLayout(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    val dot = makeColorDotView(
                        color = colorInt,
                        sizePx = circlePx,
                        ringWhite = selected
                    ) {
                        binding.canvasView.currentColor = colorInt
                        upperState = UpperBarState.COLLAPSED
                        renderUpperAttrRow()
                    }
                    holder.addView(dot, FrameLayout.LayoutParams(circlePx, circlePx, Gravity.CENTER))
                    colorsGroup.addView(holder)
                }
                row.addView(colorsGroup)
                row.addView(makeVerticalDivider(24))
                val collapsedStroke = makeStrokeDotView(
                    level = binding.canvasView.strokeLevel,
                    sizePx = circlePx,
                    ringWhite = true
                ) {
                    upperState = UpperBarState.STROKE_EXPANDED
                    renderUpperAttrRow()
                }
                row.addView(collapsedStroke)
            }

            UpperBarState.STROKE_EXPANDED -> {
                row.gravity = Gravity.CENTER_VERTICAL
                val collapsedColor = makeColorDotView(
                    color = binding.canvasView.currentColor,
                    sizePx = circlePx,
                    ringWhite = true
                ) {
                    upperState = UpperBarState.COLOR_EXPANDED
                    renderUpperAttrRow()
                }
                row.addView(collapsedColor)
                row.addView(makeVerticalDivider(24))

                val strokesGroup = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                for (lvl in AnnotationCanvasView.MIN_LEVEL..AnnotationCanvasView.MAX_LEVEL) {
                    val selected = binding.canvasView.strokeLevel == lvl
                    val holder = FrameLayout(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    val dot = makeStrokeDotView(
                        level = lvl,
                        sizePx = circlePx,
                        ringWhite = selected
                    ) {
                        binding.canvasView.strokeLevel = lvl
                        showStrokeLevelPreview()
                        upperState = UpperBarState.COLLAPSED
                        renderUpperAttrRow()
                    }
                    holder.addView(dot, FrameLayout.LayoutParams(circlePx, circlePx, Gravity.CENTER))
                    strokesGroup.addView(holder)
                }
                row.addView(strokesGroup)
            }
        }
    }

    private fun makeColorDotView(color: Int, sizePx: Int, ringWhite: Boolean, onClick: () -> Unit): View {
        val isVeryDark = color == Color.parseColor("#111111")
        return View(this).apply {
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
                when {
                    ringWhite -> setStroke((2.6f * density).toInt(), Color.WHITE)
                    isVeryDark -> setStroke((1.3f * density).toInt(), Color.parseColor("#4B5563"))
                }
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makeStrokeDotView(level: Int, sizePx: Int, ringWhite: Boolean, onClick: () -> Unit): View {
        val innerDp = when (level.coerceIn(1, 5)) {
            1 -> 6f
            2 -> 10f
            3 -> 15f
            4 -> 21f
            else -> 28f
        }
        val innerPx = (innerDp * density).toInt()
        val container = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.BLACK)
                setStroke(
                    ((if (ringWhite) 2.5f else 1.3f) * density).toInt(),
                    if (ringWhite) Color.WHITE else Color.parseColor("#525252")
                )
            }
            setOnClickListener { onClick() }
        }
        val dot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
        }
        container.addView(dot, FrameLayout.LayoutParams(innerPx, innerPx, Gravity.CENTER))
        return container
    }

    private fun showStrokeLevelPreview() {
        val cv = binding.canvasView
        val alpha = if (cv.currentTool == AnnotationCanvasView.Tool.PEN && cv.penMode == AnnotationCanvasView.PenMode.HIGHLIGHTER) {
            cv.highlighterAlphaForLevel()
        } else {
            255
        }
        binding.sliderPreview.showStrokePreview(
            tool = cv.currentTool,
            shapeKind = cv.shapeKind,
            shapeFilled = cv.shapeFilled,
            color = cv.currentColor,
            diameterViewPx = cv.getCurrentPreviewDiameterViewPx(),
            scale = cv.strokeScaleForLevel(),
            alpha = alpha,
            textWhiteStroke = cv.textWhiteStrokeEnabled,
            nextBadgeNumber = cv.getNextNumber()
        )
        binding.sliderPreview.fadeOutDelayed()
    }

    // ==================== Row 2: 6 Circular Tools + Inline Tool Expansion Zone ====================

    private fun renderBottomToolRow() {
        val row = binding.bottomToolRow
        row.removeAllViews()

        val expanded = expandedBottomTool
        if (expanded == null) {
            // Default collapsed 6-button row
            val tools = listOf(
                AnnotationCanvasView.Tool.ARROW,
                AnnotationCanvasView.Tool.SHAPE,
                AnnotationCanvasView.Tool.PEN,
                AnnotationCanvasView.Tool.TEXT,
                AnnotationCanvasView.Tool.MOSAIC,
                AnnotationCanvasView.Tool.NUMBER
            )
            tools.forEach { tool ->
                val isSelected = binding.canvasView.currentTool == tool
                val holder = FrameLayout(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                }
                val btn = makeCircularIconButton(
                    iconRes = iconForMainTool(tool),
                    active = isSelected,
                    contentDesc = nameForTool(tool)
                ) {
                    binding.canvasView.currentTool = tool
                    upperState = UpperBarState.COLLAPSED
                    expandedBottomTool = if (tool == AnnotationCanvasView.Tool.NUMBER) null else tool
                    renderUpperAttrRow()
                    renderBottomToolRow()
                }
                holder.addView(btn, FrameLayout.LayoutParams(btn.layoutParams.width, btn.layoutParams.height, Gravity.CENTER))
                row.addView(holder)
            }
            return
        }

        // Inline horizontal expansion: left anchor tool circle + divider + tool-specific expansion buttons
        val leftAnchor = makeCircularIconButton(
            iconRes = iconForMainTool(expanded),
            active = true,
            contentDesc = nameForTool(expanded)
        ) {
            expandedBottomTool = null
            renderBottomToolRow()
        }
        row.addView(leftAnchor)
        row.addView(makeVerticalDivider(28))

        val expandContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        row.addView(expandContainer)

        when (expanded) {
            AnnotationCanvasView.Tool.ARROW -> populateArrowExpansion(expandContainer)
            AnnotationCanvasView.Tool.SHAPE -> populateShapeExpansion(expandContainer)
            AnnotationCanvasView.Tool.PEN -> populatePenExpansion(expandContainer)
            AnnotationCanvasView.Tool.TEXT -> populateTextExpansion(expandContainer)
            AnnotationCanvasView.Tool.MOSAIC -> populateMosaicExpansion(expandContainer)
            AnnotationCanvasView.Tool.NUMBER -> Unit
        }
    }

    private fun populateArrowExpansion(container: LinearLayout) {
        val solid = binding.canvasView.arrowStyle == AnnotationCanvasView.ArrowStyle.SOLID
        container.addView(
            makeLabeledOptionCell(R.drawable.ic_tool_arrow_solid, "实心", active = solid) {
                binding.canvasView.arrowStyle = AnnotationCanvasView.ArrowStyle.SOLID
                expandedBottomTool = null
                renderBottomToolRow()
            }
        )
        container.addView(
            makeLabeledOptionCell(R.drawable.ic_tool_arrow_hollow, "空心", active = !solid) {
                binding.canvasView.arrowStyle = AnnotationCanvasView.ArrowStyle.HOLLOW
                expandedBottomTool = null
                renderBottomToolRow()
            }
        )
    }

    private fun populateShapeExpansion(container: LinearLayout) {
        val isRect = binding.canvasView.shapeKind == AnnotationCanvasView.ShapeKind.RECT
        val filled = binding.canvasView.shapeFilled

        container.addView(
            makeLabeledOptionCell(
                iconRes = if (filled) R.drawable.ic_tool_rect_fill else R.drawable.ic_tool_rect,
                label = "方框",
                active = isRect
            ) {
                binding.canvasView.shapeKind = AnnotationCanvasView.ShapeKind.RECT
                renderBottomToolRow()
            }
        )
        container.addView(
            makeLabeledOptionCell(
                iconRes = if (filled) R.drawable.ic_tool_oval_fill else R.drawable.ic_tool_oval,
                label = "圆形",
                active = !isRect
            ) {
                binding.canvasView.shapeKind = AnnotationCanvasView.ShapeKind.OVAL
                renderBottomToolRow()
            }
        )
        container.addView(
            makeLabeledOptionCell(
                iconRes = R.drawable.ic_tool_oval_fill,
                label = "实心填充",
                active = filled
            ) {
                binding.canvasView.shapeFilled = !binding.canvasView.shapeFilled
                showStrokeLevelPreview()
                renderBottomToolRow()
            }
        )
    }

    private fun populatePenExpansion(container: LinearLayout) {
        val isHighlighter = binding.canvasView.penMode == AnnotationCanvasView.PenMode.HIGHLIGHTER
        val alphaLevel = binding.canvasView.highlighterAlphaLevel

        container.addView(
            makeLabeledOptionCell(R.drawable.ic_tool_squiggle, "画笔", active = !isHighlighter, circleDp = 36) {
                binding.canvasView.penMode = AnnotationCanvasView.PenMode.NORMAL
                expandedBottomTool = null
                renderBottomToolRow()
            }
        )
        container.addView(
            makeLabeledOptionCell(R.drawable.ic_tool_highlighter, "荧光笔", active = isHighlighter, circleDp = 36) {
                binding.canvasView.penMode = AnnotationCanvasView.PenMode.HIGHLIGHTER
                showStrokeLevelPreview()
                renderBottomToolRow()
            }
        )

        val opacityDefs = listOf(
            Triple(1, "淡", 75),
            Triple(2, "中", 145),
            Triple(3, "浓", 225)
        )
        opacityDefs.forEach { (lvl, label, dotAlpha) ->
            val selected = isHighlighter && alphaLevel == lvl
            container.addView(
                makeOpacityDotCell(label = label, innerAlpha = dotAlpha, active = selected) {
                    binding.canvasView.penMode = AnnotationCanvasView.PenMode.HIGHLIGHTER
                    binding.canvasView.highlighterAlphaLevel = lvl
                    showStrokeLevelPreview()
                    renderBottomToolRow()
                }
            )
        }
    }

    private fun populateTextExpansion(container: LinearLayout) {
        val strokeOn = binding.canvasView.textWhiteStrokeEnabled
        container.addView(
            makeLabeledOptionCell(
                iconRes = R.drawable.ic_tool_text_stroke,
                label = if (strokeOn) "白色描边：开" else "白色描边：关",
                active = strokeOn
            ) {
                binding.canvasView.textWhiteStrokeEnabled = !binding.canvasView.textWhiteStrokeEnabled
                showStrokeLevelPreview()
                renderBottomToolRow()
            }
        )
    }

    private fun populateMosaicExpansion(container: LinearLayout) {
        for (lvl in AnnotationCanvasView.MIN_LEVEL..AnnotationCanvasView.MAX_LEVEL) {
            val selected = binding.canvasView.mosaicLevel == lvl
            container.addView(
                makeMosaicLevelCell(level = lvl, active = selected) {
                    binding.canvasView.mosaicLevel = lvl
                    binding.sliderPreview.showMosaicLevelPreview(lvl)
                    binding.sliderPreview.fadeOutDelayed()
                    expandedBottomTool = null
                    renderBottomToolRow()
                }
            )
        }
    }

    private fun iconForMainTool(tool: AnnotationCanvasView.Tool): Int = when (tool) {
        AnnotationCanvasView.Tool.ARROW ->
            if (binding.canvasView.arrowStyle == AnnotationCanvasView.ArrowStyle.SOLID) {
                R.drawable.ic_tool_arrow_solid
            } else {
                R.drawable.ic_tool_arrow_hollow
            }
        AnnotationCanvasView.Tool.SHAPE -> when {
            binding.canvasView.shapeKind == AnnotationCanvasView.ShapeKind.RECT && binding.canvasView.shapeFilled ->
                R.drawable.ic_tool_rect_fill
            binding.canvasView.shapeKind == AnnotationCanvasView.ShapeKind.RECT ->
                R.drawable.ic_tool_rect
            binding.canvasView.shapeFilled ->
                R.drawable.ic_tool_oval_fill
            else ->
                R.drawable.ic_tool_oval
        }
        AnnotationCanvasView.Tool.PEN ->
            if (binding.canvasView.penMode == AnnotationCanvasView.PenMode.HIGHLIGHTER) {
                R.drawable.ic_tool_highlighter
            } else {
                R.drawable.ic_tool_squiggle
            }
        AnnotationCanvasView.Tool.TEXT -> R.drawable.ic_tool_text
        AnnotationCanvasView.Tool.MOSAIC -> R.drawable.ic_tool_mosaic_checker
        AnnotationCanvasView.Tool.NUMBER -> R.drawable.ic_tool_number
    }

    private fun nameForTool(tool: AnnotationCanvasView.Tool): String = when (tool) {
        AnnotationCanvasView.Tool.ARROW -> "箭头"
        AnnotationCanvasView.Tool.SHAPE -> "方框"
        AnnotationCanvasView.Tool.PEN -> "画笔"
        AnnotationCanvasView.Tool.TEXT -> "文字"
        AnnotationCanvasView.Tool.MOSAIC -> "马赛克"
        AnnotationCanvasView.Tool.NUMBER -> "序号"
    }

    private fun makeCircularIconButton(
        iconRes: Int,
        active: Boolean,
        contentDesc: String,
        sizeDp: Int = 44,
        onClick: () -> Unit
    ): FrameLayout {
        val sizePx = (sizeDp * density).toInt()
        val iconPx = ((sizeDp * 0.50f) * density).toInt()
        val btn = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            contentDescription = contentDesc
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#262626"))
                if (active) {
                    setStroke((2.4f * density).toInt(), Color.WHITE)
                }
            }
            setOnClickListener { onClick() }
        }
        val iv = ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(Color.WHITE)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        btn.addView(iv, FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER))
        return btn
    }

    private fun makeLabeledOptionCell(
        iconRes: Int,
        label: String,
        active: Boolean,
        circleDp: Int = 38,
        onClick: () -> Unit
    ): LinearLayout {
        val circle = makeCircularIconButton(
            iconRes = iconRes,
            active = active,
            contentDesc = label,
            sizeDp = circleDp,
            onClick = onClick
        )
        val tv = TextView(this).apply {
            text = label
            textSize = 10f
            maxLines = 1
            gravity = Gravity.CENTER
            setTextColor(if (active) Color.WHITE else Color.parseColor("#9CA3AF"))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(circle)
            addView(
                tv,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (3 * density).toInt()
                }
            )
            setOnClickListener { onClick() }
        }
    }

    private fun makeOpacityDotCell(
        label: String,
        innerAlpha: Int,
        active: Boolean,
        onClick: () -> Unit
    ): LinearLayout {
        val sizePx = (36 * density).toInt()
        val innerPx = (18 * density).toInt()
        val circle = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#262626"))
                setStroke(
                    ((if (active) 2.2f else 1.2f) * density).toInt(),
                    if (active) Color.WHITE else Color.parseColor("#4B5563")
                )
            }
            setOnClickListener { onClick() }
        }
        val innerDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(innerAlpha, 255, 255, 255))
            }
        }
        circle.addView(innerDot, FrameLayout.LayoutParams(innerPx, innerPx, Gravity.CENTER))

        val tv = TextView(this).apply {
            text = label
            textSize = 10f
            maxLines = 1
            gravity = Gravity.CENTER
            setTextColor(if (active) Color.WHITE else Color.parseColor("#9CA3AF"))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(circle)
            addView(
                tv,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (3 * density).toInt()
                }
            )
            setOnClickListener { onClick() }
        }
    }

    private fun makeMosaicLevelCell(
        level: Int,
        active: Boolean,
        onClick: () -> Unit
    ): LinearLayout {
        val sizePx = (38 * density).toInt()
        val glyphPx = (18 * density).toInt()
        val circle = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#262626"))
                setStroke(
                    ((if (active) 2.3f else 1.2f) * density).toInt(),
                    if (active) Color.WHITE else Color.parseColor("#4B5563")
                )
            }
            setOnClickListener { onClick() }
        }
        val glyph = MosaicLevelGlyphView(this, level)
        circle.addView(glyph, FrameLayout.LayoutParams(glyphPx, glyphPx, Gravity.CENTER))

        val tv = TextView(this).apply {
            text = "${level}级"
            textSize = 10f
            maxLines = 1
            gravity = Gravity.CENTER
            setTextColor(if (active) Color.WHITE else Color.parseColor("#9CA3AF"))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(circle)
            addView(
                tv,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (3 * density).toInt()
                }
            )
            setOnClickListener { onClick() }
        }
    }

    /** Crisp tiny mosaic-block preview icon scaling from fine (Lv1) to chunky (Lv5). */
    private class MosaicLevelGlyphView(
        context: Context,
        private val level: Int
    ) : View(context) {
        private val paint = Paint().apply {
            isAntiAlias = false
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val s = minOf(width, height).toFloat()
            if (s <= 0f) return
            // Level 1..5 -> progressively coarser visible blocks (4x4 down to 2x2 with bigger fill)
            val cells = when (level) {
                1 -> 4
                2 -> 4
                3 -> 3
                4 -> 3
                else -> 2
            }
            val inset = when (level) {
                1 -> s * 0.22f
                2 -> s * 0.14f
                3 -> s * 0.12f
                4 -> s * 0.06f
                else -> 0f
            }
            val drawSize = (s - inset * 2f).coerceAtLeast(4f)
            val cell = drawSize / cells
            for (r in 0 until cells) {
                for (c in 0 until cells) {
                    val lit = (r + c) % 2 == 0
                    paint.color = if (lit) Color.WHITE else Color.argb(95, 255, 255, 255)
                    canvas.drawRect(
                        inset + c * cell,
                        inset + r * cell,
                        inset + (c + 1) * cell,
                        inset + (r + 1) * cell,
                        paint
                    )
                }
            }
        }
    }

    private fun makeVerticalDivider(heightDp: Int): View {
        return View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                (1 * density).toInt().coerceAtLeast(1),
                (heightDp * density).toInt()
            ).apply {
                marginStart = (10 * density).toInt()
                marginEnd = (10 * density).toInt()
            }
            setBackgroundColor(Color.parseColor("#2AFFFFFF"))
        }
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
        val pad = (20 * density).toInt()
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
        if (upperState != UpperBarState.COLLAPSED || expandedBottomTool != null) {
            upperState = UpperBarState.COLLAPSED
            expandedBottomTool = null
            renderUpperAttrRow()
            renderBottomToolRow()
            return
        }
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
