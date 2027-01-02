package com.savegaze.util

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import com.savegaze.ml.BoundingBox
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * Resizes the bitmap to [width] x [height] and converts it to a direct CHW float buffer
 * normalized to 0..1 (RGB channel order).
 * Must use allocateDirect with native byte order so ONNX Runtime JNI can access it without SIGSEGV.
 */
fun Bitmap.toFloatBuffer(width: Int, height: Int): FloatBuffer {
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

    val byteBuffer = ByteBuffer.allocateDirect(3 * width * height * 4)
        .order(ByteOrder.nativeOrder())
    val buffer = byteBuffer.asFloatBuffer()
    val channelSize = width * height

    // CHW layout: all R values, then all G values, then all B values
    for (i in pixels.indices) {
        val pixel = pixels[i]
        buffer.put(i, ((pixel shr 16) and 0xFF) / 255f)                    // R
        buffer.put(i + channelSize, ((pixel shr 8) and 0xFF) / 255f)       // G
        buffer.put(i + 2 * channelSize, (pixel and 0xFF) / 255f)           // B
    }

    buffer.rewind()
    return buffer
}

/**
 * Scales this bitmap using top-left aspect-ratio letterbox padding into [netWidth] x [netHeight]
 * matching Darknet YOLOv4-tiny inference preprocessing (RGB, 0..1, bottom/right black pad).
 * Returns the CHW FloatBuffer along with reciprocal scaling factors (tileW/newW, tileH/newH).
 */
fun Bitmap.toTopLeftLetterboxFloatBuffer(
    netWidth: Int,
    netHeight: Int
): Triple<FloatBuffer, Float, Float> {
    val srcW = this.width
    val srcH = this.height
    val scale = minOf(netWidth.toFloat() / srcW, netHeight.toFloat() / srcH)
    val newW = (srcW * scale).toInt().coerceIn(1, netWidth)
    val newH = (srcH * scale).toInt().coerceIn(1, netHeight)

    var cur: Bitmap = this
    while (cur.width >= newW * 2 && cur.height >= newH * 2) {
        val halfW = (cur.width / 2).coerceAtLeast(newW)
        val halfH = (cur.height / 2).coerceAtLeast(newH)
        val next = Bitmap.createScaledBitmap(cur, halfW, halfH, true)
        if (cur !== this && cur !== next) cur.recycle()
        cur = next
    }
    val resized = if (cur.width == newW && cur.height == newH) {
        cur
    } else {
        Bitmap.createScaledBitmap(cur, newW, newH, true).also {
            if (cur !== this && cur !== it) cur.recycle()
        }
    }

    val srcPixels = IntArray(newW * newH)
    resized.getPixels(srcPixels, 0, newW, 0, 0, newW, newH)
    if (resized !== this) {
        resized.recycle()
    }

    val channelSize = netWidth * netHeight
    val byteBuffer = ByteBuffer.allocateDirect(3 * channelSize * 4)
        .order(ByteOrder.nativeOrder())
    val buffer = byteBuffer.asFloatBuffer()
    // Direct buffers are zero-initialized so black bottom/right padding is already 0f.
    for (y in 0 until newH) {
        val srcRow = y * newW
        val dstRow = y * netWidth
        for (x in 0 until newW) {
            val pixel = srcPixels[srcRow + x]
            val dstIdx = dstRow + x
            buffer.put(dstIdx, ((pixel shr 16) and 0xFF) / 255f)
            buffer.put(dstIdx + channelSize, ((pixel shr 8) and 0xFF) / 255f)
            buffer.put(dstIdx + 2 * channelSize, (pixel and 0xFF) / 255f)
        }
    }

    buffer.rewind()
    return Triple(buffer, srcW.toFloat() / newW.toFloat(), srcH.toFloat() / newH.toFloat())
}

/**
 * Creates a batched direct CHW float buffer for a list of bitmaps.
 * Shape: [bitmaps.size, 3, width, height]
 * Normalized to 0..1 (RGB channel order).
 */
fun List<Bitmap>.toBatchedFloatBuffer(width: Int, height: Int): FloatBuffer {
    val batchSize = this.size
    val channelSize = width * height
    val imageSize = 3 * channelSize
    val byteBuffer = ByteBuffer.allocateDirect(batchSize * imageSize * 4)
        .order(ByteOrder.nativeOrder())
    val buffer = byteBuffer.asFloatBuffer()
    val pixels = IntArray(width * height)

    for (b in indices) {
        val src = this[b]
        val resized = if (src.width == width && src.height == height) {
            src
        } else {
            Bitmap.createScaledBitmap(src, width, height, true)
        }
        resized.getPixels(pixels, 0, width, 0, 0, width, height)
        if (resized !== src) {
            resized.recycle()
        }

        val batchOffset = b * imageSize
        for (i in pixels.indices) {
            val pixel = pixels[i]
            buffer.put(batchOffset + i, ((pixel shr 16) and 0xFF) / 255f)                    // R
            buffer.put(batchOffset + i + channelSize, ((pixel shr 8) and 0xFF) / 255f)       // G
            buffer.put(batchOffset + i + 2 * channelSize, (pixel and 0xFF) / 255f)           // B
        }
    }

    buffer.rewind()
    return buffer
}

/**
 * Creates a copy of this bitmap with the specified [regions] blurred.
 * Uses a CPU-based stack blur (box blur approximation) since RenderScript is deprecated.
 */
fun Bitmap.applyBlur(regions: List<BoundingBox>, blurRadius: Int = 25): Bitmap {
    if (regions.isEmpty()) return this.copy(this.config ?: Bitmap.Config.ARGB_8888, false)

    val result = this.copy(this.config ?: Bitmap.Config.ARGB_8888, true)
    val bitmapWidth = result.width
    val bitmapHeight = result.height

    for (region in regions) {
        // Clamp region to bitmap bounds
        val rx1 = max(0, region.x1.toInt())
        val ry1 = max(0, region.y1.toInt())
        val rx2 = min(bitmapWidth, region.x2.toInt())
        val ry2 = min(bitmapHeight, region.y2.toInt())

        val regionWidth = rx2 - rx1
        val regionHeight = ry2 - ry1

        if (regionWidth <= 0 || regionHeight <= 0) continue

        // Extract the region pixels
        val regionPixels = IntArray(regionWidth * regionHeight)
        result.getPixels(regionPixels, 0, regionWidth, rx1, ry1, regionWidth, regionHeight)

        // Apply stack blur
        val effectiveRadius = min(blurRadius, min(regionWidth, regionHeight) / 2)
        if (effectiveRadius > 0) {
            stackBlur(regionPixels, regionWidth, regionHeight, effectiveRadius)
        }

        // Write blurred pixels back
        result.setPixels(regionPixels, 0, regionWidth, rx1, ry1, regionWidth, regionHeight)
    }

    return result
}

/**
 * CPU-based stack blur implementation.
 * Two-pass (horizontal then vertical) box blur applied [radius] times effectively.
 * Uses the stack blur algorithm by Mario Klingemann for good quality at reasonable speed.
 */
fun stackBlur(pixels: IntArray, width: Int, height: Int, radius: Int) {
    if (radius <= 0) return

    val div = 2 * radius + 1
    val divSum = (radius + 1) * (radius + 1)

    val r = IntArray(width * height)
    val g = IntArray(width * height)
    val b = IntArray(width * height)

    val vMin = IntArray(max(width, height))
    val vMax = IntArray(max(width, height))

    val dv = IntArray(256 * divSum)
    for (i in dv.indices) {
        dv[i] = i / divSum
    }

    // Horizontal pass
    for (y in 0 until height) {
        var rSum = 0
        var gSum = 0
        var bSum = 0

        // Pre-compute sum for the initial window
        for (i in -radius..radius) {
            val x = i.coerceIn(0, width - 1)
            val pixel = pixels[y * width + x]
            val weight = radius + 1 - kotlin.math.abs(i)
            rSum += ((pixel shr 16) and 0xFF) * weight
            gSum += ((pixel shr 8) and 0xFF) * weight
            bSum += (pixel and 0xFF) * weight
        }

        for (x in 0 until width) {
            r[y * width + x] = dv[min(rSum, dv.size - 1).coerceAtLeast(0)]
            g[y * width + x] = dv[min(gSum, dv.size - 1).coerceAtLeast(0)]
            b[y * width + x] = dv[min(bSum, dv.size - 1).coerceAtLeast(0)]

            val nextIdx = min(x + radius + 1, width - 1)
            val prevIdx = max(x - radius, 0)
            val nextPixel = pixels[y * width + nextIdx]
            val prevPixel = pixels[y * width + prevIdx]

            rSum += ((nextPixel shr 16) and 0xFF) - ((prevPixel shr 16) and 0xFF)
            gSum += ((nextPixel shr 8) and 0xFF) - ((prevPixel shr 8) and 0xFF)
            bSum += (nextPixel and 0xFF) - (prevPixel and 0xFF)
        }
    }

    // Write intermediate result back to pixels for the vertical pass
    for (i in pixels.indices) {
        pixels[i] = (0xFF shl 24) or
                (r[i].coerceIn(0, 255) shl 16) or
                (g[i].coerceIn(0, 255) shl 8) or
                b[i].coerceIn(0, 255)
    }

    // Vertical pass
    for (x in 0 until width) {
        var rSum = 0
        var gSum = 0
        var bSum = 0

        for (i in -radius..radius) {
            val y = i.coerceIn(0, height - 1)
            val pixel = pixels[y * width + x]
            val weight = radius + 1 - kotlin.math.abs(i)
            rSum += ((pixel shr 16) and 0xFF) * weight
            gSum += ((pixel shr 8) and 0xFF) * weight
            bSum += (pixel and 0xFF) * weight
        }

        for (y in 0 until height) {
            r[y * width + x] = dv[min(rSum, dv.size - 1).coerceAtLeast(0)]
            g[y * width + x] = dv[min(gSum, dv.size - 1).coerceAtLeast(0)]
            b[y * width + x] = dv[min(bSum, dv.size - 1).coerceAtLeast(0)]

            val nextIdx = min(y + radius + 1, height - 1)
            val prevIdx = max(y - radius, 0)
            val nextPixel = pixels[nextIdx * width + x]
            val prevPixel = pixels[prevIdx * width + x]

            rSum += ((nextPixel shr 16) and 0xFF) - ((prevPixel shr 16) and 0xFF)
            gSum += ((nextPixel shr 8) and 0xFF) - ((prevPixel shr 8) and 0xFF)
            bSum += (nextPixel and 0xFF) - (prevPixel and 0xFF)
        }
    }

    // Write final result
    for (i in pixels.indices) {
        pixels[i] = (0xFF shl 24) or
                (r[i].coerceIn(0, 255) shl 16) or
                (g[i].coerceIn(0, 255) shl 8) or
                b[i].coerceIn(0, 255)
    }
}

private fun isRedOnionPixel(r: Int, g: Int, b: Int): Boolean =
    (r in 110..220) && (g in 20..85) && (b in 20..95) && ((r - g) > 65)

private fun isWarmOrDeepSkinPixel(r: Int, g: Int, b: Int): Boolean {
    if (isRedOnionPixel(r, g, b)) return false
    val maxC = maxOf(r, g, b)
    val minC = minOf(r, g, b)
    val chroma = maxC - minC
    if (chroma < 8) return false

    val cb = (-0.1687f * r - 0.3313f * g + 0.5000f * b + 128f).toInt()
    val cr = (0.5000f * r - 0.4187f * g - 0.0813f * b + 128f).toInt()

    // 1. Standard warm + golden stage-lit human skin cluster (rejects burgundy/magenta/gingham fabrics where B exceeds G)
    val isWarmSkin = (r > 32 && g > 20 && b > 14) &&
        chroma >= 14 &&
        (r > g && r > b && (r - g) >= 6 && b <= g + 3 && !(g < 70 && b > g)) &&
        (cb in 70..130) &&
        (cr in 132..188) &&
        (cr <= 176 || (r > 90 && (r - g) >= 16 && (r - b) >= 28))

    // 1b. Soft pink/cool stage-lit human skin cluster (rejects gray, white, blue, purple, and red-white gingham cloth)
    val isSoftPinkSkin = (r > 100 && g > 70 && b > 70) &&
        chroma >= 14 &&
        (r >= g + 12 && r >= b + 8 && b <= g + 1) &&
        (cb in 116..130) &&
        (cr in 134..172)

    // 2. Deep melanin / low-light skin cluster (indoor mirror / dim ambient lighting)
    val isDeepSkin = (r in 24..75 && g in 14..55 && b in 10..45) &&
        chroma >= 13 &&
        (r > g && r > b && (r - g) >= 6 && (r - b) >= 12 && b <= g + 2 && r >= b * 1.28f) &&
        (cb in 78..128) &&
        (cr in 134..176)

    return isWarmSkin || isSoftPinkSkin || isDeepSkin
}

private fun isHumanSkinPixel(r: Int, g: Int, b: Int): Boolean {
    if (isWarmOrDeepSkinPixel(r, g, b)) return true
    if (isRedOnionPixel(r, g, b)) return false
    val maxC = maxOf(r, g, b)
    val minC = minOf(r, g, b)
    val chroma = maxC - minC
    // Reject neutral grays, white walls, silver furniture, and dark shadows
    if (chroma < 14) return false

    val cb = (-0.1687f * r - 0.3313f * g + 0.5000f * b + 128f).toInt()
    val cr = (0.5000f * r - 0.4187f * g - 0.0813f * b + 128f).toInt()

    // 3. Cool / neon / ambient lit human skin (rejects navy, indigo, blue, lavender, and crimson fabrics)
    return (r > 40 && g > 28 && b > 24) &&
        (cb in 84..132) &&
        (cr in 130..168) &&
        (r >= g * 0.90f) &&
        (b <= r + 8) &&
        (b <= g + 4) &&
        !(g > r + 8 && g > b + 8) &&
        !(r < 95 && chroma < 22 && cr < 137)
}

/**
 * Pure JVM-testable rules for male mustache/beard correction on ambiguous FACE_FEMALE boxes
 * and face-calibrated female neck-to-ankle exposure detection.
 */
object ExposureAndFacialHairRules {
    fun hasLikelyMaleFacialHair(
        faceConfidence: Float,
        mustacheHairRatio: Float,
        beardHairRatio: Float
    ): Boolean {
        return (faceConfidence < 0.65f && mustacheHairRatio >= 0.14f && beardHairRatio >= 0.08f) ||
            (faceConfidence < 0.72f && beardHairRatio >= 0.36f && mustacheHairRatio >= 0.06f) ||
            (faceConfidence < 0.75f && mustacheHairRatio >= 0.24f && beardHairRatio >= 0.04f) ||
            (faceConfidence < 0.75f && beardHairRatio >= 0.28f && mustacheHairRatio >= 0.10f) ||
            (faceConfidence < 0.86f && beardHairRatio >= 0.28f && mustacheHairRatio >= 0.12f) ||
            (faceConfidence < 0.86f && mustacheHairRatio >= 0.32f && beardHairRatio >= 0.18f)
    }

