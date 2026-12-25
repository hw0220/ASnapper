package com.asnapper.app.ui

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.asnapper.app.ASnapperApp
import com.asnapper.app.data.HistoryItem
import com.asnapper.app.databinding.ActivityHistoryPickerBinding
import com.asnapper.app.databinding.ItemHistoryBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HistoryPickerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHistoryPickerBinding
    private lateinit var app: ASnapperApp
    private var currentPinId: String? = null
    private var selectedItem: HistoryItem? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHistoryPickerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        app = ASnapperApp.from(this)
        app.pinManager.acquireHideToken(HIDE_TOKEN)
        currentPinId = intent.getStringExtra(EXTRA_PIN_ID)

        binding.backdrop.setOnClickListener { finishCleanly() }
        binding.cardContainer.setOnClickListener { /* absorb inside card */ }
        binding.btnClose.setOnClickListener { finishCleanly() }

        val items = app.historyRepo.listHistory()
        if (items.isEmpty()) {
            binding.tvEmpty.visibility = View.VISIBLE
            binding.rvHistoryPicker.visibility = View.GONE
            return
        }

        val adapter = PickerAdapter(items) { item ->
            selectedItem = item
            binding.btnReplacePin.isEnabled = (currentPinId != null)
            binding.btnCoPin.isEnabled = true
            binding.tvCountHint.text = "已选中 1 张"
        }
        binding.rvHistoryPicker.layoutManager = GridLayoutManager(this, 3)
        binding.rvHistoryPicker.adapter = adapter

        // If launched without a source pin, hide replace button
        if (currentPinId == null) {
            binding.btnReplacePin.visibility = View.GONE
        }

        binding.btnReplacePin.setOnClickListener {
            val chosen = selectedItem ?: return@setOnClickListener
            val pinId = currentPinId ?: return@setOnClickListener
            val bmp = app.historyRepo.loadBitmap(chosen.file.absolutePath)
            if (bmp == null) {
                Toast.makeText(this, "图片加载失败", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val updated = app.pinManager.updatePinBitmap(pinId, bmp, chosen.file.absolutePath)
            if (updated) {
                Toast.makeText(this, "已替换当前贴图", Toast.LENGTH_SHORT).show()
            } else {
                // Fallback: if original pin was closed meanwhile, pin as new
                app.pinManager.pinBitmap(bmp, chosen.file.absolutePath, null)
                app.syncOverlayServices()
            }
            finishCleanly()
        }

        binding.btnCoPin.setOnClickListener {
            val chosen = selectedItem ?: return@setOnClickListener
            val bmp = app.historyRepo.loadBitmap(chosen.file.absolutePath)
            if (bmp == null) {
                Toast.makeText(this, "图片加载失败", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            app.pinManager.pinBitmap(bmp, chosen.file.absolutePath, null)
            app.syncOverlayServices()
            Toast.makeText(this, "已添加贴图，与当前贴图一起显示", Toast.LENGTH_SHORT).show()
            finishCleanly()
        }
    }

    private inner class PickerAdapter(
        private val items: List<HistoryItem>,
        private val onSelect: (HistoryItem) -> Unit
    ) : RecyclerView.Adapter<PickerAdapter.VH>() {

        private var selectedPos = RecyclerView.NO_POSITION
        private val timeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        private val density = resources.displayMetrics.density

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemHistoryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.binding.tvTime.text = timeFmt.format(Date(item.lastModified))

            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(item.file.absolutePath, opts)
            val maxDim = maxOf(opts.outWidth, opts.outHeight).coerceAtLeast(1)
            val sample = (maxDim / 300).coerceAtLeast(1)
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val thumb = BitmapFactory.decodeFile(item.file.absolutePath, decodeOpts)
            holder.binding.ivThumb.setImageBitmap(thumb)

            val isSelected = position == selectedPos
            val pad = if (isSelected) (3 * density).toInt() else 0
            holder.binding.root.setPadding(pad, pad, pad, pad)
            holder.binding.root.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 6f * density
                setColor(if (isSelected) Color.parseColor("#2563EB") else Color.parseColor("#F1F5F9"))
            }

            holder.binding.root.setOnClickListener {
                val prev = selectedPos
                selectedPos = holder.bindingAdapterPosition
                if (prev != RecyclerView.NO_POSITION) notifyItemChanged(prev)
                notifyItemChanged(selectedPos)
                onSelect(item)
            }
        }

        override fun getItemCount(): Int = items.size

        inner class VH(val binding: ItemHistoryBinding) : RecyclerView.ViewHolder(binding.root)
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
        private const val EXTRA_PIN_ID = "extra_pin_id"
        private const val HIDE_TOKEN = "history_picker"

        fun start(context: Context, pinId: String?) {
            val intent = Intent(context, HistoryPickerActivity::class.java).apply {
                if (pinId != null) putExtra(EXTRA_PIN_ID, pinId)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            }
            context.startActivity(intent)
        }
    }
}
