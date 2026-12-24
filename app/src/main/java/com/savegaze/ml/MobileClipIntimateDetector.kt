package com.savegaze.ml

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.savegaze.util.toFloatBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class ClipIntimateScore(
    val intimateProb: Float,
    val margin: Float,
    val maxPosSim: Float,
    val maxNegSim: Float,
    val nakedCoupleSim: Float = 0f,
    val nakedCoupleMargin: Float = -1f
)

/**
 * Pure cosine-similarity & softmax scoring engine for MobileCLIP2-S0 prompt matching.
 */
object MobileClipIntimateRules {

    fun hasVisualContent(lumas: FloatArray): Boolean {
        if (lumas.isEmpty()) return false
        var sum = 0.0
        for (l in lumas) sum += l
        val mean = sum / lumas.size
        if (mean < 6.5) return false
        var varSum = 0.0
        for (l in lumas) {
            val d = l - mean
            varSum += d * d
        }
        val stdDev = sqrt(varSum / lumas.size)
        return stdDev >= 5.0
    }

    fun score(
        imageEmbedding: FloatArray,
        promptEmbeddings: Array<FloatArray>,
        positiveCount: Int,
        logitScale: Float = 55f
    ): ClipIntimateScore {
        if (promptEmbeddings.isEmpty() || positiveCount <= 0 || positiveCount >= promptEmbeddings.size) {
            return ClipIntimateScore(0f, 0f, 0f, 0f)
        }
        var normSq = 0f
        for (v in imageEmbedding) normSq += v * v
        val invNorm = if (normSq > 1e-8f) 1f / sqrt(normSq) else 1f

        val sims = FloatArray(promptEmbeddings.size)
        var maxPos = Float.NEGATIVE_INFINITY
        var maxNeg = Float.NEGATIVE_INFINITY
        var maxAll = Float.NEGATIVE_INFINITY

        for (i in promptEmbeddings.indices) {
            val p = promptEmbeddings[i]
            val len = min(imageEmbedding.size, p.size)
            var dot = 0f
            for (k in 0 until len) {
                dot += (imageEmbedding[k] * invNorm) * p[k]
            }
            sims[i] = dot
            if (dot > maxAll) maxAll = dot
            if (i < positiveCount) {
                if (dot > maxPos) maxPos = dot
            } else {
                if (dot > maxNeg) maxNeg = dot
            }
        }

        var sumPosExp = 0.0
        var sumNegExp = 0.0
        for (i in sims.indices) {
            val e = exp(((sims[i] - maxAll) * logitScale).toDouble().coerceIn(-40.0, 40.0))
            if (i < positiveCount) sumPosExp += e else sumNegExp += e
        }
        val total = sumPosExp + sumNegExp
        val prob = if (total > 0.0) (sumPosExp / total).toFloat() else 0f
        // Prompt indices 3 and 5 correspond to explicit naked couple intimacy in clip_intimate_prompts.json
        val nakedCoupleSim = if (positiveCount >= 6) max(sims[3], sims[5]) else 0f
        val nakedCoupleMargin = if (positiveCount >= 6) (nakedCoupleSim - maxNeg) else -1f

        return ClipIntimateScore(
            intimateProb = prob,
            margin = maxPos - maxNeg,
            maxPosSim = maxPos,
            maxNegSim = maxNeg,
            nakedCoupleSim = nakedCoupleSim,
            nakedCoupleMargin = nakedCoupleMargin
        )
    }
}

/**
 * On-device MobileCLIP2-S0 vision encoder (`mobileclip_vision_q.onnx`) using precomputed
 * text prompt embeddings (`clip_intimate_prompts.json`) to detect clothed kissing,
 * embracing, and bed scenes in widescreen movies (Nuvio, Stremio, CloudStream, etc.).
 * Evaluated asynchronously in background so it adds zero latency to real-time blurring.
 */
class MobileClipIntimateDetector(context: Context) {

    companion object {
        private const val TAG = "MobileClipDetector"
        private const val VISION_MODEL_FILE = "mobileclip_vision.onnx"
        private const val PROMPTS_FILE = "clip_intimate_prompts.json"
        private const val INPUT_SIZE = 256
    }

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val mutex = Mutex()
    private val sessionLock = Any()
    @Volatile private var isClosed = false
    private val promptEmbeddings: Array<FloatArray>
    private val positiveCount: Int

    init {
        val jsonStr = context.assets.open(PROMPTS_FILE).bufferedReader().use { it.readText() }
        val root = JSONObject(jsonStr)
        positiveCount = root.getInt("positive_count")
        val embArray = root.getJSONArray("embeddings")
        promptEmbeddings = Array(embArray.length()) { r ->
            val row = embArray.getJSONArray(r)
            FloatArray(row.length()) { c -> row.getDouble(c).toFloat() }
        }

        val modelBytes = context.assets.open(VISION_MODEL_FILE).use { it.readBytes() }
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        session = env.createSession(modelBytes, opts)
        Log.i(TAG, "MobileCLIP FP32 vision loaded (${promptEmbeddings.size} prompts, positive=$positiveCount)")
    }

