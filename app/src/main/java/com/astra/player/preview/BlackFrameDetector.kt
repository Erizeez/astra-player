package com.astra.player.preview

import android.graphics.Bitmap
import kotlin.math.sqrt

data class FrameLuminanceStats(
    val darkRatio: Float,
    val meanLuma: Float,
    val lumaStdDev: Float,
    val isBlack: Boolean,
)

/**
 * Lightweight luminance analyzer for 192x108 preview tiles.
 *
 * Detects intro/fade-to-black frames where most of the frame area is black so cover thumbnails
 * in grid view and single-thumbnail list view automatically advance to the first visible scene.
 */
object BlackFrameDetector {

    const val DEFAULT_DARK_LUMA_THRESHOLD = 20
    const val DEFAULT_DARK_RATIO_CUTOFF = 0.85f
    const val DEFAULT_LOW_MEAN_LUMA_CUTOFF = 14f
    const val DEFAULT_LOW_STDDEV_CUTOFF = 10f

    fun analyzeBitmapTile(
        bitmap: Bitmap,
        slot: Int,
        tileWidth: Int,
        tileHeight: Int,
        stride: Int = 4,
    ): FrameLuminanceStats {
        if (bitmap.isRecycled || tileWidth <= 0 || tileHeight <= 0 || slot < 0) {
            return FrameLuminanceStats(darkRatio = 1f, meanLuma = 0f, lumaStdDev = 0f, isBlack = true)
        }
        val startX = slot * tileWidth
        if (startX + tileWidth > bitmap.width || tileHeight > bitmap.height) {
            return FrameLuminanceStats(darkRatio = 1f, meanLuma = 0f, lumaStdDev = 0f, isBlack = true)
        }

        val step = stride.coerceAtLeast(1)
        val rowBuffer = IntArray(tileWidth)
        var count = 0
        var darkCount = 0
        var sum = 0.0
        var sumSq = 0.0

        var y = 0
        while (y < tileHeight) {
            bitmap.getPixels(rowBuffer, 0, tileWidth, startX, y, tileWidth, 1)
            var x = 0
            while (x < tileWidth) {
                val argb = rowBuffer[x]
                val r = (argb ushr 16) and 0xFF
                val g = (argb ushr 8) and 0xFF
                val b = argb and 0xFF
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                if (luma <= DEFAULT_DARK_LUMA_THRESHOLD) darkCount++
                sum += luma
                sumSq += luma * luma
                count++
                x += step
            }
            y += step
        }

        return summarizeStats(count, darkCount, sum, sumSq)
    }

    /**
     * Pure-Kotlin ARGB pixel array analyzer so JVM unit tests verify luminance logic directly
     * without requiring Robolectric or an Android runtime.
     */
    fun analyzeArgbPixels(
        pixels: IntArray,
        width: Int,
        height: Int,
        stride: Int = 4,
        darkThreshold: Int = DEFAULT_DARK_LUMA_THRESHOLD,
    ): FrameLuminanceStats {
        if (width <= 0 || height <= 0 || pixels.size < width * height) {
            return FrameLuminanceStats(darkRatio = 1f, meanLuma = 0f, lumaStdDev = 0f, isBlack = true)
        }
        val step = stride.coerceAtLeast(1)
        var count = 0
        var darkCount = 0
        var sum = 0.0
        var sumSq = 0.0

        var y = 0
        while (y < height) {
            val rowOffset = y * width
            var x = 0
            while (x < width) {
                val argb = pixels[rowOffset + x]
                val r = (argb ushr 16) and 0xFF
                val g = (argb ushr 8) and 0xFF
                val b = argb and 0xFF
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                if (luma <= darkThreshold) darkCount++
                sum += luma
                sumSq += luma * luma
                count++
                x += step
            }
            y += step
        }

        return summarizeStats(count, darkCount, sum, sumSq)
    }

    private fun summarizeStats(
        count: Int,
        darkCount: Int,
        sum: Double,
        sumSq: Double,
    ): FrameLuminanceStats {
        if (count <= 0) {
            return FrameLuminanceStats(darkRatio = 1f, meanLuma = 0f, lumaStdDev = 0f, isBlack = true)
        }
        val darkRatio = darkCount.toFloat() / count.toFloat()
        val mean = (sum / count).toFloat()
        val variance = ((sumSq / count) - (mean * mean)).coerceAtLeast(0.0)
        val stdDev = sqrt(variance).toFloat()
        val isBlack = isBlackStats(darkRatio, mean, stdDev)
        return FrameLuminanceStats(
            darkRatio = darkRatio,
            meanLuma = mean,
            lumaStdDev = stdDev,
            isBlack = isBlack,
        )
    }

    fun isBlackStats(darkRatio: Float, meanLuma: Float, lumaStdDev: Float): Boolean {
        if (darkRatio >= DEFAULT_DARK_RATIO_CUTOFF) return true
        return meanLuma <= DEFAULT_LOW_MEAN_LUMA_CUTOFF && lumaStdDev <= DEFAULT_LOW_STDDEV_CUTOFF
    }

    /**
     * Picks the earliest populated slot that is not flagged as a black frame.
     * Falls back to the brightest populated slot (or earliest populated slot) when every
     * extracted frame so far is dark.
     */
    fun resolvePreferredCoverSlot(
        frameCount: Int,
        populatedMask: Long,
        blackFrameMask: Long,
        slotMeanLumas: FloatArray? = null,
        skipBlackFrames: Boolean = true,
    ): Int? {
        if (frameCount <= 0 || populatedMask == 0L) return null
        val maxSlots = frameCount.coerceAtMost(62)

        if (skipBlackFrames) {
            for (slot in 0 until maxSlots) {
                val bit = 1L shl slot
                if ((populatedMask and bit) != 0L && (blackFrameMask and bit) == 0L) {
                    return slot
                }
            }
            if (slotMeanLumas != null) {
                var bestSlot: Int? = null
                var bestLuma = -1f
                for (slot in 0 until maxSlots) {
                    if ((populatedMask and (1L shl slot)) != 0L) {
                        val luma = slotMeanLumas.getOrElse(slot) { 0f }
                        if (bestSlot == null || luma > bestLuma) {
                            bestSlot = slot
                            bestLuma = luma
                        }
                    }
                }
                if (bestSlot != null) return bestSlot
            }
        }

        for (slot in 0 until maxSlots) {
            if ((populatedMask and (1L shl slot)) != 0L) {
                return slot
            }
        }
        return null
    }
}
