package com.example.feeder.feed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min

class FullscreenZoomPolicyTest {

    private val cover = 968f to 2376f
    private val inner = 1856f to 2160f

    private fun assertFinite(state: FullscreenZoomPolicy.ZoomState) {
        assertTrue(state.fillProgress.isFinite())
        assertTrue(state.extraScale.isFinite())
        assertTrue(state.panX.isFinite())
        assertTrue(state.panY.isFinite())
    }

    @Test
    fun `starts at fit`() {
        val state = FullscreenZoomPolicy.fit()
        assertEquals(FullscreenZoomPolicy.ZoomStage.FIT, state.stage)
        assertEquals(0f, state.fillProgress, 0f)
        assertEquals(1f, state.extraScale, 0f)
        assertEquals(0f, state.panX, 0f)
        assertEquals(0f, state.panY, 0f)
        assertEquals(1f, FullscreenZoomPolicy.effectiveScale(state, 4f), 0f)
        assertTrue(FullscreenZoomPolicy.isAtFit(state))
    }

    @Test
    fun `exact fillRatio for 16x9 9x16 1x1 4x5 on cover and inner viewports`() {
        val videos = listOf(
            1920f to 1080f,
            1080f to 1920f,
            1080f to 1080f,
            1080f to 1350f,
        )
        for ((vw, vh) in listOf(cover, inner)) {
            for ((videoW, videoH) in videos) {
                val expected = max(vw / videoW, vh / videoH) / min(vw / videoW, vh / videoH)
                val actual = FullscreenZoomPolicy.fillRatio(vw, vh, videoW, videoH)
                assertEquals(expected, actual, 0.0001f)
                assertTrue(actual.isFinite())
                val fillState = FullscreenZoomPolicy.ZoomState(
                    stage = FullscreenZoomPolicy.ZoomStage.FILL,
                    fillProgress = 1f,
                    extraScale = 1f,
                )
                assertEquals(actual, FullscreenZoomPolicy.effectiveScale(fillState, actual), 0.0001f)
            }
        }
    }

    @Test
    fun `zero video dimensions fall back to fillRatio 1 and never produce NaN`() {
        assertEquals(1f, FullscreenZoomPolicy.fillRatio(968f, 2376f, 0f, 0f), 0f)
        assertEquals(1f, FullscreenZoomPolicy.fillRatio(968f, 2376f, 0f, 1080f), 0f)
        assertEquals(1f, FullscreenZoomPolicy.fillRatio(968f, 2376f, 1920f, 0f), 0f)
        assertEquals(1f, FullscreenZoomPolicy.fillRatio(0f, 0f, 1920f, 1080f), 0f)
        val state = FullscreenZoomPolicy.applyPinch(
            FullscreenZoomPolicy.fit(),
            zoomChange = 2f,
            viewportW = 968f,
            viewportH = 2376f,
            videoW = 0f,
            videoH = 0f,
        )
        assertFinite(state)
        val scale = FullscreenZoomPolicy.effectiveScale(state, 1f)
        assertTrue(scale.isFinite())
        assertFalse(scale.isNaN())
        val bounds = FullscreenZoomPolicy.maxPan(scale, 968f, 2376f, 0f, 0f)
        assertTrue(bounds.first.isFinite() && bounds.second.isFinite())
    }

