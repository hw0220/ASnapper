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
import android.icu.text.BreakIterator
import android.icu.util.ULocale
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
 * Designed specifically for manual tap-to-extract (single English word / single Chinese word)
 * and drag-box region extraction: never runs full-image OCR automatically, keeping latency
 * ~60-150ms while preserving full pixel resolution for high Chinese accuracy.
 */
class PaddleOcrEngine private constructor(context: Context) {

    data class OcrExtractResult(
        val regionBmp: RectF,
        val text: String,
        val lineCount: Int
    )

    data class RecognizedChar(
        val ch: Char,
        val leftX: Float,
        val rightX: Float,
        val centerX: Float
    )

    data class RecDetail(
        val text: String,
        val score: Float,
        val chars: List<RecognizedChar>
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
     * Detects all selectable text regions across [fullBitmap] using overlapping high-res vertical
     * tiles for tall phone screenshots so small Chinese characters remain crisp and accurately localized.
     * Returned boxes are deduplicated and ordered in natural reading order.
     */
    fun detectAllTextBoxes(fullBitmap: Bitmap): List<RectF> {
        ensureInitialized()
        val bw = fullBitmap.width
        val bh = fullBitmap.height
        if (bw < 8 || bh < 8) return emptyList()

        val rawBoxes = mutableListOf<RectF>()
        val useTiling = bh > bw * 1.45f && bh > 1280
        if (!useTiling) {
            val padPx = 20
            val padded = padWithEdgeColor(fullBitmap, padPx)
            val boxes = try {
                detectTextBoxes(padded, maxSideLimit = DET_TILE_MAX_SIDE)
            } finally {
                padded.recycle()
            }
            for (b in boxes) {
                val r = RectF(
                    (b.left - padPx).coerceIn(0f, bw.toFloat()),
                    (b.top - padPx).coerceIn(0f, bh.toFloat()),
                    (b.right - padPx).coerceIn(0f, bw.toFloat()),
                    (b.bottom - padPx).coerceIn(0f, bh.toFloat())
                )
                if (r.width() >= 6f && r.height() >= 6f) rawBoxes.add(r)
            }
        } else {
            val tileH = max((bw * 1.25f).roundToInt(), 1100).coerceAtMost(bh)
            val overlap = 150
            val stride = (tileH - overlap).coerceAtLeast(320)
            var top = 0
            while (top < bh) {
                val bottom = min(bh, top + tileH)
                val actualTop = if (bottom == bh && bottom - top < tileH / 2 && top > 0) {
                    max(0, bh - tileH)
                } else {
                    top
                }
                val sliceH = bottom - actualTop
                val slice = Bitmap.createBitmap(fullBitmap, 0, actualTop, bw, sliceH)
                val padPx = 20
                val padded = padWithEdgeColor(slice, padPx)
                slice.recycle()
                val sliceBoxes = try {
                    detectTextBoxes(padded, maxSideLimit = DET_TILE_MAX_SIDE)
                } finally {
                    padded.recycle()
                }
                for (b in sliceBoxes) {
                    val r = RectF(
                        (b.left - padPx).coerceIn(0f, bw.toFloat()),
                        (b.top - padPx + actualTop).coerceIn(0f, bh.toFloat()),
                        (b.right - padPx).coerceIn(0f, bw.toFloat()),
                        (b.bottom - padPx + actualTop).coerceIn(0f, bh.toFloat())
                    )
                    // Drop boxes clipped right at an internal tile cut (the overlapping neighbor tile captures them whole)
                    val clippedTop = actualTop > 0 && (r.top - actualTop) <= 4f
                    val clippedBottom = bottom < bh && (bottom - r.bottom) <= 4f
                    if (!clippedTop && !clippedBottom && r.width() >= 6f && r.height() >= 6f) {
                        rawBoxes.add(r)
                    }
                }
                if (bottom >= bh) break
                top += stride
            }
        }

        val deduped = deduplicateBoxes(rawBoxes)
        return clusterIntoReadingLines(deduped).flatten()
    }

    /** Recognizes a single detected text box on [fullBitmap] with per-character X bounds. */
    fun recognizeBoxInBitmap(fullBitmap: Bitmap, box: RectF): RecDetail {
        ensureInitialized()
        return recognizeBoxDetailed(fullBitmap, box)
    }

    private fun deduplicateBoxes(boxes: List<RectF>): List<RectF> {
        if (boxes.size <= 1) return boxes
        val sorted = boxes.sortedByDescending { it.width() * it.height() }
        val kept = mutableListOf<RectF>()
        for (cand in sorted) {
            var duplicate = false
            val candArea = (cand.width() * cand.height()).coerceAtLeast(1f)
            for (existing in kept) {
                val ix1 = max(cand.left, existing.left)
                val iy1 = max(cand.top, existing.top)
                val ix2 = min(cand.right, existing.right)
                val iy2 = min(cand.bottom, existing.bottom)
                val iw = (ix2 - ix1).coerceAtLeast(0f)
                val ih = (iy2 - iy1).coerceAtLeast(0f)
                val inter = iw * ih
                if (inter > 0f) {
                    val existArea = (existing.width() * existing.height()).coerceAtLeast(1f)
                    val minArea = min(candArea, existArea)
                    if (inter / minArea >= 0.48f) {
                        duplicate = true
                        break
                    }
                }
            }
            if (!duplicate) kept.add(cand)
        }
        return kept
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
                    val rec = recognizeBoxDetailed(crop, box)
                    if (rec.text.isNotEmpty() && (rec.score >= MIN_REC_SCORE || effectiveBoxes.size == 1)) {
                        parts.add(rec.text)
                    }
                }
                val mergedLine = formatCjkLatinSpacing(joinSameLineFragments(parts))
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
     * Manual tap-to-extract (word-level): runs fast local detection ONLY in a narrow band
     * around [tapBmp] (never full-image OCR), decodes per-character X bounds inside the tapped
     * box, and selects ONLY 1 English word or 1 Chinese word (词语) with a tight bounding box.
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

        // Pick ONLY the single detection box hit by (or closest to) the tap point — do NOT merge whole line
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

        val boxInBand = RectF(
            (anchor.left - bandLeft).coerceIn(0f, band.width.toFloat()),
            (anchor.top - bandTop).coerceIn(0f, band.height.toFloat()),
            (anchor.right - bandLeft).coerceIn(0f, band.width.toFloat()),
            (anchor.bottom - bandTop).coerceIn(0f, band.height.toFloat())
        )

        val rec = try {
            recognizeBoxDetailed(band, boxInBand)
        } finally {
            band.recycle()
        }

        if (rec.text.isEmpty() || rec.chars.isEmpty() || rec.score < MIN_REC_SCORE) {
            return null
        }

        // Find the character whose X span is closest to the user's tap X in band coordinates
        val tapXInBand = tapBmp.x - bandLeft
        var hitIdx = 0
        var minDx = Float.MAX_VALUE
        for (i in rec.chars.indices) {
            val c = rec.chars[i]
            val dx = when {
                tapXInBand < c.leftX -> c.leftX - tapXInBand
                tapXInBand > c.rightX -> tapXInBand - c.rightX
                else -> abs(tapXInBand - c.centerX) * 0.1f
            }
            if (dx < minDx) {
                minDx = dx
                hitIdx = i
            }
        }

        val range = segmentSingleWordAt(rec.text, hitIdx)
        val startIdx = range.first.coerceIn(0, rec.chars.lastIndex)
        val endIdx = range.last.coerceIn(startIdx, rec.chars.lastIndex)
        val wordText = formatCjkLatinSpacing(rec.text.substring(startIdx, endIdx + 1).trim())
        if (wordText.isEmpty()) return null

        val wordLeftFull = rec.chars[startIdx].leftX + bandLeft
        val wordRightFull = rec.chars[endIdx].rightX + bandLeft
        val visualPadX = (anchor.height() * 0.12f).coerceIn(3f, 8f)
        val visualPadY = (anchor.height() * 0.08f).coerceIn(2f, 6f)
        val wordRegion = clampRectToBitmap(
            RectF(
                wordLeftFull - visualPadX,
                anchor.top - visualPadY,
                wordRightFull + visualPadX,
                anchor.bottom + visualPadY
            ),
            bw,
            bh
        )

        return OcrExtractResult(
            regionBmp = wordRegion,
            text = wordText,
            lineCount = 1
        )
    }

