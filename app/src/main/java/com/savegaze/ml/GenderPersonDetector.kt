package com.savegaze.ml

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.savegaze.util.isPortraitLetterboxed
import com.savegaze.util.toTopLeftLetterboxFloatBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.exp

/**
 * Dedicated fast YOLOv4-tiny person & gender detector converted from Porda AI (`pordav4x3.onnx`).
 * Class 0 = MALE, Class 1 = FEMALE. Input size: 544 x 320 (top-left letterboxed RGB 0..1).
 */
class GenderPersonDetector(
    context: Context,
    var confidenceThreshold: Float = 0.25f,
    private val iouThreshold: Float = 0.45f
) {
    companion object {
        private const val TAG = "GenderPersonDetector"
        private const val MODEL_FILE = "pordav4x3.onnx"
        private const val INPUT_NAME = "images"
        const val MODEL_WIDTH = 544
        const val MODEL_HEIGHT = 320
        private const val NUM_ANCHORS_PER_HEAD = 3
        private const val NUM_CLASSES = 2
        private const val STRIDE_PER_ANCHOR = 5 + NUM_CLASSES // 7
        private const val SCALE_XY = 1.05f
        private val ANCHORS = arrayOf(
            floatArrayOf(10f, 14f),
            floatArrayOf(23f, 27f),
            floatArrayOf(37f, 58f),
            floatArrayOf(81f, 82f),
            floatArrayOf(135f, 169f),
            floatArrayOf(344f, 319f)
        )
        private val HEAD_MASKS = arrayOf(
            intArrayOf(3, 4, 5), // Head 0: 10x17
            intArrayOf(0, 1, 2)  // Head 1: 20x34
        )
        private val HEAD_NAMES = listOf("conv29_out", "conv36_out")

        private fun sigmoid(x: Float): Float = 1f / (1f + exp(-x))

        /**
         * Decodes a raw YOLOv4-tiny head tensor `[21, gridH, gridW]` back into bitmap coordinates.
         * Exposed internally for unit testing.
         */
        fun decodeHead(
            headTensor: Array<FloatArray>,
            gridH: Int,
            gridW: Int,
            headIndex: Int,
            scaleX: Float,
            scaleY: Float,
            offsetY: Float,
            maxWidth: Float,
            maxHeight: Float,
            threshold: Float,
            offsetX: Float = 0f
        ): List<PersonGenderBox> {
            val mask = HEAD_MASKS[headIndex]
            val candidates = mutableListOf<PersonGenderBox>()
            val offsetBias = 0.5f * (SCALE_XY - 1.0f)

            for (a in 0 until NUM_ANCHORS_PER_HEAD) {
                val baseCh = a * STRIDE_PER_ANCHOR
                val anchorW = ANCHORS[mask[a]][0]
                val anchorH = ANCHORS[mask[a]][1]
                val txRow = headTensor[baseCh]
                val tyRow = headTensor[baseCh + 1]
                val twRow = headTensor[baseCh + 2]
                val thRow = headTensor[baseCh + 3]
                val objRow = headTensor[baseCh + 4]
                val cls0Row = headTensor[baseCh + 5]
                val cls1Row = headTensor[baseCh + 6]

                for (cy in 0 until gridH) {
                    val rowOffset = cy * gridW
                    for (cx in 0 until gridW) {
                        val idx = rowOffset + cx
                        val objScore = sigmoid(objRow[idx])
                        if (objScore < threshold) continue

                        val maleScore = objScore * sigmoid(cls0Row[idx])
                        val femaleScore = objScore * sigmoid(cls1Row[idx])
                        val bestScore: Float
                        val otherScore: Float
                        val gender: PersonGender
                        if (femaleScore >= maleScore) {
                            bestScore = femaleScore
                            otherScore = maleScore
                            gender = PersonGender.FEMALE
                        } else {
                            bestScore = maleScore
                            otherScore = femaleScore
                            gender = PersonGender.MALE
                        }
                        if (bestScore < threshold) continue

                        val bx = (cx + sigmoid(txRow[idx]) * SCALE_XY - offsetBias) / gridW
                        val by = (cy + sigmoid(tyRow[idx]) * SCALE_XY - offsetBias) / gridH
                        val bw = exp(twRow[idx].coerceIn(-10f, 10f)) * anchorW / MODEL_WIDTH
                        val bh = exp(thRow[idx].coerceIn(-10f, 10f)) * anchorH / MODEL_HEIGHT

                        val cxPx = bx * MODEL_WIDTH * scaleX + offsetX
                        val cyPx = by * MODEL_HEIGHT * scaleY + offsetY
                        val wPx = bw * MODEL_WIDTH * scaleX
                        val hPx = bh * MODEL_HEIGHT * scaleY

                        val box = BoundingBox(
                            x1 = (cxPx - wPx / 2f).coerceIn(0f, maxWidth),
                            y1 = (cyPx - hPx / 2f).coerceIn(0f, maxHeight),
                            x2 = (cxPx + wPx / 2f).coerceIn(0f, maxWidth),
                            y2 = (cyPx + hPx / 2f).coerceIn(0f, maxHeight)
                        )
                        if (box.width >= 10f && box.height >= 10f) {
                            candidates.add(PersonGenderBox(gender, bestScore, box, otherScore))
                        }
                    }
                }
            }
            return candidates
        }

        /**
         * Drops vertical side-seam slivers produced when a middle L/R tile slices the edge of a person
         * whose full extent fits inside the partner tile's overlap zone (or yields a narrow vertical strip).
         */
        internal fun isVerticalTileSeamSliver(
            box: BoundingBox,
            tileX: Int,
            tileRight: Int,
            overlapMinX: Float,
            overlapMaxX: Float,
            marginPx: Float = 24f
        ): Boolean {
            val touchesLeftSeam = tileX > 0 && box.x1 <= tileX + marginPx
            val touchesRightSeam = tileX == 0 && box.x2 >= tileRight - marginPx
            if (!touchesLeftSeam && !touchesRightSeam) return false
            val fitsInsidePartnerOverlap = (touchesLeftSeam && box.x2 <= overlapMaxX - 14f) ||
                (touchesRightSeam && box.x1 >= overlapMinX + 14f)
            return fitsInsidePartnerOverlap || box.width < box.height * 0.55f
        }

        /** Applies greedy NMS and suppresses conflicting lower-scoring opposite-gender boxes on the same person. */
        fun applyNms(detections: List<PersonGenderBox>, iouThreshold: Float = 0.45f): List<PersonGenderBox> {
            if (detections.isEmpty()) return emptyList()
            // Prefer full-frame boxes over edge-truncated portrait half-tiles so a chest-cropped tile never discards full-body context.
            val sorted = detections.sortedByDescending {
                val decisive = (it.confidence - it.oppositeConfidence * 0.85f).coerceAtLeast(0.01f)
                if (it.fromCroppedTile) decisive * 0.62f else decisive
            }
            val kept = mutableListOf<PersonGenderBox>()
            for (cand in sorted) {
                var suppressed = false
                for (i in kept.indices) {
                    val existing = kept[i]
                    val iou = cand.box.iou(existing.box)
                    if (existing.gender == cand.gender) {
                        if (iou > iouThreshold) {
                            suppressed = true
                            break
                        }
                    } else {
                        val candInsideExisting = cand.box.centerX in existing.box.x1..existing.box.x2 &&
                            cand.box.centerY in existing.box.y1..existing.box.y2 &&
                            existing.confidence >= cand.confidence * 1.35f
                        if (iou > 0.42f || candInsideExisting) {
                            val isWeakCroppedOppNoise = cand.fromCroppedTile &&
                                !existing.fromCroppedTile &&
                                existing.confidence >= 0.65f &&
                                existing.oppositeConfidence < 0.05f &&
                                (cand.confidence < 0.42f || cand.confidence < cand.oppositeConfidence * 2.0f)
                            if (!isWeakCroppedOppNoise && cand.confidence > existing.oppositeConfidence) {
                                kept[i] = existing.copy(oppositeConfidence = cand.confidence)
                            }
                            suppressed = true
                            break
                        }
                    }
                }
                if (!suppressed) {
                    kept.add(cand)
                }
            }
            return kept
        }
    }

    private val ortEnvironment: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val ortSession: OrtSession
    private val mutex = Mutex()
    private val sessionLock = Any()
    @Volatile private var isClosed = false

    init {
        val modelBytes = context.assets.open(MODEL_FILE).use { it.readBytes() }
        val sessionOptions = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
        }
        ortSession = ortEnvironment.createSession(modelBytes, sessionOptions)
        Log.d(TAG, "PordaV4x3 ONNX model loaded successfully")
    }

    suspend fun detect(
        bitmap: Bitmap,
        includeTiles: Boolean = true,
        extraFocusBand: BoundingBox? = null,
        includeSubBands: Boolean = includeTiles
    ): List<PersonGenderBox> = withContext(Dispatchers.Default) {
        mutex.withLock {
            if (isClosed) return@withContext emptyList()

            val fullW = bitmap.width.toFloat()
            val fullH = bitmap.height.toFloat()
            val aspectRatio = fullH / fullW
            val all = mutableListOf<PersonGenderBox>()

            val isSinglePassPortraitReel = !includeTiles && aspectRatio > 1.35f && fullH > 600f && extraFocusBand == null
            if (isSinglePassPortraitReel) {
                val topY = (fullH * 0.04f).toInt().coerceIn(0, bitmap.height - 1)
                val tileH = (fullH * 0.82f).toInt().coerceAtMost(bitmap.height - topY)
                if (tileH > 32) {
                    try {
                        val tile = Bitmap.createBitmap(bitmap, 0, topY, bitmap.width, tileH)
                        all.addAll(runInference(tile, topY.toFloat(), fullW, fullH))
                        tile.recycle()
                    } catch (e: Exception) {
                        Log.w(TAG, "Reel viewport pass skipped", e)
                    }
                } else {
                    all.addAll(runInference(bitmap, 0f, fullW, fullH))
                }
            } else {
                // 1. Global letterboxed pass
                val globalHits = runInference(bitmap, 0f, fullW, fullH)
                if (includeTiles && aspectRatio > 1.35f && fullH > 600f) {
                    all.addAll(globalHits.filter { it.box.width >= fullW * 0.45f || it.box.height >= fullH * 0.35f })
                } else {
                    all.addAll(globalHits)
                }

                // 2. Portrait mobile halves (56% overlapping strips) + middle-band L/R sub-tiles for multi-card feeds/grids
                if (includeTiles && aspectRatio > 1.35f && fullH > 600f) {
                    val stripH = (fullH * 0.56f).toInt().coerceAtLeast(1)
                    val offsets = intArrayOf(
                        0,
                        (fullH * 0.44f).toInt()
                    )
                    for (yOff in offsets) {
                        val safeH = minOf(stripH, bitmap.height - yOff)
                        if (safeH <= 32) continue
                        try {
                            val tile = Bitmap.createBitmap(bitmap, 0, yOff, bitmap.width, safeH)
                            val tileBottom = (yOff + safeH).toFloat()
                            val tileHits = runInference(tile, yOff.toFloat(), fullW, fullH).mapNotNull { pb ->
                                val touchesCutSeam = (yOff == 0 && pb.box.y2 >= tileBottom - 16f) ||
                                    (yOff > 0 && pb.box.y1 <= yOff + 16f)
                                if (touchesCutSeam && pb.box.height < pb.box.width * 0.55f) {
                                    null
                                } else if (touchesCutSeam) {
                                    pb.copy(fromCroppedTile = true)
                                } else {
                                    pb
                                }
                            }
                            all.addAll(tileHits)
                            tile.recycle()
                        } catch (e: Exception) {
                            Log.w(TAG, "Portrait tile skipped at y=$yOff", e)
                        }
                    }
                    if (includeSubBands && fullW > 600f) {
                        val subW = (fullW * 0.58f).toInt().coerceAtLeast(1)
                        val overlapMinX = fullW * 0.42f
                        val overlapMaxX = subW.toFloat()
                        val xOffsets = intArrayOf(0, (fullW * 0.42f).toInt().coerceIn(0, bitmap.width - 1))
                        val yFracs = floatArrayOf(0.12f, 0.50f)
                        for (yFrac in yFracs) {
                            val bandY = (fullH * yFrac).toInt().coerceIn(0, bitmap.height - 1)
                            val bandH = (fullH * 0.40f).toInt().coerceAtMost(bitmap.height - bandY)
                            if (bandH <= 32) continue
                            for (xOff in xOffsets) {
                                val safeW = minOf(subW, bitmap.width - xOff)
                                if (safeW <= 32) continue
                                try {
                                    val sub = Bitmap.createBitmap(bitmap, xOff, bandY, safeW, bandH)
                                    val subRight = (xOff + safeW).toFloat()
                                    val subBottom = (bandY + bandH).toFloat()
                                    val subHits = runInference(sub, bandY.toFloat(), fullW, fullH, xOff.toFloat()).mapNotNull { pb ->
                                        if (isVerticalTileSeamSliver(pb.box, xOff, xOff + safeW, overlapMinX, overlapMaxX)) {
                                            return@mapNotNull null
                                        }
                                        val touchesCutSeam = (bandY > 0 && pb.box.y1 <= bandY + 24f) ||
                                            (subBottom < fullH - 16f && pb.box.y2 >= subBottom - 24f) ||
                                            (xOff == 0 && pb.box.x2 >= subRight - 24f) ||
                                            (xOff > 0 && pb.box.x1 <= xOff + 24f)
                                        if (touchesCutSeam && pb.box.height < pb.box.width * 0.55f) {
                                            null
                                        } else if (touchesCutSeam) {
                                            pb.copy(fromCroppedTile = true)
                                        } else {
                                            pb
                                        }
                                    }
                                    all.addAll(subHits)
                                    sub.recycle()
                                } catch (e: Exception) {
                                    Log.w(TAG, "Sub-band L/R tile skipped at x=$xOff,y=$bandY", e)
                                }
                            }
                        }
                    }
                }
            }

            if (extraFocusBand != null && extraFocusBand.height < fullH * 0.90f) {
                val bx = extraFocusBand.x1.toInt().coerceIn(0, (bitmap.width - 1).coerceAtLeast(0))
                val by = extraFocusBand.y1.toInt().coerceIn(0, (bitmap.height - 1).coerceAtLeast(0))
                val bw = extraFocusBand.x2.toInt().coerceIn(bx, bitmap.width) - bx
                val bh = extraFocusBand.y2.toInt().coerceIn(by, bitmap.height) - by
                if (bw > 32 && bh > 32) {
                    try {
                        val bandTile = Bitmap.createBitmap(bitmap, bx, by, bw, bh)
                        all.addAll(runInference(bandTile, by.toFloat(), fullW, fullH, bx.toFloat()))
                        bandTile.recycle()
                    } catch (e: Exception) {
                        Log.w(TAG, "Focus band tile skipped at y=$by", e)
                    }
                }
            }

            applyNms(all, iouThreshold)
        }
    }

    private fun runInference(
        tile: Bitmap,
        offsetY: Float,
        fullW: Float,
        fullH: Float,
        offsetX: Float = 0f
    ): List<PersonGenderBox> {
        if (isClosed) return emptyList()
        val (floatBuffer, scaleX, scaleY) = tile.toTopLeftLetterboxFloatBuffer(MODEL_WIDTH, MODEL_HEIGHT)
        val shape = longArrayOf(1, 3, MODEL_HEIGHT.toLong(), MODEL_WIDTH.toLong())
        return synchronized(sessionLock) {
            if (isClosed) return@synchronized emptyList()
            var inputTensor: OnnxTensor? = null
            var results: OrtSession.Result? = null
            try {
                inputTensor = OnnxTensor.createTensor(ortEnvironment, floatBuffer, shape)
                results = ortSession.run(mapOf(INPUT_NAME to inputTensor))
                val parsed = mutableListOf<PersonGenderBox>()

                HEAD_NAMES.forEachIndexed { headIndex, outputName ->
                    val tensorOpt = results.get(outputName)
                    if (tensorOpt.isPresent) {
                        @Suppress("UNCHECKED_CAST")
                        val raw = (tensorOpt.get().value as Array<Array<Array<FloatArray>>>)[0]
                        val gridH = raw[0].size
                        val gridW = raw[0][0].size
                        val flattened = Array(raw.size) { c ->
                            val flat = FloatArray(gridH * gridW)
                            for (y in 0 until gridH) {
                                System.arraycopy(raw[c][y], 0, flat, y * gridW, gridW)
                            }
                            flat
                        }
                        parsed.addAll(
                            decodeHead(
                                headTensor = flattened,
                                gridH = gridH,
                                gridW = gridW,
                                headIndex = headIndex,
                                scaleX = scaleX,
                                scaleY = scaleY,
                                offsetY = offsetY,
                                maxWidth = fullW,
                                maxHeight = fullH,
                                threshold = confidenceThreshold,
                                offsetX = offsetX
                            )
                        )
                    }
                }
                parsed
            } catch (e: Exception) {
                Log.e(TAG, "PordaV4x3 inference failed", e)
                emptyList()
            } finally {
                try { results?.close() } catch (_: Exception) {}
                try { inputTensor?.close() } catch (_: Exception) {}
            }
        }
    }

    fun close() {
        if (isClosed) return
        isClosed = true
        Thread({
            synchronized(sessionLock) {
                try {
                    ortSession.close()
                } catch (e: Exception) {
                    Log.e(TAG, "Error closing GenderPersonDetector session", e)
                }
            }
        }, "GenderPersonClose").apply { isDaemon = true }.start()
    }
}
