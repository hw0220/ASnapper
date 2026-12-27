package com.asnapper.app.data

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class HistoryItem(
    val file: File,
    val lastModified: Long
)

class HistoryRepository(private val context: Context) {

    private val historyDir: File by lazy {
        File(context.filesDir, "history").apply { mkdirs() }
    }

    private val sharedDir: File by lazy {
        File(context.cacheDir, "shared").apply { mkdirs() }
    }

    private val listeners = mutableSetOf<() -> Unit>()

    fun addChangeListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeChangeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyChanged() {
        listeners.forEach { it.invoke() }
    }

    fun saveToHistory(bitmap: Bitmap, overwritePath: String? = null): File {
        val target = if (overwritePath != null && File(overwritePath).parentFile == historyDir) {
            File(overwritePath)
        } else {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            File(historyDir, "snap_$stamp.png")
        }
        FileOutputStream(target).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        pruneOldHistory()
        notifyChanged()
        return target
    }

    fun listHistory(): List<HistoryItem> {
        val files = historyDir.listFiles { f -> f.isFile && f.name.endsWith(".png") } ?: return emptyList()
        return files
            .sortedByDescending { it.lastModified() }
            .map { HistoryItem(it, it.lastModified()) }
    }

    fun deleteHistoryItem(file: File) {
        if (file.exists()) {
            file.delete()
            notifyChanged()
        }
    }

    fun deleteHistoryItems(files: Collection<File>): Int {
        var deleted = 0
        for (file in files) {
            if (file.exists() && file.delete()) {
                deleted++
            }
        }
        if (deleted > 0) {
            notifyChanged()
        }
        return deleted
    }

    fun pruneToLimit() {
        val removed = pruneOldHistory()
        if (removed > 0) {
            notifyChanged()
        }
    }

    fun clearHistory() {
        historyDir.listFiles()?.forEach { it.delete() }
        notifyChanged()
    }

    fun loadBitmap(path: String): Bitmap? {
        val file = File(path)
        if (!file.exists()) return null
        return BitmapFactory.decodeFile(path)
    }

    fun saveBitmapToGallery(bitmap: Bitmap): Boolean {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "ASnapper_$stamp.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ASnapper")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            false
        }
    }

    fun copyBitmapToClipboard(bitmap: Bitmap): Boolean {
        return try {
            // Keep shared cache tidy
            sharedDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(5)?.forEach { it.delete() }
            val tempFile = File(sharedDir, "clip_${System.currentTimeMillis()}.png")
            FileOutputStream(tempFile).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", tempFile)
            val clip = ClipData.newUri(context.contentResolver, "ASnapper Image", uri)
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(clip)
            true
        } catch (e: Exception) {
            false
        }
    }

    fun shareBitmap(bitmap: Bitmap) {
        try {
            val app = com.asnapper.app.ASnapperApp.from(context)
            // Auto-dock any expanded pins cleanly to the edge so they never block the share sheet,
            // and the user can tap the edge tab anytime to bring the pin right back!
            app.pinManager.dockAllPins()

            val prefs = app.prefs
            val wmText = prefs.shareWatermarkText.trim()
            val toShare = if (prefs.shareWatermarkEnabled && wmText.isNotEmpty()) {
                WatermarkRenderer.applyWatermark(bitmap, wmText, prefs.shareWatermarkLevel)
            } else {
                bitmap
            }

            sharedDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(10)?.forEach { it.delete() }
            val tempFile = File(sharedDir, "share_${System.currentTimeMillis()}.png")
            FileOutputStream(tempFile).use { out ->
                toShare.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (toShare !== bitmap) {
                toShare.recycle()
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", tempFile)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("ASnapper", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(intent, "分享截图").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
        } catch (_: Exception) {
        }
    }

    fun shareHistoryItems(files: List<File>): Boolean {
        val validFiles = files.filter { it.exists() && it.isFile }
        if (validFiles.isEmpty()) return false
        return try {
            val app = com.asnapper.app.ASnapperApp.from(context)
            // Auto-dock any expanded pins cleanly to the edge so they never block the share sheet.
            app.pinManager.dockAllPins()

            val prefs = app.prefs
            val wmText = prefs.shareWatermarkText.trim()
            val useWatermark = prefs.shareWatermarkEnabled && wmText.isNotEmpty()
            val wmLevel = prefs.shareWatermarkLevel
            if (useWatermark) {
                sharedDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(20)?.forEach { it.delete() }
            }

            val stamp = System.currentTimeMillis()
            val uris = ArrayList<Uri>(validFiles.size)
            for ((index, file) in validFiles.withIndex()) {
                val targetFile = if (useWatermark) {
                    val bmp = BitmapFactory.decodeFile(file.absolutePath)
                    if (bmp != null) {
                        val watermarked = WatermarkRenderer.applyWatermark(bmp, wmText, wmLevel)
                        val outFile = File(sharedDir, "share_wm_${stamp}_$index.png")
                        FileOutputStream(outFile).use { out ->
                            watermarked.compress(Bitmap.CompressFormat.PNG, 100, out)
                        }
                        if (watermarked !== bmp) watermarked.recycle()
                        bmp.recycle()
                        outFile
                    } else {
                        file
                    }
                } else {
                    file
                }
                uris.add(FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", targetFile))
            }
            if (uris.isEmpty()) return false

            val intent = if (uris.size == 1) {
                val uri = uris.first()
                Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri("ASnapper", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            } else {
                val clip = ClipData.newRawUri("ASnapper", uris.first()).apply {
                    for (i in 1 until uris.size) {
                        addItem(ClipData.Item(uris[i]))
                    }
                }
                Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = "image/png"
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                    clipData = clip
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }

            val title = if (uris.size == 1) "分享截图" else "分享 ${uris.size} 张截图"
            val chooser = Intent.createChooser(intent, title).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(chooser)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun currentMaxHistory(): Int {
        return try {
            com.asnapper.app.ASnapperApp.from(context).prefs.historyMaxCount
        } catch (_: Throwable) {
            AppPrefs.DEFAULT_HISTORY_MAX
        }
    }

    private fun pruneOldHistory(): Int {
        val maxHistory = currentMaxHistory()
        val files = historyDir.listFiles { f -> f.isFile && f.name.endsWith(".png") } ?: return 0
        var removed = 0
        if (files.size > maxHistory) {
            files.sortedByDescending { it.lastModified() }
                .drop(maxHistory)
                .forEach {
                    if (it.delete()) removed++
                }
        }
        return removed
    }
}