    @Test
    fun `pinch out progresses FIT to FILL first then FREE_ZOOM`() {
        val vw = cover.first
        val vh = cover.second
        val videoW = 1920f
        val videoH = 1080f
        val fill = FullscreenZoomPolicy.fillRatio(vw, vh, videoW, videoH)
        assertTrue(fill > 1f)

        var state = FullscreenZoomPolicy.fit()
        // First outward pinch stays in stage 1 (progress 0..1), never free zoom.
        state = FullscreenZoomPolicy.applyPinch(state, 1.5f, viewportW = vw, viewportH = vh, videoW = videoW, videoH = videoH)
        assertEquals(FullscreenZoomPolicy.ZoomStage.FIT, state.stage)
        assertTrue(state.fillProgress > 0f && state.fillProgress < 1f)
        assertEquals(1f, state.extraScale, 0f)
        val expectedScale = 1f + (fill - 1f) * state.fillProgress
        assertEquals(expectedScale, FullscreenZoomPolicy.effectiveScale(state, fill), 0.0001f)

        // Reaching the detent band lands on exact Fill.
        val toFill = (fill / FullscreenZoomPolicy.effectiveScale(state, fill)) * 0.98f
        state = FullscreenZoomPolicy.applyPinch(state, toFill, viewportW = vw, viewportH = vh, videoW = videoW, videoH = videoH)
        assertEquals(FullscreenZoomPolicy.ZoomStage.FILL, state.stage)
        assertEquals(1f, state.fillProgress, 0f)
        assertEquals(1f, state.extraScale, 0f)
        assertEquals(fill, FullscreenZoomPolicy.effectiveScale(state, fill), 0.0001f)
        assertEquals(0f, state.panX, 0f)
        assertEquals(0f, state.panY, 0f)

        // A small pinch inside the detent still rests exactly on Fill.
        state = FullscreenZoomPolicy.applyPinch(state, 1.02f, viewportW = vw, viewportH = vh, videoW = videoW, videoH = videoH)
        assertEquals(FullscreenZoomPolicy.ZoomStage.FILL, state.stage)
        assertEquals(1f, state.extraScale, 0f)

        // Continued outward pinch enters FREE_ZOOM with extraScale > 1.
        state = FullscreenZoomPolicy.applyPinch(state, 1.5f, viewportW = vw, viewportH = vh, videoW = videoW, videoH = videoH)
        assertEquals(FullscreenZoomPolicy.ZoomStage.FREE_ZOOM, state.stage)
        assertEquals(1f, state.fillProgress, 0f)
        assertTrue(state.extraScale > 1f)
        assertEquals(
            fill * state.extraScale,
            FullscreenZoomPolicy.effectiveScale(state, fill),
            0.0001f,
        )
        // Clamped to MAX_EXTRA_ZOOM.
        var deep = state
        repeat(10) {
            deep = FullscreenZoomPolicy.applyPinch(
                deep, 2f,
                viewportW = vw, viewportH = vh, videoW = videoW, videoH = videoH,
            )
        }
        assertEquals(FullscreenZoomPolicy.MAX_EXTRA_ZOOM, deep.extraScale, 0.0001f)
    }

    @Test
    fun `pinch in reverses FREE_ZOOM to FILL to FIT and clamps at FIT`() {
        val vw = inner.first
        val vh = inner.second
        val videoW = 1080f
        val videoH = 1920f
        val fill = FullscreenZoomPolicy.fillRatio(vw, vh, videoW, videoH)
        var state = FullscreenZoomPolicy.ZoomState(
            stage = FullscreenZoomPolicy.ZoomStage.FREE_ZOOM,
            fillProgress = 1f,
            extraScale = 2f,
        )
        // Inward pinch from free zoom: remains free zoom above detent.
        state = FullscreenZoomPolicy.applyPinch(state, 0.8f, viewportW = vw, viewportH = vh, videoW = videoW, videoH = videoH)
        assertEquals(FullscreenZoomPolicy.ZoomStage.FREE_ZOOM, state.stage)
        assertTrue(state.extraScale > 1f)
        assertTrue(state.extraScale < 2f)
        // Crossing back into the detent snaps exactly to Fill.
        state = FullscreenZoomPolicy.applyPinch(state, 0.6f, viewportW = vw, viewportH = vh, videoW = videoW, videoH = videoH)
        assertEquals(FullscreenZoomPolicy.ZoomStage.FILL, state.stage)
        assertEquals(1f, state.extraScale, 0f)
        assertEquals(fill, FullscreenZoomPolicy.effectiveScale(state, fill), 0.0001f)
        // Small inward pinch inside detent keeps Fill.
        state = FullscreenZoomPolicy.applyPinch(state, 0.98f, viewportW = vw, viewportH = vh, videoW = videoW, videoH = videoH)
        assertEquals(FullscreenZoomPolicy.ZoomStage.FILL, state.stage)
        // Bigger inward pinch returns toward Fit (stage 1).
        state = FullscreenZoomPolicy.applyPinch(state, 0.6f, viewportW = vw, viewportH = vh, videoW = videoW, videoH = videoH)
        assertEquals(FullscreenZoomPolicy.ZoomStage.FIT, state.stage)
        assertTrue(state.fillProgress < 1f)
        // Pinching further in clamps at Fit.
        repeat(5) {
            state = FullscreenZoomPolicy.applyPinch(
                state, 0.5f,
                viewportW = vw, viewportH = vh, videoW = videoW, videoH = videoH,
            )
        }
        assertTrue(FullscreenZoomPolicy.isAtFit(state))
        assertEquals(1f, FullscreenZoomPolicy.effectiveScale(state, fill), 0.0001f)
        assertEquals(0f, state.panX, 0f)
        assertEquals(0f, state.panY, 0f)
    }