    // ==================== PP-OCRv4 Detection (DBNet) ====================

    private fun detectTextBoxes(bitmap: Bitmap, maxSideLimit: Int = DET_MAX_SIDE): List<RectF> {
        val session = detSession ?: return emptyList()
        val srcW = bitmap.width
        val srcH = bitmap.height
        if (srcW < 4 || srcH < 4) return emptyList()

        val maxSide = max(srcW, srcH)
        val minSide = min(srcW, srcH)
        val scale = when {
            maxSide > maxSideLimit -> maxSideLimit.toFloat() / maxSide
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

    private fun recognizeBoxDetailed(bitmap: Bitmap, box: RectF): RecDetail {
        val session = recSession ?: return RecDetail("", 0f, emptyList())
        val padX = (box.height() * 0.10f).coerceIn(2f, 10f)
        val padY = (box.height() * 0.05f).coerceIn(1f, 6f)
        val l = (box.left - padX).toInt().coerceIn(0, bitmap.width - 1)
        val t = (box.top - padY).toInt().coerceIn(0, bitmap.height - 1)
        val r = (box.right + padX).roundToInt().coerceIn(l + 1, bitmap.width)
        val b = (box.bottom + padY).roundToInt().coerceIn(t + 1, bitmap.height)
        val cw = r - l
        val ch = b - t
        if (cw < 2 || ch < 2) return RecDetail("", 0f, emptyList())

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

        if (outShape.size < 3) return RecDetail("", 0f, emptyList())
        val steps = outShape[1].toInt()
        val numClasses = outShape[2].toInt()
        if (steps <= 0 || numClasses <= 0 || outFloats.size < steps * numClasses) {
            return RecDetail("", 0f, emptyList())
        }

        data class RawToken(val ch: Char, val startStep: Int, var endStep: Int, val prob: Float)
        val rawTokens = ArrayList<RawToken>(32)
        var prevIdx = -1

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
            if (bestIdx != 0) {
                if (bestIdx == prevIdx && rawTokens.isNotEmpty()) {
                    rawTokens[rawTokens.lastIndex].endStep = tStep
                } else if (bestIdx < vocab.size) {
                    val tokenStr = vocab[bestIdx]
                    if (tokenStr.isNotEmpty()) {
                        rawTokens.add(RawToken(tokenStr[0], tStep, tStep, bestProb))
                    }
                }
            }
            prevIdx = bestIdx
        }

        // Trim leading/trailing whitespace tokens while keeping char index alignment 1:1 with text
        var firstNonWs = 0
        while (firstNonWs < rawTokens.size && rawTokens[firstNonWs].ch.isWhitespace()) firstNonWs++
        var lastNonWs = rawTokens.lastIndex
        while (lastNonWs >= firstNonWs && rawTokens[lastNonWs].ch.isWhitespace()) lastNonWs--
        if (firstNonWs > lastNonWs) return RecDetail("", 0f, emptyList())

        val trimmedTokens = rawTokens.subList(firstNonWs, lastNonWs + 1)
        val centers = FloatArray(trimmedTokens.size)
        val stepToResizedX = imgW.toFloat() / steps.toFloat()
        val sb = StringBuilder(trimmedTokens.size)
        var scoreSum = 0f

        for (i in trimmedTokens.indices) {
            val tk = trimmedTokens[i]
            sb.append(tk.ch)
            scoreSum += tk.prob
            val midStep = (tk.startStep + tk.endStep + 1) * 0.5f
            val xResized = midStep * stepToResizedX
            val frac = (xResized / resizedW.toFloat()).coerceIn(0f, 1f)
            centers[i] = l + frac * cw
        }

        val chHeight = box.height().coerceAtLeast(8f)
        val chars = ArrayList<RecognizedChar>(trimmedTokens.size)
        for (i in trimmedTokens.indices) {
            val chChar = trimmedTokens[i].ch
            val cx = centers[i]
            val halfW = if (isCjkChar(chChar)) chHeight * 0.50f else chHeight * 0.30f
            val leftX = if (i > 0) {
                max(cx - halfW, (centers[i - 1] + cx) * 0.5f)
            } else {
                max(l.toFloat(), cx - halfW)
            }
            val rightX = if (i + 1 < trimmedTokens.size) {
                min(cx + halfW, (cx + centers[i + 1]) * 0.5f)
            } else {
                min(r.toFloat(), cx + halfW)
            }
            chars.add(
                RecognizedChar(
                    ch = chChar,
                    leftX = leftX,
                    rightX = max(rightX, leftX + 2f),
                    centerX = cx
                )
            )
        }

        val avgScore = scoreSum / trimmedTokens.size
        return RecDetail(sb.toString(), avgScore, chars)
    }

    /**
     * Segments ONLY 1 English word or 1 Chinese word (词语) around [hitIdx]:
     * - English/ASCII word: expands across contiguous letters/digits (plus internal `'`, `-`, `_`, `.`).
     * - Chinese run: isolates the contiguous CJK substring and segments with Android ICU Simplified Chinese word BreakIterator.
     */
    fun segmentSingleWordAt(text: String, hitIdx: Int): IntRange {
        if (text.isEmpty()) return 0..0
        var idx = hitIdx.coerceIn(0, text.lastIndex)

        // If user tapped on whitespace between words, snap to nearest non-whitespace char
        if (text[idx].isWhitespace()) {
            var left = idx - 1
            var right = idx + 1
            while (left >= 0 || right < text.length) {
                if (left >= 0 && !text[left].isWhitespace()) {
                    idx = left
                    break
                }
                if (right < text.length && !text[right].isWhitespace()) {
                    idx = right
                    break
                }
                left--
                right++
            }
        }

        val ch = text[idx]
        // 1. English word / alphanumeric token -> 1 single English word
        if (isEnglishWordCore(ch)) {
            var start = idx
            while (start > 0) {
                val prev = text[start - 1]
                if (isEnglishWordCore(prev)) {
                    start--
                } else if (isEnglishWordJoiner(prev) && start >= 2 && isEnglishWordCore(text[start - 2])) {
                    start -= 2
                } else {
                    break
                }
            }
            var end = idx
            while (end + 1 < text.length) {
                val next = text[end + 1]
                if (isEnglishWordCore(next)) {
                    end++
                } else if (isEnglishWordJoiner(next) && end + 2 < text.length && isEnglishWordCore(text[end + 2])) {
                    end += 2
                } else {
                    break
                }
            }
            return start..end
        }

        // 2. Chinese character -> 1 single Chinese word (词语) via Android ICU Chinese dictionary BreakIterator
        if (isCjkChar(ch)) {
            var cjkStart = idx
            while (cjkStart > 0 && isCjkChar(text[cjkStart - 1])) cjkStart--
            var cjkEnd = idx
            while (cjkEnd + 1 < text.length && isCjkChar(text[cjkEnd + 1])) cjkEnd++

            val sub = text.substring(cjkStart, cjkEnd + 1)
            val localIdx = idx - cjkStart
            try {
                val bi = BreakIterator.getWordInstance(ULocale.SIMPLIFIED_CHINESE)
                bi.setText(sub)
                var bStart = bi.first()
                var bEnd = bi.next()
                while (bEnd != BreakIterator.DONE) {
                    if (localIdx in bStart until bEnd) {
                        return (cjkStart + bStart)..(cjkStart + bEnd - 1)
                    }
                    bStart = bEnd
                    bEnd = bi.next()
                }
            } catch (_: Throwable) {
                // Fallback to single char if ICU unavailable
            }
            return idx..idx
        }

        return idx..idx
    }

    private fun isEnglishWordCore(ch: Char): Boolean {
        return (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9')
    }

    private fun isEnglishWordJoiner(ch: Char): Boolean {
        return ch == '\'' || ch == '-' || ch == '_' || ch == '.'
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
        private const val DET_TILE_MAX_SIDE = 1088
        private const val DET_THRESH = 0.30f
        private const val DET_BOX_THRESH = 0.52f
        private const val DET_UNCLIP_RATIO = 1.60f

        private const val REC_HEIGHT = 48
        private const val REC_MIN_WIDTH = 320
        private const val REC_MAX_WIDTH = 2048
        const val MIN_REC_SCORE = 0.35f

        @Volatile
        private var instance: PaddleOcrEngine? = null

        fun getInstance(context: Context): PaddleOcrEngine {
            return instance ?: synchronized(this) {
                instance ?: PaddleOcrEngine(context).also { instance = it }
            }
        }

        fun isCjkChar(ch: Char): Boolean {
            val code = ch.code
            return (code in 0x4E00..0x9FFF) ||
                (code in 0x3400..0x4DBF) ||
                (code in 0xF900..0xFAFF)
        }

        fun isAsciiLetter(ch: Char): Boolean {
            return (ch in 'a'..'z') || (ch in 'A'..'Z')
        }

        fun isAsciiAlphaNum(ch: Char): Boolean {
            return isAsciiLetter(ch) || (ch in '0'..'9')
        }

        /**
         * Inserts a clean single ASCII space between adjacent Chinese (CJK) and English text,
         * preserving line breaks and avoiding duplicate spaces or breaking pure Chinese+digit counts (e.g. "2026年").
         */
        fun formatCjkLatinSpacing(text: String): String {
            if (text.length < 2) return text
            val sb = StringBuilder(text.length + 8)
            for (i in text.indices) {
                val curr = text[i]
                if (i > 0) {
                    val prev = text[i - 1]
                    if (prev != '\n' && curr != '\n' && !prev.isWhitespace() && !curr.isWhitespace()) {
                        val cjkToEng = isCjkChar(prev) && (
                            isAsciiLetter(curr) || (curr.isDigit() && forwardTokenHasAsciiLetter(text, i))
                            )
                        val engToCjk = isCjkChar(curr) && (
                            isAsciiLetter(prev) || (prev.isDigit() && backwardTokenHasAsciiLetter(text, i - 1))
                            )
                        if (cjkToEng || engToCjk) {
                            sb.append(' ')
                        }
                    }
                }
                sb.append(curr)
            }
            return sb.toString()
        }

        private fun backwardTokenHasAsciiLetter(s: String, endIdx: Int): Boolean {
            var j = endIdx
            while (j >= 0 && (isAsciiAlphaNum(s[j]) || s[j] == '-' || s[j] == '_' || s[j] == '.')) {
                if (isAsciiLetter(s[j])) return true
                j--
            }
            return false
        }

        private fun forwardTokenHasAsciiLetter(s: String, startIdx: Int): Boolean {
            var j = startIdx
            while (j < s.length && (isAsciiAlphaNum(s[j]) || s[j] == '-' || s[j] == '_' || s[j] == '.')) {
                if (isAsciiLetter(s[j])) return true
                j++
            }
            return false
        }
    }
}
