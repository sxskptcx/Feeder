package com.example.feeder.feed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FullscreenZoomPolicyTest {

    @Test
    fun `fill scale covers portrait and landscape containers`() {
        val portraitFill = FullscreenZoomPolicy.fillScale(1080f, 2400f, 1920f, 1080f)
        assertEquals((1920f / 1080f) / (1080f / 2400f), portraitFill, 0.0001f)
        assertTrue(portraitFill > 1f)

        val landscapeFill = FullscreenZoomPolicy.fillScale(2400f, 1080f, 1920f, 1080f)
        assertTrue(landscapeFill > 1f)
        assertEquals(1f, FullscreenZoomPolicy.fillScale(1920f, 1080f, 1920f, 1080f), 0.0001f)
    }

    @Test
    fun `fill scale handles missing dimensions and portrait videos`() {
        assertEquals(1f, FullscreenZoomPolicy.fillScale(0f, 100f, 1920f, 1080f), 0.0001f)
        val portraitVideoOnLandscape = FullscreenZoomPolicy.fillScale(2400f, 1080f, 1080f, 1920f)
        assertTrue(portraitVideoOnLandscape > 2f)
        val fallback = FullscreenZoomPolicy.fillScale(1080f, 2400f, 0f, 0f)
        assertTrue(fallback > 1f)
    }

    @Test
    fun `small pinch from fit snaps to fill and tiny touch returns to fit`() {
        val fill = 4f
        assertEquals(fill, FullscreenZoomPolicy.snap(1.10f, fill, 1f), 0.0001f)
        assertEquals(4f, FullscreenZoomPolicy.snap(2.5f, fill, 1f), 0.0001f)
        assertEquals(1f, FullscreenZoomPolicy.snap(1.02f, fill, 1f), 0.0001f)
        assertEquals(1f, FullscreenZoomPolicy.snap(0.9f, fill, 1f), 0.0001f)
    }

    @Test
    fun `beyond fill zoom stays and unzoom snaps back`() {
        val fill = 4f
        // Zooming beyond fill stays where released.
        assertEquals(6f, FullscreenZoomPolicy.snap(6f, fill, fill), 0.0001f)
        // Slight unzoom from fill or above snaps back to fill.
        assertEquals(fill, FullscreenZoomPolicy.snap(3.2f, fill, fill), 0.0001f)
        assertEquals(fill, FullscreenZoomPolicy.snap(3.2f, fill, 6f), 0.0001f)
        // Pulling well below fill snaps to fit.
        assertEquals(1f, FullscreenZoomPolicy.snap(2f, fill, fill), 0.0001f)
        assertEquals(1f, FullscreenZoomPolicy.snap(1.5f, fill, 6f), 0.0001f)
    }

    @Test
    fun `already filling video can still zoom further`() {
        val fill = 1f
        assertEquals(1.5f, FullscreenZoomPolicy.snap(1.5f, fill, 1f), 0.0001f)
        assertEquals(1f, FullscreenZoomPolicy.snap(1.02f, fill, 1f), 0.0001f)
        assertEquals(1f, FullscreenZoomPolicy.snap(1.02f, fill, 1.5f), 0.0001f)
        assertTrue(FullscreenZoomPolicy.maxScale(fill) > 2f)
    }

    @Test
    fun `scale and offset are clamped to valid bounds`() {
        val fill = 4f
        assertEquals(1f, FullscreenZoomPolicy.clampScale(0.2f, fill), 0.0001f)
        assertEquals(
            FullscreenZoomPolicy.maxScale(fill),
            FullscreenZoomPolicy.clampScale(99f, fill),
            0.0001f,
        )
        // Portrait container, 16:9 video at fill: horizontal pan exists, vertical does not.
        val actualFill = FullscreenZoomPolicy.fillScale(1080f, 2400f, 1920f, 1080f)
        val maxX = FullscreenZoomPolicy.maxTranslationX(actualFill, 1080f, 2400f, 16f / 9f)
        val maxY = FullscreenZoomPolicy.maxTranslationY(actualFill, 1080f, 2400f, 16f / 9f)
        assertTrue(maxX > 0f)
        assertEquals(0f, maxY, 0.01f)
        val (x, y) = FullscreenZoomPolicy.clampOffset(
            9999f,
            -9999f,
            actualFill,
            1080f,
            2400f,
            16f / 9f,
        )
        assertEquals(maxX, x, 0.01f)
        assertEquals(0f, y, 0.01f)
        assertFalse(FullscreenZoomPolicy.isAtFit(2f))
        assertTrue(FullscreenZoomPolicy.isAtFit(1f))
    }
}