    @Test
    fun `pan is zero at fit and fill and clamps to overflow bounds in free zoom`() {
        val vw = cover.first
        val vh = cover.second
        val videoW = 1920f
        val videoH = 1080f
        val fill = FullscreenZoomPolicy.fillRatio(vw, vh, videoW, videoH)
        for (stage in listOf(
            FullscreenZoomPolicy.ZoomStage.FIT,
            FullscreenZoomPolicy.ZoomStage.FILL,
        )) {
            val panState = FullscreenZoomPolicy.ZoomState(
                stage = stage,
                fillProgress = if (stage == FullscreenZoomPolicy.ZoomStage.FILL) 1f else 0f,
                extraScale = 1f,
                panX = 500f,
                panY = -500f,
            )
            val clamped = FullscreenZoomPolicy.clampPan(panState, vw, vh, videoW, videoH)
            assertEquals(0f, clamped.panX, 0f)
            assertEquals(0f, clamped.panY, 0f)
        }

        var state = FullscreenZoomPolicy.ZoomState(
            stage = FullscreenZoomPolicy.ZoomStage.FREE_ZOOM,
            fillProgress = 1f,
            extraScale = 2f,
        )
        val scale = FullscreenZoomPolicy.effectiveScale(state, fill)
        val (fitW, fitH) = FullscreenZoomPolicy.fittedContentSize(vw, vh, videoW, videoH)
        val maxX = (fitW * scale - vw) / 2f
        val maxY = (fitH * scale - vh) / 2f
        val (measuredX, measuredY) = FullscreenZoomPolicy.maxPan(scale, vw, vh, videoW, videoH)
        assertEquals(max(0f, maxX), measuredX, 0.01f)
        assertEquals(max(0f, maxY), measuredY, 0.01f)

        state = FullscreenZoomPolicy.applyPinch(
            state,
            zoomChange = 1f,
            panDeltaX = 999999f,
            panDeltaY = -999999f,
            viewportW = vw,
            viewportH = vh,
            videoW = videoW,
            videoH = videoH,
        )
        assertEquals(measuredX, state.panX, 0.01f)
        assertEquals(-measuredY, state.panY, 0.01f)

        // No gap ever exposed: rendered size covers viewport with the panned edge.
        assertTrue(fitW * scale >= vw + 2f * state.panX - 0.1f)
        assertTrue(fitH * scale >= vh - 2f * state.panY - 0.1f)
    }

    @Test
    fun `page scroll preserves fill and free zoom stages with new video fillRatio`() {
        val vw = inner.first
        val vh = inner.second
        val fillLandscape = FullscreenZoomPolicy.fillRatio(vw, vh, 1920f, 1080f)
        val fillPortrait = FullscreenZoomPolicy.fillRatio(vw, vh, 1080f, 1920f)

        // FILL survives scroll; next video computes its own fillRatio.
        val atFill = FullscreenZoomPolicy.ZoomState(
            stage = FullscreenZoomPolicy.ZoomStage.FILL,
            fillProgress = 1f,
            extraScale = 1f,
        )
        val nextFill = FullscreenZoomPolicy.onPageChanged(atFill)
        assertEquals(FullscreenZoomPolicy.ZoomStage.FILL, nextFill.stage)
        assertEquals(1f, nextFill.extraScale, 0f)
        assertEquals(
            fillPortrait,
            FullscreenZoomPolicy.effectiveScale(nextFill, fillPortrait),
            0.0001f,
        )
        assertTrue(fillLandscape != fillPortrait)

        // FREE_ZOOM(extraScale) survives scroll; pan resets to centered.
        val atFree = FullscreenZoomPolicy.ZoomState(
            stage = FullscreenZoomPolicy.ZoomStage.FREE_ZOOM,
            fillProgress = 1f,
            extraScale = 2.5f,
            panX = 120f,
            panY = -80f,
        )
        val nextFree = FullscreenZoomPolicy.onPageChanged(atFree)
        assertEquals(FullscreenZoomPolicy.ZoomStage.FREE_ZOOM, nextFree.stage)
        assertEquals(2.5f, nextFree.extraScale, 0f)
        assertEquals(0f, nextFree.panX, 0f)
        assertEquals(0f, nextFree.panY, 0f)
        assertEquals(
            fillPortrait * 2.5f,
            FullscreenZoomPolicy.effectiveScale(nextFree, fillPortrait),
            0.0001f,
        )
        assertEquals(
            fillLandscape * 2.5f,
            FullscreenZoomPolicy.effectiveScale(nextFree, fillLandscape),
            0.0001f,
        )
    }

