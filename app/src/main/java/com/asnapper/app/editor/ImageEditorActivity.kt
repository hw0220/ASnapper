package com.asnapper.app.editor

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.asnapper.app.ASnapperApp
import com.asnapper.app.R
import com.asnapper.app.databinding.ActivityImageEditorBinding
import com.asnapper.app.ocr.OcrResultActivity
import kotlin.math.abs

class ImageEditorActivity : AppCompatActivity() {

    private enum class UpperBarState {
        COLLAPSED, COLOR_EXPANDED, STROKE_EXPANDED
    }

    private enum class UpperAnimRole {
        GLIDE, EMERGE, CONVERGE, HIDDEN_FOLLOW, TRASH_IN, TRASH_OUT
    }

    private data class ViewAnimSpec(
        val view: View,
        val startTx: Float,
        val targetTx: Float,
        val startAlpha: Float,
        val targetAlpha: Float,
        val startScale: Float,
        val targetScale: Float,
        val role: UpperAnimRole,
        val delayFraction: Float = 0f
    )

    private lateinit var binding: ActivityImageEditorBinding
    private var filePath: String = ""
    private var pinId: String? = null

    // 5 colors: Red, Yellow, Sky Blue, White, Black
    private val palette = listOf(
        Color.parseColor("#F43F3E"),
        Color.parseColor("#FACC15"),
        Color.parseColor("#1EA7FF"),
        Color.parseColor("#FFFFFF"),
        Color.parseColor("#111111")
    )

    private val mainToolOrder = listOf(
        AnnotationCanvasView.Tool.ARROW,
        AnnotationCanvasView.Tool.SHAPE,
        AnnotationCanvasView.Tool.PEN,
        AnnotationCanvasView.Tool.TEXT,
        AnnotationCanvasView.Tool.MOSAIC,
        AnnotationCanvasView.Tool.NUMBER
    )

    private var upperState: UpperBarState = UpperBarState.COLLAPSED
    private var lastUpperState: UpperBarState = UpperBarState.COLLAPSED
    private var expandedBottomTool: AnnotationCanvasView.Tool? = null
    private var lastExpandedBottomTool: AnnotationCanvasView.Tool? = null

    private val density by lazy { resources.displayMetrics.density }
    private val circlePx by lazy { (36 * density).toInt() }
    private val trashPx by lazy { (40 * density).toInt() }
    private val mainToolPx by lazy { (44 * density).toInt() }

