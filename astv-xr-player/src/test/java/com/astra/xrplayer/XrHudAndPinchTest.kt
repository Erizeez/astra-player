package com.astra.xrplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XrHudAndPinchTest {

    @Test
    fun formatTimeMsFormatsMinutesSecondsAndHoursCleanly() {
        assertEquals("00:00", ComposeXrHudHost.formatTimeMs(-500L))
        assertEquals("00:00", ComposeXrHudHost.formatTimeMs(0L))
        assertEquals("00:45", ComposeXrHudHost.formatTimeMs(45_200L))
        assertEquals("03:20", ComposeXrHudHost.formatTimeMs(200_000L))
        assertEquals("1:01:05", ComposeXrHudHost.formatTimeMs(3_665_000L))
    }

    @Test
    fun clampUvToPixelsClampsToHudDimensions() {
        val (x0, y0) = ComposeXrHudHost.clampUvToPixels(-0.25f, 1.5f)
        assertEquals(0f, x0, 1e-4f)
        assertEquals(ComposeXrHudHost.HEIGHT.toFloat(), y0, 1e-4f)

        val (xm, ym) = ComposeXrHudHost.clampUvToPixels(0.5f, 0.25f)
        assertEquals(ComposeXrHudHost.WIDTH * 0.5f, xm, 1e-4f)
        assertEquals(ComposeXrHudHost.HEIGHT * 0.25f, ym, 1e-4f)
    }

    @Test
    fun canRenderComposeViewRequiresAttachedAndNotDestroyed() {
        assertTrue(ComposeXrHudHost.canRenderComposeView(destroyed = false, attachedToWindow = true))
        assertFalse(ComposeXrHudHost.canRenderComposeView(destroyed = false, attachedToWindow = false))
        assertFalse(ComposeXrHudHost.canRenderComposeView(destroyed = true, attachedToWindow = true))
        assertFalse(ComposeXrHudHost.canRenderComposeView(destroyed = true, attachedToWindow = false))
    }
}
