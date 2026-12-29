package com.asnapper.app.ocr

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.RectF
import android.os.Bundle
import android.view.View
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

/**
 * Interactive manual tap-to-extract / drag-to-select offline Chinese OCR activity powered by PP-OCRv4.
 *
 * Does NOT run full-image OCR automatically upon opening:
 *  - Pre-warms ONNX Runtime PP-OCRv4 sessions in the background for instant response.
 *  - Light tap on text -> snaps to the tapped visual text line and extracts it immediately.
 *  - Drag rectangle -> extracts all lines inside the drawn region in crisp reading order.
 *  - Drag any of the 4 corner handles -> dynamically re-extracts the adjusted region.
 *  - Supports Single mode (replace) and Append mode (numbered multi-region accumulation).
 */
class OcrResultActivity : AppCompatActivity() {

    private lateinit var binding: ActivityOcrResultBinding
    private var sourceBitmap: Bitmap? = null
    private lateinit var ocrEngine: PaddleOcrEngine

    private val selections = mutableListOf<OcrSelectionCanvasView.SelectionItem>()
    private var nextSelectionId = 1
    private var activeSelectionId: Int? = null
    private var appendMode = false
    private var mergeLines = false
    private var activeJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityOcrResultBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.ocrRoot) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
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

        binding.ocrCanvasView.setBitmap(bitmap)
        setupCanvasCallbacks()
        setupControls()
        updateUiState()

        // Pre-warm PP-OCRv4 sessions silently (NO full-image OCR)
        warmUpOcrEngine()
    }

    private fun warmUpOcrEngine() {
        binding.progressBar.visibility = View.VISIBLE
        binding.tvEngineBadge.text = "PP-OCRv4 加载中..."
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.Default) {
                try {
                    ocrEngine.ensureInitialized()
                    true
                } catch (_: Throwable) {
                    false
                }
            }
            binding.progressBar.visibility = View.GONE
            binding.tvEngineBadge.text = if (ok) "PP-OCRv4 离线" else "引擎加载失败"
        }
    }

    private fun setupCanvasCallbacks() {
        binding.ocrCanvasView.onTapExtract = { bmpPoint, maxSnapDistBmp ->
            handleTapExtract(bmpPoint, maxSnapDistBmp)
        }
        binding.ocrCanvasView.onRegionDrawn = { rectBmp ->
            handleRegionExtract(rectBmp)
        }
        binding.ocrCanvasView.onSelectionResized = { itemId, newRectBmp ->
            handleSelectionResize(itemId, newRectBmp)
        }
        binding.ocrCanvasView.onSelectionRemoved = { itemId ->
            val removed = selections.removeAll { it.id == itemId }
            if (removed) {
                if (activeSelectionId == itemId) {
                    activeSelectionId = selections.lastOrNull()?.id
                }
                binding.ocrCanvasView.setSelections(selections, activeSelectionId)
                renderCombinedOutput()
                updateUiState()
            }
        }
    }

    private fun setupControls() {
        binding.btnClose.setOnClickListener { finishCleanly() }

        val clearAction = View.OnClickListener {
            if (selections.isEmpty() && binding.etRecognized.text.isNullOrEmpty()) return@OnClickListener
            activeJob?.cancel()
            binding.ocrCanvasView.stopScanning()
            selections.clear()
            activeSelectionId = null
            binding.ocrCanvasView.setSelections(emptyList(), null)
            binding.etRecognized.setText("")
            setBusy(false)
            updateUiState()
        }
        binding.btnTopClear.setOnClickListener(clearAction)
        binding.btnClear.setOnClickListener(clearAction)

        val thumbStates = arrayOf(
            intArrayOf(android.R.attr.state_checked),
            intArrayOf(-android.R.attr.state_checked)
        )
        binding.switchAppend.thumbTintList = android.content.res.ColorStateList(
            thumbStates,
            intArrayOf(Color.WHITE, Color.parseColor("#CBD5E1"))
        )
        binding.switchAppend.trackTintList = android.content.res.ColorStateList(
            thumbStates,
            intArrayOf(Color.parseColor("#2F7CF6"), Color.parseColor("#334155"))
        )
        binding.switchAppend.setOnCheckedChangeListener { _, isChecked ->
            appendMode = isChecked
            binding.tvAppendLabel.setTextColor(
                if (isChecked) Color.parseColor("#38BDF8") else Color.parseColor("#CBD5E1")
            )
            binding.ocrCanvasView.setAppendMode(isChecked)
        }
        binding.appendToggleRow.setOnClickListener {
            binding.switchAppend.isChecked = !binding.switchAppend.isChecked
        }

        binding.etRecognized.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                val hasText = !s.isNullOrBlank()
                val actionAlpha = if (hasText) 1f else 0.45f
                binding.btnShareText.alpha = actionAlpha
                binding.btnCopyAll.alpha = actionAlpha
            }
        })

        binding.btnToggleMerge.setOnClickListener {
            mergeLines = !mergeLines
            binding.btnToggleMerge.text = if (mergeLines) "合并换行：开" else "合并换行：关"
            binding.btnToggleMerge.setTextColor(
                if (mergeLines) Color.parseColor("#38BDF8") else Color.parseColor("#CBD5E1")
            )
            renderCombinedOutput()
        }

        binding.btnCopyAll.setOnClickListener {
            val txt = binding.etRecognized.text?.toString().orEmpty().trim()
            if (txt.isEmpty()) {
                Toast.makeText(this, "请先点选或框选文字区域", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            copyText(txt, "已复制提取文字")
            finishCleanly()
        }

        binding.btnShareText.setOnClickListener {
            val txt = binding.etRecognized.text?.toString().orEmpty().trim()
            if (txt.isEmpty()) {
                Toast.makeText(this, "请先点选或框选文字区域", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, txt)
            }
            startActivity(Intent.createChooser(intent, "分享提取文字"))
        }
    }

    private fun handleTapExtract(bmpPoint: PointF, maxSnapDistBmp: Float) {
        val bmp = sourceBitmap ?: return
        activeJob?.cancel()
        setBusy(true, "正在提取...")
        activeJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.Default) {
                try {
                    ocrEngine.detectAndExtractAtPoint(bmp, bmpPoint, maxSnapDistBmp)
                } catch (_: Throwable) {
                    null
                }
            }
            setBusy(false)
            if (result == null || result.text.isBlank()) {
                Toast.makeText(this@OcrResultActivity, "此处未检测到文字，可按住拖动框选区域", Toast.LENGTH_SHORT).show()
                return@launch
            }
            commitExtractedSelection(result.regionBmp, result.text)
        }
    }

    private fun handleRegionExtract(rectBmp: RectF) {
        val bmp = sourceBitmap ?: return
        activeJob?.cancel()
        setBusy(true, "正在提取...")
        binding.ocrCanvasView.startScanning(rectBmp)
        activeJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.Default) {
                try {
                    ocrEngine.extractRegion(bmp, rectBmp)
                } catch (_: Throwable) {
                    null
                }
            }
            binding.ocrCanvasView.stopScanning()
            setBusy(false)
            if (result == null || result.text.isBlank()) {
                Toast.makeText(this@OcrResultActivity, "选区内未识别到文字，可微调选框范围", Toast.LENGTH_SHORT).show()
                commitExtractedSelection(rectBmp, "")
                return@launch
            }
            commitExtractedSelection(result.regionBmp, result.text)
        }
    }

    private fun handleSelectionResize(itemId: Int, newRectBmp: RectF) {
        val bmp = sourceBitmap ?: return
        activeJob?.cancel()
        setBusy(true, "重新提取...")
        binding.ocrCanvasView.startScanning(newRectBmp)
        activeJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.Default) {
                try {
                    ocrEngine.extractRegion(bmp, newRectBmp)
                } catch (_: Throwable) {
                    null
                }
            }
            binding.ocrCanvasView.stopScanning()
            setBusy(false)
            val target = selections.firstOrNull { it.id == itemId } ?: return@launch
            target.rectBmp.set(newRectBmp)
            target.text = result?.text.orEmpty()
            binding.ocrCanvasView.setSelections(selections, activeSelectionId)
            renderCombinedOutput()
            updateUiState()
        }
    }

    private fun commitExtractedSelection(regionBmp: RectF, text: String) {
        if (!appendMode) {
            selections.clear()
        }
        val item = OcrSelectionCanvasView.SelectionItem(
            id = nextSelectionId++,
            rectBmp = RectF(regionBmp),
            text = text
        )
        selections.add(item)
        activeSelectionId = item.id
        binding.ocrCanvasView.setSelections(selections, activeSelectionId)
        renderCombinedOutput()
        updateUiState()
    }

    private fun renderCombinedOutput() {
        val nonEmpty = selections.map { it.text.trim() }.filter { it.isNotEmpty() }
        val formatted = if (mergeLines) {
            nonEmpty.joinToString("") { block ->
                mergeLinesSmartly(block.lines())
            }
        } else {
            nonEmpty.joinToString("\n")
        }
        binding.etRecognized.setText(formatted)
        binding.etRecognized.setSelection(formatted.length)
    }

    /** Joins multi-line Chinese/Latin text cleanly without introducing awkward spaces between Chinese characters. */
    private fun mergeLinesSmartly(lines: List<String>): String {
        val cleaned = lines.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return ""
        val sb = StringBuilder(cleaned[0])
        for (i in 1 until cleaned.size) {
            val prev = cleaned[i - 1]
            val curr = cleaned[i]
            val lastCh = prev.last()
            val firstCh = curr.first()
            val needSpace = isAsciiAlphaNum(lastCh) && isAsciiAlphaNum(firstCh)
            if (needSpace) sb.append(' ')
            sb.append(curr)
        }
        return sb.toString()
    }

    private fun isAsciiAlphaNum(ch: Char): Boolean {
        return (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9')
    }

    private fun setBusy(busy: Boolean, label: String = "PP-OCRv4 离线") {
        binding.progressBar.visibility = if (busy) View.VISIBLE else View.GONE
        binding.tvEngineBadge.text = if (busy) label else "PP-OCRv4 离线"
    }

    private fun updateUiState() {
        val hasSelections = selections.isNotEmpty()
        val hasText = !binding.etRecognized.text.isNullOrBlank()

        binding.tvHint.visibility = if (hasSelections) View.GONE else View.VISIBLE
        binding.resultSection.visibility = if (hasSelections) View.VISIBLE else View.GONE
        binding.tvCountBadge.text = if (hasSelections) "已选 ${selections.size} 处" else ""

        val clearAlpha = if (hasSelections) 1f else 0.38f
        binding.btnTopClear.alpha = clearAlpha
        binding.btnClear.alpha = clearAlpha

        val actionAlpha = if (hasText) 1f else 0.45f
        binding.btnShareText.alpha = actionAlpha
        binding.btnCopyAll.alpha = actionAlpha
    }

    private fun copyText(text: String, toastMsg: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("ASnapper OCR", text))
        Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show()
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
        if (selections.isNotEmpty()) {
            binding.btnClear.performClick()
            return
        }
        finishCleanly()
    }

    override fun onDestroy() {
        activeJob?.cancel()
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
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                }
            }
            context.startActivity(intent)
        }
    }
}