    fun isWashedOutWatermarkFace(p05Luma: Float, p90Luma: Float, p10Luma: Float = 0f): Boolean =
        (p05Luma > 110f && (p90Luma - p05Luma) < 85f) ||
            (p10Luma > 150f && (p90Luma - p10Luma) < 65f)

    fun isValidFaceToPersonAnatomy(
        faceBox: BoundingBox,
        personBox: BoundingBox?,
        splitSeamY: Float? = null
    ): Boolean {
        if (personBox == null) return true
        val fh = maxOf(faceBox.height, 1f)
        val fw = maxOf(faceBox.width, 1f)
        val ph = maxOf(personBox.height, 1f)
        val pw = maxOf(personBox.width, 1f)
        val torsoBelow = personBox.y2 - faceBox.y2
        val startsAtSplitSeam = splitSeamY != null && kotlin.math.abs(personBox.y1 - splitSeamY) <= 36f
        val isWidePanelPortrait = pw >= fw * 2.95f && torsoBelow >= fh * 0.80f
        val hasSubstantialTorsoBelow = torsoBelow >= fh * 1.40f || (startsAtSplitSeam && torsoBelow >= fh * 0.80f) || isWidePanelPortrait
        val maxTopGap = if (hasSubstantialTorsoBelow) maxOf(fh * 0.96f, ph * 0.34f) else maxOf(fh * 0.72f, ph * 0.24f)
        if ((faceBox.y1 - personBox.y1) > maxTopGap) return false
        if (torsoBelow < fh * 0.55f) return false
        val topGapAbovePerson = personBox.y1 - faceBox.y2
        if (topGapAbovePerson > minOf(fh * 0.45f, pw * 0.35f)) return false
        if (topGapAbovePerson > 0f && fw > pw * 0.72f) return false
        return true
    }

    fun isRealHumanSkinFaceMetrics(
        warmOrStageSkinFrac: Float,
        surroundingChromaticFrac: Float
    ): Boolean = warmOrStageSkinFrac >= 0.22f || surroundingChromaticFrac < 0.08f

    fun discountBackgroundMatchedShoulder(shoulderRatio: Float, bgSideRatio: Float): Float =
        if (bgSideRatio >= 0.32f && shoulderRatio <= bgSideRatio + 0.16f) 0f else shoulderRatio

    fun isFemaleExposedNeckToAnkle(
        neckRatio: Float,
        vneckRatio: Float,
        deepVneckRatio: Float,
        shoulderRatio: Float,
        legsRatio: Float,
        minShoulderRatio: Float = 0f,
        bgSkinFrac: Float = 0f,
        ignoreCollarOnly: Boolean = false
    ): Boolean {
        val legsMin = if (bgSkinFrac >= 0.45f) 0.32f else 0.18f
        val collarExposed = !ignoreCollarOnly && (
            (neckRatio >= 0.22f && ((vneckRatio >= 0.34f && deepVneckRatio >= 0.14f) || vneckRatio >= 0.50f)) ||
                (neckRatio >= 0.12f && vneckRatio >= 0.55f && deepVneckRatio >= 0.45f)
            )
        return collarExposed ||
            (vneckRatio >= 0.32f && deepVneckRatio >= 0.45f && shoulderRatio >= 0.16f) ||
            (shoulderRatio >= 0.34f && (neckRatio >= 0.06f || vneckRatio >= 0.14f || minShoulderRatio >= 0.24f)) ||
            legsRatio >= legsMin
    }

    fun isMonochromeMetrics(chromaFrac: Float, totalMidtones: Int): Boolean =
        totalMidtones >= 10 && chromaFrac < 0.08f

    fun isHeadlessFemaleBackOrBodyExposed(
        upperBackFrac: Float,
        lowerBackFrac: Float,
        shoulderSpanFrac: Float,
        legsFrac: Float,
        bgSkinFrac: Float = 0f,
        centerCoreFrac: Float = upperBackFrac,
        isWaistUpBox: Boolean = false
    ): Boolean {
        val highSkinBg = bgSkinFrac >= 0.45f
        if (isWaistUpBox && lowerBackFrac < 0.14f && legsFrac < 0.18f) return false
        val hasPonytailSplitBareBack = !highSkinBg && centerCoreFrac >= 0.12f && shoulderSpanFrac >= 0.30f && lowerBackFrac >= 0.18f
        if (centerCoreFrac < 0.18f && !(!highSkinBg && legsFrac >= 0.24f) && !hasPonytailSplitBareBack) return false
        val upperMin = when {
            bgSkinFrac >= 0.65f -> 0.60f
            highSkinBg -> 0.42f
            else -> 0.26f
        }
        val lowerMin = when {
            bgSkinFrac >= 0.65f -> 0.62f
            highSkinBg -> 0.44f
            else -> 0.30f
        }
        return upperBackFrac >= upperMin ||
            (!highSkinBg && upperBackFrac >= 0.16f && (lowerBackFrac >= 0.20f || shoulderSpanFrac >= 0.26f)) ||
            hasPonytailSplitBareBack ||
            lowerBackFrac >= lowerMin ||
            (!highSkinBg && legsFrac >= 0.24f)
    }

    fun isLikelyNonHumanDoughFace(
        faceConfidence: Float,
        faceFlatRatio: Float,
        medCr: Float,
        crStd: Float,
        medRG: Float,
        medGB: Float
    ): Boolean =
        (faceConfidence < 0.65f && faceFlatRatio >= 0.42f) ||
            (faceConfidence < 0.72f && crStd < 3.8f && medCr < 147.5f && medRG < medGB * 0.85f)

    fun isUniformYellowishDoughBody(
        warmSkinFrac: Float,
        medCr: Float,
        crStd: Float,
        medRG: Float,
        medGB: Float
    ): Boolean = (warmSkinFrac >= 0.55f && crStd < 4.8f && medCr < 147.0f && medRG < medGB * 0.82f) ||
        (warmSkinFrac >= 0.50f && medCr < 139.5f && medRG < medGB * 0.95f) ||
        (warmSkinFrac >= 0.84f && crStd < 11.5f && medCr < 148.0f && medRG <= medGB)

    fun isClosedShirtOrMasculineClothedPecMetrics(
        chestCoreSkinFrac: Float,
        centerMidriffSkinFrac: Float,
        hasLowerOrMidriffCue: Boolean
    ): Boolean = !hasLowerOrMidriffCue &&
        chestCoreSkinFrac < 0.065f &&
        centerMidriffSkinFrac < 0.14f

    fun isBareMasculinePecMetrics(
        widthToHeight: Float,
        pecSurfaceFrac: Float,
        hasAbdomenContinuity: Boolean,
        underFoldRatio: Float,
        abdomenLumaDiff: Float,
        sternumRatio: Float?,
        hasMaleOrBellySupport: Boolean,
        requireStrictFlat: Boolean = false,
        adjacentChestFlat: Boolean = false
    ): Boolean {
        if (widthToHeight < 0.82f || pecSurfaceFrac < 0.58f) return false
        if (requireStrictFlat) {
            if (sternumRatio == null || widthToHeight < 0.88f || pecSurfaceFrac < 0.82f) return false
            val strictFlatChest = sternumRatio >= 0.92f && underFoldRatio >= 0.90f && pecSurfaceFrac >= 0.85f
            if (!hasAbdomenContinuity && !strictFlatChest) return false
            val minUnderFold = if (
                sternumRatio >= 0.96f && pecSurfaceFrac >= 0.92f &&
                hasAbdomenContinuity && abdomenLumaDiff <= 14f
            ) 0.83f else 0.86f
            return sternumRatio >= 0.90f && underFoldRatio >= minUnderFold &&
                (abdomenLumaDiff <= 28f || !hasAbdomenContinuity)
        }
        if (sternumRatio != null) {
            // Curled dumbbells/arms can hide the abdomen; waive continuity only for a very flat, bright sternum + no under-fold shadow
            val strictFlatChest = sternumRatio >= 0.92f && underFoldRatio >= 0.90f && pecSurfaceFrac >= 0.85f
            if (!hasAbdomenContinuity && !strictFlatChest) return false
            return sternumRatio >= 0.85f && underFoldRatio >= 0.78f &&
                (abdomenLumaDiff <= 38f || !hasAbdomenContinuity)
        }
        if (!hasAbdomenContinuity) return false
        if (hasMaleOrBellySupport && underFoldRatio >= 0.82f && abdomenLumaDiff <= 30f) return true
        return adjacentChestFlat && widthToHeight >= 0.88f && pecSurfaceFrac >= 0.88f &&
            underFoldRatio >= 0.90f && abdomenLumaDiff <= 28f
    }

    fun hasStrongBlueColorCast(
        meanR: Float,
        meanG: Float,
        meanB: Float,
        warmFrac: Float
    ): Boolean = meanB >= 55f && meanB > meanR * 1.35f && (meanB - meanR) >= 30f && warmFrac < 0.12f

    fun matchesFaceCalibratedColorSkin(
        yLuma: Float,
        cb: Float,
        cr: Float,
        gMinusB: Float,
        refY: Float,
        refCb: Float,
        refCr: Float,
        refGB: Float,
        useStageLit: Boolean,
        faceIsWarmNatural: Boolean
    ): Boolean {
        val dy = yLuma - refY
        val chromaDist = kotlin.math.abs(cb - refCb) + kotlin.math.abs(cr - refCr)
        if (chromaDist > 22f) return false
        val isWarmLitPaleCloth = !useStageLit && dy > 12f &&
            (((refCr - cr) > 7f && cr < 147f) || ((refCr - cr) > 4f && cr < 145f))
        if (isWarmLitPaleCloth) return false
        val isYellowishBeigeCloth = !useStageLit && (
            (gMinusB >= refGB + 7f && (refCr - cr) >= 3.5f && cr < 146f) ||
                (gMinusB >= refGB + 9f && (refCr - cr) >= 2.0f && cr < 150f)
            )
        if (isYellowishBeigeCloth) return false
        val isPinkCloth = faceIsWarmNatural &&
            (gMinusB <= minOf(refGB - 5f, 7f)) &&
            (dy > 4f || cb > refCb + 2.5f)
        if (isPinkCloth) return false
        val isTightLitSkin = !useStageLit && chromaDist <= 16f && cr >= 147f && cb <= 114f && (refCr - cr) <= 16f
        val dyMax = when {
            useStageLit -> 46f
            isTightLitSkin -> 62f
            else -> 32f
        }
        return dy in -58f..dyMax
    }

    fun isArmStripBackgroundWall(stripFullHeightFrac: Float): Boolean = stripFullHeightFrac >= 0.28f
}

/**
 * Returns true if the region around [box] is grayscale/black-and-white (chroma < 8% of midtones).
 */
fun Bitmap.isMonochromeRegion(box: BoundingBox): Boolean {
    val bW = this.width
    val bH = this.height
    if (bW < 8 || bH < 8) return false
    val w = maxOf(box.width, 1f)
    val h = maxOf(box.height, 1f)
    val l = (box.x1 - w * 0.25f).toInt().coerceIn(0, bW - 1)
    val t = (box.y1 - h * 0.25f).toInt().coerceIn(0, bH - 1)
    val r = (box.x2 + w * 0.25f).toInt().coerceIn(l + 1, bW)
    val b = (box.y2 + h * 0.25f).toInt().coerceIn(t + 1, bH)
    val sx = maxOf(1, (r - l) / 12)
    val sy = maxOf(1, (b - t) / 12)
    var chromaHits = 0
    var midtones = 0
    var yy = t
    while (yy < b) {
        var xx = l
        while (xx < r) {
            val p = this.getPixel(xx, yy)
            val pr = (p shr 16) and 0xFF
            val pg = (p shr 8) and 0xFF
            val pb = p and 0xFF
            val maxC = maxOf(pr, pg, pb)
            val minC = minOf(pr, pg, pb)
            if (maxC > 18 && minC < 242) {
                midtones++
                if (maxC - minC >= 14) chromaHits++
            }
            xx += sx
        }
        yy += sy
    }
    val chromaFrac = if (midtones > 0) chromaHits.toFloat() / midtones.toFloat() else 0f
    return ExposureAndFacialHairRules.isMonochromeMetrics(chromaFrac, midtones)
}

/**
 * Checks whether an ambiguous FACE_FEMALE box has strong dark, lower-Cr mustache/beard hair
 * relative to its own upper cheeks (separates long-haired mustached/bearded men from women).
 */
fun Bitmap.hasLikelyMaleFacialHair(faceBox: BoundingBox, faceConfidence: Float): Boolean {
    if (faceConfidence >= 0.86f || faceBox.width < 36f || faceBox.height < 36f) return false
    val bW = this.width
    val bH = this.height
    val x1 = faceBox.x1
    val y1 = faceBox.y1
    val fw = faceBox.width
    val fh = faceBox.height

    val ckLeft = (x1 + fw * 0.22f).toInt().coerceIn(0, bW - 1)
    val ckRight = (x1 + fw * 0.78f).toInt().coerceIn(ckLeft + 1, bW)
    val ckTop = (y1 + fh * 0.25f).toInt().coerceIn(0, bH - 1)
    val ckBot = (y1 + fh * 0.52f).toInt().coerceIn(ckTop + 1, bH)
    if (ckRight - ckLeft < 4 || ckBot - ckTop < 4) return false

    val ckStepX = maxOf(1, (ckRight - ckLeft) / 16)
    val ckStepY = maxOf(1, (ckBot - ckTop) / 10)
    val cheekLumas = ArrayList<Float>(160)
    val cheekCrs = ArrayList<Float>(160)
    var cy = ckTop
    while (cy < ckBot) {
        var cx = ckLeft
        while (cx < ckRight) {
            val p = this.getPixel(cx, cy)
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            cheekLumas.add(0.299f * r + 0.587f * g + 0.114f * b)
            cheekCrs.add(0.5000f * r - 0.4187f * g - 0.0813f * b + 128f)
            cx += ckStepX
        }
        cy += ckStepY
    }
    if (cheekLumas.size < 8) return false
    cheekLumas.sort()
    cheekCrs.sort()
    val refY = cheekLumas[((cheekLumas.size - 1) * 0.65f).toInt()]
    val refCr = cheekCrs[cheekCrs.size / 2]
    if (refY < 35f) return false

    fun hairFrac(lFrac: Float, rFrac: Float, tFrac: Float, bFrac: Float): Float {
        val zl = (x1 + fw * lFrac).toInt().coerceIn(0, bW - 1)
        val zr = (x1 + fw * rFrac).toInt().coerceIn(zl + 1, bW)
        val zt = (y1 + fh * tFrac).toInt().coerceIn(0, bH - 1)
        val zb = (y1 + fh * bFrac).toInt().coerceIn(zt + 1, bH)
        if (zr - zl < 4 || zb - zt < 3) return 0f
        val sx = maxOf(1, (zr - zl) / 16)
        val sy = maxOf(1, (zb - zt) / 10)
        var hair = 0
        var total = 0
        var yy = zt
        while (yy < zb) {
            var xx = zl
            while (xx < zr) {
                val p = this.getPixel(xx, yy)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                val cr = 0.5000f * r - 0.4187f * g - 0.0813f * b + 128f
                if (luma < refY * 0.72f && cr < refCr - 4.0f) hair++
                total++
                xx += sx
            }
            yy += sy
        }
        return if (total > 0) hair.toFloat() / total.toFloat() else 0f
    }

    val stHair = hairFrac(0.26f, 0.74f, 0.55f, 0.76f)
    val bdHair = hairFrac(0.24f, 0.76f, 0.72f, 0.98f)
    return ExposureAndFacialHairRules.hasLikelyMaleFacialHair(faceConfidence, stHair, bdHair)
}