    suspend fun classify(bitmap: Bitmap): ClipIntimateScore? = withContext(Dispatchers.Default) {
        if (isClosed) return@withContext null
        try {
            // Center square crop prevents 21:9 widescreen cinema movies from squashing or including black letterbox bars
            val cropSize = min(bitmap.width, bitmap.height).coerceAtLeast(1)
            val cropX = ((bitmap.width - cropSize) / 2).coerceAtLeast(0)
            val cropY = ((bitmap.height - cropSize) / 2).coerceAtLeast(0)
            val centerSquare = if (bitmap.width == bitmap.height) {
                bitmap
            } else {
                Bitmap.createBitmap(bitmap, cropX, cropY, cropSize, cropSize)
            }
            val meanLuma = computeVisualLuma(centerSquare) ?: run {
                if (centerSquare !== bitmap) centerSquare.recycle()
                return@withContext ClipIntimateScore(0f, -0.2f, 0f, 0.2f)
            }
            val darkGain = if (meanLuma in 12f..62f) (75f / meanLuma).coerceIn(1.0f, 1.85f) else 1.0f
            val buffer = if (darkGain > 1.05f) {
                centerSquare.toBoostedFloatBuffer(INPUT_SIZE, INPUT_SIZE, darkGain)
            } else {
                centerSquare.toFloatBuffer(INPUT_SIZE, INPUT_SIZE)
            }
            if (centerSquare !== bitmap) {
                centerSquare.recycle()
            }

            val shape = longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
            val embedding = mutex.withLock {
                synchronized(sessionLock) {
                    if (isClosed) return@synchronized null
                    var tensor: OnnxTensor? = null
                    var out: OrtSession.Result? = null
                    try {
                        val inputName = session.inputNames.firstOrNull() ?: "pixel_values"
                        tensor = OnnxTensor.createTensor(env, buffer, shape)
                        out = session.run(mapOf(inputName to tensor))
                        val arr = out[0].value as? Array<*> ?: return@synchronized null
                        arr.firstOrNull() as? FloatArray
                    } finally {
                        try { out?.close() } catch (_: Exception) {}
                        try { tensor?.close() } catch (_: Exception) {}
                    }
                }
            } ?: return@withContext null

            MobileClipIntimateRules.score(embedding, promptEmbeddings, positiveCount)
        } catch (e: Exception) {
            Log.w(TAG, "MobileCLIP inference error", e)
            null
        }
    }

    private fun computeVisualLuma(bmp: Bitmap): Float? {
        val w = bmp.width
        val h = bmp.height
        if (w < 8 || h < 8) return null
        val lumas = FloatArray(256)
        var idx = 0
        var sum = 0f
        for (r in 0 until 16) {
            val y = (r * h / 16).coerceIn(0, h - 1)
            for (c in 0 until 16) {
                val x = (c * w / 16).coerceIn(0, w - 1)
                val px = bmp.getPixel(x, y)
                val red = (px shr 16) and 0xFF
                val green = (px shr 8) and 0xFF
                val blue = px and 0xFF
                val luma = 0.299f * red + 0.587f * green + 0.114f * blue
                lumas[idx++] = luma
                sum += luma
            }
        }
        return if (MobileClipIntimateRules.hasVisualContent(lumas)) sum / lumas.size else null
    }

    private fun Bitmap.toBoostedFloatBuffer(width: Int, height: Int, gain: Float): FloatBuffer {
        val resized = if (this.width == width && this.height == height) {
            this
        } else {
            Bitmap.createScaledBitmap(this, width, height, true)
        }
        val pixels = IntArray(width * height)
        resized.getPixels(pixels, 0, width, 0, 0, width, height)
        if (resized !== this) {
            resized.recycle()
        }
        val channelSize = width * height
        val buf = ByteBuffer.allocateDirect(3 * channelSize * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        val scale = gain / 255f
        for (i in pixels.indices) {
            val px = pixels[i]
            buf.put(i, (((px shr 16) and 0xFF) * scale).coerceIn(0f, 1f))
            buf.put(i + channelSize, (((px shr 8) and 0xFF) * scale).coerceIn(0f, 1f))
            buf.put(i + 2 * channelSize, ((px and 0xFF) * scale).coerceIn(0f, 1f))
        }
        buf.rewind()
        return buf
    }

    fun close() {
        if (isClosed) return
        isClosed = true
        Thread({
            synchronized(sessionLock) {
                try {
                    session.close()
                } catch (e: Exception) {
                    Log.w(TAG, "Error closing MobileCLIP session", e)
                }
            }
        }, "MobileClipClose").apply { isDaemon = true }.start()
    }
}
