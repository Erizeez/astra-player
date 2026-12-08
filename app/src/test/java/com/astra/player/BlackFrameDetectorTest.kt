package com.astra.player

import com.astra.player.preview.BlackFrameDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BlackFrameDetectorTest {

    @Test
    fun pureBlackAndMostlyBlackIntroFramesAreFlaggedAsBlack() {
        val width = 192
        val height = 108
        val pureBlack = IntArray(width * height) { 0xFF000000.toInt() }
        val pureStats = BlackFrameDetector.analyzeArgbPixels(pureBlack, width, height)
        assertTrue(pureStats.isBlack)
        assertTrue(pureStats.darkRatio >= 0.99f)

        // 90% black background with a small bright studio logo / text block in center
        val mostlyBlack = IntArray(width * height) { 0xFF050505.toInt() }
        for (y in 48..58) {
            for (x in 80..110) {
                mostlyBlack[y * width + x] = 0xFFEFEFEF.toInt()
            }
        }
        val logoStats = BlackFrameDetector.analyzeArgbPixels(mostlyBlack, width, height)
        assertTrue(logoStats.isBlack)
        assertTrue(logoStats.darkRatio >= 0.85f)
    }

    @Test
    fun brightAndHighContrastNightScenesAreNotFlaggedAsBlack() {
        val width = 192
        val height = 108
        val daytime = IntArray(width * height) { 0xFF6A94B8.toInt() }
        val dayStats = BlackFrameDetector.analyzeArgbPixels(daytime, width, height)
        assertFalse(dayStats.isBlack)

        // Dark night scene (~70% dark sky + 30% illuminated building/streetlights)
        val nightScene = IntArray(width * height) { idx ->
            val y = idx / width
            if (y > 70) 0xFF887050.toInt() else 0xFF0B0C10.toInt()
        }
        val nightStats = BlackFrameDetector.analyzeArgbPixels(nightScene, width, height)
        assertFalse(nightStats.isBlack)
    }

    @Test
    fun resolvePreferredCoverSlotAdvancesPastBlackFramesAndFallsBackSafely() {
        // Slots 0, 1 populated, slot 0 is black, slot 1 is visible -> chooses 1
        assertEquals(
            1,
            BlackFrameDetector.resolvePreferredCoverSlot(
                frameCount = 20,
                populatedMask = 0b11L,
                blackFrameMask = 0b01L,
                skipBlackFrames = true,
            )
        )

        // Slots 0, 1, 2, 4 populated, slots 0..2 are black -> chooses 4
        assertEquals(
            4,
            BlackFrameDetector.resolvePreferredCoverSlot(
                frameCount = 20,
                populatedMask = (1L shl 0) or (1L shl 1) or (1L shl 2) or (1L shl 4),
                blackFrameMask = (1L shl 0) or (1L shl 1) or (1L shl 2),
                skipBlackFrames = true,
            )
        )

        // When skipBlackFrames is disabled, slot 0 is kept directly
        assertEquals(
            0,
            BlackFrameDetector.resolvePreferredCoverSlot(
                frameCount = 20,
                populatedMask = 0b11L,
                blackFrameMask = 0b01L,
                skipBlackFrames = false,
            )
        )

        // When all probed frames are black, choose the brightest among them
        val lumas = FloatArray(20) { -1f }.apply {
            this[0] = 2f
            this[1] = 11f
            this[2] = 5f
        }
        assertEquals(
            1,
            BlackFrameDetector.resolvePreferredCoverSlot(
                frameCount = 20,
                populatedMask = 0b111L,
                blackFrameMask = 0b111L,
                slotMeanLumas = lumas,
                skipBlackFrames = true,
            )
        )

        assertNull(
            BlackFrameDetector.resolvePreferredCoverSlot(
                frameCount = 20,
                populatedMask = 0L,
                blackFrameMask = 0L,
            )
        )
    }
}