    // Silky ease-out matching the reference video's magnetic glide & fan-out motion
    private val fluidInterpolator = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)
    private val popInterpolator = OvershootInterpolator(1.35f)

    // Persistent Row 1 views (zero distortion, continuous coordinate interpolation)
    private val colorDotViews = mutableListOf<View>()
    private val strokeDotViews = mutableListOf<FrameLayout>()
    private lateinit var trashButtonView: FrameLayout
    private var upperAnimator: ValueAnimator? = null
    private var lastUpperWidth: Int = -1
    private var upperVisible: Boolean = true

    // Persistent Row 2 views + transient expansion option views
    private val mainToolViews = mutableListOf<FrameLayout>()
    private lateinit var bottomDividerView: View
    private val activeExpandViews = mutableListOf<View>()
    private val exitingExpandViews = mutableListOf<View>()
    private var bottomAnimator: ValueAnimator? = null
    private var lastBottomWidth: Int = -1

    // Inline on-canvas text editor state
    private var inlineEditText: InlineAnnotationEditText? = null
    private var inlineEditingExistingLabel: AnnotationCanvasView.Action.TextLabel? = null
    private var inlineNewBmpTopLeft: PointF? = null
    private var lastImeVisible: Boolean = false
    private var currentImeBottom: Int = 0
    private var inlineEditCommitting: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityImageEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.editorRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)

            val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            currentImeBottom = imeInsets.bottom
            if (imeVisible) {
                lastImeVisible = true
                adjustCanvasForInlineKeyboard()
            } else if (lastImeVisible) {
                lastImeVisible = false
                if (isInlineTextEditing()) {
                    commitInlineTextEdit()
                } else {
                    resetCanvasKeyboardShift()
                }
            }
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
        binding.canvasView.onHistoryChanged = { updateUndoRedoButtons(animate = true) }
        binding.canvasView.onRequestTextInput = { bmpPoint -> startInlineNewText(bmpPoint) }
        binding.canvasView.onRequestEditText = { label -> startInlineEditExistingText(label) }
        binding.canvasView.onOutsideDoubleTapUndo = { didUndo ->
            if (didUndo) {
                Toast.makeText(this, "已撤销", Toast.LENGTH_SHORT).show()
            }
        }
        binding.canvasView.onSelectionChanged = { selected ->
            upperState = UpperBarState.COLLAPSED
            syncUpperVisibility(animate = true)
            renderUpperAttrRow(animate = true)
            val currentExpanded = expandedBottomTool
            if (currentExpanded != null) {
                if (selected != null && currentExpanded != binding.canvasView.currentTool) {
                    expandedBottomTool = binding.canvasView.currentTool
                    renderBottomToolRow(animate = true)
                } else {
                    refreshActiveExpandOptions()
                }
            } else {
                refreshMainToolButtons(pulseSelected = selected != null)
            }
        }
        binding.canvasView.onToolStateChanged = {
            syncUpperVisibility(animate = true)
            if (upperState == UpperBarState.COLLAPSED) {
                renderUpperAttrRow(animate = false)
            } else {
                updateUpperDotStyles()
            }
            if (expandedBottomTool != null) {
                refreshActiveExpandOptions()
            } else {
                refreshMainToolButtons(pulseSelected = false)
            }
        }
        binding.canvasView.onNumberStateChanged = {
            if (expandedBottomTool == AnnotationCanvasView.Tool.NUMBER) {
                refreshActiveExpandOptions()
            }
        }
        binding.canvasView.onCanvasTouchStart = {
            if (isInlineTextEditing()) {
                commitInlineTextEdit()
            }
            if (upperState != UpperBarState.COLLAPSED) {
                upperState = UpperBarState.COLLAPSED
                renderUpperAttrRow(animate = true)
            }
        }

        setupTopActions()
        initUpperAttrRow()
        initBottomToolRow()
        updateUndoRedoButtons(animate = false)
    }

    private fun setupTopActions() {
        val app = ASnapperApp.from(this)
        binding.btnCancel.setOnClickListener {
            if (isInlineTextEditing()) commitInlineTextEdit()
            finishCleanly()
        }
        binding.btnUndo.setOnClickListener {
            if (isInlineTextEditing()) commitInlineTextEdit()
            binding.canvasView.undo()
        }
        binding.btnRedo.setOnClickListener {
            if (isInlineTextEditing()) commitInlineTextEdit()
            binding.canvasView.redo()
        }

        binding.btnOcr.setOnClickListener {
            if (isInlineTextEditing()) commitInlineTextEdit()
            val rendered = binding.canvasView.renderFinalBitmap() ?: return@setOnClickListener
            val saved = app.historyRepo.saveToHistory(rendered, overwritePath = filePath)
            OcrResultActivity.start(this, saved.absolutePath)
        }

        binding.btnShare.setOnClickListener {
            if (isInlineTextEditing()) commitInlineTextEdit()
            val rendered = binding.canvasView.renderFinalBitmap() ?: return@setOnClickListener
            app.historyRepo.saveToHistory(rendered, overwritePath = filePath)
            app.historyRepo.shareBitmap(rendered)
        }

        binding.btnCopy.setOnClickListener {
            if (isInlineTextEditing()) commitInlineTextEdit()
            val rendered = binding.canvasView.renderFinalBitmap() ?: return@setOnClickListener
            val ok = app.historyRepo.copyBitmapToClipboard(rendered)
            Toast.makeText(this, if (ok) "已复制到剪贴板" else "复制失败", Toast.LENGTH_SHORT).show()
        }

        binding.btnSave.setOnClickListener {
            if (isInlineTextEditing()) commitInlineTextEdit()
            val rendered = binding.canvasView.renderFinalBitmap() ?: return@setOnClickListener
            val ok = app.historyRepo.saveBitmapToGallery(rendered)
            Toast.makeText(this, if (ok) "已保存到相册 Pictures/ASnapper" else "保存失败", Toast.LENGTH_SHORT).show()
        }

        binding.btnDonePin.setOnClickListener {
            if (isInlineTextEditing()) commitInlineTextEdit()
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

    // ==================== Row 1: Persistent Magnetic Color / Trash / Stroke Bar ====================

    private fun initUpperAttrRow() {
        val row = binding.upperAttrRow
        row.removeAllViews()
        colorDotViews.clear()
        strokeDotViews.clear()

        palette.forEachIndexed { idx, colorInt ->
            val dot = View(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    circlePx,
                    circlePx,
                    Gravity.START or Gravity.CENTER_VERTICAL
                )
                contentDescription = "颜色${idx + 1}"
                setOnClickListener { onColorDotClicked(colorInt) }
            }
            colorDotViews.add(dot)
            row.addView(dot)
        }

        for (lvl in AnnotationCanvasView.MIN_LEVEL..AnnotationCanvasView.MAX_LEVEL) {
            val dot = createStrokeDotContainer(lvl) {
                onStrokeDotClicked(lvl)
            }
            strokeDotViews.add(dot)
            row.addView(dot)
        }

        trashButtonView = createTrashDeleteButton()
        row.addView(trashButtonView)

        row.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (v.width > 0 && v.width != lastUpperWidth) {
                lastUpperWidth = v.width
                renderUpperAttrRow(animate = false)
            }
        }

        updateUpperDotStyles()
        syncUpperVisibility(animate = false)
    }

    private fun onColorDotClicked(colorInt: Int) {
        if (!upperVisible) return
        when (upperState) {
            UpperBarState.COLLAPSED -> {
                upperState = UpperBarState.COLOR_EXPANDED
                renderUpperAttrRow(animate = true)
            }
            UpperBarState.STROKE_EXPANDED -> {
                upperState = UpperBarState.COLOR_EXPANDED
                renderUpperAttrRow(animate = true)
            }
            UpperBarState.COLOR_EXPANDED -> {
                binding.canvasView.applyColor(colorInt)
                syncInlineEditTextStyle()
                upperState = UpperBarState.COLLAPSED
                renderUpperAttrRow(animate = true)
            }
        }
    }

    private fun onStrokeDotClicked(level: Int) {
        if (!upperVisible) return
        when (upperState) {
            UpperBarState.COLLAPSED -> {
                upperState = UpperBarState.STROKE_EXPANDED
                renderUpperAttrRow(animate = true)
            }
            UpperBarState.COLOR_EXPANDED -> {
                upperState = UpperBarState.STROKE_EXPANDED
                renderUpperAttrRow(animate = true)
            }
            UpperBarState.STROKE_EXPANDED -> {
                binding.canvasView.applyStrokeLevel(level)
                syncInlineEditTextStyle()
                upperState = UpperBarState.COLLAPSED
                renderUpperAttrRow(animate = true)
            }
        }
    }

    private fun selectedColorIndex(): Int {
        val idx = palette.indexOf(binding.canvasView.currentColor)
        return if (idx >= 0) idx else 0
    }

    private fun selectedStrokeIndex(): Int {
        return (binding.canvasView.strokeLevel - AnnotationCanvasView.MIN_LEVEL)
            .coerceIn(0, strokeDotViews.lastIndex)
    }

    private fun updateUpperDotStyles() {
        val selC = selectedColorIndex()
        val selS = selectedStrokeIndex()

        colorDotViews.forEachIndexed { idx, view ->
            val colorInt = palette[idx]
            val ringWhite = idx == selC
            val isVeryDark = colorInt == Color.parseColor("#111111")
            view.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(colorInt)
                when {
                    ringWhite -> setStroke((2.6f * density).toInt(), Color.WHITE)
                    isVeryDark -> setStroke((1.3f * density).toInt(), Color.parseColor("#4B5563"))
                }
            }
        }

        strokeDotViews.forEachIndexed { idx, container ->
            val ringWhite = idx == selS
            container.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.BLACK)
                setStroke(
                    ((if (ringWhite) 2.5f else 1.3f) * density).toInt(),
                    if (ringWhite) Color.WHITE else Color.parseColor("#525252")
                )
            }
        }
    }

    private fun applyUpperZOrder(prevState: UpperBarState, newState: UpperBarState, selC: Int, selS: Int) {
        val colorPrimary = newState == UpperBarState.COLOR_EXPANDED ||
            (newState == UpperBarState.COLLAPSED && prevState == UpperBarState.COLOR_EXPANDED)

        fun bringColorsOrdered() {
            (0 until colorDotViews.size)
                .filter { it != selC }
                .sortedByDescending { abs(it - selC) }
                .forEach { colorDotViews[it].bringToFront() }
            colorDotViews[selC].bringToFront()
        }

        fun bringStrokesOrdered() {
            (0 until strokeDotViews.size)
                .filter { it != selS }
                .sortedByDescending { abs(it - selS) }
                .forEach { strokeDotViews[it].bringToFront() }
            strokeDotViews[selS].bringToFront()
        }

        if (colorPrimary) {
            bringStrokesOrdered()
            bringColorsOrdered()
        } else {
            bringColorsOrdered()
            bringStrokesOrdered()
        }
        if (binding.canvasView.hasSelectedAction && newState == UpperBarState.COLLAPSED) {
            trashButtonView.bringToFront()
        }
    }

    private fun syncUpperVisibility(animate: Boolean) {
        val shouldShow = binding.canvasView.hasSelectedAction ||
            binding.canvasView.currentTool != AnnotationCanvasView.Tool.MOSAIC
        if (!shouldShow && upperState != UpperBarState.COLLAPSED) {
            upperState = UpperBarState.COLLAPSED
            renderUpperAttrRow(animate = false)
        }
        val changed = shouldShow != upperVisible
        upperVisible = shouldShow
        val row = binding.upperAttrRow
        row.animate().cancel()

        if (!animate || !changed) {
            row.alpha = if (shouldShow) 1f else 0f
            row.visibility = if (shouldShow) View.VISIBLE else View.INVISIBLE
            updateUpperClickability()
            return
        }

        if (shouldShow) {
            row.visibility = View.VISIBLE
            updateUpperClickability()
            row.animate()
                .alpha(1f)
                .setDuration(190L)
                .setInterpolator(fluidInterpolator)
                .setListener(null)
                .start()
        } else {
            disableAllUpperClicks()
            row.animate()
                .alpha(0f)
                .setDuration(160L)
                .setInterpolator(fluidInterpolator)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (!upperVisible) {
                            row.visibility = View.INVISIBLE
                        }
                    }
                })
                .start()
        }
    }

    private fun disableAllUpperClicks() {
        colorDotViews.forEach { it.isClickable = false }
        strokeDotViews.forEach { it.isClickable = false }
        trashButtonView.isClickable = false
    }

    private fun updateUpperClickability() {
        if (!upperVisible) {
            disableAllUpperClicks()
            return
        }
        val selC = selectedColorIndex()
        val selS = selectedStrokeIndex()
        when (upperState) {
            UpperBarState.COLLAPSED -> {
                colorDotViews.forEachIndexed { i, v -> v.isClickable = (i == selC) }
                strokeDotViews.forEachIndexed { i, v -> v.isClickable = (i == selS) }
                trashButtonView.isClickable = binding.canvasView.hasSelectedAction
            }
            UpperBarState.COLOR_EXPANDED -> {
                colorDotViews.forEach { it.isClickable = true }
                strokeDotViews.forEachIndexed { i, v -> v.isClickable = (i == selS) }
                trashButtonView.isClickable = false
            }
            UpperBarState.STROKE_EXPANDED -> {
                colorDotViews.forEachIndexed { i, v -> v.isClickable = (i == selC) }
                strokeDotViews.forEach { it.isClickable = true }
                trashButtonView.isClickable = false
            }
        }
    }

    private fun renderUpperAttrRow(animate: Boolean = true) {
        val row = binding.upperAttrRow
        val contentW = (row.width - row.paddingLeft - row.paddingRight).toFloat()
        updateUpperDotStyles()
        if (contentW <= 0f) {
            lastUpperState = upperState
            return
        }

        val prevState = lastUpperState
        val newState = upperState
        lastUpperState = newState

        val selC = selectedColorIndex()
        val selS = selectedStrokeIndex()
        val hasTrash = binding.canvasView.hasSelectedAction && newState == UpperBarState.COLLAPSED
        val isCrossSwitch = (prevState == UpperBarState.COLOR_EXPANDED && newState == UpperBarState.STROKE_EXPANDED) ||
            (prevState == UpperBarState.STROKE_EXPANDED && newState == UpperBarState.COLOR_EXPANDED)

        upperAnimator?.cancel()
        upperAnimator = null
        applyUpperZOrder(prevState, newState, selC, selS)

        fun slotCenterX(col: Int): Float = contentW * (col + 0.5f) / 6f
        val halfGap = if (hasTrash) 74f * density else 46f * density
        val collapsedLeftX = contentW * 0.5f - halfGap
        val collapsedRightX = contentW * 0.5f + halfGap
        val centerX = contentW * 0.5f

        val specs = mutableListOf<ViewAnimSpec>()

        colorDotViews.forEachIndexed { idx, view ->
            val targetCenter = when (newState) {
                UpperBarState.COLLAPSED -> collapsedLeftX
                UpperBarState.COLOR_EXPANDED -> slotCenterX(idx)
                UpperBarState.STROKE_EXPANDED -> slotCenterX(0)
            }
            val targetVisible = when (newState) {
                UpperBarState.COLOR_EXPANDED -> true
                UpperBarState.COLLAPSED, UpperBarState.STROKE_EXPANDED -> idx == selC
            }
            val targetTx = targetCenter - circlePx * 0.5f
            val targetAlpha = if (targetVisible) 1f else 0f
            val targetScale = if (targetVisible) 1f else 0.92f
            val startAlpha = if (view.visibility == View.VISIBLE) view.alpha else 0f
            val startScale = if (view.visibility == View.VISIBLE) view.scaleX else 0.92f
            val role = when {
                startAlpha > 0.5f && targetAlpha > 0.5f -> UpperAnimRole.GLIDE
                targetAlpha > 0.5f -> UpperAnimRole.EMERGE
                startAlpha > 0.02f -> UpperAnimRole.CONVERGE
                else -> UpperAnimRole.HIDDEN_FOLLOW
            }
            val delay = if (isCrossSwitch && role == UpperAnimRole.EMERGE) 0.08f else 0f
            specs.add(
                ViewAnimSpec(
                    view = view,
                    startTx = view.translationX,
                    targetTx = targetTx,
                    startAlpha = startAlpha,
                    targetAlpha = targetAlpha,
                    startScale = startScale,
                    targetScale = targetScale,
                    role = role,
                    delayFraction = delay
                )
            )
        }

        strokeDotViews.forEachIndexed { idx, view ->
            val targetCenter = when (newState) {
                UpperBarState.COLLAPSED -> collapsedRightX
                UpperBarState.COLOR_EXPANDED -> slotCenterX(5)
                UpperBarState.STROKE_EXPANDED -> slotCenterX(idx + 1)
            }
            val targetVisible = when (newState) {
                UpperBarState.STROKE_EXPANDED -> true
                UpperBarState.COLLAPSED, UpperBarState.COLOR_EXPANDED -> idx == selS
            }
            val targetTx = targetCenter - circlePx * 0.5f
            val targetAlpha = if (targetVisible) 1f else 0f
            val targetScale = if (targetVisible) 1f else 0.92f
            val startAlpha = if (view.visibility == View.VISIBLE) view.alpha else 0f
            val startScale = if (view.visibility == View.VISIBLE) view.scaleX else 0.92f
            val role = when {
                startAlpha > 0.5f && targetAlpha > 0.5f -> UpperAnimRole.GLIDE
                targetAlpha > 0.5f -> UpperAnimRole.EMERGE
                startAlpha > 0.02f -> UpperAnimRole.CONVERGE
                else -> UpperAnimRole.HIDDEN_FOLLOW
            }
            val delay = if (isCrossSwitch && role == UpperAnimRole.EMERGE) 0.08f else 0f
            specs.add(
                ViewAnimSpec(
                    view = view,
                    startTx = view.translationX,
                    targetTx = targetTx,
                    startAlpha = startAlpha,
                    targetAlpha = targetAlpha,
                    startScale = startScale,
                    targetScale = targetScale,
                    role = role,
                    delayFraction = delay
                )
            )
        }

        // Center trash button (2nd Edit State)
        val trashTargetTx = centerX - trashPx * 0.5f
        val trashStartAlpha = if (trashButtonView.visibility == View.VISIBLE) trashButtonView.alpha else 0f
        val trashStartScale = if (trashButtonView.visibility == View.VISIBLE) trashButtonView.scaleX else 0.45f
        val trashTargetAlpha = if (hasTrash) 1f else 0f
        val trashTargetScale = if (hasTrash) 1f else 0.45f
        val trashRole = when {
            hasTrash && trashStartAlpha < 0.99f -> UpperAnimRole.TRASH_IN
            !hasTrash && trashStartAlpha > 0.01f -> UpperAnimRole.TRASH_OUT
            hasTrash -> UpperAnimRole.GLIDE
            else -> UpperAnimRole.HIDDEN_FOLLOW
        }
        specs.add(
            ViewAnimSpec(
                view = trashButtonView,
                startTx = trashTargetTx,
                targetTx = trashTargetTx,
                startAlpha = trashStartAlpha,
                targetAlpha = trashTargetAlpha,
                startScale = trashStartScale,
                targetScale = trashTargetScale,
                role = trashRole
            )
        )

        updateUpperClickability()

        if (!animate) {
            specs.forEach { s ->
                s.view.translationX = s.targetTx
                s.view.alpha = s.targetAlpha
                s.view.scaleX = s.targetScale
                s.view.scaleY = s.targetScale
                s.view.visibility = if (s.targetAlpha > 0f) View.VISIBLE else View.INVISIBLE
            }
            return
        }

        // Make participating views visible before running
        specs.forEach { s ->
            if (s.startAlpha > 0f || s.targetAlpha > 0f) {
                s.view.visibility = View.VISIBLE
            } else {
                s.view.visibility = View.INVISIBLE
            }
        }

        val durationMs = when {
            isCrossSwitch -> 340L
            prevState == newState -> 260L
            else -> 300L
        }

        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            addUpdateListener { va ->
                val rawT = va.animatedValue as Float
                specs.forEach { s ->
                    val localT = if (s.delayFraction > 0f) {
                        ((rawT - s.delayFraction) / (1f - s.delayFraction)).coerceIn(0f, 1f)
                    } else {
                        rawT
                    }
                    val easedT = fluidInterpolator.getInterpolation(localT)
                    s.view.translationX = lerp(s.startTx, s.targetTx, easedT)

                    when (s.role) {
                        UpperAnimRole.GLIDE -> {
                            s.view.alpha = 1f
                            s.view.scaleX = 1f
                            s.view.scaleY = 1f
                        }
                        UpperAnimRole.EMERGE -> {
                            // Fan out cleanly while fading in as dots separate from underneath
                            val alphaProgress = ((localT - 0.04f) / 0.64f).coerceIn(0f, 1f)
                            s.view.alpha = lerp(s.startAlpha, 1f, alphaProgress)
                            val sc = lerp(s.startScale, 1f, easedT)
                            s.view.scaleX = sc
                            s.view.scaleY = sc
                        }
                        UpperAnimRole.CONVERGE -> {
                            // Keep converging dots rich while overlapping/stacking, then tuck cleanly under top dot
                            val alpha = if (isCrossSwitch) {
                                val fadeP = ((rawT - 0.22f) / 0.56f).coerceIn(0f, 1f)
                                lerp(s.startAlpha, 0f, fadeP)
                            } else {
                                if (rawT <= 0.45f) {
                                    lerp(s.startAlpha, s.startAlpha * 0.84f, rawT / 0.45f)
                                } else {
                                    val fadeP = ((rawT - 0.45f) / 0.51f).coerceIn(0f, 1f)
                                    lerp(s.startAlpha * 0.84f, 0f, fadeP)
                                }
                            }
                            s.view.alpha = alpha.coerceIn(0f, 1f)
                            val sc = lerp(s.startScale, s.targetScale, easedT)
                            s.view.scaleX = sc
                            s.view.scaleY = sc
                        }
                        UpperAnimRole.HIDDEN_FOLLOW -> {
                            s.view.alpha = 0f
                            s.view.scaleX = s.targetScale
                            s.view.scaleY = s.targetScale
                        }
                        UpperAnimRole.TRASH_IN -> {
                            val popP = ((rawT - 0.12f) / 0.88f).coerceIn(0f, 1f)
                            val popEased = popInterpolator.getInterpolation(popP)
                            s.view.alpha = lerp(s.startAlpha, 1f, (popP / 0.55f).coerceIn(0f, 1f))
                            val sc = lerp(s.startScale, 1f, popEased).coerceAtLeast(0.01f)
                            s.view.scaleX = sc
                            s.view.scaleY = sc
                        }
                        UpperAnimRole.TRASH_OUT -> {
                            val outP = (rawT / 0.55f).coerceIn(0f, 1f)
                            val outEased = fluidInterpolator.getInterpolation(outP)
                            s.view.alpha = lerp(s.startAlpha, 0f, outP)
                            val sc = lerp(s.startScale, s.targetScale, outEased)
                            s.view.scaleX = sc
                            s.view.scaleY = sc
                        }
                    }
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    if (upperAnimator === animation) {
                        upperAnimator = null
                    }
                    if (!cancelled) {
                        specs.forEach { s ->
                            s.view.translationX = s.targetTx
                            s.view.alpha = s.targetAlpha
                            s.view.scaleX = s.targetScale
                            s.view.scaleY = s.targetScale
                            s.view.visibility = if (s.targetAlpha > 0f) View.VISIBLE else View.INVISIBLE
                        }
                    }
                }
            })
        }
        upperAnimator = animator
        animator.start()
    }

    private fun createTrashDeleteButton(): FrameLayout {
        val iconPx = (20 * density).toInt()
        val btn = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                trashPx,
                trashPx,
                Gravity.START or Gravity.CENTER_VERTICAL
            )
            contentDescription = "删除选中标识"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#3B181A"))
                setStroke((1.8f * density).toInt(), Color.parseColor("#FF4D4F"))
            }
            setOnClickListener {
                binding.canvasView.deleteSelectedAction()
            }
        }
        val iv = ImageView(this).apply {
            setImageResource(R.drawable.ic_action_delete)
            setColorFilter(Color.parseColor("#FF4D4F"))
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        btn.addView(iv, FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER))
        return btn
    }

    private fun createStrokeDotContainer(level: Int, onClick: () -> Unit): FrameLayout {
        val innerDp = when (level.coerceIn(1, 5)) {
            1 -> 6f
            2 -> 10f
            3 -> 15f
            4 -> 21f
            else -> 28f
        }
        val innerPx = (innerDp * density).toInt()
        val container = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                circlePx,
                circlePx,
                Gravity.START or Gravity.CENTER_VERTICAL
            )
            contentDescription = "笔触${level}级"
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

    // ==================== Row 2: Persistent 6 Tools + Fluid Pure-Icon Inline Expansion ====================

    private fun initBottomToolRow() {
        val row = binding.bottomToolRow
        row.removeAllViews()
        mainToolViews.clear()
        activeExpandViews.clear()
        exitingExpandViews.clear()

        bottomDividerView = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                (1 * density).toInt().coerceAtLeast(1),
                (28 * density).toInt(),
                Gravity.START or Gravity.CENTER_VERTICAL
            )
            setBackgroundColor(Color.parseColor("#2AFFFFFF"))
            alpha = 0f
            visibility = View.INVISIBLE
        }
        row.addView(bottomDividerView)

        mainToolOrder.forEach { tool ->
            val btn = createCircularIconButton(
                iconRes = iconForMainTool(tool),
                active = binding.canvasView.currentTool == tool,
                contentDesc = nameForTool(tool),
                sizeDp = 44
            ) {
                onMainToolClicked(tool)
            }
            mainToolViews.add(btn)
            row.addView(btn)
        }

        row.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (v.width > 0 && v.width != lastBottomWidth) {
                lastBottomWidth = v.width
                renderBottomToolRow(animate = false)
            }
        }
    }

    private fun onMainToolClicked(tool: AnnotationCanvasView.Tool) {
        if (isInlineTextEditing()) {
            commitInlineTextEdit()
        }
        if (expandedBottomTool == tool) {
            expandedBottomTool = null
            renderBottomToolRow(animate = true)
            return
        }

        binding.canvasView.selectTool(tool)
        val hadUpperExpanded = upperState != UpperBarState.COLLAPSED
        upperState = UpperBarState.COLLAPSED
        expandedBottomTool = tool

        syncUpperVisibility(animate = true)
        if (hadUpperExpanded) {
            renderUpperAttrRow(animate = true)
        }
        renderBottomToolRow(animate = true)
    }

    private fun refreshMainToolButtons(pulseSelected: Boolean = false) {
        mainToolOrder.forEachIndexed { idx, tool ->
            val btn = mainToolViews.getOrNull(idx) ?: return@forEachIndexed
            val isSelected = binding.canvasView.currentTool == tool
            styleCircularIconButton(btn, iconForMainTool(tool), active = isSelected)
            if (pulseSelected && isSelected) {
                pulseView(btn)
            }
        }
    }

    private fun pulseView(view: View) {
        view.animate().cancel()
        view.scaleX = 0.88f
        view.scaleY = 0.88f
        view.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180L)
            .setInterpolator(popInterpolator)
            .start()
    }

    private fun clearExitingExpandViews() {
        val row = binding.bottomToolRow
        exitingExpandViews.forEach { row.removeView(it) }
        exitingExpandViews.clear()
    }

    private fun renderBottomToolRow(animate: Boolean = true) {
        val row = binding.bottomToolRow
        val contentW = (row.width - row.paddingLeft - row.paddingRight).toFloat()
        refreshMainToolButtons(pulseSelected = false)
        if (contentW <= 0f) {
            lastExpandedBottomTool = expandedBottomTool
            return
        }

        val prevExpanded = lastExpandedBottomTool
        val newExpanded = expandedBottomTool
        lastExpandedBottomTool = newExpanded

        bottomAnimator?.cancel()
        bottomAnimator = null
        clearExitingExpandViews()

        fun slotCenterX(col: Int): Float = contentW * (col + 0.5f) / 6f
        val leftAnchorX = maxOf(slotCenterX(0), mainToolPx * 0.5f)
        val dividerW = bottomDividerView.layoutParams.width
        val dividerCenterX = leftAnchorX + mainToolPx * 0.5f + 10f * density
        val dividerTx = dividerCenterX - dividerW * 0.5f
        val zoneStart = dividerCenterX + 10f * density
        val zoneWidth = (contentW - zoneStart).coerceAtLeast(1f)

        bottomDividerView.translationX = dividerTx

        if (newExpanded == null) {
            // Collapse: retract existing expansion options into left anchor while gliding 6 main tools home
            exitingExpandViews.addAll(activeExpandViews)
            activeExpandViews.clear()
            exitingExpandViews.forEach { it.isClickable = false }

            val anchorIdx = prevExpanded?.let { mainToolOrder.indexOf(it) }?.takeIf { it >= 0 }
            if (anchorIdx != null) {
                mainToolViews[anchorIdx].bringToFront()
            }

            mainToolViews.forEach { it.isClickable = true }

            val mainSpecs = mainToolViews.mapIndexed { idx, view ->
                val targetTx = slotCenterX(idx) - mainToolPx * 0.5f
                val startAlpha = if (view.visibility == View.VISIBLE) view.alpha else 0f
                val startScale = if (view.visibility == View.VISIBLE) view.scaleX else 0.86f
                val startTx = if (startAlpha <= 0.01f) {
                    lerp(targetTx, leftAnchorX - mainToolPx * 0.5f, 0.38f)
                } else {
                    view.translationX
                }
                ViewAnimSpec(
                    view = view,
                    startTx = startTx,
                    targetTx = targetTx,
                    startAlpha = startAlpha,
                    targetAlpha = 1f,
                    startScale = startScale,
                    targetScale = 1f,
                    role = if (idx == anchorIdx) UpperAnimRole.GLIDE else UpperAnimRole.EMERGE
                )
            }

            val exitSpecs = exitingExpandViews.map { view ->
                val vw = view.layoutParams.width.coerceAtLeast(1)
                ViewAnimSpec(
                    view = view,
                    startTx = view.translationX,
                    targetTx = leftAnchorX - vw * 0.5f,
                    startAlpha = view.alpha,
                    targetAlpha = 0f,
                    startScale = view.scaleX,
                    targetScale = 0.86f,
                    role = UpperAnimRole.CONVERGE
                )
            }

            val divStartAlpha = if (bottomDividerView.visibility == View.VISIBLE) bottomDividerView.alpha else 0f

            if (!animate) {
                clearExitingExpandViews()
                bottomDividerView.alpha = 0f
                bottomDividerView.scaleY = 0.35f
                bottomDividerView.visibility = View.INVISIBLE
                mainSpecs.forEach { s ->
                    s.view.translationX = s.targetTx
                    s.view.alpha = 1f
                    s.view.scaleX = 1f
                    s.view.scaleY = 1f
                    s.view.visibility = View.VISIBLE
                }
                return
            }

            mainSpecs.forEach { it.view.visibility = View.VISIBLE }
            if (divStartAlpha > 0f) bottomDividerView.visibility = View.VISIBLE

            val animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 290L
                addUpdateListener { va ->
                    val rawT = va.animatedValue as Float
                    val easedT = fluidInterpolator.getInterpolation(rawT)

                    // Exiting expansion options magnetically converge back into left anchor
                    exitSpecs.forEach { s ->
                        s.view.translationX = lerp(s.startTx, s.targetTx, easedT)
                        val alpha = if (rawT <= 0.38f) {
                            lerp(s.startAlpha, s.startAlpha * 0.82f, rawT / 0.38f)
                        } else {
                            val fadeP = ((rawT - 0.38f) / 0.48f).coerceIn(0f, 1f)
                            lerp(s.startAlpha * 0.82f, 0f, fadeP)
                        }
                        s.view.alpha = alpha.coerceIn(0f, 1f)
                        val sc = lerp(s.startScale, s.targetScale, easedT)
                        s.view.scaleX = sc
                        s.view.scaleY = sc
                    }

                    // Divider fades out smoothly
                    if (divStartAlpha > 0f) {
                        val divP = (rawT / 0.42f).coerceIn(0f, 1f)
                        bottomDividerView.alpha = lerp(divStartAlpha, 0f, divP)
                        bottomDividerView.scaleY = lerp(1f, 0.35f, divP)
                    }

                    // 6 main tools smoothly glide & fan back to their home slots
                    mainSpecs.forEach { s ->
                        s.view.translationX = lerp(s.startTx, s.targetTx, easedT)
                        if (s.role == UpperAnimRole.GLIDE) {
                            s.view.alpha = 1f
                            s.view.scaleX = 1f
                            s.view.scaleY = 1f
                        } else {
                            val fadeP = ((rawT - 0.12f) / 0.66f).coerceIn(0f, 1f)
                            s.view.alpha = lerp(s.startAlpha, 1f, fadeP)
                            val sc = lerp(s.startScale, 1f, easedT)
                            s.view.scaleX = sc
                            s.view.scaleY = sc
                        }
                    }
                }
                addListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                    }
                    override fun onAnimationEnd(animation: Animator) {
                        if (bottomAnimator === animation) {
                            bottomAnimator = null
                        }
                        clearExitingExpandViews()
                        if (!cancelled) {
                            bottomDividerView.alpha = 0f
                            bottomDividerView.scaleY = 0.35f
                            bottomDividerView.visibility = View.INVISIBLE
                            mainSpecs.forEach { s ->
                                s.view.translationX = s.targetTx
                                s.view.alpha = 1f
                                s.view.scaleX = 1f
                                s.view.scaleY = 1f
                                s.view.visibility = View.VISIBLE
                            }
                        }
                    }
                })
            }
            bottomAnimator = animator
            animator.start()
            return
        }

        // Expanded state: glide tapped main tool to left anchor & fan out sub-tool options cleanly
        val anchorIdx = mainToolOrder.indexOf(newExpanded).coerceAtLeast(0)

        // Remove any previous active expand views before creating fresh ones for newExpanded
        activeExpandViews.forEach { row.removeView(it) }
        activeExpandViews.clear()

        val optionViews = buildExpansionOptionViews(newExpanded)
        val count = optionViews.size.coerceAtLeast(1)

        optionViews.forEach { opt ->
            row.addView(opt)
            activeExpandViews.add(opt)
        }
        // Keep the anchored main tool button on top of emerging options and fading peers
        bottomDividerView.bringToFront()
        mainToolViews[anchorIdx].bringToFront()

        mainToolViews.forEachIndexed { idx, view ->
            view.isClickable = (idx == anchorIdx)
        }

        val mainSpecs = mainToolViews.mapIndexed { idx, view ->
            val homeTx = slotCenterX(idx) - mainToolPx * 0.5f
            val anchorTx = leftAnchorX - mainToolPx * 0.5f
            val targetTx = if (idx == anchorIdx) anchorTx else lerp(homeTx, anchorTx, 0.38f)
            val startAlpha = if (view.visibility == View.VISIBLE) view.alpha else 0f
            val startScale = if (view.visibility == View.VISIBLE) view.scaleX else 0.86f
            ViewAnimSpec(
                view = view,
                startTx = view.translationX,
                targetTx = targetTx,
                startAlpha = startAlpha,
                targetAlpha = if (idx == anchorIdx) 1f else 0f,
                startScale = startScale,
                targetScale = if (idx == anchorIdx) 1f else 0.86f,
                role = if (idx == anchorIdx) UpperAnimRole.GLIDE else UpperAnimRole.CONVERGE
            )
        }

        val optionSpecs = optionViews.mapIndexed { j, opt ->
            val vw = opt.layoutParams.width.coerceAtLeast(1)
            val targetCenter = zoneStart + zoneWidth * (j + 0.5f) / count
            val targetTx = targetCenter - vw * 0.5f
            val clusteredStartCenter = leftAnchorX + (j * 8f * density).coerceAtMost(24f * density)
            val startTx = clusteredStartCenter - vw * 0.5f
            val delay = (j * 0.045f).coerceAtMost(0.18f)
            ViewAnimSpec(
                view = opt,
                startTx = startTx,
                targetTx = targetTx,
                startAlpha = 0f,
                targetAlpha = 1f,
                startScale = 0.86f,
                targetScale = 1f,
                role = UpperAnimRole.EMERGE,
                delayFraction = delay
            )
        }

        if (!animate) {
            bottomDividerView.alpha = 1f
            bottomDividerView.scaleY = 1f
            bottomDividerView.visibility = View.VISIBLE
            mainSpecs.forEach { s ->
                s.view.translationX = s.targetTx
                s.view.alpha = s.targetAlpha
                s.view.scaleX = s.targetScale
                s.view.scaleY = s.targetScale
                s.view.visibility = if (s.targetAlpha > 0f) View.VISIBLE else View.INVISIBLE
            }
            optionSpecs.forEach { s ->
                s.view.translationX = s.targetTx
                s.view.alpha = 1f
                s.view.scaleX = 1f
                s.view.scaleY = 1f
                s.view.visibility = View.VISIBLE
            }
            return
        }

        bottomDividerView.visibility = View.VISIBLE
        bottomDividerView.alpha = 0f
        bottomDividerView.scaleY = 0.35f
        mainSpecs.forEach { s ->
            if (s.startAlpha > 0f || s.targetAlpha > 0f) {
                s.view.visibility = View.VISIBLE
            } else {
                s.view.visibility = View.INVISIBLE
            }
        }
        optionSpecs.forEach { s ->
            s.view.visibility = View.VISIBLE
            s.view.translationX = s.startTx
            s.view.alpha = 0f
            s.view.scaleX = s.startScale
            s.view.scaleY = s.startScale
        }

        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 300L
            addUpdateListener { va ->
                val rawT = va.animatedValue as Float
                val easedT = fluidInterpolator.getInterpolation(rawT)

                mainSpecs.forEach { s ->
                    s.view.translationX = lerp(s.startTx, s.targetTx, easedT)
                    if (s.role == UpperAnimRole.GLIDE) {
                        s.view.alpha = if (s.startAlpha < 0.99f) {
                            lerp(s.startAlpha, 1f, (rawT / 0.35f).coerceIn(0f, 1f))
                        } else {
                            1f
                        }
                        val sc = lerp(s.startScale, 1f, easedT)
                        s.view.scaleX = sc
                        s.view.scaleY = sc
                    } else {
                        val fadeP = (rawT / 0.50f).coerceIn(0f, 1f)
                        s.view.alpha = lerp(s.startAlpha, 0f, fadeP)
                        val sc = lerp(s.startScale, s.targetScale, easedT)
                        s.view.scaleX = sc
                        s.view.scaleY = sc
                    }
                }

                val divP = ((rawT - 0.14f) / 0.58f).coerceIn(0f, 1f)
                bottomDividerView.alpha = divP
                bottomDividerView.scaleY = lerp(0.35f, 1f, fluidInterpolator.getInterpolation(divP))

                optionSpecs.forEach { s ->
                    val localT = ((rawT - s.delayFraction) / (1f - s.delayFraction)).coerceIn(0f, 1f)
                    val optEased = fluidInterpolator.getInterpolation(localT)
                    s.view.translationX = lerp(s.startTx, s.targetTx, optEased)
                    s.view.alpha = ((localT - 0.04f) / 0.62f).coerceIn(0f, 1f)
                    val sc = lerp(s.startScale, 1f, optEased)
                    s.view.scaleX = sc
                    s.view.scaleY = sc
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    if (bottomAnimator === animation) {
                        bottomAnimator = null
                    }
                    if (!cancelled) {
                        bottomDividerView.alpha = 1f
                        bottomDividerView.scaleY = 1f
                        bottomDividerView.visibility = View.VISIBLE
                        mainSpecs.forEach { s ->
                            s.view.translationX = s.targetTx
                            s.view.alpha = s.targetAlpha
                            s.view.scaleX = s.targetScale
                            s.view.scaleY = s.targetScale
                            s.view.visibility = if (s.targetAlpha > 0f) View.VISIBLE else View.INVISIBLE
                        }
                        optionSpecs.forEach { s ->
                            s.view.translationX = s.targetTx
                            s.view.alpha = 1f
                            s.view.scaleX = 1f
                            s.view.scaleY = 1f
                            s.view.visibility = View.VISIBLE
                        }
                    }
                }
            })
        }
        bottomAnimator = animator
        animator.start()
    }

    /** Refresh expanded option buttons in-place without re-running the expand/collapse glide. */
    private fun refreshActiveExpandOptions(pulsedIndex: Int = -1) {
        val tool = expandedBottomTool ?: return
        bottomAnimator?.end()
        refreshMainToolButtons(pulseSelected = false)

        val row = binding.bottomToolRow
        val contentW = (row.width - row.paddingLeft - row.paddingRight).toFloat()
        if (contentW <= 0f) return

        val leftAnchorX = maxOf(contentW * 0.5f / 6f, mainToolPx * 0.5f)
        val dividerCenterX = leftAnchorX + mainToolPx * 0.5f + 10f * density
        val zoneStart = dividerCenterX + 10f * density
        val zoneWidth = (contentW - zoneStart).coerceAtLeast(1f)

        activeExpandViews.forEach { row.removeView(it) }
        activeExpandViews.clear()

        val optionViews = buildExpansionOptionViews(tool)
        val count = optionViews.size.coerceAtLeast(1)
        optionViews.forEachIndexed { j, opt ->
            val vw = opt.layoutParams.width.coerceAtLeast(1)
            val targetCenter = zoneStart + zoneWidth * (j + 0.5f) / count
            opt.translationX = targetCenter - vw * 0.5f
            row.addView(opt)
            activeExpandViews.add(opt)
            if (j == pulsedIndex) {
                pulseView(opt)
            }
        }
        val anchorIdx = mainToolOrder.indexOf(tool).coerceAtLeast(0)
        mainToolViews[anchorIdx].bringToFront()
    }

    private fun buildExpansionOptionViews(tool: AnnotationCanvasView.Tool): List<View> = when (tool) {
        AnnotationCanvasView.Tool.ARROW -> {
            val solid = binding.canvasView.arrowStyle == AnnotationCanvasView.ArrowStyle.SOLID
            listOf(
                createCircularIconButton(R.drawable.ic_tool_arrow_solid, solid, "实心箭头", sizeDp = 42) {
                    binding.canvasView.applyArrowStyle(AnnotationCanvasView.ArrowStyle.SOLID)
                    refreshActiveExpandOptions(pulsedIndex = 0)
                },
                createCircularIconButton(R.drawable.ic_tool_arrow_hollow, !solid, "空心箭头", sizeDp = 42) {
                    binding.canvasView.applyArrowStyle(AnnotationCanvasView.ArrowStyle.HOLLOW)
                    refreshActiveExpandOptions(pulsedIndex = 1)
                }
            )
        }
        AnnotationCanvasView.Tool.SHAPE -> {
            val isRect = binding.canvasView.shapeKind == AnnotationCanvasView.ShapeKind.RECT
            val filled = binding.canvasView.shapeFilled
            listOf(
                createCircularIconButton(
                    iconRes = if (filled) R.drawable.ic_tool_rect_fill else R.drawable.ic_tool_rect,
                    active = isRect,
                    contentDesc = "方框",
                    sizeDp = 42
                ) {
                    binding.canvasView.applyShapeKind(AnnotationCanvasView.ShapeKind.RECT)
                    refreshActiveExpandOptions(pulsedIndex = 0)
                },
                createCircularIconButton(
                    iconRes = if (filled) R.drawable.ic_tool_oval_fill else R.drawable.ic_tool_oval,
                    active = !isRect,
                    contentDesc = "圆形",
                    sizeDp = 42
                ) {
                    binding.canvasView.applyShapeKind(AnnotationCanvasView.ShapeKind.OVAL)
                    refreshActiveExpandOptions(pulsedIndex = 1)
                },
                createCircularIconButton(
                    iconRes = R.drawable.ic_tool_oval_fill,
                    active = filled,
                    contentDesc = "实心填充",
                    sizeDp = 42
                ) {
                    binding.canvasView.applyShapeFilled(!binding.canvasView.shapeFilled)
                    refreshActiveExpandOptions(pulsedIndex = 2)
                }
            )
        }
        AnnotationCanvasView.Tool.PEN -> {
            val isHighlighter = binding.canvasView.penMode == AnnotationCanvasView.PenMode.HIGHLIGHTER
            val alphaLevel = binding.canvasView.highlighterAlphaLevel
            val list = mutableListOf<View>()
            list.add(
                createCircularIconButton(R.drawable.ic_tool_squiggle, !isHighlighter, "画笔", sizeDp = 40) {
                    binding.canvasView.applyPenMode(AnnotationCanvasView.PenMode.NORMAL)
                    refreshActiveExpandOptions(pulsedIndex = 0)
                }
            )
            list.add(
                createCircularIconButton(R.drawable.ic_tool_highlighter, isHighlighter, "荧光笔", sizeDp = 40) {
                    binding.canvasView.applyPenMode(AnnotationCanvasView.PenMode.HIGHLIGHTER)
                    refreshActiveExpandOptions(pulsedIndex = 1)
                }
            )
            val opacityDefs = listOf(
                Triple(1, "荧光淡", 75),
                Triple(2, "荧光中", 145),
                Triple(3, "荧光浓", 225)
            )
            opacityDefs.forEachIndexed { idx, (lvl, desc, dotAlpha) ->
                val selected = isHighlighter && alphaLevel == lvl
                list.add(
                    createOpacityDotButton(desc = desc, innerAlpha = dotAlpha, active = selected) {
                        binding.canvasView.applyHighlighterAlphaLevel(lvl)
                        refreshActiveExpandOptions(pulsedIndex = 2 + idx)
                    }
                )
            }
            list
        }
        AnnotationCanvasView.Tool.TEXT -> {
            val strokeOn = binding.canvasView.textWhiteStrokeEnabled
            listOf(
                createCircularIconButton(R.drawable.ic_tool_text_stroke, strokeOn, "白色外描边", sizeDp = 42) {
                    binding.canvasView.applyTextWhiteStroke(!binding.canvasView.textWhiteStrokeEnabled)
                    refreshActiveExpandOptions(pulsedIndex = 0)
                }
            )
        }
        AnnotationCanvasView.Tool.MOSAIC -> {
            (AnnotationCanvasView.MIN_LEVEL..AnnotationCanvasView.MAX_LEVEL).map { lvl ->
                val selected = binding.canvasView.mosaicLevel == lvl
                createMosaicLevelButton(level = lvl, active = selected) {
                    binding.canvasView.applyMosaicLevel(lvl)
                    refreshActiveExpandOptions(pulsedIndex = lvl - AnnotationCanvasView.MIN_LEVEL)
                }
            }
        }
        AnnotationCanvasView.Tool.NUMBER -> {
            val resetOn = binding.canvasView.resetNumberEnabled
            listOf(
                createCircularIconButton(R.drawable.ic_tool_number_reset, resetOn, "重计数（下次从1开始）", sizeDp = 42) {
                    binding.canvasView.resetNumberEnabled = !binding.canvasView.resetNumberEnabled
                    refreshActiveExpandOptions(pulsedIndex = 0)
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

    private fun createCircularIconButton(
        iconRes: Int,
        active: Boolean,
        contentDesc: String,
        sizeDp: Int = 44,
        onClick: () -> Unit
    ): FrameLayout {
        val sizePx = (sizeDp * density).toInt()
        val iconPx = ((sizeDp * 0.50f) * density).toInt()
        val btn = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                sizePx,
                sizePx,
                Gravity.START or Gravity.CENTER_VERTICAL
            )
            contentDescription = contentDesc
            setOnClickListener { onClick() }
        }
        val iv = ImageView(this).apply {
            setColorFilter(Color.WHITE)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        btn.addView(iv, FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER))
        styleCircularIconButton(btn, iconRes, active)
        return btn
    }

    private fun styleCircularIconButton(btn: FrameLayout, iconRes: Int, active: Boolean) {
        btn.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#262626"))
            if (active) {
                setStroke((2.4f * density).toInt(), Color.WHITE)
            }
        }
        (btn.getChildAt(0) as? ImageView)?.setImageResource(iconRes)
    }

    private fun createOpacityDotButton(
        desc: String,
        innerAlpha: Int,
        active: Boolean,
        onClick: () -> Unit
    ): FrameLayout {
        val sizePx = (38 * density).toInt()
        val innerPx = (18 * density).toInt()
        val circle = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                sizePx,
                sizePx,
                Gravity.START or Gravity.CENTER_VERTICAL
            )
            contentDescription = desc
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
        val innerDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(innerAlpha, 255, 255, 255))
            }
        }
        circle.addView(innerDot, FrameLayout.LayoutParams(innerPx, innerPx, Gravity.CENTER))
        return circle
    }

    private fun createMosaicLevelButton(
        level: Int,
        active: Boolean,
        onClick: () -> Unit
    ): FrameLayout {
        val sizePx = (40 * density).toInt()
        val glyphPx = (19 * density).toInt()
        val circle = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                sizePx,
                sizePx,
                Gravity.START or Gravity.CENTER_VERTICAL
            )
            contentDescription = "马赛克${level}级"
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
        return circle
    }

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

    private fun lerp(start: Float, end: Float, fraction: Float): Float =
        start + (end - start) * fraction

    private fun updateUndoRedoButtons(animate: Boolean) {
        val undoAlpha = if (binding.canvasView.canUndo()) 1f else 0.35f
        val redoAlpha = if (binding.canvasView.canRedo()) 1f else 0.35f
        if (!animate) {
            binding.btnUndo.alpha = undoAlpha
            binding.btnRedo.alpha = redoAlpha
            return
        }
        binding.btnUndo.animate().alpha(undoAlpha).setDuration(150L).start()
        binding.btnRedo.animate().alpha(redoAlpha).setDuration(150L).start()
    }

    private fun isInlineTextEditing(): Boolean = inlineEditText != null

    private fun startInlineNewText(bmpPoint: PointF) {
        if (isInlineTextEditing()) {
            commitInlineTextEdit()
        }
        val imgRect = binding.canvasView.getImageDisplayRectCopy()
        if (imgRect.width() <= 1f || imgRect.height() <= 1f) return

        val textSizePx = binding.canvasView.currentTextSizeViewPx().coerceAtLeast(14f * density)
        val padX = (textSizePx * 0.24f).toInt().coerceAtLeast((6 * density).toInt())
        val padY = (textSizePx * 0.18f).toInt().coerceAtLeast((4 * density).toInt())
        val viewPt = binding.canvasView.bitmapToViewPoint(bmpPoint)
        val minBoxW = (88f * density).coerceAtMost(imgRect.width().coerceAtLeast(48f * density))
        val estBoxH = textSizePx * 1.25f + padY * 2f

        val boxLeft = (viewPt.x - padX).coerceIn(imgRect.left, (imgRect.right - minBoxW).coerceAtLeast(imgRect.left))
        val boxTop = (viewPt.y - estBoxH * 0.5f).coerceIn(imgRect.top, (imgRect.bottom - estBoxH).coerceAtLeast(imgRect.top))
        val maxBoxW = (imgRect.right - boxLeft).coerceAtLeast(minBoxW).toInt()

        inlineEditingExistingLabel = null
        inlineNewBmpTopLeft = binding.canvasView.viewToBitmapPointPublic(boxLeft + padX, boxTop + padY)
        showInlineEditOverlay(
            initialText = "",
            boxLeft = boxLeft,
            boxTop = boxTop,
            minBoxW = minBoxW.toInt(),
            maxBoxW = maxBoxW,
            padX = padX,
            padY = padY,
            textSizePx = textSizePx,
            textColor = binding.canvasView.currentColor,
            whiteStroke = binding.canvasView.textWhiteStrokeEnabled
        )
    }

    private fun startInlineEditExistingText(label: AnnotationCanvasView.Action.TextLabel) {
        if (isInlineTextEditing()) {
            commitInlineTextEdit()
        }
        val imgRect = binding.canvasView.getImageDisplayRectCopy()
        if (imgRect.width() <= 1f || imgRect.height() <= 1f) return

        val boxRect = binding.canvasView.getTextBoxViewRect(label)
        val textSizePx = binding.canvasView.textSizeViewPxFor(label).coerceAtLeast(14f * density)
        val padX = (textSizePx * 0.24f).toInt().coerceAtLeast((6 * density).toInt())
        val padY = (textSizePx * 0.18f).toInt().coerceAtLeast((4 * density).toInt())
        val minBoxW = maxOf(88f * density, boxRect.width()).coerceAtMost(imgRect.width().coerceAtLeast(48f * density))
        val boxLeft = boxRect.left.coerceIn(imgRect.left, (imgRect.right - minBoxW).coerceAtLeast(imgRect.left))
        val boxTop = boxRect.top.coerceIn(imgRect.top, (imgRect.bottom - boxRect.height()).coerceAtLeast(imgRect.top))
        val maxBoxW = (imgRect.right - boxLeft).coerceAtLeast(minBoxW).toInt()

        inlineEditingExistingLabel = label
        inlineNewBmpTopLeft = null
        binding.canvasView.hiddenEditingText = label
        showInlineEditOverlay(
            initialText = label.text,
            boxLeft = boxLeft,
            boxTop = boxTop,
            minBoxW = minBoxW.toInt(),
            maxBoxW = maxBoxW,
            padX = padX,
            padY = padY,
            textSizePx = textSizePx,
            textColor = label.color,
            whiteStroke = label.hasWhiteStroke
        )
    }

    private fun showInlineEditOverlay(
        initialText: String,
        boxLeft: Float,
        boxTop: Float,
        minBoxW: Int,
        maxBoxW: Int,
        padX: Int,
        padY: Int,
        textSizePx: Float,
        textColor: Int,
        whiteStroke: Boolean
    ) {
        if (upperState != UpperBarState.COLLAPSED) {
            upperState = UpperBarState.COLLAPSED
            renderUpperAttrRow(animate = true)
        }
        val edit = InlineAnnotationEditText(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.TOP
            )
            translationX = boxLeft
            translationY = boxTop
            minWidth = minBoxW
            maxWidth = maxBoxW
            setPadding(padX, padY, padX, padY)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.TRANSPARENT)
                setStroke((1.6f * density).toInt().coerceAtLeast(1), Color.parseColor("#22A5F7"))
            }
            textCursorDrawable = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setSize((2f * density).toInt().coerceAtLeast(2), (textSizePx * 1.08f).toInt().coerceAtLeast(12))
                setColor(Color.parseColor("#22A5F7"))
            }
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            setLineSpacing(0f, 1.16f)
            gravity = Gravity.START or Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
            if (whiteStroke) {
                setShadowLayer(maxOf(2f, textSizePx * 0.10f), 0f, 0f, Color.WHITE)
            }
            if (initialText.isNotEmpty()) {
                setText(initialText)
                setSelection(initialText.length)
            }
            onImeBackPressed = { commitInlineTextEdit() }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    post { adjustCanvasForInlineKeyboard() }
                }
            })
        }

        inlineEditCommitting = false
        inlineEditText = edit
        binding.canvasView.isInlineTextEditing = true
        binding.canvasContainer.addView(edit)

        edit.post {
            edit.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
            adjustCanvasForInlineKeyboard()
        }
    }

    private fun syncInlineEditTextStyle() {
        val edit = inlineEditText ?: return
        val existing = inlineEditingExistingLabel
        val color = existing?.color ?: binding.canvasView.currentColor
        val sizePx = (if (existing != null) {
            binding.canvasView.textSizeViewPxFor(existing)
        } else {
            binding.canvasView.currentTextSizeViewPx()
        }).coerceAtLeast(14f * density)
        val whiteStroke = existing?.hasWhiteStroke ?: binding.canvasView.textWhiteStrokeEnabled

        edit.setTextColor(color)
        edit.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx)
        if (whiteStroke) {
            edit.setShadowLayer(maxOf(2f, sizePx * 0.10f), 0f, 0f, Color.WHITE)
        } else {
            edit.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
        }
        edit.post { adjustCanvasForInlineKeyboard() }
    }

    private fun adjustCanvasForInlineKeyboard() {
        val edit = inlineEditText ?: return
        if (currentImeBottom <= 0) return
        val decorHeight = window?.decorView?.height ?: binding.editorRoot.height
        if (decorHeight <= 0) return

        val loc = IntArray(2)
        edit.getLocationInWindow(loc)
        val editBottomOnScreen = loc[1] + edit.height - binding.canvasContainer.translationY
        val safeBottom = decorHeight - currentImeBottom - (18f * density)
        val neededShift = (safeBottom - editBottomOnScreen).coerceAtMost(0f)
        if (abs(binding.canvasContainer.translationY - neededShift) > 1f) {
            binding.canvasContainer.animate()
                .translationY(neededShift)
                .setDuration(160L)
                .setInterpolator(fluidInterpolator)
                .start()
        }
    }

    private fun resetCanvasKeyboardShift() {
        if (binding.canvasContainer.translationY != 0f) {
            binding.canvasContainer.animate()
                .translationY(0f)
                .setDuration(180L)
                .setInterpolator(fluidInterpolator)
                .start()
        }
    }

    private fun commitInlineTextEdit() {
        if (inlineEditCommitting) return
        val edit = inlineEditText ?: return
        inlineEditCommitting = true

        val text = edit.text?.toString().orEmpty()
        val existing = inlineEditingExistingLabel
        val newTopLeft = inlineNewBmpTopLeft

        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(edit.windowToken, 0)

        binding.canvasContainer.removeView(edit)
        inlineEditText = null
        inlineEditingExistingLabel = null
        inlineNewBmpTopLeft = null
        binding.canvasView.isInlineTextEditing = false
        binding.canvasView.hiddenEditingText = null
        resetCanvasKeyboardShift()

        if (existing != null) {
            binding.canvasView.updateTextAnnotationContent(existing, text)
        } else if (newTopLeft != null && text.isNotBlank()) {
            binding.canvasView.addTextAnnotation(text, newTopLeft, selectImmediately = true)
        }
        inlineEditCommitting = false
    }

    private class InlineAnnotationEditText(context: Context) : AppCompatEditText(context) {
        var onImeBackPressed: (() -> Unit)? = null

        override fun onKeyPreIme(keyCode: Int, event: KeyEvent?): Boolean {
            if (keyCode == KeyEvent.KEYCODE_BACK && event?.action == KeyEvent.ACTION_UP) {
                onImeBackPressed?.invoke()
                return true
            }
            return super.onKeyPreIme(keyCode, event)
        }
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
        if (isInlineTextEditing()) {
            commitInlineTextEdit()
            return
        }
        if (binding.canvasView.hasSelectedAction) {
            binding.canvasView.clearSelection()
            return
        }
        if (upperState != UpperBarState.COLLAPSED || expandedBottomTool != null) {
            val hadUpper = upperState != UpperBarState.COLLAPSED
            val hadBottom = expandedBottomTool != null
            upperState = UpperBarState.COLLAPSED
            expandedBottomTool = null
            if (hadUpper) renderUpperAttrRow(animate = true)
            if (hadBottom) renderBottomToolRow(animate = true)
            return
        }
        finishCleanly()
    }

    override fun onDestroy() {
        inlineEditText?.let {
            binding.canvasContainer.removeView(it)
            inlineEditText = null
        }
        binding.canvasContainer.animate().cancel()
        upperAnimator?.cancel()
        bottomAnimator?.cancel()
        binding.upperAttrRow.animate().cancel()
        binding.btnUndo.animate().cancel()
        binding.btnRedo.animate().cancel()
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
