package com.astra.player.preview

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-Kotlin corner luminance sampling and contrast-adaptive badge styling for library cover cards.
 * Ensures top-left video-type badges and bottom-right duration pills stay clearly legible on both
 * pitch-black VR scene corners and bright/overexposed footage.
 */
data class CoverCornerLuma(
    val topLeftLuma: Float = -1f,
    val bottomRightLuma: Float = -1f,
)

enum class CornerBadgeTone {
    UNKNOWN,
    DARK_BG,
    NEUTRAL_BG,
    LIGHT_BG,
}

data class CornerBadgePalette(
    val containerArgb: Long,
    val borderArgb: Long,
    val contentArgb: Long,
    val tone: CornerBadgeTone,
)

object CoverBadgeContrast {
    const val DARK_LUMA_THRESHOLD = 84f
    const val LIGHT_LUMA_THRESHOLD = 158f

    fun sampleCornerLumas(
        argbPixels: IntArray,
        width: Int,
        height: Int,
    ): CoverCornerLuma {
        if (width <= 0 || height <= 0 || argbPixels.size < width * height) {
            return CoverCornerLuma()
        }
        val topLeft = sampleRegionMeanLuma(
            argbPixels = argbPixels,
            width = width,
            height = height,
            leftFrac = 0.02f,
            topFrac = 0.02f,
            rightFrac = 0.36f,
            bottomFrac = 0.28f,
        )
        val bottomRight = sampleRegionMeanLuma(
            argbPixels = argbPixels,
            width = width,
            height = height,
            leftFrac = 0.62f,
            topFrac = 0.72f,
            rightFrac = 0.98f,
            bottomFrac = 0.98f,
        )
        return CoverCornerLuma(
            topLeftLuma = topLeft,
            bottomRightLuma = bottomRight,
        )
    }

    fun sampleRegionMeanLuma(
        argbPixels: IntArray,
        width: Int,
        height: Int,
        leftFrac: Float,
        topFrac: Float,
        rightFrac: Float,
        bottomFrac: Float,
    ): Float {
        if (width <= 0 || height <= 0 || argbPixels.size < width * height) return -1f
        val x0 = (leftFrac * width).roundToInt().coerceIn(0, width - 1)
        val x1 = (rightFrac * width).roundToInt().coerceIn(x0 + 1, width)
        val y0 = (topFrac * height).roundToInt().coerceIn(0, height - 1)
        val y1 = (bottomFrac * height).roundToInt().coerceIn(y0 + 1, height)

        val stepX = max(1, (x1 - x0) / 14)
        val stepY = max(1, (y1 - y0) / 10)

        var sum = 0.0
        var count = 0
        var y = y0
        while (y < y1) {
            val rowOffset = y * width
            var x = x0
            while (x < x1) {
                val px = argbPixels[rowOffset + x]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                sum += 0.2126 * r + 0.5870 * g + 0.1140 * b
                count++
                x += stepX
            }
            y += stepY
        }
        return if (count > 0) min(255f, (sum / count).toFloat()) else -1f
    }

    /**
     * Resolves an elevated high-contrast pill palette for the sampled corner luminance:
     * - Dark corners (< 84 luma): crisp frosted light-silver pill + deep obsidian ink + rim,
     *   standing cleanly out from pitch-black video corners.
     * - Bright corners (> 158 luma): deep obsidian pill + crisp white ink.
     * - Neutral / unknown corners: translucent dark slate pill + visible light rim + crisp white ink.
     */
    fun resolveBadgePalette(meanLuma: Float): CornerBadgePalette {
        if (meanLuma < 0f) {
            return CornerBadgePalette(
                containerArgb = 0xCC161B24L,
                borderArgb = 0x4DFFFFFFL,
                contentArgb = 0xFFFFFFFFL,
                tone = CornerBadgeTone.UNKNOWN,
            )
        }
        return when {
            meanLuma < DARK_LUMA_THRESHOLD -> CornerBadgePalette(
                containerArgb = 0xE8EEF2F8L,
                borderArgb = 0x78FFFFFFL,
                contentArgb = 0xFF0E131BL,
                tone = CornerBadgeTone.DARK_BG,
            )
            meanLuma > LIGHT_LUMA_THRESHOLD -> CornerBadgePalette(
                containerArgb = 0xE60B0F16L,
                borderArgb = 0x3DFFFFFFL,
                contentArgb = 0xFFFFFFFFL,
                tone = CornerBadgeTone.LIGHT_BG,
            )
            else -> CornerBadgePalette(
                containerArgb = 0xD4161B24L,
                borderArgb = 0x52FFFFFFL,
                contentArgb = 0xFFFFFFFFL,
                tone = CornerBadgeTone.NEUTRAL_BG,
            )
        }
    }
}
