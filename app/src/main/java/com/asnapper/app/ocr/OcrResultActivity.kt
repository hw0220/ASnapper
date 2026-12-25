package com.asnapper.app.ocr

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.asnapper.app.ASnapperApp
import com.asnapper.app.databinding.ActivityOcrResultBinding

class OcrResultActivity : AppCompatActivity() {

    private lateinit var binding: ActivityOcrResultBinding
    private var rawBlocks: List<String> = emptyList()
    private var mergeLines = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityOcrResultBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ASnapperApp.from(this).pinManager.acquireHideToken(HIDE_TOKEN)

        binding.backdrop.setOnClickListener { finishCleanly() }
        binding.cardContainer.setOnClickListener { /* absorb clicks inside card */ }
        binding.btnClose.setOnClickListener { finishCleanly() }

        binding.btnToggleMerge.setOnClickListener {
            mergeLines = !mergeLines
            binding.btnToggleMerge.text = if (mergeLines) "合并换行：开" else "合并换行：关"
            renderTextOutput()
        }

        binding.btnCopyAll.setOnClickListener {
            val txt = binding.etRecognized.text?.toString().orEmpty()
            if (txt.isNotEmpty()) {
                copyText(txt, "已复制全部识别文字")
                finishCleanly()
            }
        }

        binding.btnShareText.setOnClickListener {
            val txt = binding.etRecognized.text?.toString().orEmpty()
            if (txt.isNotEmpty()) {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, txt)
                }
                startActivity(Intent.createChooser(intent, "分享提取文字"))
            }
        }

        val path = intent.getStringExtra(EXTRA_FILE_PATH) ?: ""
        val bitmap = ASnapperApp.from(this).historyRepo.loadBitmap(path)
        if (bitmap == null) {
            Toast.makeText(this, "图片加载失败", Toast.LENGTH_SHORT).show()
            finishCleanly()
            return
        }

        runOfflineOcr(bitmap)
    }

    private fun runOfflineOcr(bitmap: android.graphics.Bitmap) {
        val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        val image = InputImage.fromBitmap(bitmap, 0)

        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                binding.progressBar.visibility = View.GONE
                val blocks = visionText.textBlocks
                    .map { it.text.trim() }
                    .filter { it.isNotEmpty() }

                if (blocks.isEmpty()) {
                    binding.tvStatus.visibility = View.VISIBLE
                    binding.tvStatus.text = "未在图片中识别到文字"
                    return@addOnSuccessListener
                }

                rawBlocks = blocks
                binding.tvStatus.visibility = View.GONE
                binding.etRecognized.visibility = View.VISIBLE
                binding.tvLinesTitle.visibility = View.VISIBLE
                binding.linesScroll.visibility = View.VISIBLE

                renderTextOutput()
                populateBlockChips(blocks)
            }
            .addOnFailureListener { e ->
                binding.progressBar.visibility = View.GONE
                binding.tvStatus.visibility = View.VISIBLE
                binding.tvStatus.text = "识别失败：${e.localizedMessage ?: "未知错误"}"
            }
    }

    private fun renderTextOutput() {
        val formatted = if (mergeLines) {
            rawBlocks.joinToString(" ") { it.replace("\n", " ") }
        } else {
            rawBlocks.joinToString("\n\n")
        }
        binding.etRecognized.setText(formatted)
    }

    private fun populateBlockChips(blocks: List<String>) {
        binding.linesContainer.removeAllViews()
        val density = resources.displayMetrics.density
        blocks.forEach { blockText ->
            val tv = TextView(this).apply {
                text = blockText.replace("\n", " ")
                textSize = 13f
                setTextColor(Color.parseColor("#0F172A"))
                maxLines = 2
                setPadding((12 * density).toInt(), (8 * density).toInt(), (12 * density).toInt(), (8 * density).toInt())
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 10f * density
                    setColor(Color.parseColor("#F1F5F9"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (6 * density).toInt()
                }
                setOnClickListener {
                    copyText(blockText, "已复制该段文字")
                }
            }
            binding.linesContainer.addView(tv)
        }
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
        finishCleanly()
    }

    override fun onDestroy() {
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
