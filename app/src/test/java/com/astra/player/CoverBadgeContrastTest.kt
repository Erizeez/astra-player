package com.astra.player

import com.astra.player.preview.CornerBadgeTone
import com.astra.player.preview.CoverBadgeContrast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverBadgeContrastTest {

    @Test
    fun darkTopLeftAndBrightBottomRightCornersYieldOppositeHighContrastPalettes() {
        val w = 100
        val h = 100
        val pixels = IntArray(w * h) { 0xFF808080.toInt() }

        // Pitch-black top-left region (0..40, 0..35)
        for (y in 0 until 35) {
            for (x in 0 until 40) {
                pixels[y * w + x] = 0xFF06080A.toInt()
            }
        }
        // Bright near-white bottom-right region (60..100, 70..100)
        for (y in 70 until h) {
            for (x in 60 until w) {
                pixels[y * w + x] = 0xFFF2F5FA.toInt()
            }
        }

        val lumas = CoverBadgeContrast.sampleCornerLumas(pixels, w, h)
        assertTrue("Expected dark top-left luma, got ${lumas.topLeftLuma}", lumas.topLeftLuma < 20f)
        assertTrue("Expected bright bottom-right luma, got ${lumas.bottomRightLuma}", lumas.bottomRightLuma > 220f)

        val topLeftStyle = CoverBadgeContrast.resolveBadgePalette(lumas.topLeftLuma)
        val bottomRightStyle = CoverBadgeContrast.resolveBadgePalette(lumas.bottomRightLuma)

        assertEquals(CornerBadgeTone.DARK_BG, topLeftStyle.tone)
        assertEquals(CornerBadgeTone.LIGHT_BG, bottomRightStyle.tone)

        // Dark corner pill uses light frosted fill + dark ink; bright corner pill uses dark fill + white ink
        val topContainerBrightness = ((topLeftStyle.containerArgb ushr 16) and 0xFF)
        val topInkBrightness = ((topLeftStyle.contentArgb ushr 16) and 0xFF)
        assertTrue(topContainerBrightness > 200)
        assertTrue(topInkBrightness < 40)

        val bottomContainerBrightness = ((bottomRightStyle.containerArgb ushr 16) and 0xFF)
        val bottomInkBrightness = ((bottomRightStyle.contentArgb ushr 16) and 0xFF)
        assertTrue(bottomContainerBrightness < 30)
        assertTrue(bottomInkBrightness > 240)
    }

    @Test
    fun neutralAndUnknownLumasUseLegibleBorderedSlatePalette() {
        val unknown = CoverBadgeContrast.resolveBadgePalette(-1f)
        assertEquals(CornerBadgeTone.UNKNOWN, unknown.tone)
        assertEquals(0xFFFFFFFFL, unknown.contentArgb)

        val neutral = CoverBadgeContrast.resolveBadgePalette(120f)
        assertEquals(CornerBadgeTone.NEUTRAL_BG, neutral.tone)
        assertEquals(0xFFFFFFFFL, neutral.contentArgb)
    }
}
