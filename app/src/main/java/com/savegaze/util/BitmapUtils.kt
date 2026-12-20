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

    val resized = if (srcW == newW && srcH == newH) {
        this
    } else {
        Bitmap.createScaledBitmap(this, newW, newH, true)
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

private fun isHumanSkinPixel(r: Int, g: Int, b: Int): Boolean {
    if (isRedOnionPixel(r, g, b)) return false
    val maxC = maxOf(r, g, b)
    val minC = minOf(r, g, b)
    val chroma = maxC - minC
    // Reject neutral grays, white walls, silver furniture, and dark shadows
    if (chroma < 8) return false

    val cb = (-0.1687f * r - 0.3313f * g + 0.5000f * b + 128f).toInt()
    val cr = (0.5000f * r - 0.4187f * g - 0.0813f * b + 128f).toInt()

    // 1. Standard warm human skin cluster (rejects burgundy/magenta fabrics where B far exceeds G)
    val isWarmSkin = (r > 32 && g > 20 && b > 14) &&
        chroma >= 14 &&
        (r > g && r > b && (r - g) >= 6 && b <= g + 12) &&
        (cb in 74..130) &&
        (cr in 132..176)

    // 2. Deep melanin / low-light skin cluster (indoor mirror / dim ambient lighting)
    val isDeepSkin = (r in 24..75 && g in 14..55 && b in 10..45) &&
        chroma >= 8 &&
        (r > g && r > b && (r - g) >= 4 && (r - b) >= 8 && b <= g + 6) &&
        (cb in 78..132) &&
        (cr in 131..176)

    // 3. Cool / neon / ambient lit human skin (rejects navy, indigo, blue, and lavender fabrics)
    val isCoolSkin = (r > 40 && g > 28 && b > 24) &&
        chroma >= 14 &&
        (cb in 84..138) &&
        (cr in 128..168) &&
        (r >= g * 0.90f) &&
        (b <= r + 14) &&
        (b <= g + 18) &&
        !(g > r + 8 && g > b + 8)

    return isWarmSkin || isDeepSkin || isCoolSkin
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

    val halfSpan = maxOf(anchorBox.width * 0.8f, bWidth * 0.30f, 40f)
    val sampleLeft = (anchorBox.centerX - halfSpan).toInt().coerceIn(0, bWidth - 1)
    val sampleRight = (anchorBox.centerX + halfSpan).toInt().coerceIn(0, bWidth - 1)
    if (sampleRight <= sampleLeft) return bHeight.toFloat()
    val step = maxOf(1, (sampleRight - sampleLeft) / 10)

    var consecutiveUiRows = 0
    var firstBandY = -1

    for (y in checkYStart until bHeight - 4 step 3) {
        var uiBgCount = 0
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
            // Web light mode page background (#f5f5f5 to #ffffff)
            val isLightUi = (r >= 242 && g >= 242 && b >= 242)
            // Blue action buttons ("Visit")
            val isActionBtn = (b > 190 && b > r + 38 && b > g + 20)

            if (isPureBlackBar || isDarkUi || isLightUi) {
                uiBgCount++
            }
            if (isActionBtn) {
                actionBtnCount++
            }
            total++
            x += step
        }

        val isUniformRow = (maxR - minR <= 8) && (maxG - minG <= 8) && (maxB - minB <= 8)
        val matchesBoundary = total > 0 && ((isUniformRow && uiBgCount.toFloat() / total >= 0.80f) || actionBtnCount.toFloat() / total >= 0.80f)
        if (matchesBoundary) {
            if (consecutiveUiRows == 0) firstBandY = y
            consecutiveUiRows++
            if (consecutiveUiRows >= 3) {
                return firstBandY.toFloat()
            }
        } else {
            consecutiveUiRows = 0
            firstBandY = -1
        }
    }
    return bHeight.toFloat()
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
                if (isHumanSkinPixel(r, g, b)) {
                    skinCount++
                    if (px < bandMinX) bandMinX = px
                    if (px > bandMaxX) bandMaxX = px
                }
                total++
                px += stepX
            }
            py += stepY
        }

        val frac = if (total > 0) skinCount.toFloat() / total.toFloat() else 0f
        if (skinCount >= 3 && frac >= 0.05f) {
            foundAny = true
            consecutiveMisses = 0
            if (bandMinX < minSkinX) minSkinX = bandMinX
            if (bandMaxX > maxSkinX) maxSkinX = bandMaxX
            maxSkinY = bandEnd
        } else {
            consecutiveMisses++
            if (consecutiveMisses >= 2) break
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
        hasConfidentRealFace: Boolean = false
    ): Boolean {
        // 1. Flat 2D cartoons, vector graphics, icons, anime cel-shading
        if (insideFlatRatio >= 0.74f && insideUniqueColors <= 42) return true
        // Backdrop-based 3D CGI rules must NOT reject real studio human photos with a confident real face
        if (!hasConfidentRealFace) {
            // 2. Single-tone noiseless 3D CGI backdrop
            if (outerZeroDiffRatio >= 0.62f && outerDominantBgRatio >= 0.55f) return true
            // 3. Two-tone wall+floor 3D CGI studio backdrop (measured on left/right side strips at subject height)
            if (sideZeroDiffRatio >= 0.80f && sideTop2BinRatio >= 0.76f && sideUniqueColors <= 18) return true
        }
        return false
    }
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
    val quantizedColors = HashSet<Int>(64)

    var y = iy1
    while (y < iy2 - 1) {
        var x = ix1
        while (x < ix2 - 1) {
            val p = this.getPixel(x, y)
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            if (maxOf(r, g, b) > 5) {
                quantizedColors.add(((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4))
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
    val uniqueColors = quantizedColors.size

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
        hasConfidentRealFace = hasConfidentRealFace
    )
}

