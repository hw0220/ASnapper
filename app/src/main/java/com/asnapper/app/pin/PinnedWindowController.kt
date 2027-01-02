package com.asnapper.app.pin

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.asnapper.app.ASnapperApp
import com.asnapper.app.R
import com.asnapper.app.editor.ImageEditorActivity
import com.asnapper.app.ocr.OcrResultActivity
import com.asnapper.app.ui.HistoryPickerActivity
import kotlin.math.min
import kotlin.math.roundToInt

class PinnedWindowController(
    private val context: Context,
    val pinId: String,
    initialBitmap: Bitmap,
    initialFilePath: String,
    private val initialScreenRect: RectF?,
    private val onClosed: (String) -> Unit,
    private val onStateChanged: () -> Unit
) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = context.resources.displayMetrics.density

    private var bitmap: Bitmap = initialBitmap
    private var filePath: String = initialFilePath
    private var aspectRatio: Float = bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1).toFloat()

    private var rootLayout: LinearLayout? = null
    private var windowParams: WindowManager.LayoutParams? = null

    private lateinit var imageContainer: FrameLayout
    private lateinit var imageView: ImageView
    private lateinit var cornerOverlay: CornerBracketsOverlayView
    private lateinit var toolbarGrid: LinearLayout
    private lateinit var opacityRow: LinearLayout
    private lateinit var dockedView: TextView

    private var imgWidthPx: Int = 0
    private var imgHeightPx: Int = 0
    private var currentAlpha: Float = 1.0f
    private var controlsVisible: Boolean = false
    var isDocked: Boolean = false
        private set
    private var dockedOnRight: Boolean = true
    private var savedBeforeDockX: Int = 0
    private var savedBeforeDockY: Int = 0
    private var lastScreenW: Int = 0
    private var lastScreenH: Int = 0

    var isLocked: Boolean = false
        private set

    private val minWidthPx: Int = (88 * density).roundToInt()
    private val maxWidthPx: Int
        get() = (screenWidth() * 0.96f).roundToInt()
    private val maxHeightPx: Int
        get() {
            val sh = screenHeight()
            val reservedForMenu = statusBarTopInset() + navigationBarBottomInset() + (116 * density).roundToInt()
            val menuSafeMax = (sh - reservedForMenu).coerceAtLeast((140 * density).roundToInt())
            return min((sh * 0.80f).roundToInt(), menuSafeMax)
        }

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        val sw = screenWidth()
        val sh = screenHeight()
        lastScreenW = sw
        lastScreenH = sh
        val topSafeInset = statusBarTopInset()
        val bottomSafeInset = navigationBarBottomInset()

        // Determine initial display size & position
        if (initialScreenRect != null && initialScreenRect.width() > 40f && initialScreenRect.height() > 40f) {
            imgWidthPx = initialScreenRect.width().roundToInt().coerceIn(minWidthPx, maxWidthPx)
            imgHeightPx = (imgWidthPx / aspectRatio).roundToInt().coerceIn(minWidthPx / 2, maxHeightPx)
            imgWidthPx = (imgHeightPx * aspectRatio).roundToInt().coerceIn(minWidthPx, maxWidthPx)
        } else {
            val targetW = (sw * 0.62f).roundToInt()
            val targetH = (targetW / aspectRatio).roundToInt()
            if (targetH > (sh * 0.56f).roundToInt()) {
                imgHeightPx = (sh * 0.56f).roundToInt()
                imgWidthPx = (imgHeightPx * aspectRatio).roundToInt().coerceIn(minWidthPx, maxWidthPx)
            } else {
                imgWidthPx = targetW.coerceIn(minWidthPx, maxWidthPx)
                imgHeightPx = targetH.coerceAtLeast(minWidthPx / 2)
            }
        }

        val minY = topSafeInset + (6 * density).roundToInt()
        val maxInitY = (sh - bottomSafeInset - imgHeightPx - (12 * density).roundToInt()).coerceAtLeast(minY)
        val initX = (initialScreenRect?.left?.roundToInt() ?: ((sw - imgWidthPx) / 2))
            .coerceIn(0, (sw - imgContainerWidthPx()).coerceAtLeast(0))
        val initY = (initialScreenRect?.top?.roundToInt() ?: ((sh - imgHeightPx) / 3))
            .coerceIn(minY, maxInitY)

        // Center toolbarGrid & opacityRow horizontally directly beneath imageContainer (portrait & landscape)
        val root = object : LinearLayout(context) {
            override fun onConfigurationChanged(newConfig: android.content.res.Configuration?) {
                super.onConfigurationChanged(newConfig)
                post { onDisplayMetricsChanged() }
                postDelayed({ onDisplayMetricsChanged() }, 180L)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
        }

        // Docked mini-tab (hidden unless docked)
        dockedView = TextView(context).apply {
            text = "贴图"
            textSize = 12f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_docked_tab)
            setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
            visibility = View.GONE
            elevation = 8 * density
        }

        // Image container tightly wraps ONLY the image (explicit WRAP_CONTENT fixes the white gap bug!)
        imageContainer = FrameLayout(context).apply {
            background = buildFrameDrawable(highlighted = false)
            val pad = (2 * density).toInt()
            setPadding(pad, pad, pad, pad)
            elevation = 10 * density
            clipToOutline = false
        }

        imageView = ImageView(context).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.FIT_XY
            adjustViewBounds = false
        }

        cornerOverlay = CornerBracketsOverlayView(context)

        imageContainer.addView(
            imageView,
            FrameLayout.LayoutParams(imgWidthPx, imgHeightPx)
        )
        imageContainer.addView(
            cornerOverlay,
            FrameLayout.LayoutParams(imgWidthPx, imgHeightPx)
        )

        // Fixed 2-row x 5-button toolbar (never changes layout with pin size)
        toolbarGrid = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_pin_toolbar)
            setPadding((6 * density).toInt(), (5 * density).toInt(), (6 * density).toInt(), (5 * density).toInt())
            visibility = View.GONE
            elevation = 10 * density
        }

        val row1 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val row2 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        fun addToolBtn(
            row: LinearLayout,
            iconRes: Int,
            desc: String,
            colorHex: String = "#FFFFFF",
            onClick: () -> Unit
        ) {
            val tintColor = Color.parseColor(colorHex)
            val iconSize = (21 * density).toInt()
            val iv = ImageView(context).apply {
                setImageResource(iconRes)
                setColorFilter(tintColor)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val cell = FrameLayout(context).apply {
                contentDescription = desc
                setPadding((4 * density).toInt(), (9 * density).toInt(), (4 * density).toInt(), (9 * density).toInt())
                addView(iv, FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER))
                setOnClickListener { onClick() }
            }
            row.addView(
                cell,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
        }

        // Row 1 (5 icon buttons)
        addToolBtn(row1, R.drawable.ic_menu_edit, "编辑", "#60A5FA") {
            setControlsVisible(false)
            ImageEditorActivity.start(context, filePath, pinId = pinId)
        }
        addToolBtn(row1, R.drawable.ic_menu_ocr, "提字", "#34D399") {
            setControlsVisible(false)
            OcrResultActivity.start(context, filePath)
        }
        addToolBtn(row1, R.drawable.ic_menu_history, "历史", "#FBBF24") {
            setControlsVisible(false)
            HistoryPickerActivity.start(context, pinId = pinId)
        }
        addToolBtn(row1, R.drawable.ic_menu_share, "分享", "#38BDF8") {
            setControlsVisible(false)
            ASnapperApp.from(context).historyRepo.shareBitmap(bitmap)
        }
        addToolBtn(row1, R.drawable.ic_menu_opacity, "透明") {
            opacityRow.visibility = if (opacityRow.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            windowParams?.let { ensureToolbarFitsOnScreen(it) }
            safeUpdateLayout()
        }

        // Row 2 (5 icon buttons)
        addToolBtn(row2, R.drawable.ic_menu_dock, "贴边") {
            dockToEdge()
        }
        addToolBtn(row2, R.drawable.ic_menu_lock, "锁定") {
            setLocked(true)
        }
        addToolBtn(row2, R.drawable.ic_menu_copy, "复制") {
            val ok = ASnapperApp.from(context).historyRepo.copyBitmapToClipboard(bitmap)
            Toast.makeText(context, if (ok) "已复制到剪贴板，可直接粘贴" else "复制失败", Toast.LENGTH_SHORT).show()
            setControlsVisible(false)
        }
        addToolBtn(row2, R.drawable.ic_menu_save, "保存") {
            val ok = ASnapperApp.from(context).historyRepo.saveBitmapToGallery(bitmap)
            Toast.makeText(context, if (ok) "已保存到相册 Pictures/ASnapper" else "保存失败", Toast.LENGTH_SHORT).show()
            setControlsVisible(false)
        }
        addToolBtn(row2, R.drawable.ic_menu_close, "关闭", "#FF4D4F") {
            dismiss(notifyCallback = true)
        }

        toolbarGrid.addView(
            row1,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        toolbarGrid.addView(
            row2,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = (2 * density).toInt()
            }
        )

        // Opacity slider row (consistent 0% = clear .. 80% = transparent)
        val opacityLabel = TextView(context).apply {
            text = "透明度 0%"
            textSize = 11.5f
            setTextColor(Color.WHITE)
            setPadding((4 * density).toInt(), 0, (8 * density).toInt(), 0)
        }
        val seekBar = SeekBar(context).apply {
            max = 80 // 0% .. 80% transparency
            progress = 0
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    currentAlpha = (100 - progress) / 100f
                    imageContainer.alpha = currentAlpha
                    opacityLabel.text = "透明度 $progress%"
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        opacityRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_pin_toolbar)
            setPadding((10 * density).toInt(), (6 * density).toInt(), (10 * density).toInt(), (6 * density).toInt())
            visibility = View.GONE
            addView(opacityLabel)
            addView(seekBar, LinearLayout.LayoutParams((130 * density).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        // Explicit WRAP_CONTENT on imageContainer so it NEVER stretches to toolbar width!
        root.addView(
            dockedView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        root.addView(
            imageContainer,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        root.addView(
            toolbarGrid,
            LinearLayout.LayoutParams(
                computeFixedToolbarWidthPx(),
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (6 * density).toInt()
            }
        )
        root.addView(
            opacityRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (4 * density).toInt()
            }
        )

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initX
            y = initY
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        setupImageAndCornerGestures(lp)
        setupDockedTabGesture(lp)

        try {
            windowManager.addView(root, lp)
            rootLayout = root
            windowParams = lp
        } catch (e: Exception) {
            Toast.makeText(context, "创建悬浮贴图失败：${e.localizedMessage}", Toast.LENGTH_SHORT).show()
            onClosed(pinId)
        }
    }

    private fun imgContainerWidthPx(imageW: Int = imgWidthPx): Int =
        imageW + (4 * density).roundToInt()

    private fun computeFixedToolbarWidthPx(): Int {
        val margin = (16 * density).roundToInt()
        val maxScreenWidth = (screenWidth() - margin * 2).coerceAtLeast((200 * density).roundToInt())
        return min((244 * density).roundToInt(), maxScreenWidth)
    }

    private fun imageOffsetInRoot(imageW: Int, menuVisible: Boolean): Int {
        val containerW = imgContainerWidthPx(imageW)
        if (!menuVisible) return 0
        val toolbarW = computeFixedToolbarWidthPx()
        val rootW = maxOf(containerW, toolbarW)
        return (rootW - containerW) / 2
    }

    private fun measureExtraMenuHeightPx(): Int {
        if (!controlsVisible) return 0
        val toolbarW = computeFixedToolbarWidthPx()
        val wSpec = View.MeasureSpec.makeMeasureSpec(toolbarW, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        toolbarGrid.measure(wSpec, hSpec)
        var total = (6 * density).roundToInt() + toolbarGrid.measuredHeight
        if (opacityRow.visibility == View.VISIBLE) {
            val opWSpec = View.MeasureSpec.makeMeasureSpec(screenWidth(), View.MeasureSpec.AT_MOST)
            opacityRow.measure(opWSpec, hSpec)
            total += (4 * density).roundToInt() + opacityRow.measuredHeight
        }
        return total
    }

    private fun ensureToolbarFitsOnScreen(lp: WindowManager.LayoutParams) {
        val toolbarW = computeFixedToolbarWidthPx()
        val params = toolbarGrid.layoutParams
        if (params.width != toolbarW) {
            params.width = toolbarW
            toolbarGrid.layoutParams = params
        }

        val sh = screenHeight()
        val topSafe = statusBarTopInset() + (6 * density).roundToInt()
        val bottomSafe = navigationBarBottomInset() + (10 * density).roundToInt()
        val availH = (sh - topSafe - bottomSafe).coerceAtLeast((160 * density).roundToInt())
        val extraMenuH = measureExtraMenuHeightPx()
        val framePadV = (4 * density).roundToInt()

        // If pinned image + 2x5 menu (+ optional opacity slider) exceeds available height
        // (e.g. fullscreen screenshot or landscape), gently shrink image keeping aspect ratio
        // so the menu is never clipped at the bottom.
        val maxImgHForMenu = (availH - framePadV - extraMenuH).coerceAtLeast((60 * density).roundToInt())
        if (imgHeightPx > maxImgHForMenu) {
            val oldOffset = imageOffsetInRoot(imgWidthPx, controlsVisible)
            val oldW = imgWidthPx
            imgHeightPx = maxImgHForMenu
            imgWidthPx = (imgHeightPx * aspectRatio).roundToInt().coerceIn(minWidthPx, maxWidthPx)
            syncImageViewSize()
            val newOffset = imageOffsetInRoot(imgWidthPx, controlsVisible)
            lp.x += (oldW - imgWidthPx) / 2 + (oldOffset - newOffset)
        }

        val rootW = maxOf(imgContainerWidthPx(), toolbarW)
        val margin = (10 * density).roundToInt()
        val minX = margin
        val maxX = (screenWidth() - rootW - margin).coerceAtLeast(minX)
        lp.x = lp.x.coerceIn(minX, maxX)

        val totalH = imgHeightPx + framePadV + extraMenuH
        val maxY = (sh - bottomSafe - totalH).coerceAtLeast(topSafe)
        lp.y = lp.y.coerceIn(topSafe, maxY)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupImageAndCornerGestures(lp: WindowManager.LayoutParams) {
        val gestureDetector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    setControlsVisible(!controlsVisible)
                    return true
                }
            }
        )

        var downRawX = 0f
        var downRawY = 0f
        var startWinX = 0
        var startWinY = 0
        var startW = 0
        var startH = 0
        var activeCorner = CornerBracketsOverlayView.Corner.NONE

        imageView.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startWinX = lp.x
                    startWinY = lp.y
                    startW = imgWidthPx
                    startH = imgHeightPx
                    activeCorner = hitTestCorner(event.x, event.y)
                    cornerOverlay.activeCorner = activeCorner
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY

                    if (activeCorner != CornerBracketsOverlayView.Corner.NONE) {
                        val outwardDx = when (activeCorner) {
                            CornerBracketsOverlayView.Corner.TOP_RIGHT,
                            CornerBracketsOverlayView.Corner.BOTTOM_RIGHT -> dx
                            CornerBracketsOverlayView.Corner.TOP_LEFT,
                            CornerBracketsOverlayView.Corner.BOTTOM_LEFT -> -dx
                            else -> 0f
                        }
                        val outwardDy = when (activeCorner) {
                            CornerBracketsOverlayView.Corner.BOTTOM_LEFT,
                            CornerBracketsOverlayView.Corner.BOTTOM_RIGHT -> dy
                            CornerBracketsOverlayView.Corner.TOP_LEFT,
                            CornerBracketsOverlayView.Corner.TOP_RIGHT -> -dy
                            else -> 0f
                        }
                        val deltaW = (outwardDx + outwardDy * aspectRatio) * 0.5f
                        val targetW = (startW + deltaW).roundToInt()

                        applyImageWidthAnchored(
                            desiredWidth = targetW,
                            lp = lp,
                            corner = activeCorner,
                            startWinX = startWinX,
                            startWinY = startWinY,
                            startW = startW,
                            startH = startH
                        )
                    } else {
                        val minVisible = (44 * density).roundToInt()
                        lp.x = (startWinX + dx.roundToInt()).coerceIn(-imgWidthPx + minVisible, screenWidth() - minVisible)
                        lp.y = (startWinY + dy.roundToInt()).coerceIn(-imgHeightPx / 2, screenHeight() - minVisible)
                        safeUpdateLayout()
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    activeCorner = CornerBracketsOverlayView.Corner.NONE
                    cornerOverlay.activeCorner = CornerBracketsOverlayView.Corner.NONE
                    true
                }

                else -> false
            }
        }
    }

    private fun hitTestCorner(localX: Float, localY: Float): CornerBracketsOverlayView.Corner {
        val w = imgWidthPx.toFloat()
        val h = imgHeightPx.toFloat()
        val zone = min(30f * density, min(w, h) * 0.30f)

        val nearLeft = localX <= zone
        val nearRight = localX >= w - zone
        val nearTop = localY <= zone
        val nearBottom = localY >= h - zone

        return when {
            nearLeft && nearTop -> CornerBracketsOverlayView.Corner.TOP_LEFT
            nearRight && nearTop -> CornerBracketsOverlayView.Corner.TOP_RIGHT
            nearLeft && nearBottom -> CornerBracketsOverlayView.Corner.BOTTOM_LEFT
            nearRight && nearBottom -> CornerBracketsOverlayView.Corner.BOTTOM_RIGHT
            else -> CornerBracketsOverlayView.Corner.NONE
        }
    }

    private fun applyImageWidthAnchored(
        desiredWidth: Int,
        lp: WindowManager.LayoutParams,
        corner: CornerBracketsOverlayView.Corner,
        startWinX: Int,
        startWinY: Int,
        startW: Int,
        startH: Int
    ) {
        val (newW, newH) = constrainSize(desiredWidth)
        if (newW == imgWidthPx && newH == imgHeightPx) return

        imgWidthPx = newW
        imgHeightPx = newH
        syncImageViewSize()

        val oldOffset = imageOffsetInRoot(startW, controlsVisible)
        val newOffset = imageOffsetInRoot(newW, controlsVisible)
        val startImageScreenX = startWinX + oldOffset

        when (corner) {
            CornerBracketsOverlayView.Corner.BOTTOM_RIGHT -> {
                lp.x = startImageScreenX - newOffset
                lp.y = startWinY
            }
            CornerBracketsOverlayView.Corner.BOTTOM_LEFT -> {
                lp.x = startImageScreenX + (startW - newW) - newOffset
                lp.y = startWinY
            }
            CornerBracketsOverlayView.Corner.TOP_RIGHT -> {
                lp.x = startImageScreenX - newOffset
                lp.y = startWinY + (startH - newH)
            }
            CornerBracketsOverlayView.Corner.TOP_LEFT -> {
                lp.x = startImageScreenX + (startW - newW) - newOffset
                lp.y = startWinY + (startH - newH)
            }
            CornerBracketsOverlayView.Corner.NONE -> Unit
        }
        safeUpdateLayout()
    }

    private fun constrainSize(desiredWidth: Int): Pair<Int, Int> {
        var w = desiredWidth.coerceIn(minWidthPx, maxWidthPx)
        var h = (w / aspectRatio).roundToInt()
        val minH = (60 * density).roundToInt()
        if (h > maxHeightPx) {
            h = maxHeightPx
            w = (h * aspectRatio).roundToInt().coerceIn(minWidthPx, maxWidthPx)
        } else if (h < minH) {
            h = minH
            w = (h * aspectRatio).roundToInt().coerceIn(minWidthPx, maxWidthPx)
        }
        return w to h
    }

    private fun syncImageViewSize() {
        val ivParams = imageView.layoutParams
        ivParams.width = imgWidthPx
        ivParams.height = imgHeightPx
        imageView.layoutParams = ivParams

        val ovParams = cornerOverlay.layoutParams
        ovParams.width = imgWidthPx
        ovParams.height = imgHeightPx
        cornerOverlay.layoutParams = ovParams
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDockedTabGesture(lp: WindowManager.LayoutParams) {
        var downRawY = 0f
        var startY = 0
        var moved = false
        val slop = 10 * density

        dockedView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawY = event.rawY
                    startY = lp.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = event.rawY - downRawY
                    if (kotlin.math.abs(dy) > slop) {
                        moved = true
                        lp.y = (startY + dy.roundToInt()).coerceIn(statusBarTopInset() + 20, screenHeight() - 180)
                        safeUpdateLayout()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        undockFromEdge()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun setControlsVisible(visible: Boolean) {
        val wasVisible = controlsVisible
        val oldOffset = imageOffsetInRoot(imgWidthPx, wasVisible)
        controlsVisible = visible
        val newOffset = imageOffsetInRoot(imgWidthPx, visible)

        toolbarGrid.visibility = if (visible) View.VISIBLE else View.GONE
        cornerOverlay.isMenuActive = visible

        windowParams?.let { lp ->
            if (wasVisible != visible) {
                // Keep imageContainer visually anchored while centered menu expands/collapses beneath it
                lp.x += (oldOffset - newOffset)
            }
            if (visible) {
                ensureToolbarFitsOnScreen(lp)
            }
        }
        if (!visible) {
            opacityRow.visibility = View.GONE
        }
        imageContainer.background = buildFrameDrawable(highlighted = visible)
        safeUpdateLayout()
    }

    fun dockToEdge() {
        if (isDocked) return
        val lp = windowParams ?: return
        isDocked = true
        val imgOffset = imageOffsetInRoot(imgWidthPx, controlsVisible)
        savedBeforeDockX = lp.x + imgOffset
        savedBeforeDockY = lp.y
        setControlsVisible(false)

        imageContainer.visibility = View.GONE
        dockedView.visibility = View.VISIBLE

        val sw = screenWidth()
        val tabW = (52 * density).roundToInt()
        val centerX = savedBeforeDockX + imgWidthPx / 2
        dockedOnRight = (centerX >= sw / 2)
        lp.x = if (dockedOnRight) (sw - tabW) else 0
        lp.y = lp.y.coerceIn(statusBarTopInset() + 40, (screenHeight() - 160).coerceAtLeast(60))
        safeUpdateLayout()
        onStateChanged()
    }

    fun onDisplayMetricsChanged() {
        val lp = windowParams ?: return
        val newW = screenWidth()
        val newH = screenHeight()
        if (newW <= 0 || newH <= 0) return
        if (newW == lastScreenW && newH == lastScreenH) return

        val oldW = lastScreenW.coerceAtLeast(1)
        val oldH = lastScreenH.coerceAtLeast(1)
        lastScreenW = newW
        lastScreenH = newH

        if (isDocked) {
            val tabW = (52 * density).roundToInt()
            val yFrac = (lp.y.toFloat() / oldH.toFloat()).coerceIn(0.08f, 0.88f)
            lp.x = if (dockedOnRight) (newW - tabW).coerceAtLeast(0) else 0
            lp.y = (newH * yFrac).roundToInt().coerceIn(statusBarTopInset() + 20, (newH - 120).coerceAtLeast(40))
        } else {
            // Preserve relative screen position & keep centered menu cleanly below pin in portrait & landscape
            val oldOffset = imageOffsetInRoot(imgWidthPx, controlsVisible)
            val xFrac = ((lp.x + oldOffset + imgWidthPx / 2f) / oldW.toFloat()).coerceIn(0.05f, 0.95f)
            val yFrac = ((lp.y + imgHeightPx / 2f) / oldH.toFloat()).coerceIn(0.05f, 0.95f)
            val (w, h) = constrainSize(imgWidthPx)
            if (w != imgWidthPx || h != imgHeightPx) {
                imgWidthPx = w
                imgHeightPx = h
                syncImageViewSize()
            }
            val newOffset = imageOffsetInRoot(imgWidthPx, controlsVisible)
            val minVisible = (44 * density).roundToInt()
            lp.x = (newW * xFrac - imgWidthPx / 2f - newOffset).roundToInt()
                .coerceIn(-imgWidthPx + minVisible, newW - minVisible)
            lp.y = (newH * yFrac - imgHeightPx / 2f).roundToInt()
                .coerceIn(statusBarTopInset(), (newH - minVisible).coerceAtLeast(statusBarTopInset()))
            if (controlsVisible) {
                ensureToolbarFitsOnScreen(lp)
            }
        }
        safeUpdateLayout()
    }

    fun undockFromEdge() {
        if (!isDocked) return
        val lp = windowParams ?: return
        isDocked = false
        dockedView.visibility = View.GONE
        imageContainer.visibility = View.VISIBLE
        lp.x = savedBeforeDockX.coerceIn(0, (screenWidth() - imgWidthPx).coerceAtLeast(0))
        lp.y = savedBeforeDockY.coerceIn(statusBarTopInset() + 10, (screenHeight() - imgHeightPx).coerceAtLeast(40))
        safeUpdateLayout()
        onStateChanged()
    }

    fun setLocked(locked: Boolean) {
        val lp = windowParams ?: return
        isLocked = locked
        if (locked) {
            setControlsVisible(false)
            cornerOverlay.visibility = View.GONE
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            Toast.makeText(context, "已锁定穿透，可在下拉通知栏点「解锁全部」恢复", Toast.LENGTH_LONG).show()
        } else {
            cornerOverlay.visibility = View.VISIBLE
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        safeUpdateLayout()
        onStateChanged()
    }

    fun updateImage(newBitmap: Bitmap, newFilePath: String) {
        bitmap = newBitmap
        filePath = newFilePath
        aspectRatio = bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1).toFloat()
        imageView.setImageBitmap(bitmap)
        val (w, h) = constrainSize(imgWidthPx)
        imgWidthPx = w
        imgHeightPx = h
        syncImageViewSize()
        if (controlsVisible) {
            windowParams?.let { ensureToolbarFitsOnScreen(it) }
        }
        safeUpdateLayout()
    }

    fun setTemporaryHidden(hidden: Boolean) {
        rootLayout?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
    }

    fun dismiss(notifyCallback: Boolean) {
        rootLayout?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
            }
        }
        rootLayout = null
        windowParams = null
        if (notifyCallback) {
            onClosed(pinId)
        }
    }

    private fun safeUpdateLayout() {
        val root = rootLayout ?: return
        val lp = windowParams ?: return
        try {
            windowManager.updateViewLayout(root, lp)
        } catch (_: Exception) {
        }
    }

    private fun buildFrameDrawable(highlighted: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 6f * density
            setColor(Color.WHITE)
            setStroke(
                ((if (highlighted) 2f else 1.5f) * density).roundToInt(),
                Color.WHITE
            )
        }
    }

    private fun screenWidth(): Int = windowManager.currentWindowMetrics.bounds.width()
    private fun screenHeight(): Int = windowManager.currentWindowMetrics.bounds.height()

    private fun statusBarTopInset(): Int {
        return try {
            windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout())
                .top
        } catch (_: Exception) {
            (32 * density).roundToInt()
        }
    }

    private fun navigationBarBottomInset(): Int {
        return try {
            windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
                .bottom
        } catch (_: Exception) {
            (24 * density).roundToInt()
        }
    }
}
