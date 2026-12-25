package com.asnapper.app.ui

import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.asnapper.app.data.HistoryItem
import com.asnapper.app.databinding.ItemHistoryBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HistoryAdapter(
    private val onItemClick: (HistoryItem) -> Unit
) : RecyclerView.Adapter<HistoryAdapter.VH>() {

    private var items: List<HistoryItem> = emptyList()
    private val timeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    fun submitList(newItems: List<HistoryItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemHistoryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.binding.tvTime.text = timeFmt.format(Date(item.lastModified))

        // Downsampled thumbnail decode so scrolling stays buttery smooth
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(item.file.absolutePath, opts)
        val maxDim = maxOf(opts.outWidth, opts.outHeight).coerceAtLeast(1)
        val sample = (maxDim / 320).coerceAtLeast(1)
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val thumb = BitmapFactory.decodeFile(item.file.absolutePath, decodeOpts)
        holder.binding.ivThumb.setImageBitmap(thumb)

        holder.binding.root.setOnClickListener { onItemClick(item) }
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemHistoryBinding) : RecyclerView.ViewHolder(binding.root)
}