private fun isStageLitFaceSkinPixel(r: Int, g: Int, b: Int): Boolean {
    val chroma = maxOf(r, g, b) - minOf(r, g, b)
    if (chroma < 12 || r <= 70 || g <= 45 || b <= 50) return false
    val cb = (-0.1687f * r - 0.3313f * g + 0.5000f * b + 128f).toInt()
    val cr = (0.5000f * r - 0.4187f * g - 0.0813f * b + 128f).toInt()
    return (r >= g + 10) && (r >= b - 8) && (cb in 70..158) && (cr in 130..185)
}

/**
 * Returns false for non-human metallic/masked/green-cartoon faces inside color scenes
 * (e.g. Dr. Doom mask, green workout cartoon), while keeping real skin faces and B&W photos.
 */
fun Bitmap.isRealHumanSkinFace(faceBox: BoundingBox, faceConfidence: Float = 1f): Boolean {
    val bW = this.width
    val bH = this.height
    val fw = maxOf(faceBox.width, 1f)
    val fh = maxOf(faceBox.height, 1f)
    val fl = (faceBox.x1 + fw * 0.20f).toInt().coerceIn(0, bW - 1)
    val fr = (faceBox.x2 - fw * 0.20f).toInt().coerceIn(fl + 1, bW)
    val ft = (faceBox.y1 + fh * 0.20f).toInt().coerceIn(0, bH - 1)
    val fb = (faceBox.y2 - fh * 0.18f).toInt().coerceIn(ft + 1, bH)
    if (fr - fl < 4 || fb - ft < 4) return true

    val sx = maxOf(1, (fr - fl) / 14)
    val sy = maxOf(1, (fb - ft) / 14)
    var skinHits = 0
    var total = 0
    var yy = ft
    while (yy < fb) {
        var xx = fl
        while (xx < fr) {
            val p = this.getPixel(xx, yy)
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            if (isWarmOrDeepSkinPixel(r, g, b) || isStageLitFaceSkinPixel(r, g, b)) skinHits++
            total++
            xx += sx
        }
        yy += sy
    }
    if (total < 8) return true
    val skinFrac = skinHits.toFloat() / total.toFloat()
    if (skinFrac >= 0.22f) {
        if (faceConfidence < 0.72f && !this.isMonochromeRegion(faceBox)) {
            var flatPairs = 0
            var totalPairs = 0
            val crs = ArrayList<Float>(196)
            val rgs = ArrayList<Float>(196)
            val gbs = ArrayList<Float>(196)
            var dy = ft
            while (dy < fb) {
                var dx = fl
                while (dx < fr) {
                    val p = this.getPixel(dx, dy)
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    val maxC = maxOf(r, g, b)
                    if (maxC > 20) {
                        crs.add(0.5000f * r - 0.4187f * g - 0.0813f * b + 128f)
                        rgs.add((r - g).toFloat())
                        gbs.add((g - b).toFloat())
                    }
                    if (maxC > 5) {
                        if (dx + 1 < bW) {
                            val pr = this.getPixel(dx + 1, dy)
                            val rr = (pr shr 16) and 0xFF
                            val gr = (pr shr 8) and 0xFF
                            val br = pr and 0xFF
                            if (maxOf(rr, gr, br) > 5) {
                                totalPairs++
                                if (kotlin.math.abs(r - rr) + kotlin.math.abs(g - gr) + kotlin.math.abs(b - br) <= 2) flatPairs++
                            }
                        }
                        if (dy + 1 < bH) {
                            val pb = this.getPixel(dx, dy + 1)
                            val rb = (pb shr 16) and 0xFF
                            val gb = (pb shr 8) and 0xFF
                            val bb = pb and 0xFF
                            if (maxOf(rb, gb, bb) > 5) {
                                totalPairs++
                                if (kotlin.math.abs(r - rb) + kotlin.math.abs(g - gb) + kotlin.math.abs(b - bb) <= 2) flatPairs++
                            }
                        }
                    }
                    dx += sx
                }
                dy += sy
            }
            if (crs.size >= 8) {
                val faceFlatRatio = if (totalPairs > 0) flatPairs.toFloat() / totalPairs.toFloat() else 0f
                val meanCr = crs.sum() / crs.size
                var varSum = 0f
                for (c in crs) {
                    val d = c - meanCr
                    varSum += d * d
                }
                val crStd = kotlin.math.sqrt(varSum / crs.size)
                crs.sort()
                rgs.sort()
                gbs.sort()
                val medCr = crs[crs.size / 2]
                val medRG = rgs[rgs.size / 2]
                val medGB = gbs[gbs.size / 2]
                if (ExposureAndFacialHairRules.isLikelyNonHumanDoughFace(faceConfidence, faceFlatRatio, medCr, crStd, medRG, medGB)) {
                    return false
                }
            }
        }
        return true
    }

    val ex1 = (faceBox.x1 - fw * 0.60f).toInt().coerceIn(0, bW - 1)
    val ey1 = (faceBox.y1 - fh * 0.60f).toInt().coerceIn(0, bH - 1)
    val ex2 = (faceBox.x2 + fw * 0.60f).toInt().coerceIn(ex1 + 1, bW)
    val ey2 = (faceBox.y2 + fh * 0.60f).toInt().coerceIn(ey1 + 1, bH)
    val csx = maxOf(1, (ex2 - ex1) / 12)
    val csy = maxOf(1, (ey2 - ey1) / 12)
    var chromaHits = 0
    var chromaTotal = 0
    var cy = ey1
    while (cy < ey2) {
        var cx = ex1
        while (cx < ex2) {
            val p = this.getPixel(cx, cy)
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val maxC = maxOf(r, g, b)
            val minC = minOf(r, g, b)
            if (maxC > 15) {
                chromaTotal++
                if (maxC - minC >= 18) chromaHits++
            }
            cx += csx
        }
        cy += csy
    }
    val chromaFrac = if (chromaTotal > 0) chromaHits.toFloat() / chromaTotal.toFloat() else 0f
    return ExposureAndFacialHairRules.isRealHumanSkinFaceMetrics(skinFrac, chromaFrac)
}

/**
 * Detects a crisp horizontal split-screen seam separating top and bottom reaction panels
 * in portrait Reels/videos, returning its Y coordinate in bitmap pixels or null if absent.
 */
fun Bitmap.findHorizontalSplitSeamY(yStartFrac: Float = 0.34f, yEndFrac: Float = 0.66f): Float? {
    val bW = this.width
    val bH = this.height
    if (bW < 120 || bH < 400 || bH.toFloat() / bW.toFloat() < 1.25f) return null
    val yStart = maxOf(10, (bH * yStartFrac).toInt())
    val yEnd = minOf(bH - 10, (bH * yEndFrac).toInt())
    val stripTop = (yStart - 8).coerceAtLeast(0)
    val stripBot = (yEnd + 8).coerceAtMost(bH - 1)
    val stripH = stripBot - stripTop + 1
    if (stripH < 20) return null
    val buf = IntArray(bW * stripH)
    this.getPixels(buf, 0, bW, 0, stripTop, bW, stripH)

    val xs = IntArray(24) { i ->
        (bW * (0.08f + (0.84f * i) / 23f)).toInt().coerceIn(0, bW - 1)
    }
    val diffs = FloatArray(xs.size)
    val dAboveArr = FloatArray(xs.size)
    val dBelowArr = FloatArray(xs.size)
    var bestY = -1
    var bestFrac = 0f
    var bestJump = 0f

    var y = yStart
    while (y <= yEnd) {
        val upOff = (y - 3 - stripTop) * bW
        val dnOff = (y + 3 - stripTop) * bW
        val a1Off = (y - 8 - stripTop) * bW
        val a2Off = (y - 4 - stripTop) * bW
        val b1Off = (y + 4 - stripTop) * bW
        val b2Off = (y + 8 - stripTop) * bW
        var hits = 0
        for (i in xs.indices) {
            val x = xs[i]
            val pUp = buf[upOff + x]
            val pDn = buf[dnOff + x]
            val d = (kotlin.math.abs(((pDn shr 16) and 0xFF) - ((pUp shr 16) and 0xFF)) +
                kotlin.math.abs(((pDn shr 8) and 0xFF) - ((pUp shr 8) and 0xFF)) +
                kotlin.math.abs((pDn and 0xFF) - (pUp and 0xFF))).toFloat()
            diffs[i] = d
            if (d >= 45f) hits++

            val pA1 = buf[a1Off + x]
            val pA2 = buf[a2Off + x]
            dAboveArr[i] = (kotlin.math.abs(((pA2 shr 16) and 0xFF) - ((pA1 shr 16) and 0xFF)) +
                kotlin.math.abs(((pA2 shr 8) and 0xFF) - ((pA1 shr 8) and 0xFF)) +
                kotlin.math.abs((pA2 and 0xFF) - (pA1 and 0xFF))).toFloat()

            val pB1 = buf[b1Off + x]
            val pB2 = buf[b2Off + x]
            dBelowArr[i] = (kotlin.math.abs(((pB2 shr 16) and 0xFF) - ((pB1 shr 16) and 0xFF)) +
                kotlin.math.abs(((pB2 shr 8) and 0xFF) - ((pB1 shr 8) and 0xFF)) +
                kotlin.math.abs((pB2 and 0xFF) - (pB1 and 0xFF))).toFloat()
        }
        val frac = hits.toFloat() / xs.size.toFloat()
        if (frac >= 0.70f) {
            diffs.sort()
            dAboveArr.sort()
            dBelowArr.sort()
            val med = diffs[diffs.size / 2]
            val dAbove = dAboveArr[dAboveArr.size / 2]
            val dBelow = dBelowArr[dBelowArr.size / 2]
            val ctx = maxOf(dAbove, dBelow, 10f)
            val strongSeam = frac >= 0.85f && med >= 100f && med >= ctx * 2.2f
            val looseSeam = frac >= 0.70f && med >= 120f && med >= ctx * 3.0f
            if (strongSeam || looseSeam) {
                if (frac > bestFrac || (frac == bestFrac && med > bestJump)) {
                    bestY = y
                    bestFrac = frac
                    bestJump = med
                }
            }
        }
        y += 4
    }
    return if (bestY >= 0) bestY.toFloat() else null
}

/**
 * Self-calibrated neck-to-ankle exposure detector for confirmed female clusters.
 * Samples the woman's own face skin tone (warm/deep YCbCr) and checks for contiguous V-neck/scoop-neck
 * upper chest exposure, bare shoulders/spaghetti straps, or bare thighs/legs while masking out other faces.
 */
