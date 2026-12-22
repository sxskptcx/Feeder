package com.example.feeder.feed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedUiStatePolicyTest {

    @Test
    fun `fullscreen persists across page changes and keeps pager scrollable`() {
        assertEquals(
            true,
            FullscreenModePolicy.persistsAcrossPageChange(true),
        )
        assertTrue(FullscreenModePolicy.pagerScrollEnabled(fullscreenActive = true))
        assertTrue(FullscreenModePolicy.pagerScrollEnabled(fullscreenActive = false))
    }

    @Test
    fun `fullscreen toggle enters only with direct stream and always exits`() {
        assertTrue(FullscreenModePolicy.canEnter(hasStream = true, hasEmbed = false))
        assertFalse(FullscreenModePolicy.canEnter(hasStream = false, hasEmbed = false))
        assertFalse(FullscreenModePolicy.canEnter(hasStream = true, hasEmbed = true))
        assertTrue(FullscreenModePolicy.toggle(false, canEnter = true))
        assertFalse(FullscreenModePolicy.toggle(false, canEnter = false))
        assertFalse(FullscreenModePolicy.toggle(true, canEnter = false))
    }

    @Test
    fun `back precedence closes sheets then overlays then exits fullscreen`() {
        assertEquals(
            FullscreenModePolicy.BackTarget.CLOSE_SHEET,
            FullscreenModePolicy.backTarget(true, true, true),
        )
        assertEquals(
            FullscreenModePolicy.BackTarget.CLOSE_OVERLAY,
            FullscreenModePolicy.backTarget(false, true, true),
        )
        assertEquals(
            FullscreenModePolicy.BackTarget.EXIT_FULLSCREEN,
            FullscreenModePolicy.backTarget(false, false, true),
        )
        assertEquals(
            FullscreenModePolicy.BackTarget.PLATFORM,
            FullscreenModePolicy.backTarget(false, false, false),
        )
    }

    @Test
    fun `info panel drag fraction and snap thresholds follow direction and velocity`() {
        val width = 1000f
        assertEquals(0.8f, InfoPanelMotionPolicy.fractionForDrag(1f, 200f, width), 0.0001f)
        assertEquals(1f, InfoPanelMotionPolicy.fractionForDrag(1f, -200f, width), 0.0001f)
        assertEquals(0f, InfoPanelMotionPolicy.fractionForDrag(0f, 400f, width), 0.0001f)
        assertEquals(0.5f, InfoPanelMotionPolicy.fractionForDrag(0f, -500f, width), 0.0001f)
        // Mid-position decides when velocity is small.
        assertTrue(InfoPanelMotionPolicy.shouldStayOpen(0.7f, 0f, width))
        assertFalse(InfoPanelMotionPolicy.shouldStayOpen(0.3f, 0f, width))
        // Strong fling right collapses, strong fling left opens.
        assertFalse(InfoPanelMotionPolicy.shouldStayOpen(0.9f, 1200f, width))
        assertTrue(InfoPanelMotionPolicy.shouldStayOpen(0.1f, -1200f, width))
    }

    @Test
    fun `info panel collapse expands video to full width and reveals notch`() {
        assertEquals(1f, InfoPanelMotionPolicy.videoWidthFraction(0f), 0.0001f)
        assertEquals(0.6f, InfoPanelMotionPolicy.videoWidthFraction(1f), 0.0001f)
        assertEquals(0.8f, InfoPanelMotionPolicy.videoWidthFraction(0.5f), 0.0001f)
        assertTrue(InfoPanelMotionPolicy.shouldShowNotch(0f))
        assertTrue(InfoPanelMotionPolicy.shouldShowNotch(0.5f))
        assertFalse(InfoPanelMotionPolicy.shouldShowNotch(1f))
    }

    @Test
    fun `info panel top padding follows measured debug bar height and zero when off`() {
        assertEquals(
            16f,
            InfoPanelMotionPolicy.panelTopPaddingDp(
                debugBarVisible = false,
                measuredDebugBarHeightDp = 200f,
            ),
            0.001f,
        )
        val normalFont = InfoPanelMotionPolicy.panelTopPaddingDp(
            debugBarVisible = true,
            measuredDebugBarHeightDp = 96f,
        )
        val largeFont = InfoPanelMotionPolicy.panelTopPaddingDp(
            debugBarVisible = true,
            measuredDebugBarHeightDp = 150f,
        )
        assertEquals(112f, normalFont, 0.001f)
        assertEquals(166f, largeFont, 0.001f)
        assertTrue(largeFont > normalFont)
        // Hostile/NaN measurements never produce a negative or NaN top pad.
        assertEquals(
            16f,
            InfoPanelMotionPolicy.panelTopPaddingDp(true, Float.NaN),
            0.001f,
        )
        assertEquals(
            16f,
            InfoPanelMotionPolicy.panelTopPaddingDp(true, -50f),
            0.001f,
        )
    }
}
