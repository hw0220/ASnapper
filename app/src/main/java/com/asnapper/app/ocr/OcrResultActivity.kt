package com.asnapper.app.ocr

import android.app.SearchManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.asnapper.app.ASnapperApp
import com.asnapper.app.databinding.ActivityOcrResultBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URLEncoder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Immersive Live-Text style OCR Activity matching the system screenshot-text-extraction experience:
 *  - Softly blurs non-text regions while keeping every detected text block razor-sharp.
 *  - Single tap selects 1 English word or 1 Chinese word (词语) with dual blue teardrop handles.
 *  - Dragging either blue teardrop handle expands/shrinks selection across words and lines.
 *  - Floating white capsule action bar provides Copy, Select All, Translate, Search, and Share.
 *  - Never opens the soft keyboard.
 */
class OcrResultActivity : AppCompatActivity() {

    private lateinit var binding: ActivityOcrResultBinding
    private var sourceBitmap: Bitmap? = null
    private var blurredBitmap: Bitmap? = null
    private lateinit var ocrEngine: PaddleOcrEngine

    private var topInsetPx: Int = 0
    private var bottomInsetPx: Int = 0
    private var bgRecJob: Job? = null
    private val inFlightLines = mutableSetOf<Int>()
    private val density by lazy { resources.displayMetrics.density }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityOcrResultBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.ocrRoot) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            topInsetPx = bars.top
            bottomInsetPx = bars.bottom
            (binding.btnClose.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.topMargin = topInsetPx + (14 * density).toInt()
                binding.btnClose.layoutParams = lp
            }
            (binding.statusPill.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.topMargin = topInsetPx + (16 * density).toInt()
                binding.statusPill.layoutParams = lp
            }
            insets
        }

        ASnapperApp.from(this).pinManager.acquireHideToken(HIDE_TOKEN)

        val path = intent.getStringExtra(EXTRA_FILE_PATH) ?: ""
        val bitmap = ASnapperApp.from(this).historyRepo.loadBitmap(path)
        if (bitmap == null) {
            Toast.makeText(this, "图片加载失败", Toast.LENGTH_SHORT).show()
            finishCleanly()
            return
        }
        sourceBitmap = bitmap
        ocrEngine = PaddleOcrEngine.getInstance(this)

        binding.ocrCanvasView.setBitmap(bitmap, null)
        setupControls()
        setupCanvasCallbacks()
        startDetectionPipeline(bitmap)
    }

    private fun setupControls() {
        binding.btnClose.setOnClickListener { finishCleanly() }

        binding.btnCopy.setOnClickListener {
            withReadySelectedText { text ->
                copyText(text, "已复制选中文字")
            }
        }

        binding.btnSelectAll.setOnClickListener {
            val count = binding.ocrCanvasView.getLineCount()
            if (count <= 0) return@setOnClickListener
            lifecycleScope.launch {
                val bmp = sourceBitmap ?: return@launch
                // Ensure boundary lines are recognized so full character range is exact
                ensureLinesRecognized(bmp, (0 until count).toList())
                binding.ocrCanvasView.selectAllText()
            }
        }

        binding.btnTranslate.setOnClickListener {
            withReadySelectedText { text ->
                launchTranslate(text)
            }
        }

        binding.btnSearch.setOnClickListener {
            withReadySelectedText { text ->
                launchSearch(text)
            }
        }

        binding.btnShare.setOnClickListener {
            withReadySelectedText { text ->
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                startActivity(Intent.createChooser(intent, "分享选中文字"))
            }
        }
    }

    private fun setupCanvasCallbacks() {
        binding.ocrCanvasView.onTapLine = { lineIdx, tapBmp ->
            handleTapLine(lineIdx, tapBmp)
        }
        binding.ocrCanvasView.onRequestRecognizeLine = { lineIdx ->
            requestRecognizeSingleLine(lineIdx)
        }
        binding.ocrCanvasView.onSelectionChanged = { hasSelection, isDragging, boundsView ->
            if (!hasSelection || isDragging || boundsView == null) {
                hideFloatingActionBar()
            } else {
                showFloatingActionBarNear(boundsView)
            }
        }
    }

    private fun startDetectionPipeline(bitmap: Bitmap) {
        binding.statusPill.visibility = View.VISIBLE
        binding.progressBar.visibility = View.VISIBLE
        binding.tvStatus.text = "正在识别文字..."

        lifecycleScope.launch {
            val (blurred, boxes) = withContext(Dispatchers.Default) {
                val blurBmp = createSoftBlurredBitmap(bitmap)
                val detected = try {
                    ocrEngine.detectAllTextBoxes(bitmap)
                } catch (_: Throwable) {
                    emptyList()
                }
                blurBmp to detected
            }
            blurredBitmap = blurred
            binding.ocrCanvasView.setBlurredBitmap(blurred)
            binding.ocrCanvasView.setDetectedBoxes(boxes)

            if (boxes.isEmpty()) {
                binding.progressBar.visibility = View.GONE
                binding.tvStatus.text = "未在图片中识别到文字"
                return@launch
            }

            // Smoothly hide loading pill as soon as sharp text cutouts appear
            binding.statusPill.animate()
                .alpha(0f)
                .setDuration(200L)
                .withEndAction { binding.statusPill.visibility = View.GONE }
                .start()

            // Warm-recognize all lines in background so handle dragging and copy are instantaneous
            bgRecJob?.cancel()
            bgRecJob = lifecycleScope.launch {
                for (i in boxes.indices) {
                    val block = binding.ocrCanvasView.getLineBlock(i) ?: continue
                    if (block.detail != null) continue
                    val detail = withContext(Dispatchers.Default) {
                        try {
                            ocrEngine.recognizeBoxInBitmap(bitmap, block.rectBmp)
                        } catch (_: Throwable) {
                            null
                        }
                    }
                    if (detail != null) {
                        binding.ocrCanvasView.updateLineDetail(i, detail)
                    }
                }
            }
        }
    }

    private fun handleTapLine(lineIdx: Int, tapBmp: PointF) {
        val bmp = sourceBitmap ?: return
        val block = binding.ocrCanvasView.getLineBlock(lineIdx) ?: return
        val cached = block.detail
        if (cached != null) {
            selectWordInLine(lineIdx, cached, tapBmp.x)
            return
        }

        // Priority on-demand recognition if user tapped before background queue reached this line
        lifecycleScope.launch {
            val detail = withContext(Dispatchers.Default) {
                try {
                    ocrEngine.recognizeBoxInBitmap(bmp, block.rectBmp)
                } catch (_: Throwable) {
                    null
                }
            }
            if (detail != null) {
                binding.ocrCanvasView.updateLineDetail(lineIdx, detail)
                selectWordInLine(lineIdx, detail, tapBmp.x)
            }
        }
    }

    private fun selectWordInLine(lineIdx: Int, detail: PaddleOcrEngine.RecDetail, tapX: Float) {
        if (detail.text.isEmpty() || detail.chars.isEmpty()) return
        var hitIdx = 0
        var minDx = Float.MAX_VALUE
        for (i in detail.chars.indices) {
            val c = detail.chars[i]
            val dx = when {
                tapX < c.leftX -> c.leftX - tapX
                tapX > c.rightX -> tapX - c.rightX
                else -> abs(tapX - c.centerX) * 0.1f
            }
            if (dx < minDx) {
                minDx = dx
                hitIdx = i
            }
        }
        val range = ocrEngine.segmentSingleWordAt(detail.text, hitIdx)
        val startIdx = range.first.coerceIn(0, detail.chars.lastIndex)
        val endIdx = range.last.coerceIn(startIdx, detail.chars.lastIndex)
        binding.ocrCanvasView.setSelection(
            OcrSelectionCanvasView.CharPos(lineIdx, startIdx),
            OcrSelectionCanvasView.CharPos(lineIdx, endIdx)
        )
    }

    private fun requestRecognizeSingleLine(lineIdx: Int) {
        val bmp = sourceBitmap ?: return
        val block = binding.ocrCanvasView.getLineBlock(lineIdx) ?: return
        if (block.detail != null || !inFlightLines.add(lineIdx)) return
        lifecycleScope.launch {
            val detail = withContext(Dispatchers.Default) {
                try {
                    ocrEngine.recognizeBoxInBitmap(bmp, block.rectBmp)
                } catch (_: Throwable) {
                    null
                }
            }
            inFlightLines.remove(lineIdx)
            if (detail != null) {
                binding.ocrCanvasView.updateLineDetail(lineIdx, detail)
            }
        }
    }

    private suspend fun ensureLinesRecognized(bmp: Bitmap, indices: List<Int>) {
        for (idx in indices) {
            val block = binding.ocrCanvasView.getLineBlock(idx) ?: continue
            if (block.detail != null) continue
            val detail = withContext(Dispatchers.Default) {
                try {
                    ocrEngine.recognizeBoxInBitmap(bmp, block.rectBmp)
                } catch (_: Throwable) {
                    null
                }
            }
            if (detail != null) {
                binding.ocrCanvasView.updateLineDetail(idx, detail)
            }
        }
    }

    private fun withReadySelectedText(onReady: (String) -> Unit) {
        val bmp = sourceBitmap ?: return
        val missing = binding.ocrCanvasView.getUnrecognizedSelectedLineIndices()
        if (missing.isEmpty()) {
            val txt = binding.ocrCanvasView.getSelectedText()
            if (txt.isEmpty()) {
                Toast.makeText(this, "未提取到有效文字", Toast.LENGTH_SHORT).show()
            } else {
                onReady(txt)
            }
            return
        }
        lifecycleScope.launch {
            ensureLinesRecognized(bmp, missing)
            val txt = binding.ocrCanvasView.getSelectedText()
            if (txt.isEmpty()) {
                Toast.makeText(this@OcrResultActivity, "未提取到有效文字", Toast.LENGTH_SHORT).show()
            } else {
                onReady(txt)
            }
        }
    }

    private fun showFloatingActionBarNear(selectionBounds: RectF) {
        val bar = binding.floatingActionBar
        bar.measure(
            View.MeasureSpec.makeMeasureSpec(binding.ocrRoot.width, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(binding.ocrRoot.height, View.MeasureSpec.AT_MOST)
        )
        val barW = bar.measuredWidth.coerceAtLeast((220 * density).toInt())
        val barH = bar.measuredHeight.coerceAtLeast((46 * density).toInt())
        val rootW = binding.ocrRoot.width
        val rootH = binding.ocrRoot.height
        val edgeMargin = 12f * density
        // Leave clear vertical room for the two blue teardrop handles (~22dp below selection)
        val belowGap = 28f * density
        val aboveGap = 12f * density

        val x = (selectionBounds.centerX() - barW * 0.5f)
            .coerceIn(edgeMargin, (rootW - barW - edgeMargin).coerceAtLeast(edgeMargin))

        val belowY = selectionBounds.bottom + belowGap
        val maxBottomY = rootH - bottomInsetPx - barH - 16f * density
        val minTopY = topInsetPx + 66f * density

        val y = if (belowY <= maxBottomY) {
            belowY
        } else {
            val aboveY = selectionBounds.top - barH - aboveGap
            if (aboveY >= minTopY) aboveY else maxBottomY.coerceAtLeast(minTopY)
        }

        val wasHidden = bar.visibility != View.VISIBLE
        bar.translationX = x
        bar.translationY = y
        if (wasHidden) {
            bar.visibility = View.VISIBLE
            bar.alpha = 0f
            bar.scaleX = 0.92f
            bar.scaleY = 0.92f
            bar.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(140L)
                .start()
        }
    }

    private fun hideFloatingActionBar() {
        val bar = binding.floatingActionBar
        if (bar.visibility == View.VISIBLE) {
            bar.animate().cancel()
            bar.visibility = View.GONE
        }
    }

    private fun launchTranslate(text: String) {
        val prefs = ASnapperApp.from(this).prefs
        val pkg = prefs.ocrTranslatePackage
        val act = prefs.ocrTranslateActivity
        val action = prefs.ocrTranslateAction
        val label = prefs.ocrTranslateLabel.ifEmpty { pkg }

        if (pkg.isNotEmpty() && isPackageInstalled(pkg)) {
            val launched = tryLaunchConfiguredTranslator(pkg, act, action, label, text)
            if (launched) return
        }

        // No default translator set (or uninstalled): open web translate directly in preferred browser (zero chooser)
        val encoded = URLEncoder.encode(text, "UTF-8")
        openUrlInPreferredBrowser("https://fanyi.baidu.com/#auto/zh/$encoded")
    }

    private fun tryLaunchConfiguredTranslator(
        pkg: String,
        act: String,
        action: String,
        label: String,
        text: String
    ): Boolean {
        // Attempt 1: exact configured action/component (NO createChooser, NO NEW_TASK so Back returns to OCR)
        val directIntent: Intent? = when (action) {
            com.asnapper.app.data.AppPrefs.TRANSLATE_ACTION_TRANSLATE -> Intent("android.intent.action.TRANSLATE").apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
                if (act.isNotEmpty()) component = android.content.ComponentName(pkg, act) else setPackage(pkg)
            }
            com.asnapper.app.data.AppPrefs.TRANSLATE_ACTION_PROCESS_TEXT -> Intent(Intent.ACTION_PROCESS_TEXT).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_PROCESS_TEXT, text)
                putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
                if (act.isNotEmpty()) component = android.content.ComponentName(pkg, act) else setPackage(pkg)
            }
            com.asnapper.app.data.AppPrefs.TRANSLATE_ACTION_SEND -> Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
                setPackage(pkg)
            }
            else -> null
        }

        if (directIntent != null) {
            try {
                startActivity(directIntent)
                return true
            } catch (_: Throwable) {
                // Fall through to clipboard + app launch
            }
        }

        // Attempt 2: copy selected text and open the configured app directly
        return try {
            val launchIntent = packageManager.getLaunchIntentForPackage(pkg) ?: return false
            // Keep in task backstack where possible; standard launcher intent opens app cleanly
            copyText(text, "已复制文字并打开 $label")
            startActivity(launchIntent)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun launchSearch(text: String) {
        val trimmed = text.trim()
        val url = if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            val encoded = URLEncoder.encode(trimmed, "UTF-8")
            "https://www.baidu.com/s?wd=$encoded"
        }
        openUrlInPreferredBrowser(url)
    }

    /**
     * Opens [url] in the user-configured default browser (or system default browser) using
     * Android Custom Tabs protocol inside the current task (NO FLAG_ACTIVITY_NEW_TASK),
     * so closing the tab or pressing Back always returns directly to this OCR screen.
     */
    private fun openUrlInPreferredBrowser(url: String) {
        val uri = Uri.parse(url)
        val prefs = ASnapperApp.from(this).prefs
        val preferredPkg = prefs.ocrBrowserPackage.takeIf { it.isNotEmpty() && isPackageInstalled(it) }
            ?: resolveSystemDefaultBrowserPackage()

        val ctExtras = Bundle().apply {
            putBinder("android.support.customtabs.extra.SESSION", null)
            putInt("android.support.customtabs.extra.TITLE_VISIBILITY", 1)
            putBoolean("android.support.customtabs.extra.SHOW_TITLE", true)
        }

        if (!preferredPkg.isNullOrEmpty()) {
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                putExtras(ctExtras)
                setPackage(preferredPkg)
            }
            try {
                startActivity(intent)
                return
            } catch (_: Throwable) {
                // Retry without Custom Tabs extras if browser rejects them
                try {
                    val plain = Intent(Intent.ACTION_VIEW, uri).apply {
                        addCategory(Intent.CATEGORY_BROWSABLE)
                        setPackage(preferredPkg)
                    }
                    startActivity(plain)
                    return
                } catch (_: Throwable) {
                    // Fall through to generic ACTION_VIEW
                }
            }
        }

        try {
            val fallback = Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                putExtras(ctExtras)
            }
            startActivity(fallback)
        } catch (_: Throwable) {
            copyText(url, "未找到可用浏览器，已复制链接")
        }
    }

    private fun resolveSystemDefaultBrowserPackage(): String? {
        return try {
            val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.baidu.com"))
                .addCategory(Intent.CATEGORY_BROWSABLE)
            val ri = packageManager.resolveActivity(probe, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
            val pkg = ri?.activityInfo?.packageName
            if (!pkg.isNullOrEmpty() && pkg != "android" && pkg != packageName) pkg else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun isPackageInstalled(pkg: String): Boolean {
        return try {
            packageManager.getApplicationInfo(pkg, 0)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun copyText(text: String, toastMsg: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("ASnapper OCR", text))
        Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show()
    }

    /**
     * Generates a silky soft-blurred copy of [src] using a downscaled 2-pass separable box blur
     * (< 10ms, works identically on all Android API 30+ devices without deprecated RenderScript).
     */
    private fun createSoftBlurredBitmap(src: Bitmap): Bitmap {
        val scale = 6
        val bw = (src.width / scale).coerceIn(24, 240)
        val bh = (src.height / scale).coerceIn(24, 480)
        val small = Bitmap.createScaledBitmap(src, bw, bh, true)
        val pixels = IntArray(bw * bh)
        small.getPixels(pixels, 0, bw, 0, 0, bw, bh)
        val temp = IntArray(bw * bh)

        // Two separable box-blur passes approximate a clean Gaussian blur
        repeat(2) {
            boxBlurHorizontal(pixels, temp, bw, bh, radius = 4)
            boxBlurVertical(temp, pixels, bw, bh, radius = 4)
        }

        // Subtle soft lift so non-text background visually recedes slightly like iOS/ColorOS Live Text
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (Color.red(c) * 0.92f + 255f * 0.08f).toInt().coerceIn(0, 255)
            val g = (Color.green(c) * 0.92f + 255f * 0.08f).toInt().coerceIn(0, 255)
            val b = (Color.blue(c) * 0.92f + 255f * 0.08f).toInt().coerceIn(0, 255)
            pixels[i] = Color.rgb(r, g, b)
        }

        small.setPixels(pixels, 0, bw, 0, 0, bw, bh)
        return small
    }

    private fun boxBlurHorizontal(src: IntArray, dst: IntArray, w: Int, h: Int, radius: Int) {
        val div = radius * 2 + 1
        for (y in 0 until h) {
            val row = y * w
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (i in -radius..radius) {
                val c = src[row + i.coerceIn(0, w - 1)]
                rSum += Color.red(c)
                gSum += Color.green(c)
                bSum += Color.blue(c)
            }
            for (x in 0 until w) {
                dst[row + x] = Color.rgb(rSum / div, gSum / div, bSum / div)
                val outIdx = (x - radius).coerceIn(0, w - 1)
                val inIdx = (x + radius + 1).coerceIn(0, w - 1)
                val cOut = src[row + outIdx]
                val cIn = src[row + inIdx]
                rSum += Color.red(cIn) - Color.red(cOut)
                gSum += Color.green(cIn) - Color.green(cOut)
                bSum += Color.blue(cIn) - Color.blue(cOut)
            }
        }
    }

    private fun boxBlurVertical(src: IntArray, dst: IntArray, w: Int, h: Int, radius: Int) {
        val div = radius * 2 + 1
        for (x in 0 until w) {
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (i in -radius..radius) {
                val c = src[i.coerceIn(0, h - 1) * w + x]
                rSum += Color.red(c)
                gSum += Color.green(c)
                bSum += Color.blue(c)
            }
            for (y in 0 until h) {
                dst[y * w + x] = Color.rgb(rSum / div, gSum / div, bSum / div)
                val outY = (y - radius).coerceIn(0, h - 1)
                val inY = (y + radius + 1).coerceIn(0, h - 1)
                val cOut = src[outY * w + x]
                val cIn = src[inY * w + x]
                rSum += Color.red(cIn) - Color.red(cOut)
                gSum += Color.green(cIn) - Color.green(cOut)
                bSum += Color.blue(cIn) - Color.blue(cOut)
            }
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
        if (binding.ocrCanvasView.hasSelection()) {
            binding.ocrCanvasView.clearSelection()
            return
        }
        finishCleanly()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val path = intent.getStringExtra(EXTRA_FILE_PATH) ?: return
        val bitmap = ASnapperApp.from(this).historyRepo.loadBitmap(path) ?: return
        bgRecJob?.cancel()
        inFlightLines.clear()
        hideFloatingActionBar()
        blurredBitmap?.let { if (!it.isRecycled) it.recycle() }
        blurredBitmap = null
        sourceBitmap = bitmap
        binding.ocrCanvasView.setBitmap(bitmap, null)
        binding.statusPill.alpha = 1f
        startDetectionPipeline(bitmap)
    }

    override fun onDestroy() {
        bgRecJob?.cancel()
        blurredBitmap?.let { if (!it.isRecycled) it.recycle() }
        blurredBitmap = null
        ASnapperApp.from(this).pinManager.releaseHideToken(HIDE_TOKEN)
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_FILE_PATH = "extra_file_path"
        private const val HIDE_TOKEN = "ocr_result"

        fun start(context: Context, filePath: String) {
            val intent = Intent(context, OcrResultActivity::class.java).apply {
                putExtra(EXTRA_FILE_PATH, filePath)
                if (context !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(intent)
        }
    }
}