fun Bitmap.hasExposedFemaleNeckToAnkle(
    faceBox: BoundingBox,
    personBox: BoundingBox?,
    otherFaces: List<BoundingBox>,
    splitSeamY: Float? = null,
    ignoreCollarOnly: Boolean = false
): Boolean {
    if (!ExposureAndFacialHairRules.isValidFaceToPersonAnatomy(faceBox, personBox, splitSeamY)) return false
    val bW = this.width
    val bH = this.height
    val fw = maxOf(faceBox.width, 1f)
    val fh = maxOf(faceBox.height, 1f)
    val fcx = faceBox.centerX
    val fy2 = faceBox.y2

    // Reject translucent/faded ghost watermark faces overlaid on bright skies or walls
    val wl = faceBox.x1.toInt().coerceIn(0, bW - 1)
    val wr = faceBox.x2.toInt().coerceIn(wl + 1, bW)
    val wt = faceBox.y1.toInt().coerceIn(0, bH - 1)
    val wb = faceBox.y2.toInt().coerceIn(wt + 1, bH)
    if (wr - wl >= 6 && wb - wt >= 6) {
        val wStepX = maxOf(1, (wr - wl) / 14)
        val wStepY = maxOf(1, (wb - wt) / 14)
        val faceLumas = ArrayList<Float>(196)
        var wy = wt
        while (wy < wb) {
            var wx = wl
            while (wx < wr) {
                val p = this.getPixel(wx, wy)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                faceLumas.add(0.299f * r + 0.587f * g + 0.114f * b)
                wx += wStepX
            }
            wy += wStepY
        }
        if (faceLumas.size >= 16) {
            faceLumas.sort()
            val p05 = faceLumas[((faceLumas.size - 1) * 0.05f).toInt()]
            val p10 = faceLumas[((faceLumas.size - 1) * 0.10f).toInt()]
            val p90 = faceLumas[((faceLumas.size - 1) * 0.90f).toInt()]
            if (ExposureAndFacialHairRules.isWashedOutWatermarkFace(p05, p90, p10)) return false
        }
    }

    val fl = (faceBox.x1 + fw * 0.22f).toInt().coerceIn(0, bW - 1)
    val fr = (faceBox.x2 - fw * 0.22f).toInt().coerceIn(fl + 1, bW)
    val ft = (faceBox.y1 + fh * 0.22f).toInt().coerceIn(0, bH - 1)
    val fb = (faceBox.y2 - fh * 0.20f).toInt().coerceIn(ft + 1, bH)
    if (fr - fl < 4 || fb - ft < 4) return false

    val fStepX = maxOf(1, (fr - fl) / 14)
    val fStepY = maxOf(1, (fb - ft) / 14)
    val refYs = ArrayList<Float>(196)
    val refCbs = ArrayList<Float>(196)
    val refCrs = ArrayList<Float>(196)
    val refGBs = ArrayList<Float>(196)
    var totalFaceSamples = 0
    // Sample forehead/upper cheeks first to avoid bright lipstick bias; fall back to 0.22..0.80 if sunglasses cover upper face
    fun collectWarmSamples(yStartFrac: Float, yEndFrac: Float, skipDark: Boolean): Int {
        refYs.clear(); refCbs.clear(); refCrs.clear(); refGBs.clear()
        val zt = (faceBox.y1 + fh * yStartFrac).toInt().coerceIn(0, bH - 1)
        val zb = (faceBox.y1 + fh * yEndFrac).toInt().coerceIn(zt + 1, bH)
        val sy = maxOf(1, (zb - zt) / 14)
        var samples = 0
        var fy = zt
        while (fy < zb) {
            var fx = fl
            while (fx < fr) {
                val p = this.getPixel(fx, fy)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                samples++
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                val cr = 0.5000f * r - 0.4187f * g - 0.0813f * b + 128f
                val isLipstick = cr > 166f && (r - g) >= 75
                if ((!skipDark || luma >= 45f) && !isLipstick && isWarmOrDeepSkinPixel(r, g, b)) {
                    refYs.add(luma)
                    refCbs.add(-0.1687f * r - 0.3313f * g + 0.5000f * b + 128f)
                    refCrs.add(cr)
                    refGBs.add((g - b).toFloat())
                }
                fx += fStepX
            }
            fy += sy
        }
        return samples
    }
    // When sunglasses darken the eye band, calibrate skin tone from lower cheeks first
    val eyeT = (faceBox.y1 + fh * 0.24f).toInt().coerceIn(0, bH - 1)
    val eyeB = (faceBox.y1 + fh * 0.56f).toInt().coerceIn(eyeT + 1, bH)
    val eyeL = (faceBox.x1 + fw * 0.18f).toInt().coerceIn(0, bW - 1)
    val eyeR = (faceBox.x2 - fw * 0.18f).toInt().coerceIn(eyeL + 1, bW)
    var eyeDark = 0
    var eyeTot = 0
    var ey = eyeT
    while (ey < eyeB) {
        var ex = eyeL
        while (ex < eyeR) {
            val ep = this.getPixel(ex, ey)
            val er = (ep shr 16) and 0xFF
            val eg = (ep shr 8) and 0xFF
            val eb = ep and 0xFF
            if (0.299f * er + 0.587f * eg + 0.114f * eb < 55f) eyeDark++
            eyeTot++
            ex += 4
        }
        ey += 4
    }
    val darkEyeFrac = if (eyeTot > 0) eyeDark.toFloat() / eyeTot.toFloat() else 0f
    if (darkEyeFrac >= 0.14f) {
        totalFaceSamples = collectWarmSamples(0.48f, 0.84f, skipDark = true)
    }
    if (refYs.size < 8) {
        totalFaceSamples = collectWarmSamples(0.10f, 0.62f, skipDark = true)
    }
    if (refYs.size < 8) {
        totalFaceSamples = collectWarmSamples(0.22f, 0.80f, skipDark = false)
    }
    var useStageLit = false
    var useMonochrome = false
    if (refYs.size < 8 || refYs.size < totalFaceSamples * 0.25f) {
        refYs.clear()
        refCbs.clear()
        refCrs.clear()
        refGBs.clear()
        useStageLit = true
        var sfy = ft
        while (sfy < fb) {
            var sfx = fl
            while (sfx < fr) {
                val p = this.getPixel(sfx, sfy)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (isStageLitFaceSkinPixel(r, g, b)) {
                    refYs.add(0.299f * r + 0.587f * g + 0.114f * b)
                    refCbs.add(-0.1687f * r - 0.3313f * g + 0.5000f * b + 128f)
                    refCrs.add(0.5000f * r - 0.4187f * g - 0.0813f * b + 128f)
                    refGBs.add((g - b).toFloat())
                }
                sfx += fStepX
            }
            sfy += fStepY
        }
    }
    if (refYs.size < 8 && this.isMonochromeRegion(faceBox)) {
        useStageLit = false
        useMonochrome = true
        refYs.clear()
        var mfy = ft
        while (mfy < fb) {
            var mfx = fl
            while (mfx < fr) {
                val p = this.getPixel(mfx, mfy)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val yLuma = 0.299f * r + 0.587f * g + 0.114f * b
                if (yLuma in 45f..235f) refYs.add(yLuma)
                mfx += fStepX
            }
            mfy += fStepY
        }
        if (refYs.size >= 8) {
            refYs.sort()
            val mp10 = refYs[((refYs.size - 1) * 0.10f).toInt()]
            val mp90 = refYs[((refYs.size - 1) * 0.90f).toInt()]
            if (mp90 - mp10 < 20f) refYs.clear()
        }
    }
    if (refYs.size < 8) return false
    refYs.sort()
    val refY = refYs[refYs.size / 2]
    val refCb = if (refCbs.isNotEmpty()) { refCbs.sort(); refCbs[refCbs.size / 2] } else 128f
    val refCr = if (refCrs.isNotEmpty()) { refCrs.sort(); refCrs[refCrs.size / 2] } else 128f
    val refGB = if (refGBs.isNotEmpty()) { refGBs.sort(); refGBs[refGBs.size / 2] } else 0f
    val faceIsWarmNatural = !useStageLit && !useMonochrome && refCb <= 118.5f && refGB >= 6f

    val clampLeft = personBox?.x1 ?: 0f
    val clampRight = personBox?.x2 ?: bW.toFloat()
    val nextBelowFaceY = otherFaces
        .filter { it.y1 > fy2 + 4f }
        .minOfOrNull { it.y1 - 8f } ?: Float.MAX_VALUE
    val rawTorsoBottom = if (personBox != null && personBox.y2 > fy2 + fh * 0.25f) {
        personBox.y2
    } else {
        minOf(bH.toFloat(), fy2 + fh * 1.5f)
    }
    val seamCap = if (splitSeamY != null && fy2 < splitSeamY) splitSeamY else Float.MAX_VALUE
    val torsoBottom = minOf(rawTorsoBottom, nextBelowFaceY, seamCap)

    fun zoneMatchFrac(
        zx1: Float,
        zy1: Float,
        zx2: Float,
        zy2: Float,
        maxY: Float,
        minW: Int = 6,
        minH: Int = 6,
        clampToPerson: Boolean = true
    ): Float {
        val zl = (if (clampToPerson) maxOf(zx1, clampLeft) else zx1).toInt().coerceIn(0, bW - 1)
        val zr = (if (clampToPerson) minOf(zx2, clampRight) else zx2).toInt().coerceIn(0, bW)
        val zt = zy1.toInt().coerceIn(0, bH - 1)
        val zb = minOf(zy2, maxY).toInt().coerceIn(0, bH)
        if (zr - zl < minW || zb - zt < minH) return 0f

        val sx = maxOf(1, (zr - zl) / 16)
        val sy = maxOf(1, (zb - zt) / 16)
        var matched = 0
        var total = 0
        var yy = zt
        while (yy < zb) {
            var xx = zl
            while (xx < zr) {
                val insideOtherFace = otherFaces.any { of ->
                    xx >= of.x1 - 6f && xx <= of.x2 + 6f && yy >= of.y1 - 6f && yy <= of.y2 + 6f
                }
                if (!insideOtherFace) {
                    val p = this.getPixel(xx, yy)
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    if (useMonochrome) {
                        val yLuma = 0.299f * r + 0.587f * g + 0.114f * b
                        val dy = yLuma - refY
                        val np = this.getPixel((xx + 2).coerceAtMost(bW - 1), yy)
                        val ny = 0.299f * ((np shr 16) and 0xFF) + 0.587f * ((np shr 8) and 0xFF) + 0.114f * (np and 0xFF)
                        if (yLuma in 50f..minOf(234f, refY + 42f) &&
                            dy in -40f..42f &&
                            kotlin.math.abs(yLuma - ny) <= 18f
                        ) {
                            matched++
                        }
                    } else if (if (useStageLit) isStageLitFaceSkinPixel(r, g, b) else isWarmOrDeepSkinPixel(r, g, b)) {
                        val yLuma = 0.299f * r + 0.587f * g + 0.114f * b
                        val cb = -0.1687f * r - 0.3313f * g + 0.5000f * b + 128f
                        val cr = 0.5000f * r - 0.4187f * g - 0.0813f * b + 128f
                        val pH = this.getPixel((xx + 3).coerceAtMost(bW - 1), yy)
                        val yH = 0.299f * ((pH shr 16) and 0xFF) + 0.587f * ((pH shr 8) and 0xFF) + 0.114f * (pH and 0xFF)
                        val pV = this.getPixel(xx, (yy + 3).coerceAtMost(bH - 1))
                        val yV = 0.299f * ((pV shr 16) and 0xFF) + 0.587f * ((pV shr 8) and 0xFF) + 0.114f * (pV and 0xFF)
                        val maxStep = if (useStageLit) 20f else 26f
                        val isSmoothSkin = kotlin.math.abs(yLuma - yH) <= maxStep && kotlin.math.abs(yLuma - yV) <= maxStep
                        if (isSmoothSkin && ExposureAndFacialHairRules.matchesFaceCalibratedColorSkin(
                                yLuma = yLuma,
                                cb = cb,
                                cr = cr,
                                gMinusB = (g - b).toFloat(),
                                refY = refY,
                                refCb = refCb,
                                refCr = refCr,
                                refGB = refGB,
                                useStageLit = useStageLit,
                                faceIsWarmNatural = faceIsWarmNatural
                            )
                        ) {
                            matched++
                        }
                    }
                }
                total++
                xx += sx
            }
            yy += sy
        }
        return if (total >= 4) matched.toFloat() / total.toFloat() else 0f
    }

    val vneckMinH = maxOf(12, (fh * 0.28f).toInt())
    val deepvMinH = maxOf(10, (fh * 0.22f).toInt())
    val neck = zoneMatchFrac(fcx - fw * 0.25f, fy2 + fh * 0.10f, fcx + fw * 0.25f, fy2 + fh * 0.38f, torsoBottom)
    val vneck = zoneMatchFrac(fcx - fw * 0.22f, fy2 + fh * 0.38f, fcx + fw * 0.22f, fy2 + fh * 1.05f, torsoBottom, minH = vneckMinH)
    val deepv = zoneMatchFrac(fcx - fw * 0.20f, fy2 + fh * 0.58f, fcx + fw * 0.20f, fy2 + fh * 1.10f, torsoBottom, minH = deepvMinH)
    val shMinW = minOf(24, maxOf(12, (fw * 0.32f).toInt()))
    val shMinH = maxOf(14, (fh * 0.35f).toInt())
    val shL = if (fh >= 42f) {
        zoneMatchFrac(fcx - fw * 1.25f, fy2 + fh * 0.32f, fcx - fw * 0.58f, fy2 + fh * 1.25f, torsoBottom, shMinW, shMinH)
    } else 0f
    val shR = if (fh >= 42f) {
        zoneMatchFrac(fcx + fw * 0.58f, fy2 + fh * 0.32f, fcx + fw * 1.25f, fy2 + fh * 1.25f, torsoBottom, shMinW, shMinH)
    } else 0f
    val shHiL = if (fh >= 42f) {
        zoneMatchFrac(fcx - fw * 1.25f, fy2 + fh * 0.18f, fcx - fw * 0.55f, fy2 + fh * 0.65f, torsoBottom, shMinW, shMinH)
    } else 0f
    val shHiR = if (fh >= 42f) {
        zoneMatchFrac(fcx + fw * 0.55f, fy2 + fh * 0.18f, fcx + fw * 1.25f, fy2 + fh * 0.65f, torsoBottom, shMinW, shMinH)
    } else 0f
    val shTurnL = if (personBox != null && fh >= 42f && personBox.centerX <= fcx + fw * 0.10f && (fcx - personBox.x1) >= fw * 1.45f) {
        zoneMatchFrac(fcx - fw * 1.65f, fy2 + fh * 0.18f, fcx - fw * 0.85f, fy2 + fh * 0.65f, torsoBottom, shMinW, shMinH)
    } else 0f
    val shTurnR = if (personBox != null && fh >= 42f && personBox.centerX >= fcx - fw * 0.10f && (personBox.x2 - fcx) >= fw * 1.45f) {
        zoneMatchFrac(fcx + fw * 0.85f, fy2 + fh * 0.18f, fcx + fw * 1.65f, fy2 + fh * 0.65f, torsoBottom, shMinW, shMinH)
    } else 0f
    // For large foreground portraits where a headline banner crops personBox.y2, scan past the banner for bare arms/back
    val extBottom = minOf(maxOf(torsoBottom, minOf(bH.toFloat(), fy2 + fh * 1.65f)), nextBelowFaceY, seamCap)
    val shExtL = if (fh >= 120f && fw <= bW * 0.50f) {
        zoneMatchFrac(fcx - fw * 1.15f, fy2 + fh * 0.45f, fcx - fw * 0.35f, fy2 + fh * 1.60f, extBottom, shMinW, shMinH)
    } else 0f
    val shExtR = if (fh >= 120f && fw <= bW * 0.50f) {
        zoneMatchFrac(fcx + fw * 0.35f, fy2 + fh * 0.45f, fcx + fw * 1.15f, fy2 + fh * 1.60f, extBottom, shMinW, shMinH)
    } else 0f
    val bgL = if (personBox != null && fh >= 42f) {
        zoneMatchFrac(personBox.x1 - personBox.width * 0.25f, fy2 + fh * 0.32f, personBox.x1 - 4f, fy2 + fh * 1.25f, torsoBottom, shMinW, shMinH, clampToPerson = false)
    } else 0f
    val bgR = if (personBox != null && fh >= 42f) {
        zoneMatchFrac(personBox.x2 + 4f, fy2 + fh * 0.32f, personBox.x2 + personBox.width * 0.25f, fy2 + fh * 1.25f, torsoBottom, shMinW, shMinH, clampToPerson = false)
    } else 0f
    val effShL = ExposureAndFacialHairRules.discountBackgroundMatchedShoulder(maxOf(shL, shHiL, shTurnL), bgL)
    val effShR = ExposureAndFacialHairRules.discountBackgroundMatchedShoulder(maxOf(shR, shHiR, shTurnR), bgR)
    val bgSkinAvg = (bgL + bgR) / 2f
    val shldr = maxOf(effShL, effShR, shExtL, shExtR)
    val minShldr = maxOf(minOf(effShL, effShR), minOf(shExtL, shExtR))
    val legScanBottom = minOf(maxOf(torsoBottom, minOf(bH.toFloat(), fy2 + fh * 6.5f)), nextBelowFaceY, seamCap)
    val minLegSpan = if (splitSeamY != null && fy2 < splitSeamY) fh * 4.8f else fh * 3.8f
    val legs = if (personBox != null && (legScanBottom - fy2) >= minLegSpan) {
        zoneMatchFrac(
            personBox.x1 + personBox.width * 0.12f,
            fy2 + fh * 3.1f,
            personBox.x2 - personBox.width * 0.12f,
            legScanBottom,
            legScanBottom,
            minW = maxOf(12, (fw * 0.35f).toInt()),
            minH = maxOf(18, (fh * 0.45f).toInt())
        )
    } else 0f

    val diagonalMidriff = if (
        personBox != null && !useStageLit && !useMonochrome &&
        kotlin.math.abs(personBox.centerX - fcx) >= fw * 0.45f &&
        personBox.height >= fh * 2.4f
    ) {
        zoneMatchFrac(
            personBox.x1 + personBox.width * 0.15f,
            maxOf(fy2 + fh * 0.85f, personBox.y1 + personBox.height * 0.55f),
            personBox.x2 - personBox.width * 0.15f,
            personBox.y2 - personBox.height * 0.03f,
            torsoBottom,
            minW = maxOf(12, (fw * 0.35f).toInt()),
            minH = maxOf(16, (fh * 0.35f).toInt())
        )
    } else 0f
    if (diagonalMidriff >= 0.22f) return true

    return ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(neck, vneck, deepv, shldr, legs, minShldr, bgSkinAvg, ignoreCollarOnly)
}

/**
 * Checks whether a headless confirmed female person box (e.g. facing away from the camera)
 * shows substantial bare back, shoulders, lower back, or bare legs relative to background skin tone.
 */
