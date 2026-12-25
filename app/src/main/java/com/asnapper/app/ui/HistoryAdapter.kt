package com.asnapper.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.asnapper.app.data.HistoryItem
import com.asnapper.app.databinding.ItemHistoryBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HistoryAdapter(
    private val onItemClick: (HistoryItem) -> Unit,
    private val onItemLongClick: (HistoryItem) -> Unit
) : RecyclerView.Adapter<HistoryAdapter.VH>() {

    private var items: List<HistoryItem> = emptyList()
    private val timeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    private var selectionMode: Boolean = false
    private var selectedPaths: Set<String> = emptySet()

    // In-memory thumbnail cache keeps 200-item scrolling & multi-select toggles buttery smooth
    private val thumbCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun submitList(newItems: List<HistoryItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    fun updateSelection(inSelectionMode: Boolean, selected: Set<String>) {
        selectionMode = inSelectionMode
        selectedPaths = selected.toSet()
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemHistoryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val density = holder.binding.root.resources.displayMetrics.density
        holder.binding.tvTime.text = timeFmt.format(Date(item.lastModified))

        val cacheKey = "${item.file.absolutePath}:${item.lastModified}"
        val thumb = thumbCache.get(cacheKey) ?: decodeThumb(item.file.absolutePath)?.also {
            thumbCache.put(cacheKey, it)
        }
        holder.binding.ivThumb.setImageBitmap(thumb)

        val isSelected = selectionMode && selectedPaths.contains(item.file.absolutePath)
        if (selectionMode) {
            holder.binding.tvSelectBadge.visibility = View.VISIBLE
            holder.binding.tvSelectBadge.text = if (isSelected) "✓" else ""
            holder.binding.tvSelectBadge.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                if (isSelected) {
                    setColor(Color.parseColor("#2563EB"))
                    setStroke((1.5f * density).toInt(), Color.WHITE)
                } else {
                    setColor(Color.parseColor("#66000000"))
                    setStroke((1.5f * density).toInt(), Color.WHITE)
                }
            }
            if (isSelected) {
                holder.binding.vSelectedOverlay.visibility = View.VISIBLE
                holder.binding.vSelectedOverlay.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(Color.parseColor("#332563EB"))
                    setStroke((2.5f * density).toInt(), Color.parseColor("#2563EB"))
                }
            } else {
                holder.binding.vSelectedOverlay.visibility = View.GONE
            }
        } else {
            holder.binding.tvSelectBadge.visibility = View.GONE
            holder.binding.vSelectedOverlay.visibility = View.GONE
        }

        holder.binding.root.setOnClickListener { onItemClick(item) }
        holder.binding.root.setOnLongClickListener {
            onItemLongClick(item)
            true
        }
    }

    private fun decodeThumb(path: String): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            val maxDim = maxOf(opts.outWidth, opts.outHeight).coerceAtLeast(1)
            val sample = (maxDim / 320).coerceAtLeast(1)
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(path, decodeOpts)
        } catch (_: Throwable) {
            null
        }
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemHistoryBinding) : RecyclerView.ViewHolder(binding.root)
}
