package com.asnapper.app.ocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Offline PaddleOCR PP-OCRv4 Chinese + English OCR engine powered by ONNX Runtime.
 *
 * Uses bundled PP-OCRv4 mobile detection (`ch_PP-OCRv4_det_infer.onnx`), recognition
 * (`ch_PP-OCRv4_rec_infer.onnx`), and 6,623-character Chinese/Latin dictionary (`ppocr_keys_v1.txt`).
 *
 * Designed specifically for manual tap-to-extract and drag-box region extraction:
 * never runs slow full-image OCR automatically, keeping latency ~60-150ms while preserving
 * full pixel resolution of user-selected regions for high Chinese accuracy.
 */
class PaddleOcrEngine private constructor(context: Context) {

    data class OcrExtractResult(
        val regionBmp: RectF,
        val text: String,
        val lineCount: Int
    )

    private val appContext = context.applicationContext
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val lock = Any()

    @Volatile
    private var initialized = false
    private var detSession: OrtSession? = null
    private var recSession: OrtSession? = null
    private var detInputName: String = "x"
    private var recInputName: String = "x"
    private var vocab: Array<String> = emptyArray()

    fun ensureInitialized() {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            val modelDir = File(appContext.filesDir, "ppocrv4_models")
            if (!modelDir.exists()) modelDir.mkdirs()

            val detFile = ensureAssetCopied(ASSET_DET, File(modelDir, FILE_DET))
            val recFile = ensureAssetCopied(ASSET_REC, File(modelDir, FILE_REC))
            val keysFile = ensureAssetCopied(ASSET_KEYS, File(modelDir, FILE_KEYS))

            val keyLines = keysFile.readLines(Charsets.UTF_8)
                .map { it.trimEnd('\r', '\n') }
                .filter { it.isNotEmpty() }
            // PaddleOCR PP-OCRv4 CTC layout: index 0 = blank, 1..N = dictionary chars, N+1 = space
            val vocabList = ArrayList<String>(keyLines.size + 2)
            vocabList.add("")
            vocabList.addAll(keyLines)
            vocabList.add(" ")
            vocab = vocabList.toTypedArray()

            val cores = Runtime.getRuntime().availableProcessors()
            val threads = (cores / 2).coerceIn(2, 4)
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(threads)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            detSession = env.createSession(detFile.absolutePath, opts).also { s ->
                detInputName = s.inputNames.firstOrNull() ?: "x"
            }
            recSession = env.createSession(recFile.absolutePath, opts).also { s ->
                recInputName = s.inputNames.firstOrNull() ?: "x"
            }
            opts.close()
            initialized = true
        }
    }

    private fun ensureAssetCopied(assetPath: String, target: File): File {
        val expectedSize = appContext.assets.openFdOrSize(assetPath)
        if (target.exists() && target.length() > 0L && (expectedSize <= 0L || target.length() == expectedSize)) {
            return target
        }
        val tmp = File(target.parentFile, "${target.name}.tmp")
        appContext.assets.open(assetPath).use { input ->
            tmp.outputStream().use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        }
        if (target.exists()) target.delete()
        tmp.renameTo(target)
        return target
    }

    private fun android.content.res.AssetManager.openFdOrSize(path: String): Long {
        return try {
            openFd(path).use { it.length }
        } catch (_: Throwable) {
            -1L
        }
    }

    /**
     * Extracts text exclusively from the user-selected [regionBmp] on [fullBitmap].
     * Preserves native pixel sharpness, pads with edge-matched color so boundary characters
     * are detected reliably in both dark and light themes, then runs PP-OCRv4 det + rec.
     */
    fun extractRegion(fullBitmap: Bitmap, regionBmp: RectF): OcrExtractResult {
        ensureInitialized()
        val clamped = clampRectToBitmap(regionBmp, fullBitmap.width, fullBitmap.height)
        val cropRect = Rect(
            clamped.left.toInt(),
            clamped.top.toInt(),
            clamped.right.roundToInt().coerceAtLeast(clamped.left.toInt() + 1),
            clamped.bottom.roundToInt().coerceAtLeast(clamped.top.toInt() + 1)
        )
        if (cropRect.width() < 4 || cropRect.height() < 4) {
            return OcrExtractResult(clamped, "", 0)
        }

        val crop = Bitmap.createBitmap(
            fullBitmap,
            cropRect.left,
            cropRect.top,
            cropRect.width().coerceAtMost(fullBitmap.width - cropRect.left),
            cropRect.height().coerceAtMost(fullBitmap.height - cropRect.top)
        )

        val padPx = (min(crop.width, crop.height) / 5).coerceIn(18, 36)
        val padded = padWithEdgeColor(crop, padPx)
        val detectedPadded = try {
            detectTextBoxes(padded)
        } finally {
            padded.recycle()
        }

        val boxesInCrop = detectedPadded.mapNotNull { b ->
            val r = RectF(
                (b.left - padPx).coerceIn(0f, crop.width.toFloat()),
                (b.top - padPx).coerceIn(0f, crop.height.toFloat()),
                (b.right - padPx).coerceIn(0f, crop.width.toFloat()),
                (b.bottom - padPx).coerceIn(0f, crop.height.toFloat())
            )
            if (r.width() >= 4f && r.height() >= 4f) r else null
        }

        val effectiveBoxes = if (boxesInCrop.isNotEmpty()) {
            boxesInCrop
        } else {
            // Fallback for tight single-word or 1-2 character selections where DBNet threshold is strict
            listOf(RectF(0f, 0f, crop.width.toFloat(), crop.height.toFloat()))
        }

        val lines = clusterIntoReadingLines(effectiveBoxes)
        val recognizedLines = ArrayList<String>(lines.size)
        try {
            for (lineBoxes in lines) {
                val parts = ArrayList<String>(lineBoxes.size)
                for (box in lineBoxes) {
                    val (txt, score) = recognizeBox(crop, box)
                    if (txt.isNotEmpty() && (score >= MIN_REC_SCORE || effectiveBoxes.size == 1)) {
                        parts.add(txt)
                    }
                }
                val mergedLine = joinSameLineFragments(parts)
                if (mergedLine.isNotEmpty()) {
                    recognizedLines.add(mergedLine)
                }
            }
        } finally {
            crop.recycle()
        }

        return OcrExtractResult(
            regionBmp = clamped,
            text = recognizedLines.joinToString("\n"),
            lineCount = recognizedLines.size
        )
    }

    /**
     * Manual tap-to-extract: runs fast local detection ONLY in a narrow horizontal band
     * around [tapBmp] (never full-image OCR), snaps to the tapped visual text line,
     * and extracts its text with PP-OCRv4.
     */
    fun detectAndExtractAtPoint(
        fullBitmap: Bitmap,
        tapBmp: PointF,
        maxSnapDistBmp: Float
    ): OcrExtractResult? {
        ensureInitialized()
        val bw = fullBitmap.width
        val bh = fullBitmap.height
        if (bw < 8 || bh < 8) return null

        val bandHalfH = max(bh * 0.14f, 180f).coerceAtMost(380f)
        val bandTop = (tapBmp.y - bandHalfH).toInt().coerceIn(0, bh - 1)
        val bandBottom = (tapBmp.y + bandHalfH).roundToInt().coerceIn(bandTop + 1, bh)
        val bandLeft = 0
        val bandRight = bw

        val band = Bitmap.createBitmap(fullBitmap, bandLeft, bandTop, bandRight - bandLeft, bandBottom - bandTop)
        val padPx = 24
        val padded = padWithEdgeColor(band, padPx)
        val detectedInPadded = try {
            detectTextBoxes(padded)
        } finally {
            padded.recycle()
        }

        val fullBoxes = detectedInPadded.mapNotNull { b ->
            val r = RectF(
                (b.left - padPx + bandLeft).coerceIn(0f, bw.toFloat()),
                (b.top - padPx + bandTop).coerceIn(0f, bh.toFloat()),
                (b.right - padPx + bandLeft).coerceIn(0f, bw.toFloat()),
                (b.bottom - padPx + bandTop).coerceIn(0f, bh.toFloat())
            )
            if (r.width() >= 4f && r.height() >= 4f) r else null
        }

        if (fullBoxes.isEmpty()) {
            band.recycle()
            return null
        }

        // Find the box containing the tap point, or the closest box within maxSnapDistBmp
        var bestBox: RectF? = null
        var bestDist = Float.MAX_VALUE
        for (box in fullBoxes) {
            val dist = distancePointToRect(tapBmp.x, tapBmp.y, box)
            if (dist < bestDist) {
                bestDist = dist
                bestBox = box
            }
        }
        val anchor = bestBox
        if (anchor == null || bestDist > maxSnapDistBmp) {
            band.recycle()
            return null
        }

        // Merge horizontally adjacent boxes belonging to the exact same text line
        val sameRow = fullBoxes.filter { other ->
            val overlapY = min(anchor.bottom, other.bottom) - max(anchor.top, other.top)
            val minH = min(anchor.height(), other.height()).coerceAtLeast(1f)
            overlapY >= minH * 0.45f
        }.sortedBy { it.left }

        val anchorIdx = sameRow.indexOf(anchor).coerceAtLeast(0)
        val maxGap = max(anchor.height() * 3.8f, bw * 0.14f)
        val lineGroup = mutableListOf(sameRow[anchorIdx])
        // Expand left along the same line
        for (i in anchorIdx - 1 downTo 0) {
            val cand = sameRow[i]
            val first = lineGroup.first()
            if (first.left - cand.right <= maxGap) {
                lineGroup.add(0, cand)
            } else {
                break
            }
        }
        // Expand right along the same line
        for (i in anchorIdx + 1 until sameRow.size) {
            val cand = sameRow[i]
            val last = lineGroup.last()
            if (cand.left - last.right <= maxGap) {
                lineGroup.add(cand)
            } else {
                break
            }
        }

        val mergedRect = RectF(lineGroup.first())
        for (i in 1 until lineGroup.size) {
            mergedRect.union(lineGroup[i])
        }
        // Slight visual breathing room around the snapped line box
        val visualPadX = (mergedRect.height() * 0.14f).coerceIn(4f, 12f)
        val visualPadY = (mergedRect.height() * 0.10f).coerceIn(3f, 8f)
        val snappedRegion = clampRectToBitmap(
            RectF(
                mergedRect.left - visualPadX,
                mergedRect.top - visualPadY,
                mergedRect.right + visualPadX,
                mergedRect.bottom + visualPadY
            ),
            bw,
            bh
        )

        val parts = ArrayList<String>(lineGroup.size)
        try {
            for (box in lineGroup) {
                val boxInBand = RectF(
                    (box.left - bandLeft).coerceIn(0f, band.width.toFloat()),
                    (box.top - bandTop).coerceIn(0f, band.height.toFloat()),
                    (box.right - bandLeft).coerceIn(0f, band.width.toFloat()),
                    (box.bottom - bandTop).coerceIn(0f, band.height.toFloat())
                )
                val (txt, score) = recognizeBox(band, boxInBand)
                if (txt.isNotEmpty() && score >= MIN_REC_SCORE) {
                    parts.add(txt)
                }
            }
        } finally {
            band.recycle()
        }

        val lineText = joinSameLineFragments(parts)
        return OcrExtractResult(
            regionBmp = snappedRegion,
            text = lineText,
            lineCount = if (lineText.isNotEmpty()) 1 else 0
        )
    }

    // ==================== PP-OCRv4 Detection (DBNet) ====================

    private fun detectTextBoxes(bitmap: Bitmap): List<RectF> {
        val session = detSession ?: return emptyList()
        val srcW = bitmap.width
        val srcH = bitmap.height
        if (srcW < 4 || srcH < 4) return emptyList()

        val maxSide = max(srcW, srcH)
        val minSide = min(srcW, srcH)
        val scale = when {
            maxSide > DET_MAX_SIDE -> DET_MAX_SIDE.toFloat() / maxSide
            minSide < 96 && maxSide < 640 -> min(2.0f, 640f / maxSide)
            else -> 1.0f
        }
        val resizeW = max(32, (((srcW * scale) / 32f).roundToInt()) * 32)
        val resizeH = max(32, (((srcH * scale) / 32f).roundToInt()) * 32)

        val resized = if (resizeW == srcW && resizeH == srcH) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, resizeW, resizeH, true)
        }

        val pixels = IntArray(resizeW * resizeH)
        resized.getPixels(pixels, 0, resizeW, 0, 0, resizeW, resizeH)
        if (resized !== bitmap) resized.recycle()

        val planeSize = resizeW * resizeH
        val inputData = FloatArray(3 * planeSize)
        val invScale = 1f / 255f
        for (i in 0 until planeSize) {
            val px = pixels[i]
            val r = ((px shr 16) and 0xFF) * invScale
            val g = ((px shr 8) and 0xFF) * invScale
            val b = (px and 0xFF) * invScale
            // RapidOCR PP-OCRv4 det expects BGR channel order, mean=0.5, std=0.5
            inputData[i] = (b - 0.5f) / 0.5f
            inputData[planeSize + i] = (g - 0.5f) / 0.5f
            inputData[2 * planeSize + i] = (r - 0.5f) / 0.5f
        }

        val probMap: FloatArray
        val shape = longArrayOf(1L, 3L, resizeH.toLong(), resizeW.toLong())
        synchronized(lock) {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(inputData), shape).use { tensor ->
                session.run(mapOf(detInputName to tensor)).use { results ->
                    val outTensor = results[0] as OnnxTensor
                    val fb = outTensor.floatBuffer
                    probMap = FloatArray(fb.remaining())
                    fb.get(probMap)
                }
            }
        }

        return extractBoxesFromProbMap(probMap, resizeW, resizeH, srcW, srcH)
    }

    private fun extractBoxesFromProbMap(
        probMap: FloatArray,
        mapW: Int,
        mapH: Int,
        srcW: Int,
        srcH: Int
    ): List<RectF> {
        val total = mapW * mapH
        if (probMap.size < total) return emptyList()

        val visited = BooleanArray(total)
        val queue = IntArray(total)
        val boxes = mutableListOf<RectF>()
        val scaleX = srcW.toFloat() / mapW.toFloat()
        val scaleY = srcH.toFloat() / mapH.toFloat()

        for (y in 0 until mapH) {
            val rowOff = y * mapW
            for (x in 0 until mapW) {
                val startIdx = rowOff + x
                if (visited[startIdx] || probMap[startIdx] < DET_THRESH) continue

                var head = 0
                var tail = 0
                queue[tail++] = startIdx
                visited[startIdx] = true

                var minX = x
                var maxX = x
                var minY = y
                var maxY = y
                var sumProb = 0f
                var count = 0

                while (head < tail) {
                    val idx = queue[head++]
                    val cy = idx / mapW
                    val cx = idx - cy * mapW
                    sumProb += probMap[idx]
                    count++
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    // 4-connected neighbors
                    if (cx > 0) {
                        val n = idx - 1
                        if (!visited[n] && probMap[n] >= DET_THRESH) {
                            visited[n] = true
                            queue[tail++] = n
                        }
                    }
                    if (cx + 1 < mapW) {
                        val n = idx + 1
                        if (!visited[n] && probMap[n] >= DET_THRESH) {
                            visited[n] = true
                            queue[tail++] = n
                        }
                    }
                    if (cy > 0) {
                        val n = idx - mapW
                        if (!visited[n] && probMap[n] >= DET_THRESH) {
                            visited[n] = true
                            queue[tail++] = n
                        }
                    }
                    if (cy + 1 < mapH) {
                        val n = idx + mapW
                        if (!visited[n] && probMap[n] >= DET_THRESH) {
                            visited[n] = true
                            queue[tail++] = n
                        }
                    }
                }

                val bw = (maxX - minX + 1).toFloat()
                val bh = (maxY - minY + 1).toFloat()
                if (bw < 3f || bh < 3f || count < 6) continue

                val meanProb = sumProb / count
                if (meanProb < DET_BOX_THRESH) continue

                // DBNet unclip expansion
                val area = bw * bh
                val perimeter = 2f * (bw + bh)
                val dist = (area * DET_UNCLIP_RATIO) / perimeter
                val expLeft = (minX - dist).coerceIn(0f, mapW.toFloat())
                val expRight = (maxX + 1f + dist).coerceIn(0f, mapW.toFloat())
                val expTop = (minY - dist * 0.90f).coerceIn(0f, mapH.toFloat())
                val expBottom = (maxY + 1f + dist * 0.90f).coerceIn(0f, mapH.toFloat())

                val box = RectF(
                    expLeft * scaleX,
                    expTop * scaleY,
                    expRight * scaleX,
                    expBottom * scaleY
                )
                if (box.width() >= 4f && box.height() >= 4f) {
                    boxes.add(box)
                }
            }
        }
        return boxes
    }

    // ==================== PP-OCRv4 Recognition (SVTR + CTC) ====================

    private fun recognizeBox(bitmap: Bitmap, box: RectF): Pair<String, Float> {
        val session = recSession ?: return "" to 0f
        val padX = (box.height() * 0.10f).coerceIn(2f, 10f)
        val padY = (box.height() * 0.05f).coerceIn(1f, 6f)
        val l = (box.left - padX).toInt().coerceIn(0, bitmap.width - 1)
        val t = (box.top - padY).toInt().coerceIn(0, bitmap.height - 1)
        val r = (box.right + padX).roundToInt().coerceIn(l + 1, bitmap.width)
        val b = (box.bottom + padY).roundToInt().coerceIn(t + 1, bitmap.height)
        val cw = r - l
        val ch = b - t
        if (cw < 2 || ch < 2) return "" to 0f

        val crop = Bitmap.createBitmap(bitmap, l, t, cw, ch)
        val ratio = cw.toFloat() / ch.toFloat()
        val maxWhRatio = max(REC_MIN_WIDTH.toFloat() / REC_HEIGHT.toFloat(), ratio)
        val imgW = (REC_HEIGHT * maxWhRatio).toInt().coerceIn(REC_MIN_WIDTH, REC_MAX_WIDTH)
        val resizedW = min(imgW, ceil(REC_HEIGHT * ratio).toInt().coerceAtLeast(1))

        val resized = Bitmap.createScaledBitmap(crop, resizedW, REC_HEIGHT, true)
        crop.recycle()

        val pixels = IntArray(resizedW * REC_HEIGHT)
        resized.getPixels(pixels, 0, resizedW, 0, 0, resizedW, REC_HEIGHT)
        resized.recycle()

        val planeSize = REC_HEIGHT * imgW
        val inputData = FloatArray(3 * planeSize) // right padding [resizedW..imgW) stays 0f
        val invScale = 1f / 255f
        for (y in 0 until REC_HEIGHT) {
            val srcRow = y * resizedW
            val dstRow = y * imgW
            for (x in 0 until resizedW) {
                val px = pixels[srcRow + x]
                val rv = ((px shr 16) and 0xFF) * invScale
                val gv = ((px shr 8) and 0xFF) * invScale
                val bv = (px and 0xFF) * invScale
                val dstIdx = dstRow + x
                // BGR order, normalized to [-1, 1]
                inputData[dstIdx] = (bv - 0.5f) / 0.5f
                inputData[planeSize + dstIdx] = (gv - 0.5f) / 0.5f
                inputData[2 * planeSize + dstIdx] = (rv - 0.5f) / 0.5f
            }
        }

        val shape = longArrayOf(1L, 3L, REC_HEIGHT.toLong(), imgW.toLong())
        val outFloats: FloatArray
        val outShape: LongArray
        synchronized(lock) {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(inputData), shape).use { tensor ->
                session.run(mapOf(recInputName to tensor)).use { results ->
                    val outTensor = results[0] as OnnxTensor
                    outShape = outTensor.info.shape
                    val fb = outTensor.floatBuffer
                    outFloats = FloatArray(fb.remaining())
                    fb.get(outFloats)
                }
            }
        }

        if (outShape.size < 3) return "" to 0f
        val steps = outShape[1].toInt()
        val numClasses = outShape[2].toInt()
        if (steps <= 0 || numClasses <= 0 || outFloats.size < steps * numClasses) return "" to 0f

        val sb = StringBuilder()
        var prevIdx = -1
        var scoreSum = 0f
        var charCount = 0

        for (tStep in 0 until steps) {
            val base = tStep * numClasses
            var bestIdx = 0
            var bestProb = outFloats[base]
            for (c in 1 until numClasses) {
                val p = outFloats[base + c]
                if (p > bestProb) {
                    bestProb = p
                    bestIdx = c
                }
            }
            if (bestIdx != 0 && bestIdx != prevIdx) {
                if (bestIdx < vocab.size) {
                    sb.append(vocab[bestIdx])
                    scoreSum += bestProb
                    charCount++
                }
            }
            prevIdx = bestIdx
        }

        val avgScore = if (charCount > 0) scoreSum / charCount else 0f
        return sb.toString().trim() to avgScore
    }

    // ==================== Layout Sorting & Text Joining Helpers ====================

    private fun clusterIntoReadingLines(boxes: List<RectF>): List<List<RectF>> {
        val sortedByY = boxes.sortedBy { it.centerY() }
        val lines = mutableListOf<MutableList<RectF>>()

        for (box in sortedByY) {
            var placed = false
            for (line in lines) {
                val ref = line[0]
                val overlapY = min(ref.bottom, box.bottom) - max(ref.top, box.top)
                val minH = min(ref.height(), box.height()).coerceAtLeast(1f)
                if (overlapY >= minH * 0.45f) {
                    line.add(box)
                    placed = true
                    break
                }
            }
            if (!placed) {
                lines.add(mutableListOf(box))
            }
        }

        lines.forEach { line -> line.sortBy { it.left } }
        lines.sortBy { line -> line.map { it.centerY() }.average() }
        return lines
    }

    private fun joinSameLineFragments(parts: List<String>): String {
        if (parts.isEmpty()) return ""
        val sb = StringBuilder(parts[0])
        for (i in 1 until parts.size) {
            val prev = parts[i - 1]
            val curr = parts[i]
            if (prev.isEmpty() || curr.isEmpty()) continue
            val lastCh = prev.last()
            val firstCh = curr.first()
            val needSpace = isAsciiAlphaNum(lastCh) && isAsciiAlphaNum(firstCh)
            if (needSpace) sb.append(' ')
            sb.append(curr)
        }
        return sb.toString().trim()
    }

    private fun isAsciiAlphaNum(ch: Char): Boolean {
        return (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9')
    }

    private fun padWithEdgeColor(src: Bitmap, padPx: Int): Bitmap {
        val bgColor = sampleBorderColor(src)
        val out = Bitmap.createBitmap(src.width + padPx * 2, src.height + padPx * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(bgColor)
        canvas.drawBitmap(src, padPx.toFloat(), padPx.toFloat(), null)
        return out
    }

    private fun sampleBorderColor(bmp: Bitmap): Int {
        val w = bmp.width
        val h = bmp.height
        val samples = ArrayList<Int>(32)
        val stepX = max(1, w / 8)
        val stepY = max(1, h / 8)
        var x = 0
        while (x < w) {
            samples.add(bmp.getPixel(x, 0))
            samples.add(bmp.getPixel(x, h - 1))
            x += stepX
        }
        var y = 0
        while (y < h) {
            samples.add(bmp.getPixel(0, y))
            samples.add(bmp.getPixel(w - 1, y))
            y += stepY
        }
        if (samples.isEmpty()) return Color.WHITE
        // Sort by luminance and pick median color so dark-mode stays dark and light-mode stays light
        samples.sortBy { c ->
            Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114
        }
        val med = samples[samples.size / 2]
        return Color.rgb(Color.red(med), Color.green(med), Color.blue(med))
    }

    private fun clampRectToBitmap(rect: RectF, w: Int, h: Int): RectF {
        val left = min(rect.left, rect.right).coerceIn(0f, w.toFloat())
        val right = max(rect.left, rect.right).coerceIn(0f, w.toFloat())
        val top = min(rect.top, rect.bottom).coerceIn(0f, h.toFloat())
        val bottom = max(rect.top, rect.bottom).coerceIn(0f, h.toFloat())
        return RectF(left, top, right, bottom)
    }

    private fun distancePointToRect(px: Float, py: Float, r: RectF): Float {
        val dx = when {
            px < r.left -> r.left - px
            px > r.right -> px - r.right
            else -> 0f
        }
        val dy = when {
            py < r.top -> r.top - py
            py > r.bottom -> py - r.bottom
            else -> 0f
        }
        return hypot(dx.toDouble(), dy.toDouble()).toFloat()
    }

    companion object {
        private const val ASSET_DET = "ppocrv4/ch_PP-OCRv4_det_infer.onnx"
        private const val ASSET_REC = "ppocrv4/ch_PP-OCRv4_rec_infer.onnx"
        private const val ASSET_KEYS = "ppocrv4/ppocr_keys_v1.txt"

        private const val FILE_DET = "ch_PP-OCRv4_det_infer.onnx"
        private const val FILE_REC = "ch_PP-OCRv4_rec_infer.onnx"
        private const val FILE_KEYS = "ppocr_keys_v1.txt"

        private const val DET_MAX_SIDE = 960
        private const val DET_THRESH = 0.30f
        private const val DET_BOX_THRESH = 0.52f
        private const val DET_UNCLIP_RATIO = 1.60f

        private const val REC_HEIGHT = 48
        private const val REC_MIN_WIDTH = 320
        private const val REC_MAX_WIDTH = 2048
        private const val MIN_REC_SCORE = 0.35f

        @Volatile
        private var instance: PaddleOcrEngine? = null

        fun getInstance(context: Context): PaddleOcrEngine {
            return instance ?: synchronized(this) {
                instance ?: PaddleOcrEngine(context).also { instance = it }
            }
        }
    }
}