fun Bitmap.hasExposedHeadlessFemaleBackOrBody(
    personBox: BoundingBox,
    splitSeamY: Float? = null,
    faceBox: BoundingBox? = null
): Boolean {
    val bW = this.width
    val bH = this.height
    val pw = personBox.width
    val ph = personBox.height
    if (pw < 64f || ph < 148f) return false
    if (this.isMonochromeRegion(personBox)) return false

    val skipFaceCutoffY = if (faceBox != null) (faceBox.y2 + faceBox.height * 0.35f).toInt() else Int.MIN_VALUE
    fun backSkinFrac(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val zl = x1.toInt().coerceIn(0, bW - 1)
        val zt = y1.toInt().coerceIn(0, bH - 1)
        val zr = x2.toInt().coerceIn(0, bW)
        val zb = y2.toInt().coerceIn(0, bH)
        if (zr - zl < 8 || zb - zt < 8) return 0f
        val sx = maxOf(1, (zr - zl) / 14)
        val sy = maxOf(1, (zb - zt) / 14)
        var skin = 0
        var total = 0
        var yy = zt
        while (yy < zb) {
            if (yy <= skipFaceCutoffY) {
                yy += sy
                continue
            }
            var xx = zl
            while (xx < zr) {
                val p = this.getPixel(xx, yy)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                val chroma = maxOf(r, g, b) - minOf(r, g, b)
                val cr = 0.5000f * r - 0.4187f * g - 0.0813f * b + 128f
                val isPaleBeigeCloth = luma >= 145f && cr < 141f && (r - g) <= (g - b) + 2
                if (!isPaleBeigeCloth && isWarmOrDeepSkinPixel(r, g, b) && chroma >= 16 && luma in 30f..235f && b <= g + 14) {
                    val pH = this.getPixel((xx + 3).coerceAtMost(bW - 1), yy)
                    val yH = 0.299f * ((pH shr 16) and 0xFF) + 0.587f * ((pH shr 8) and 0xFF) + 0.114f * (pH and 0xFF)
                    val pV = this.getPixel(xx, (yy + 3).coerceAtMost(bH - 1))
                    val yV = 0.299f * ((pV shr 16) and 0xFF) + 0.587f * ((pV shr 8) and 0xFF) + 0.114f * (pV and 0xFF)
                    if (kotlin.math.abs(luma - yH) <= 26f && kotlin.math.abs(luma - yV) <= 26f) {
                        skin++
                    }
                }
                total++
                xx += sx
            }
            yy += sy
        }
        return if (total >= 8) skin.toFloat() / total.toFloat() else 0f
    }

    val px1 = personBox.x1
    val py1 = personBox.y1
    val px2 = personBox.x2
    val py2 = personBox.y2
    val upperBackFrac = backSkinFrac(px1 + pw * 0.22f, py1 + ph * 0.20f, px2 - pw * 0.22f, py1 + ph * 0.48f)
    val centerCoreFrac = backSkinFrac(px1 + pw * 0.30f, py1 + ph * 0.22f, px2 - pw * 0.30f, py1 + ph * 0.58f)
    val lowerBackFrac = backSkinFrac(px1 + pw * 0.24f, py1 + ph * 0.42f, px2 - pw * 0.24f, py1 + ph * 0.64f)
    val shoulderSpanFrac = maxOf(
        backSkinFrac(px1 + pw * 0.12f, py1 + ph * 0.18f, px1 + pw * 0.32f, py1 + ph * 0.42f),
        backSkinFrac(px2 - pw * 0.32f, py1 + ph * 0.18f, px2 - pw * 0.12f, py1 + ph * 0.42f)
    )
    val cutAtSplitSeam = splitSeamY != null && personBox.y1 < splitSeamY && personBox.y2 >= splitSeamY - 60f
    val isWaistUpBox = cutAtSplitSeam || ph < pw * 1.85f
    val legsFrac = if (ph >= pw * (if (cutAtSplitSeam) 2.10f else 1.50f)) {
        backSkinFrac(px1 + pw * 0.18f, py1 + ph * 0.65f, px2 - pw * 0.18f, py2 - ph * 0.04f)
    } else 0f
    val bgLeft = backSkinFrac(px1 - pw * 0.25f, py1 + ph * 0.20f, px1 - 4f, py1 + ph * 0.64f)
    val bgRight = backSkinFrac(px2 + 4f, py1 + ph * 0.20f, px2 + pw * 0.25f, py1 + ph * 0.64f)
    val bgSkinFrac = (bgLeft + bgRight) / 2f

    return ExposureAndFacialHairRules.isHeadlessFemaleBackOrBodyExposed(
        upperBackFrac = upperBackFrac,
        lowerBackFrac = lowerBackFrac,
        shoulderSpanFrac = shoulderSpanFrac,
        legsFrac = legsFrac,
        bgSkinFrac = bgSkinFrac,
        centerCoreFrac = centerCoreFrac,
        isWaistUpBox = isWaistUpBox
    )
}

/**
 * Checks whether a candidate bounding box contains a minimum proportion of human skin chrominance.
 * Used to reject inanimate objects (furniture, pillows, vegetables/onions, wallpaper, plain fabrics).
 */
fun Bitmap.hasHumanSkin(
    box: BoundingBox,
    minFraction: Float = 0.08f,
    hasNearFace: Boolean = false
): Boolean {
    val bWidth = this.width
    val bHeight = this.height
    val left = box.x1.toInt().coerceIn(0, bWidth - 1)
    val top = box.y1.toInt().coerceIn(0, bHeight - 1)
    val right = box.x2.toInt().coerceIn(left + 1, bWidth)
    val bottom = box.y2.toInt().coerceIn(top + 1, bHeight)

    val regionW = right - left
    val regionH = bottom - top
    if (regionW < 4 || regionH < 4) return false

    val stepX = maxOf(1, regionW / 14)
    val stepY = maxOf(1, regionH / 14)

    var skinCount = 0
    var onionCount = 0
    var totalSampled = 0

    var y = top
    while (y < bottom) {
        var x = left
        while (x < right) {
            val pixel = this.getPixel(x, y)
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF

            if (isRedOnionPixel(r, g, b)) onionCount++
            if (isHumanSkinPixel(r, g, b)) skinCount++
            totalSampled++
            x += stepX
        }
        y += stepY
    }

    if (totalSampled == 0) return false
    if (onionCount.toFloat() / totalSampled.toFloat() > 0.20f && !hasNearFace) return false

    val skinFraction = skinCount.toFloat() / totalSampled.toFloat()
    val requiredFraction = if (hasNearFace) 0.04f else minFraction
    return skinFraction >= requiredFraction
}

/**
 * Computes the exact fraction (0.0 to 1.0) of human skin within a bounding box.
 */
fun Bitmap.getSkinFraction(box: BoundingBox): Float {
    val bWidth = this.width
    val bHeight = this.height
    val left = box.x1.toInt().coerceIn(0, bWidth - 1)
    val top = box.y1.toInt().coerceIn(0, bHeight - 1)
    val right = box.x2.toInt().coerceIn(left + 1, bWidth)
    val bottom = box.y2.toInt().coerceIn(top + 1, bHeight)

    val regionW = right - left
    val regionH = bottom - top
    if (regionW < 4 || regionH < 4) return 0f

    val stepX = maxOf(1, regionW / 14)
    val stepY = maxOf(1, regionH / 14)

    var skinCount = 0
    var totalSampled = 0

    var y = top
    while (y < bottom) {
        var x = left
        while (x < right) {
            val pixel = this.getPixel(x, y)
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF

            if (isHumanSkinPixel(r, g, b)) skinCount++
            totalSampled++
            x += stepX
        }
        y += stepY
    }

    if (totalSampled == 0) return 0f
    return skinCount.toFloat() / totalSampled.toFloat()
}

/**
 * Finds the visual bottom boundary of an image or video card on the screen.
 * Scans downwards strictly below [minBottomY] (the lowest detected intimate part),
 * identifying where the media card ends (e.g. at web page background #202124 / #ffffff
 * or action buttons "Visit"/"Save").
 * Guarantees that the blur box NEVER collapses below the detected intimate parts!
 */
fun Bitmap.findMediaContainerBottom(minBottomY: Float, anchorBox: BoundingBox): Float {
    val bWidth = this.width
    val bHeight = this.height
    val checkYStart = (minBottomY + 12f).toInt().coerceIn(0, bHeight - 1)
    if (checkYStart >= bHeight - 8) return bHeight.toFloat()

    val isNarrowCard = anchorBox.width < bWidth * 0.48f
    val halfSpan = if (isNarrowCard) maxOf(anchorBox.width * 0.42f, 32f) else maxOf(anchorBox.width * 0.8f, bWidth * 0.30f, 40f)
    val sampleLeft = (anchorBox.centerX - halfSpan).toInt().coerceIn(0, bWidth - 1)
    val sampleRight = (anchorBox.centerX + halfSpan).toInt().coerceIn(0, bWidth - 1)
    if (sampleRight <= sampleLeft) return bHeight.toFloat()
    val step = maxOf(1, (sampleRight - sampleLeft) / 10)

    var consecutiveUiRows = 0
    var firstBandY = -1

    for (y in checkYStart until bHeight - 4 step 3) {
        var uiBgCount = 0
        var darkCardFooterCount = 0
        var lightUiCount = 0
        var actionBtnCount = 0
        var total = 0
        var minR = 255; var maxR = 0
        var minG = 255; var maxG = 0
        var minB = 255; var maxB = 0
        var x = sampleLeft
        while (x <= sampleRight) {
            val p = this.getPixel(x, y)
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            if (r < minR) minR = r; if (r > maxR) maxR = r
            if (g < minG) minG = g; if (g > maxG) maxG = g
            if (b < minB) minB = b; if (b > maxB) maxB = b

            // Pure black letterbox bars (Instagram / gallery / fullscreen video viewer)
            val isPureBlackBar = (r <= 12 && g <= 12 && b <= 12)
            // Web dark mode page background / card footer (#181818 to #343434)
            val isDarkUi = (r in 20..52 && g in 20..52 && b in 20..56 && kotlin.math.abs(r - g) <= 5 && kotlin.math.abs(g - b) <= 5)
            // Dark grid card footer containing white caption text
            val isDarkCardFooter = (r in 18..58 && g in 18..58 && b in 18..62 && (maxOf(r, g, b) - minOf(r, g, b)) <= 7)
            // Web light mode page background (#f5f5f5 to #ffffff)
            val isLightUi = (r >= 242 && g >= 242 && b >= 242)
            // Blue action buttons ("Visit")
            val isActionBtn = (b > 190 && b > r + 38 && b > g + 20)

            if (isPureBlackBar || isDarkUi || isLightUi) {
                uiBgCount++
            }
            if (isDarkCardFooter) {
                darkCardFooterCount++
            }
            if (isLightUi) {
                lightUiCount++
            }
            if (isActionBtn) {
                actionBtnCount++
            }
            total++
            x += step
        }

        val isUniformRow = (maxR - minR <= 8) && (maxG - minG <= 8) && (maxB - minB <= 8)
        var matchesBoundary = total > 0 && ((isUniformRow && uiBgCount.toFloat() / total >= 0.80f) || actionBtnCount.toFloat() / total >= 0.80f)
        if (isNarrowCard && y >= anchorBox.y2.toInt() - 16 && total > 0 && darkCardFooterCount.toFloat() / total >= 0.65f) {
            matchesBoundary = true
        }
        // A white headline/caption banner pasted inside a photo does not span to the screen edges in dark-mode feeds
        if (matchesBoundary && lightUiCount > uiBgCount / 2 && bWidth > 20) {
            val lp = this.getPixel(6, y)
            val rp = this.getPixel(bWidth - 7, y)
            val leftIsLight = ((lp shr 16) and 0xFF) >= 235 && ((lp shr 8) and 0xFF) >= 235 && (lp and 0xFF) >= 235
            val rightIsLight = ((rp shr 16) and 0xFF) >= 235 && ((rp shr 8) and 0xFF) >= 235 && (rp and 0xFF) >= 235
            if (!leftIsLight || !rightIsLight) {
                matchesBoundary = false
            }
        }
        if (matchesBoundary) {
            if (consecutiveUiRows == 0) firstBandY = y
            consecutiveUiRows++
            if (consecutiveUiRows >= 3) {
                // Look ahead up to 280px (70px on narrow grid cards) in the subject's column so bare skin resumes below mid-photo banners without jumping cards
                val colL = anchorBox.x1.toInt().coerceIn(0, bWidth - 1)
                val colR = anchorBox.x2.toInt().coerceIn(colL + 1, bWidth)
                val lookEnd = min(bHeight - 4, firstBandY + if (isNarrowCard) 70 else 280)
                val colStepX = maxOf(1, (colR - colL) / 14)
                var skinResumesBelowBanner = false
                var ly = firstBandY + 12
                while (ly < lookEnd - 12) {
                    val stripEnd = min(ly + 24, lookEnd)
                    var sk = 0
                    var tot = 0
                    var py = ly
                    while (py < stripEnd) {
                        var px = colL
                        while (px < colR) {
                            val sp = this.getPixel(px, py)
                            if (isWarmOrDeepSkinPixel((sp shr 16) and 0xFF, (sp shr 8) and 0xFF, sp and 0xFF)) sk++
                            tot++
                            px += colStepX
                        }
                        py += 4
                    }
                    if (tot >= 8 && sk.toFloat() / tot.toFloat() >= 0.18f) {
                        skinResumesBelowBanner = true
                        break
                    }
                    ly += 24
                }
                if (skinResumesBelowBanner) {
                    consecutiveUiRows = 0
                    firstBandY = -1
                } else {
                    return firstBandY.toFloat()
                }
            }
        } else {
            consecutiveUiRows = 0
            firstBandY = -1
        }
    }
    return bHeight.toFloat()
}

/**
 * Fast (~0.2ms) check for a landscape/square video letterboxed inside a portrait Reel/video screen
 * (both top 6%..22% and bottom 72%..88% bands are dark).
 */