    @Test
    fun `viewport change recomputes fillRatio and clamps pan`() {
        val free = FullscreenZoomPolicy.ZoomState(
            stage = FullscreenZoomPolicy.ZoomStage.FREE_ZOOM,
            fillProgress = 1f,
            extraScale = 3f,
            panX = 5000f,
            panY = -5000f,
        )
        val innerState = FullscreenZoomPolicy.reconcile(
            free,
            viewportW = inner.first,
            viewportH = inner.second,
            videoW = 1920f,
            videoH = 1080f,
        )
        val fillInner = FullscreenZoomPolicy.fillRatio(inner.first, inner.second, 1920f, 1080f)
        val scaleInner = FullscreenZoomPolicy.effectiveScale(innerState, fillInner)
        val boundsInner = FullscreenZoomPolicy.maxPan(scaleInner, inner.first, inner.second, 1920f, 1080f)
        assertEquals(FullscreenZoomPolicy.ZoomStage.FREE_ZOOM, innerState.stage)
        assertEquals(3f, innerState.extraScale, 0f)
        assertEquals(boundsInner.first, kotlin.math.abs(innerState.panX), 0.01f)
        assertEquals(boundsInner.second, kotlin.math.abs(innerState.panY), 0.01f)

        val coverState = FullscreenZoomPolicy.reconcile(
            innerState,
            viewportW = cover.first,
            viewportH = cover.second,
            videoW = 1920f,
            videoH = 1080f,
        )
        val fillCover = FullscreenZoomPolicy.fillRatio(cover.first, cover.second, 1920f, 1080f)
        val scaleCover = FullscreenZoomPolicy.effectiveScale(coverState, fillCover)
        val boundsCover = FullscreenZoomPolicy.maxPan(scaleCover, cover.first, cover.second, 1920f, 1080f)
        assertEquals(FullscreenZoomPolicy.ZoomStage.FREE_ZOOM, coverState.stage)
        assertEquals(3f, coverState.extraScale, 0f)
        assertTrue(kotlin.math.abs(coverState.panX) <= boundsCover.first + 0.01f)
        assertTrue(kotlin.math.abs(coverState.panY) <= boundsCover.second + 0.01f)
        assertTrue(scaleCover != scaleInner)
    }

    @Test
    fun `exit fullscreen resets to FIT`() {
        val zoomed = FullscreenZoomPolicy.ZoomState(
            stage = FullscreenZoomPolicy.ZoomStage.FREE_ZOOM,
            fillProgress = 1f,
            extraScale = 4f,
            panX = 100f,
            panY = 50f,
        )
        val reset = FullscreenZoomPolicy.exit()
        assertEquals(FullscreenZoomPolicy.ZoomStage.FIT, reset.stage)
        assertEquals(0f, reset.fillProgress, 0f)
        assertEquals(1f, reset.extraScale, 0f)
        assertEquals(0f, reset.panX, 0f)
        assertEquals(0f, reset.panY, 0f)
        assertTrue(FullscreenZoomPolicy.isAtFit(reset))
        assertFalse(FullscreenZoomPolicy.isAtFit(zoomed))
    }
}