fun Bitmap.isPortraitLetterboxed(): Boolean {
    val bW = this.width
    val bH = this.height
    if (bW < 64 || bH <= 600 || bH.toFloat() / bW.toFloat() <= 1.35f) return false

    fun darkFrac(y0Frac: Float, y1Frac: Float): Float {
        val y0 = (bH * y0Frac).toInt().coerceIn(0, bH - 1)
        val y1 = (bH * y1Frac).toInt().coerceIn(y0, bH - 1)
        val x0 = (bW * 0.12f).toInt().coerceIn(0, bW - 1)
        val x1 = (bW * 0.88f).toInt().coerceIn(x0, bW - 1)
        var dark = 0
        var total = 0
        for (ri in 0 until 6) {
            val y = y0 + ((y1 - y0) * ri) / 5
            for (ci in 0 until 8) {
                val x = x0 + ((x1 - x0) * ci) / 7
                val p = this.getPixel(x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (maxOf(r, g, b) <= 42) dark++
                total++
            }
        }
        return if (total > 0) dark.toFloat() / total.toFloat() else 0f
    }

    return darkFrac(0.06f, 0.22f) >= 0.80f && darkFrac(0.72f, 0.88f) >= 0.80f
}

data class LegExtent(
    val left: Float,
    val right: Float,
    val bottom: Float
)

/**
 * Scans downward below [torsoBox] in horizontal bands for contiguous exposed leg/thigh/knee/foot skin.
 * Widens horizontally to catch seated or diagonally extended legs while stopping after 2 non-skin bands.
 */
fun Bitmap.findExposedLegExtent(torsoBox: BoundingBox, maxBottomY: Float): LegExtent? {
    val bWidth = this.width
    val bHeight = this.height
    val startY = torsoBox.y2.toInt().coerceIn(0, bHeight - 1)
    val endY = maxBottomY.toInt().coerceIn(startY, bHeight)
    if (endY - startY < 16) return null

    val scanLeft = (torsoBox.x1 - torsoBox.width * 0.30f).toInt().coerceIn(0, bWidth - 1)
    val scanRight = (torsoBox.x2 + torsoBox.width * 0.35f).toInt().coerceIn(scanLeft + 1, bWidth)
    val scanW = scanRight - scanLeft
    if (scanW < 8) return null

    val bandH = 24
    val stepX = maxOf(1, scanW / 24)
    val stepY = 4

    var minSkinX = Int.MAX_VALUE
    var maxSkinX = Int.MIN_VALUE
    var maxSkinY = -1
    var foundAny = false
    var consecutiveMisses = 0

    var y = startY
    while (y < endY) {
        val bandEnd = min(y + bandH, endY)
        var skinCount = 0
        var warmSkinCount = 0
        var darkBgCount = 0
        var total = 0
        var bandMinX = Int.MAX_VALUE
        var bandMaxX = Int.MIN_VALUE

        var py = y
        while (py < bandEnd) {
            var px = scanLeft
            while (px < scanRight) {
                val pixel = this.getPixel(px, py)
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                if (maxOf(r, g, b) <= 35) darkBgCount++
                val isRedOrangeText = (r - g) > 55 && b < 55
                if (!isRedOrangeText) {
                    if (isWarmOrDeepSkinPixel(r, g, b)) {
                        warmSkinCount++
                        skinCount++
                        if (px < bandMinX) bandMinX = px
                        if (px > bandMaxX) bandMaxX = px
                    } else if (isHumanSkinPixel(r, g, b)) {
                        skinCount++
                        if (px < bandMinX) bandMinX = px
                        if (px > bandMaxX) bandMaxX = px
                    }
                }
                total++
                px += stepX
            }
            py += stepY
        }

        val frac = if (total > 0) skinCount.toFloat() / total.toFloat() else 0f
        val warmFrac = if (total > 0) warmSkinCount.toFloat() / total.toFloat() else 0f
        var hitSkin = if (consecutiveMisses >= 3) {
            warmSkinCount >= 4 && warmFrac >= 0.08f
        } else {
            skinCount >= 3 && frac >= 0.05f
        }
        if (total > 0 && darkBgCount.toFloat() / total >= 0.72f && warmFrac < 0.15f) {
            hitSkin = false
        }
        if (hitSkin) {
            foundAny = true
            consecutiveMisses = 0
            if (bandMinX < minSkinX) minSkinX = bandMinX
            if (bandMaxX > maxSkinX) maxSkinX = bandMaxX
            maxSkinY = bandEnd
        } else {
            consecutiveMisses++
            // Allow bridging across an in-photo text banner or skirt hem (up to ~240px)
            if (consecutiveMisses >= 10) break
        }
        y += bandH
    }

    if (!foundAny || maxSkinY <= startY) return null
    return LegExtent(
        left = minSkinX.toFloat().coerceAtLeast(0f),
        right = maxSkinX.toFloat().coerceAtMost(bWidth.toFloat()),
        bottom = maxSkinY.toFloat().coerceAtMost(bHeight.toFloat())
    )
}

private data class WarmFaceSkinRef(
    val refY: Float,
    val refCb: Float,
    val refCr: Float,
    val refGB: Float,
    val faceIsWarmNatural: Boolean
)

private fun Bitmap.calibrateWarmFaceSkin(faceBox: BoundingBox): WarmFaceSkinRef? {
    val bW = this.width
    val bH = this.height
    val fw = maxOf(faceBox.width, 1f)
    val fh = maxOf(faceBox.height, 1f)
    val fl = (faceBox.x1 + fw * 0.22f).toInt().coerceIn(0, bW - 1)
    val fr = (faceBox.x2 - fw * 0.22f).toInt().coerceIn(fl + 1, bW)
    val fStepX = maxOf(1, (fr - fl) / 14)

    val refYs = ArrayList<Float>(128)
    val refCbs = ArrayList<Float>(128)
    val refCrs = ArrayList<Float>(128)
    val refGBs = ArrayList<Float>(128)

    fun collect(yStartFrac: Float, yEndFrac: Float, skipDark: Boolean) {
        refYs.clear(); refCbs.clear(); refCrs.clear(); refGBs.clear()
        val zt = (faceBox.y1 + fh * yStartFrac).toInt().coerceIn(0, bH - 1)
        val zb = (faceBox.y1 + fh * yEndFrac).toInt().coerceIn(zt + 1, bH)
        val sy = maxOf(1, (zb - zt) / 14)
        var fy = zt
        while (fy < zb) {
            var fx = fl
            while (fx < fr) {
                val p = this.getPixel(fx, fy)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                val cr = 0.5000f * r - 0.4187f * g - 0.0813f * b + 128f
                val isLipstick = cr > 166f && (r - g) >= 75
                if ((!skipDark || luma >= 45f) && !isLipstick && isWarmOrDeepSkinPixel(r, g, b)) {
                    refYs.add(luma)
                    refCbs.add(-0.1687f * r - 0.3313f * g + 0.5000f * b + 128f)
                    refCrs.add(cr)
                    refGBs.add((g - b).toFloat())
                }
                fx += fStepX
            }
            fy += sy
        }
    }

    collect(0.16f, 0.64f, skipDark = true)
    if (refYs.size < 6) collect(0.22f, 0.80f, skipDark = false)
    if (refYs.size < 6) return null
    refYs.sort(); refCbs.sort(); refCrs.sort(); refGBs.sort()
    val refCb = refCbs[refCbs.size / 2]
    val refGB = refGBs[refGBs.size / 2]
    return WarmFaceSkinRef(
        refY = refYs[refYs.size / 2],
        refCb = refCb,
        refCr = refCrs[refCrs.size / 2],
        refGB = refGB,
        faceIsWarmNatural = refCb <= 118.5f && refGB >= 6f
    )
}

private fun Bitmap.calibratedWarmSkinFrac(x1: Int, y1: Int, x2: Int, y2: Int, ref: WarmFaceSkinRef): Float {
    val l = x1.coerceIn(0, width - 1)
    val t = y1.coerceIn(0, height - 1)
    val r = x2.coerceIn(l, width)
    val b = y2.coerceIn(t, height)
    if (r - l < 4 || b - t < 6) return 0f
    val sx = maxOf(1, (r - l) / 8)
    val sy = maxOf(1, (b - t) / 14)
    var hits = 0
    var total = 0
    var py = t
    while (py < b) {
        var px = l
        while (px < r) {
            val p = this.getPixel(px, py)
            val pr = (p shr 16) and 0xFF
            val pg = (p shr 8) and 0xFF
            val pb = p and 0xFF
            if (isWarmOrDeepSkinPixel(pr, pg, pb)) {
                val yLuma = 0.299f * pr + 0.587f * pg + 0.114f * pb
                val cb = -0.1687f * pr - 0.3313f * pg + 0.5000f * pb + 128f
                val cr = 0.5000f * pr - 0.4187f * pg - 0.0813f * pb + 128f
                if (ExposureAndFacialHairRules.matchesFaceCalibratedColorSkin(
                        yLuma = yLuma,
                        cb = cb,
                        cr = cr,
                        gMinusB = (pg - pb).toFloat(),
                        refY = ref.refY,
                        refCb = ref.refCb,
                        refCr = ref.refCr,
                        refGB = ref.refGB,
                        useStageLit = false,
                        faceIsWarmNatural = ref.faceIsWarmNatural
                    )
                ) {
                    hits++
                }
            }
            total++
            px += sx
        }
        py += sy
    }
    return if (total >= 8) hits.toFloat() / total.toFloat() else 0f
}

/**
 * Rejects closed crew-neck/tight shirts over masculine pecs where neither the inner chest core
 * nor the torso-centered midriff band immediately below shows exposed skin.
 */
fun Bitmap.isClosedShirtOrMasculineClothedPec(
    chestBox: BoundingBox,
    faceBox: BoundingBox?,
    torsoCenterX: Float,
    torsoWidth: Float,
    hasLowerOrMidriffCue: Boolean
): Boolean {
    if (hasLowerOrMidriffCue || this.isMonochromeRegion(chestBox)) return false
    val coreX1 = chestBox.x1 + chestBox.width * 0.18f
    val coreX2 = maxOf(chestBox.x2 - chestBox.width * 0.18f, coreX1 + 6f)
    val coreY2 = maxOf(chestBox.y2 - chestBox.height * 0.12f, chestBox.y1 + 8f)
    val rawCoreY1 = maxOf(
        chestBox.y1 + chestBox.height * 0.22f,
        if (faceBox != null) faceBox.y2 + faceBox.height * 0.65f else 0f
    )
    val coreY1 = rawCoreY1.coerceIn(chestBox.y1, maxOf(chestBox.y1, coreY2 - 8f))

    val midHalfW = maxOf(minOf(torsoWidth * 0.24f, chestBox.width * 0.35f), 16f)
    val midX1 = torsoCenterX - midHalfW
    val midX2 = torsoCenterX + midHalfW
    val midY1 = chestBox.y2
    val midY2 = chestBox.y2 + chestBox.height * 0.45f

    val ref = if (faceBox != null) this.calibrateWarmFaceSkin(faceBox) else null
    val chestCoreSkinFrac = if (ref != null) {
        this.calibratedWarmSkinFrac(coreX1.toInt(), coreY1.toInt(), coreX2.toInt(), coreY2.toInt(), ref)
    } else {
        this.getSkinFraction(BoundingBox(coreX1, coreY1, coreX2, coreY2))
    }
    val centerMidriffSkinFrac = if (ref != null) {
        this.calibratedWarmSkinFrac(midX1.toInt(), midY1.toInt(), midX2.toInt(), midY2.toInt(), ref)
    } else {
        this.getSkinFraction(BoundingBox(midX1, midY1, midX2, midY2))
    }
    return ExposureAndFacialHairRules.isClosedShirtOrMasculineClothedPecMetrics(
        chestCoreSkinFrac = chestCoreSkinFrac,
        centerMidriffSkinFrac = centerMidriffSkinFrac,
        hasLowerOrMidriffCue = false
    )
}

/**
 * Checks whether a bare chest detection matches flat masculine pectoral geometry and shading
 * (continuous skin into abdomen, no deep inframammary under-fold or vertical cleavage shadow).
 */
fun Bitmap.isLikelyBareMasculineChest(
    pecBox: BoundingBox,
    partnerPecBox: BoundingBox?,
    hasBareBellyBelow: Boolean,
    hasMaleOrBellySupport: Boolean,
    requireStrictFlat: Boolean = false
): Boolean {
    val w = pecBox.width
    val h = pecBox.height
    if (w < 28f || h < 24f || this.width < 8 || this.height < 8) return false
    val isMono = this.isMonochromeRegion(pecBox)
    var coreMid = 0
    var coreLowChroma = 0
    run {
        val cl = (pecBox.x1 + w * 0.12f).toInt().coerceIn(0, width - 1)
        val ct = (pecBox.y1 + h * 0.12f).toInt().coerceIn(0, height - 1)
        val cr = (pecBox.x2 - w * 0.12f).toInt().coerceIn(cl, width)
        val cb = (pecBox.y2 - h * 0.12f).toInt().coerceIn(ct, height)
        val csx = maxOf(1, (cr - cl) / 10)
        val csy = maxOf(1, (cb - ct) / 10)
        var cy = ct
        while (cy < cb) {
            var cx = cl
            while (cx < cr) {
                val p = this.getPixel(cx, cy)
                val pr = (p shr 16) and 0xFF
                val pg = (p shr 8) and 0xFF
                val pb = p and 0xFF
                val luma = 0.299f * pr + 0.587f * pg + 0.114f * pb
                if (luma in 45f..238f) {
                    coreMid++
                    if (maxOf(pr, pg, pb) - minOf(pr, pg, pb) <= 18) coreLowChroma++
                }
                cx += csx
            }
            cy += csy
        }
    }
    val isDesaturatedCore = isMono || (coreMid >= 8 && coreLowChroma.toFloat() / coreMid.toFloat() >= 0.72f)

    fun sampleZone(x1: Float, y1: Float, x2: Float, y2: Float, stepDiv: Int = 14): Pair<Float, Float>? {
        val l = x1.toInt().coerceIn(0, width - 1)
        val t = y1.toInt().coerceIn(0, height - 1)
        val r = x2.toInt().coerceIn(l, width)
        val b = y2.toInt().coerceIn(t, height)
        if (r - l < 4 || b - t < 4) return null
        val sx = maxOf(1, (r - l) / stepDiv)
        val sy = maxOf(1, (b - t) / stepDiv)
        val lumas = ArrayList<Float>(stepDiv * stepDiv + 16)
        var hits = 0
        var total = 0
        var yy = t
        while (yy < b) {
            var xx = l
            while (xx < r) {
                val p = this.getPixel(xx, yy)
                val pr = (p shr 16) and 0xFF
                val pg = (p shr 8) and 0xFF
                val pb = p and 0xFF
                val luma = 0.299f * pr + 0.587f * pg + 0.114f * pb
                lumas.add(luma)
                val hit = if (isDesaturatedCore) {
                    luma in 45f..238f && (maxOf(pr, pg, pb) - minOf(pr, pg, pb)) <= 22
                } else {
                    isHumanSkinPixel(pr, pg, pb)
                }
                if (hit) hits++
                total++
                xx += sx
            }
            yy += sy
        }
        if (total < 6 || lumas.isEmpty()) return null
        lumas.sort()
        return Pair(lumas[lumas.size / 2], hits.toFloat() / total.toFloat())
    }

    val coreSample = sampleZone(
        pecBox.x1 + w * 0.12f,
        pecBox.y1 + h * 0.12f,
        pecBox.x2 - w * 0.12f,
        pecBox.y2 - h * 0.12f
    ) ?: return false
    val pecMedY = coreSample.first
    val pecSurfaceFrac = coreSample.second
    if (pecMedY < 40f) return false

    val underSample = sampleZone(
        pecBox.x1 + w * 0.18f,
        pecBox.y2 - h * 0.16f,
        pecBox.x2 - w * 0.18f,
        pecBox.y2 + h * 0.14f
    )
    val underFoldRatio = if (underSample != null) underSample.first / pecMedY else 0f

    val abdX1 = if (partnerPecBox != null) minOf(pecBox.centerX, partnerPecBox.centerX) else pecBox.x1 + w * 0.10f
    val abdX2 = if (partnerPecBox != null) maxOf(pecBox.centerX, partnerPecBox.centerX) else pecBox.x2 - w * 0.10f
    val abdSample = sampleZone(abdX1, pecBox.y2 + 4f, abdX2, pecBox.y2 + h * 0.85f)
    val abdomenSkinOrMonoFrac = abdSample?.second ?: 0f
    val abdomenLumaDiff = if (abdSample != null) kotlin.math.abs(abdSample.first - pecMedY) else Float.MAX_VALUE
    val hasAbdomenContinuity = hasBareBellyBelow || abdomenSkinOrMonoFrac >= 0.55f

    val sternumRatio = if (partnerPecBox != null) {
        val leftPec = if (pecBox.centerX <= partnerPecBox.centerX) pecBox else partnerPecBox
        val rightPec = if (pecBox.centerX <= partnerPecBox.centerX) partnerPecBox else pecBox
        val gapMid = (leftPec.x2 + rightPec.x1) / 2f
        val rawStX1 = leftPec.x2 - leftPec.width * 0.22f
        val rawStX2 = rightPec.x1 + rightPec.width * 0.22f
        val stX1 = if (rawStX2 - rawStX1 < 8f) gapMid - 4f else rawStX1
        val stX2 = if (rawStX2 - rawStX1 < 8f) gapMid + 4f else rawStX2
        val stY1 = minOf(leftPec.y1, rightPec.y1) + h * 0.15f
        val stY2 = maxOf(leftPec.y2, rightPec.y2) - h * 0.15f
        sampleZone(stX1, stY1, stX2, stY2)?.let { it.first / pecMedY }
    } else {
        null
    }

    val adjacentChestFlat = if (partnerPecBox == null && !requireStrictFlat) {
        val sL = sampleZone(pecBox.x1 - w * 0.45f, pecBox.y1 + h * 0.15f, pecBox.x1 + w * 0.10f, pecBox.y2 - h * 0.15f)
        val sR = sampleZone(pecBox.x2 - w * 0.10f, pecBox.y1 + h * 0.15f, pecBox.x2 + w * 0.45f, pecBox.y2 - h * 0.15f)
        listOfNotNull(sL, sR).any { (sideY, sideFrac) ->
            sideFrac >= 0.82f && (sideY / pecMedY) >= 0.92f
        }
    } else {
        false
    }

    return ExposureAndFacialHairRules.isBareMasculinePecMetrics(
        widthToHeight = w / maxOf(h, 1f),
        pecSurfaceFrac = pecSurfaceFrac,
        hasAbdomenContinuity = hasAbdomenContinuity,
        underFoldRatio = underFoldRatio,
        abdomenLumaDiff = abdomenLumaDiff,
        sternumRatio = sternumRatio,
        hasMaleOrBellySupport = hasMaleOrBellySupport,
        requireStrictFlat = requireStrictFlat,
        adjacentChestFlat = adjacentChestFlat
    )
}

/**
 * Returns true for uniform yellowish sculpted/baked dough figures (e.g. gingerbread cookies)
 * where most of the body matches warm skin chrominance with unnaturally low Cr variance and R-G < G-B.
 */
fun Bitmap.isUniformYellowishDoughBody(box: BoundingBox): Boolean {
    val bW = this.width
    val bH = this.height
    val l = box.x1.toInt().coerceIn(0, (bW - 1).coerceAtLeast(0))
    val t = box.y1.toInt().coerceIn(0, (bH - 1).coerceAtLeast(0))
    val r = box.x2.toInt().coerceIn(l, bW)
    val b = box.y2.toInt().coerceIn(t, bH)
    if (r - l < 24 || b - t < 24) return false
    if (this.isMonochromeRegion(box)) return false

    val sx = maxOf(1, (r - l) / 16)
    val sy = maxOf(1, (b - t) / 16)
    var warmCount = 0
    var total = 0
    val crs = ArrayList<Float>(256)
    val rgs = ArrayList<Float>(256)
    val gbs = ArrayList<Float>(256)
    var yy = t
    while (yy < b) {
        var xx = l
        while (xx < r) {
            val p = this.getPixel(xx, yy)
            val pr = (p shr 16) and 0xFF
            val pg = (p shr 8) and 0xFF
            val pb = p and 0xFF
            if (isWarmOrDeepSkinPixel(pr, pg, pb)) {
                warmCount++
                crs.add(0.5000f * pr - 0.4187f * pg - 0.0813f * pb + 128f)
                rgs.add((pr - pg).toFloat())
                gbs.add((pg - pb).toFloat())
            }
            total++
            xx += sx
        }
        yy += sy
    }
    if (total < 16 || crs.size < 12) return false
    val meanCr = crs.sum() / crs.size
    var varSum = 0f
    for (c in crs) {
        val d = c - meanCr
        varSum += d * d
    }
    val crStd = kotlin.math.sqrt(varSum / crs.size)
    crs.sort(); rgs.sort(); gbs.sort()
    return ExposureAndFacialHairRules.isUniformYellowishDoughBody(
        warmSkinFrac = warmCount.toFloat() / total.toFloat(),
        medCr = crs[crs.size / 2],
        crStd = crStd,
        medRG = rgs[rgs.size / 2],
        medGB = gbs[gbs.size / 2]
    )
}

/**
 * Scans horizontally outward from [bodyBox] in 16px strips using a 36px sliding vertical window
 * to cover outstretched bare arms matching [faceBox]'s calibrated skin tone.
 */
fun Bitmap.findExposedArmExtent(
    bodyBox: BoundingBox,
    faceBox: BoundingBox,
    minLeftX: Float,
    maxRightX: Float
): Pair<Float, Float>? {
    if (faceBox.height < 24f || this.isMonochromeRegion(faceBox)) return null
    val ref = this.calibrateWarmFaceSkin(faceBox) ?: return null

    val stripW = 16
    val winH = 36
    val winStep = 16
    val maxReach = faceBox.width * 3.2f
    val scanTop = bodyBox.y1.toInt().coerceIn(0, (height - 1).coerceAtLeast(0))
    val scanBot = minOf(bodyBox.y2, bodyBox.y1 + faceBox.height * 3.8f).toInt().coerceIn(scanTop, height)
    if (scanBot - scanTop < 12) return null

    fun maxWindowSkinFrac(sx1: Int, sx2: Int): Float {
        val l = sx1.coerceIn(0, width - 1)
        val r = sx2.coerceIn(l, width)
        if (r - l < 4) return 0f
        var best = 0f
        var stripHits = 0
        var stripTotal = 0
        var wy = scanTop
        while (wy < scanBot) {
            val wyEnd = minOf(wy + winH, scanBot)
            if (wyEnd - wy >= 12) {
                var hits = 0
                var total = 0
                var py = wy
                while (py < wyEnd) {
                    var px = l
                    while (px < r) {
                        val p = this.getPixel(px, py)
                        val pr = (p shr 16) and 0xFF
                        val pg = (p shr 8) and 0xFF
                        val pb = p and 0xFF
                        if (isWarmOrDeepSkinPixel(pr, pg, pb)) {
                            val yLuma = 0.299f * pr + 0.587f * pg + 0.114f * pb
                            val cb = -0.1687f * pr - 0.3313f * pg + 0.5000f * pb + 128f
                            val cr = 0.5000f * pr - 0.4187f * pg - 0.0813f * pb + 128f
                            if (ExposureAndFacialHairRules.matchesFaceCalibratedColorSkin(
                                    yLuma = yLuma,
                                    cb = cb,
                                    cr = cr,
                                    gMinusB = (pg - pb).toFloat(),
                                    refY = ref.refY,
                                    refCb = ref.refCb,
                                    refCr = ref.refCr,
                                    refGB = ref.refGB,
                                    useStageLit = false,
                                    faceIsWarmNatural = ref.faceIsWarmNatural
                                )
                            ) {
                                hits++
                                stripHits++
                            }
                        }
                        total++
                        stripTotal++
                        px += 4
                    }
                    py += 4
                }
                if (total >= 8) {
                    val f = hits.toFloat() / total.toFloat()
                    if (f > best) best = f
                }
            }
            wy += winStep
        }
        if (stripTotal >= 16 && ExposureAndFacialHairRules.isArmStripBackgroundWall(stripHits.toFloat() / stripTotal.toFloat())) {
            return 0f
        }
        return best
    }

    var extLeft = bodyBox.x1
    val leftLimit = maxOf(minLeftX, bodyBox.x1 - maxReach).toInt()
    var lx = bodyBox.x1.toInt()
    var leftMiss = 0
    while (lx - stripW >= leftLimit) {
        val frac = maxWindowSkinFrac(lx - stripW, lx)
        if (frac >= 0.22f) {
            extLeft = (lx - stripW).toFloat()
            leftMiss = 0
        } else if (frac >= 0.12f && leftMiss == 0) {
            leftMiss = 1
        } else {
            break
        }
        lx -= stripW
    }

    var extRight = bodyBox.x2
    val rightLimit = minOf(maxRightX, bodyBox.x2 + maxReach).toInt()
    var rx = bodyBox.x2.toInt()
    var rightMiss = 0
    while (rx + stripW <= rightLimit) {
        val frac = maxWindowSkinFrac(rx, rx + stripW)
        if (frac >= 0.22f) {
            extRight = (rx + stripW).toFloat()
            rightMiss = 0
        } else if (frac >= 0.12f && rightMiss == 0) {
            rightMiss = 1
        } else {
            break
        }
        rx += stripW
    }

    return if (extLeft < bodyBox.x1 || extRight > bodyBox.x2) Pair(extLeft, extRight) else null
}

/**
 * Checks whether bare shin/ankle skin matching [faceBox]'s skin tone extends directly above [footBox].
 */
fun Bitmap.hasExposedLegsAboveFoot(
    footBox: BoundingBox,
    personBox: BoundingBox,
    faceBox: BoundingBox
): Boolean {
    if (this.isMonochromeRegion(faceBox)) return false
    val ref = this.calibrateWarmFaceSkin(faceBox) ?: return false
    val x1 = (footBox.centerX - maxOf(footBox.width * 1.1f, personBox.width * 0.45f))
        .coerceAtLeast(personBox.x1 - 24f).toInt()
    val x2 = (footBox.centerX + maxOf(footBox.width * 1.1f, personBox.width * 0.45f))
        .coerceAtMost(personBox.x2 + 24f).toInt()
    val y1 = maxOf(personBox.y2 - 36f, footBox.y1 - maxOf(footBox.height * 1.8f, 60f)).toInt()
    val y2 = (footBox.y1 + footBox.height * 0.35f).toInt()
    return this.calibratedWarmSkinFrac(x1, y1, x2, y2, ref) >= 0.16f
}

/**
 * Detects a strong blue/cyan club-lighting cast across full, bottom, or top bands of the frame.
 */
fun Bitmap.findStrongBlueCastBand(): BoundingBox? {
    val bW = this.width
    val bH = this.height
    if (bW < 64 || bH < 64) return null
    val probes = arrayOf(
        floatArrayOf(0.05f, 0.95f, 0.08f, 0.88f, 1f),
        floatArrayOf(0.05f, 0.95f, 0.42f, 0.76f, 0f),
        floatArrayOf(0.05f, 0.95f, 0.08f, 0.46f, 0f),
        floatArrayOf(0.04f, 0.48f, 0.40f, 0.58f, 0f),
        floatArrayOf(0.52f, 0.96f, 0.40f, 0.58f, 0f),
        floatArrayOf(0.04f, 0.48f, 0.30f, 0.72f, 0f),
        floatArrayOf(0.52f, 0.96f, 0.30f, 0.72f, 0f)
    )
    for (probe in probes) {
        val x0f = probe[0]; val x1f = probe[1]
        val y0f = probe[2]; val y1f = probe[3]
        val isFull = probe[4] > 0.5f
        val x0 = (bW * x0f).toInt()
        val x1 = (bW * x1f).toInt()
        val y0 = (bH * y0f).toInt()
        val y1 = (bH * y1f).toInt()
        var sumR = 0L; var sumG = 0L; var sumB = 0L
        var warm = 0; var count = 0
        for (ri in 0 until 12) {
            val y = (y0 + ((y1 - y0) * ri) / 11).coerceIn(0, bH - 1)
            for (ci in 0 until 12) {
                val x = (x0 + ((x1 - x0) * ci) / 11).coerceIn(0, bW - 1)
                val p = this.getPixel(x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (maxOf(r, g, b) <= 25) continue
                sumR += r; sumG += g; sumB += b
                if (r - b >= 8) warm++
                count++
            }
        }
        if (count >= 16 && ExposureAndFacialHairRules.hasStrongBlueColorCast(
                meanR = sumR.toFloat() / count,
                meanG = sumG.toFloat() / count,
                meanB = sumB.toFloat() / count,
                warmFrac = warm.toFloat() / count
            )
        ) {
            return if (isFull) BoundingBox(0f, 0f, bW.toFloat(), bH.toFloat())
            else BoundingBox(bW * x0f, bH * y0f, bW * x1f, bH * y1f)
        }
    }
    return null
}

/**
 * Returns a mutable ARGB_8888 copy with white balance (or cyan/blue club-light reflectance
 * reconstruction when red is depleted) applied inside [band].
 */
fun Bitmap.withWhiteBalancedBand(band: BoundingBox): Bitmap {
    val copy = this.copy(Bitmap.Config.ARGB_8888, true)
    val l = band.x1.toInt().coerceIn(0, copy.width - 1)
    val t = band.y1.toInt().coerceIn(0, copy.height - 1)
    val r = band.x2.toInt().coerceIn(l + 1, copy.width)
    val b = band.y2.toInt().coerceIn(t + 1, copy.height)
    val w = r - l
    val h = b - t
    val pixels = IntArray(w * h)
    copy.getPixels(pixels, 0, w, l, t, w, h)
    var sumR = 0L; var sumG = 0L; var sumB = 0L; var count = 0
    for (p in pixels) {
        val pr = (p shr 16) and 0xFF
        val pg = (p shr 8) and 0xFF
        val pb = p and 0xFF
        if (maxOf(pr, pg, pb) > 25) {
            sumR += pr; sumG += pg; sumB += pb; count++
        }
    }
    if (count > 0) {
        val mR = sumR.toFloat() / count
        val mG = sumG.toFloat() / count
        val mB = sumB.toFloat() / count
        if (mR < mG * 0.78f && mB > mR * 1.35f) {
            for (i in pixels.indices) {
                val p = pixels[i]
                val a = p and -0x1000000
                val pr = (p shr 16) and 0xFF
                val pg = (p shr 8) and 0xFF
                val pb = p and 0xFF
                val y = 0.20f * pr + 0.50f * pg + 0.30f * pb
                val cyan = maxOf(0f, minOf(pg, pb).toFloat() - pr.toFloat())
                // Weight color restoration by luminance and cyan cast so shadowed/warm skin stays intact.
                val weight = ((y - 34f) / 34f).coerceIn(0f, 1f) * (cyan / 18f).coerceIn(0f, 1f)
                val nr = (pr * (1f - weight) + (y + cyan * 0.42f) * weight).toInt().coerceIn(0, 255)
                val ng = (pg * (1f - weight) + (y * 0.94f - cyan * 0.04f) * weight).toInt().coerceIn(0, 255)
                val nb = (pb * (1f - weight) + (y * 0.86f - cyan * 0.18f) * weight).toInt().coerceIn(0, 255)
                pixels[i] = a or (nr shl 16) or (ng shl 8) or nb
            }
        } else {
            val avg = (mR + mG + mB) / 3f
            val sR = avg / maxOf(mR, 1f)
            val sG = avg / maxOf(mG, 1f)
            val sB = avg / maxOf(mB, 1f)
            for (i in pixels.indices) {
                val p = pixels[i]
                val a = p and -0x1000000
                val nr = (((p shr 16) and 0xFF) * sR).toInt().coerceIn(0, 255)
                val ng = (((p shr 8) and 0xFF) * sG).toInt().coerceIn(0, 255)
                val nb = ((p and 0xFF) * sB).toInt().coerceIn(0, 255)
                pixels[i] = a or (nr shl 16) or (ng shl 8) or nb
            }
        }
        copy.setPixels(pixels, 0, w, l, t, w, h)
    }
    return copy
}

/**
 * Pure JVM-testable synthetic / animation / CGI classifier metrics.
 */
object SyntheticImageRules {
    fun isLikelySynthetic(
        insideFlatRatio: Float,
        insideUniqueColors: Int,
        outerZeroDiffRatio: Float,
        outerDominantBgRatio: Float,
        sideZeroDiffRatio: Float = 0f,
        sideTop2BinRatio: Float = 0f,
        sideUniqueColors: Int = Int.MAX_VALUE,
        hasConfidentRealFace: Boolean = false,
        isMonochrome: Boolean = false
    ): Boolean {
        // Real B&W photos only occupy ~12-16 RGB 4-bit buckets, so use stricter line-art/icon thresholds on monochrome
        if (isMonochrome) {
            return insideFlatRatio >= 0.86f && insideUniqueColors <= 20
        }
        // 1. Flat 2D cartoons, vector graphics, icons, anime cel-shading
        if (insideFlatRatio >= 0.74f && insideUniqueColors <= 42) return true
        // Backdrop-based & smooth-shaded 3D CGI rules must NOT reject real studio human photos with a confident real face
        if (!hasConfidentRealFace) {
            if (insideFlatRatio >= 0.76f && insideUniqueColors <= 72) return true
            // 2. Single-tone noiseless 3D CGI backdrop
            if (outerZeroDiffRatio >= 0.62f && outerDominantBgRatio >= 0.55f) return true
            // 3. Two-tone wall+floor 3D CGI studio backdrop (measured on left/right side strips at subject height)
            if (sideZeroDiffRatio >= 0.80f && sideTop2BinRatio >= 0.76f && sideUniqueColors <= 18) return true
        }
        return false
    }

    fun isLikelyMedicalOrCellIllustration(
        purpleFrac: Float,
        yellowFrac: Float,
        flatRatio: Float
    ): Boolean = (purpleFrac >= 0.025f && yellowFrac >= 0.04f && flatRatio >= 0.50f) ||
        (yellowFrac >= 0.24f && flatRatio >= 0.50f)
}

/**
 * Returns true for smooth 3D medical/organ/cell illustrations (e.g., pink liver cells with
 * purple nuclei and yellow lipid droplets) that NudeNet can mistake for exposed skin.
 */
fun Bitmap.isLikelyMedicalOrganOrCellAnimation(box: BoundingBox): Boolean {
    val bW = this.width
    val bH = this.height
    if (bW < 32 || bH < 32) return false
    val padX = box.width * 0.25f
    val padY = box.height * 0.25f
    val l = (box.x1 - padX).toInt().coerceIn(0, bW - 2)
    val t = (box.y1 - padY).toInt().coerceIn(0, bH - 2)
    val r = (box.x2 + padX).toInt().coerceIn(l + 2, bW)
    val b = (box.y2 + padY).toInt().coerceIn(t + 2, bH)
    val sx = maxOf(1, (r - l) / 14)
    val sy = maxOf(1, (b - t) / 14)
    var purple = 0
    var yellow = 0
    var flat = 0
    var total = 0
    var pairs = 0
    var yy = t
    while (yy < b - 1) {
        var xx = l
        while (xx < r - 1) {
            val p = this.getPixel(xx, yy)
            val pr = (p shr 16) and 0xFF
            val pg = (p shr 8) and 0xFF
            val pb = p and 0xFF
            if (pb > pg + 22 && pr > pg + 16 && pr > 90) purple++
            if (pr > 165 && pg > 140 && pg > pb + 38 && (pr - pg) < 48) yellow++
            total++

            val pR = this.getPixel(xx + 1, yy)
            val dR = kotlin.math.abs(pr - ((pR shr 16) and 0xFF)) +
                kotlin.math.abs(pg - ((pR shr 8) and 0xFF)) +
                kotlin.math.abs(pb - (pR and 0xFF))
            if (dR <= 2) flat++
            pairs++

            val pD = this.getPixel(xx, yy + 1)
            val dD = kotlin.math.abs(pr - ((pD shr 16) and 0xFF)) +
                kotlin.math.abs(pg - ((pD shr 8) and 0xFF)) +
                kotlin.math.abs(pb - (pD and 0xFF))
            if (dD <= 2) flat++
            pairs++

            xx += sx
        }
        yy += sy
    }
    if (total < 16 || pairs < 16) return false
    return SyntheticImageRules.isLikelyMedicalOrCellIllustration(
        purpleFrac = purple.toFloat() / total.toFloat(),
        yellowFrac = yellow.toFloat() / total.toFloat(),
        flatRatio = flat.toFloat() / pairs.toFloat()
    )
}

/**
 * Fast (<2ms) pixel-level discriminator distinguishing 2D cartoons/vector art and noiseless 3D CGI
 * workout/app animations from real camera photographs of humans.
 */
fun Bitmap.isLikelySyntheticOrAnimation(
    box: BoundingBox,
    hasConfidentRealFace: Boolean = false
): Boolean {
    val bWidth = this.width
    val bHeight = this.height
    if (bWidth < 32 || bHeight < 32) return false

    val ix1 = box.x1.toInt().coerceIn(0, bWidth - 2)
    val iy1 = box.y1.toInt().coerceIn(0, bHeight - 2)
    val ix2 = box.x2.toInt().coerceIn(ix1 + 2, bWidth)
    val iy2 = box.y2.toInt().coerceIn(iy1 + 2, bHeight)
    val iw = ix2 - ix1
    val ih = iy2 - iy1
    if (iw < 12 || ih < 12) return false

    val stepX = maxOf(1, iw / 16)
    val stepY = maxOf(1, ih / 16)
    var flatPairs = 0
    var totalPairs = 0
    var chromaHits = 0
    var midtoneHits = 0
    val quantizedColors = HashSet<Int>(64)
    val quantizedLuma6 = HashSet<Int>(64)

    var y = iy1
    while (y < iy2 - 1) {
        var x = ix1
        while (x < ix2 - 1) {
            val p = this.getPixel(x, y)
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val maxC = maxOf(r, g, b)
            val minC = minOf(r, g, b)
            if (maxC > 18 && minC < 242) {
                midtoneHits++
                if (maxC - minC >= 14) chromaHits++
            }
            if (maxC > 5) {
                quantizedColors.add(((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4))
                val luma = (0.299f * r + 0.587f * g + 0.114f * b).toInt().coerceIn(0, 255)
                quantizedLuma6.add(luma shr 2)
                val pr = this.getPixel(x + 1, y)
                val rr = (pr shr 16) and 0xFF
                val gr = (pr shr 8) and 0xFF
                val br = pr and 0xFF
                if (maxOf(rr, gr, br) > 5) {
                    val diffH = kotlin.math.abs(r - rr) + kotlin.math.abs(g - gr) + kotlin.math.abs(b - br)
                    if (diffH <= 2) flatPairs++
                    totalPairs++
                }
                val pb = this.getPixel(x, y + 1)
                val rb = (pb shr 16) and 0xFF
                val gb = (pb shr 8) and 0xFF
                val bb = pb and 0xFF
                if (maxOf(rb, gb, bb) > 5) {
                    val diffV = kotlin.math.abs(r - rb) + kotlin.math.abs(g - gb) + kotlin.math.abs(b - bb)
                    if (diffV <= 2) flatPairs++
                    totalPairs++
                }
            }
            x += stepX
        }
        y += stepY
    }

    val insideFlatRatio = if (totalPairs > 0) flatPairs.toFloat() / totalPairs.toFloat() else 0f
    val chromaFrac = if (midtoneHits > 0) chromaHits.toFloat() / midtoneHits.toFloat() else 0f
    val isMonochrome = ExposureAndFacialHairRules.isMonochromeMetrics(chromaFrac, midtoneHits)
    val uniqueColors = if (isMonochrome) quantizedLuma6.size else quantizedColors.size

    // Sample 1.35x expanded outer region around the candidate box for rendered studio backdrop
    val padX = (iw * 0.35f).toInt().coerceAtLeast(16)
    val padY = (ih * 0.25f).toInt().coerceAtLeast(16)
    val ox1 = (ix1 - padX).coerceIn(0, bWidth - 2)
    val oy1 = (iy1 - padY).coerceIn(0, bHeight - 2)
    val ox2 = (ix2 + padX).coerceIn(ox1 + 2, bWidth)
    val oy2 = (iy2 + padY).coerceIn(oy1 + 2, bHeight)

    // Estimate dominant border background color from 4 corners of outer box
    val cornerPixels = intArrayOf(
        this.getPixel(ox1, oy1),
        this.getPixel(ox2 - 1, oy1),
        this.getPixel(ox1, oy2 - 1),
        this.getPixel(ox2 - 1, oy2 - 1)
    )
    val validCorners = cornerPixels.filter { p ->
        maxOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) > 5
    }
    val refPixel = validCorners.firstOrNull() ?: cornerPixels[0]
    val refR = (refPixel shr 16) and 0xFF
    val refG = (refPixel shr 8) and 0xFF
    val refB = refPixel and 0xFF

    val oStepX = maxOf(1, (ox2 - ox1) / 22)
    val oStepY = maxOf(1, (oy2 - oy1) / 22)
    var zeroDiffCount = 0
    var zeroDiffTotal = 0
    var domBgCount = 0
    var domBgTotal = 0

    var oy = oy1
    while (oy < oy2) {
        var ox = ox1
        while (ox < ox2 - 1) {
            val p = this.getPixel(ox, oy)
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            if (maxOf(r, g, b) > 5) {
                domBgTotal++
                if (kotlin.math.abs(r - refR) <= 10 && kotlin.math.abs(g - refG) <= 10 && kotlin.math.abs(b - refB) <= 10) {
                    domBgCount++
                }
                val p2 = this.getPixel(ox + 1, oy)
                val r2 = (p2 shr 16) and 0xFF
                val g2 = (p2 shr 8) and 0xFF
                val b2 = p2 and 0xFF
                if (maxOf(r2, g2, b2) > 5) {
                    zeroDiffTotal++
                    if (r == r2 && g == g2 && b == b2) {
                        zeroDiffCount++
                    }
                }
            }
            ox += oStepX
        }
        oy += oStepY
    }

    val outerZeroDiffRatio = if (zeroDiffTotal > 0) zeroDiffCount.toFloat() / zeroDiffTotal.toFloat() else 0f
    val outerDominantBgRatio = if (domBgTotal > 0) domBgCount.toFloat() / domBgTotal.toFloat() else 0f

    // Sample left and right outer side strips strictly at subject height [iy1..iy2) (excludes UI chrome above/below).
    // For narrow/centered subjects (e.g. 3D workout animations with outstretched arms), sample far studio strips past the arm zone first.
    val sideStepY = maxOf(1, ih / 22)

    fun evaluateSideStrips(
        leftStart: Int,
        leftEnd: Int,
        rightStart: Int,
        rightEnd: Int,
        requireBothSides: Boolean = false
    ): Triple<Float, Float, Int>? {
        val bins = HashMap<Int, Int>(32)
        var leftSamples = 0
        var rightSamples = 0
        var zCount = 0
        var zTotal = 0

        fun isDarkUiChrome(r: Int, g: Int, b: Int): Boolean {
            val maxC = maxOf(r, g, b)
            val minC = minOf(r, g, b)
            return maxC <= 54 && (maxC - minC) <= 8
        }

        fun sampleStrip(stripStart: Int, stripEnd: Int, isLeft: Boolean) {
            val stripW = stripEnd - stripStart
            if (stripW < 8) return
            val stripStepX = maxOf(1, stripW / 14)
            var sy = iy1
            while (sy < iy2) {
                var sx = stripStart
                while (sx < stripEnd - 1) {
                    val p = this.getPixel(sx, sy)
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    if (!isDarkUiChrome(r, g, b)) {
                        if (isLeft) leftSamples++ else rightSamples++
                        val q = ((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4)
                        bins[q] = (bins[q] ?: 0) + 1
                        val p2 = this.getPixel(sx + 1, sy)
                        val r2 = (p2 shr 16) and 0xFF
                        val g2 = (p2 shr 8) and 0xFF
                        val b2 = p2 and 0xFF
                        if (!isDarkUiChrome(r2, g2, b2)) {
                            zTotal++
                            if (r == r2 && g == g2 && b == b2) {
                                zCount++
                            }
                        }
                    }
                    sx += stripStepX
                }
                sy += sideStepY
            }
        }

        sampleStrip(leftStart, leftEnd, isLeft = true)
        sampleStrip(rightStart, rightEnd, isLeft = false)
        val samples = leftSamples + rightSamples
        if (samples < 24 || zTotal < 16) return null
        if (requireBothSides && (leftSamples < 12 || rightSamples < 12)) return null
        val zRatio = zCount.toFloat() / zTotal.toFloat()
        val top2Ratio = bins.values.sortedDescending().take(2).sum().toFloat() / samples.toFloat()
        return Triple(zRatio, top2Ratio, bins.size)
    }

    val farSideMetrics = if (iw < (bWidth * 0.45f).toInt()) {
        val armSkip = maxOf((iw * 0.50f).toInt(), 60)
        val farReach = maxOf((iw * 1.80f).toInt(), 220)
        evaluateSideStrips(
            leftStart = (ix1 - farReach).coerceAtLeast(0),
            leftEnd = (ix1 - armSkip).coerceAtLeast(0),
            rightStart = (ix2 + armSkip).coerceAtMost(bWidth),
            rightEnd = (ix2 + farReach).coerceAtMost(bWidth),
            requireBothSides = true
        )
    } else {
        null
    }
    val sideMetrics = farSideMetrics ?: evaluateSideStrips(ox1, ix1, ix2, ox2)
    val sideZeroDiffRatio = sideMetrics?.first ?: 0f
    val sideTop2BinRatio = sideMetrics?.second ?: 0f
    val sideUniqueColors = sideMetrics?.third ?: Int.MAX_VALUE

    return SyntheticImageRules.isLikelySynthetic(
        insideFlatRatio = insideFlatRatio,
        insideUniqueColors = uniqueColors,
        outerZeroDiffRatio = outerZeroDiffRatio,
        outerDominantBgRatio = outerDominantBgRatio,
        sideZeroDiffRatio = sideZeroDiffRatio,
        sideTop2BinRatio = sideTop2BinRatio,
        sideUniqueColors = sideUniqueColors,
        hasConfidentRealFace = hasConfidentRealFace,
        isMonochrome = isMonochrome
    )
}

