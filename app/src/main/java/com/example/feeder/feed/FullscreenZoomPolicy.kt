package com.example.feeder.feed

import kotlin.math.max
import kotlin.math.min

/**
 * Pure-JVM two-stage fullscreen zoom/pan policy.
 *
 * Stage progression:
 *   FIT  --pinch out-->  FILL  --continued pinch out-->  FREE_ZOOM
 *   FREE_ZOOM --pinch in--> FILL --pinch in--> FIT
 *
 * - Stage 1 (FIT -> FILL): [ZoomState.fillProgress] moves 0..1 and effective
 *   scale is lerp(1, fillRatio, fillProgress). A small detent zone around the
 *   fill boundary lands cleanly on exact edge-to-edge fill (zero black bars).
 * - Stage 2 (FILL -> FREE_ZOOM): only after fill is reached does extra pinch
 *   enter free zoom (extraScale 1..MAX_EXTRA_ZOOM) at effective scale
 *   fillRatio * extraScale. Pan is allowed only in FREE_ZOOM and clamped to
 *   the rendered overflow bounds so no empty gap is ever exposed.
 * - Pan is always (0, 0) in FIT/FILL.
 * - The state is stored at feed level: [onPageChanged] preserves the stage
 *   and extraScale while centering the next video; [reconcile] preserves the
 *   stage while recomputing fillRatio for a new viewport/video size; only
 *   [exit] resets to FIT.
 */
object FullscreenZoomPolicy {

    /** Aspect used for fit geometry only when video dimensions are unknown. */
    const val DEFAULT_VIDEO_ASPECT: Float = 16f / 9f

    /** Maximum extra zoom beyond exact Fill. */
    const val MAX_EXTRA_ZOOM: Float = 4f

    /** Subtle detent band around exact Fill (4% of fill scale). */
    const val FILL_DETENT_RATIO: Float = 0.04f

    enum class ZoomStage { FIT, FILL, FREE_ZOOM }

    data class ZoomState(
        val stage: ZoomStage = ZoomStage.FIT,
        /** 0..1 progress from Fit to exact Fill (stage 1). */
        val fillProgress: Float = 0f,
        /** 1..MAX_EXTRA_ZOOM extra zoom beyond Fill (stage 2). */
        val extraScale: Float = 1f,
        val panX: Float = 0f,
        val panY: Float = 0f,
    ) {
        val isFreeZoom: Boolean get() = stage == ZoomStage.FREE_ZOOM
    }

    fun fit(): ZoomState = ZoomState()

    /**
     * Exact aspect-preserving Fill multiplier: max(viewportW/videoW,
     * viewportH/videoH) / min(...). Unknown (0) dimensions return 1f.
     */
    fun fillRatio(
        viewportW: Float,
        viewportH: Float,
        videoW: Float,
        videoH: Float,
    ): Float {
        if (!viewportW.isFinite() || !viewportH.isFinite() ||
            viewportW <= 0f || viewportH <= 0f
        ) {
            return 1f
        }
        if (!videoW.isFinite() || !videoH.isFinite() || videoW <= 0f || videoH <= 0f) {
            return 1f
        }
        val scaleW = viewportW / videoW
        val scaleH = viewportH / videoH
        if (!scaleW.isFinite() || !scaleH.isFinite() || scaleW <= 0f || scaleH <= 0f) return 1f
        val hi = max(scaleW, scaleH)
        val lo = min(scaleW, scaleH)
        if (lo <= 0f || !lo.isFinite()) return 1f
        val ratio = hi / lo
        return if (ratio.isFinite() && ratio > 0f) max(1f, ratio) else 1f
    }

    /** Effective rendered scale for the current stage/fill geometry. */
    fun effectiveScale(state: ZoomState, fillRatio: Float): Float {
        val fill = safeFill(fillRatio)
        val progress = safeProgress(state.fillProgress)
        val extra = safeExtra(state.extraScale)
        val base = 1f + (fill - 1f) * progress
        val scale = base * extra
        return if (scale.isFinite() && scale > 0f) scale else 1f
    }

    private fun safeFill(value: Float): Float =
        if (value.isFinite()) value.coerceAtLeast(1f) else 1f

    private fun safeProgress(value: Float): Float =
        if (value.isFinite()) value.coerceIn(0f, 1f) else 0f

    private fun safeExtra(value: Float): Float =
        if (value.isFinite()) value.coerceIn(1f, MAX_EXTRA_ZOOM) else 1f

    private fun safePan(value: Float): Float = if (value.isFinite()) value else 0f

    /** Video aspect ratio for fit-content geometry; unknown dims fall back. */
    fun videoAspect(videoW: Float, videoH: Float): Float {
        if (!videoW.isFinite() || !videoH.isFinite() || videoW <= 0f || videoH <= 0f) {
            return DEFAULT_VIDEO_ASPECT
        }
        val aspect = videoW / videoH
        return if (aspect.isFinite() && aspect > 0f) aspect else DEFAULT_VIDEO_ASPECT
    }

    /** Fit-inside-viewport content size (letterboxed/pillarboxed). */
    fun fittedContentSize(
        viewportW: Float,
        viewportH: Float,
        videoW: Float,
        videoH: Float,
    ): Pair<Float, Float> {
        if (!viewportW.isFinite() || !viewportH.isFinite() ||
            viewportW <= 0f || viewportH <= 0f
        ) {
            return 0f to 0f
        }
        val aspect = videoAspect(videoW, videoH)
        val viewportAspect = viewportW / viewportH
        return if (viewportAspect > aspect) {
            // Height-limited fit (pillarboxed).
            (viewportH * aspect) to viewportH
        } else {
            // Width-limited fit (letterboxed).
            viewportW to (viewportW / aspect)
        }
    }

    /** Maximum pan offset in each axis at [scale] without exposing a gap. */
    fun maxPan(
        scale: Float,
        viewportW: Float,
        viewportH: Float,
        videoW: Float,
        videoH: Float,
    ): Pair<Float, Float> {
        if (!scale.isFinite() || scale <= 1f + 0.0001f) return 0f to 0f
        val (fitW, fitH) = fittedContentSize(viewportW, viewportH, videoW, videoH)
        if (fitW <= 0f || fitH <= 0f) return 0f to 0f
        val renderedW = fitW * scale
        val renderedH = fitH * scale
        val maxX = max(0f, (renderedW - viewportW) / 2f)
        val maxY = max(0f, (renderedH - viewportH) / 2f)
        return (if (maxX.isFinite()) maxX else 0f) to (if (maxY.isFinite()) maxY else 0f)
    }

    /** Clamps pan to the overflow bounds; pan is only non-zero in FREE_ZOOM. */
    fun clampPan(
        state: ZoomState,
        viewportW: Float,
        viewportH: Float,
        videoW: Float,
        videoH: Float,
    ): ZoomState {
        if (state.stage != ZoomStage.FREE_ZOOM) {
            return state.copy(panX = 0f, panY = 0f)
        }
        val fill = fillRatio(viewportW, viewportH, videoW, videoH)
        val scale = effectiveScale(state, fill)
        val (maxX, maxY) = maxPan(scale, viewportW, viewportH, videoW, videoH)
        val x = safePan(state.panX).coerceIn(-maxX, maxX)
        val y = safePan(state.panY).coerceIn(-maxY, maxY)
        return state.copy(panX = x, panY = y)
    }

    /**
     * Applies one pinch update. [zoomChange] is the relative span ratio (e.g.
     * calculateZoom()), [panDelta] the centroid movement (e.g. calculatePan()).
     */
    fun applyPinch(
        state: ZoomState,
        zoomChange: Float,
        panDeltaX: Float = 0f,
        panDeltaY: Float = 0f,
        viewportW: Float,
        viewportH: Float,
        videoW: Float,
        videoH: Float,
    ): ZoomState {
        val fill = fillRatio(viewportW, viewportH, videoW, videoH)
        val currentScale = effectiveScale(state, fill)
        val factor = if (zoomChange.isFinite() && zoomChange > 0f) zoomChange else 1f
        val raw = (currentScale * factor).coerceAtLeast(0.01f)
        if (!raw.isFinite()) return clampPan(state, viewportW, viewportH, videoW, videoH)
        val detentLo = fill * (1f - FILL_DETENT_RATIO)
        val detentHi = fill * (1f + FILL_DETENT_RATIO)

        data class Resolved(
            val stage: ZoomStage,
            val fillProgress: Float,
            val extraScale: Float,
        )

        val resolved: Resolved = when {
            fill <= 1f + 0.001f -> {
                // Video already fills at scale 1: no letterbox to stage 1.
                when {
                    raw <= 1f + 0.0005f -> Resolved(ZoomStage.FIT, 0f, 1f)
                    raw <= 1f + FILL_DETENT_RATIO -> Resolved(ZoomStage.FILL, 1f, 1f)
                    else -> Resolved(
                        ZoomStage.FREE_ZOOM,
                        1f,
                        (raw / fill).coerceIn(1f, MAX_EXTRA_ZOOM),
                    )
                }
            }
            raw >= detentHi -> Resolved(
                ZoomStage.FREE_ZOOM,
                1f,
                (raw / fill).coerceIn(1f, MAX_EXTRA_ZOOM),
            )
            raw >= detentLo -> Resolved(ZoomStage.FILL, 1f, 1f)
            raw <= 1.0005f -> Resolved(ZoomStage.FIT, 0f, 1f)
            else -> {
                val progress = ((raw - 1f) / (fill - 1f)).coerceIn(0f, 1f)
                Resolved(ZoomStage.FIT, progress, 1f)
            }
        }

        val panApplies = resolved.stage == ZoomStage.FREE_ZOOM
        val proposed = state.copy(
            stage = resolved.stage,
            fillProgress = resolved.fillProgress,
            extraScale = resolved.extraScale,
            panX = if (panApplies) {
                (if (state.stage == ZoomStage.FREE_ZOOM) state.panX else 0f) + safePan(panDeltaX)
            } else {
                0f
            },
            panY = if (panApplies) {
                (if (state.stage == ZoomStage.FREE_ZOOM) state.panY else 0f) + safePan(panDeltaY)
            } else {
                0f
            },
        )
        return clampPan(proposed, viewportW, viewportH, videoW, videoH)
    }

    /**
     * Scrolling to another video preserves stage/extraScale; the new video
     * computes its own fillRatio at render time. Pan resets to center.
     */
    fun onPageChanged(state: ZoomState): ZoomState =
        state.copy(panX = 0f, panY = 0f)

    /**
     * Viewport or video-size change (fold/unfold/rotation/next clip): keeps
     * stage and extraScale, recomputes fillRatio externally, clamps pan.
     */
    fun reconcile(
        state: ZoomState,
        viewportW: Float,
        viewportH: Float,
        videoW: Float,
        videoH: Float,
    ): ZoomState = clampPan(state, viewportW, viewportH, videoW, videoH)

    /** Exiting fullscreen (toggle, Back, ON_STOP) resets to FIT. */
    fun exit(): ZoomState = ZoomState()

    fun isAtFit(state: ZoomState): Boolean =
        state.stage == ZoomStage.FIT && state.fillProgress <= 0.0001f && state.extraScale <= 1.0001f

    // ------------------------------------------------------------------
    // Legacy compatibility helpers retained for the archived overlay/tests.
    // ------------------------------------------------------------------

    fun fillScale(
        containerWidth: Float,
        containerHeight: Float,
        videoWidth: Float,
        videoHeight: Float,
    ): Float = fillRatio(containerWidth, containerHeight, videoWidth, videoHeight)

    fun fillScaleForAspect(
        containerWidth: Float,
        containerHeight: Float,
        videoAspect: Float,
    ): Float {
        val aspect = if (videoAspect.isFinite() && videoAspect > 0f) videoAspect else DEFAULT_VIDEO_ASPECT
        return fillRatio(containerWidth, containerHeight, aspect, 1f)
    }

    fun maxScale(fillScale: Float): Float {
        val fill = safeFill(fillScale)
        return (fill * MAX_EXTRA_ZOOM).coerceAtLeast(1f)
    }

    fun clampScale(rawScale: Float, fillScale: Float): Float {
        if (!rawScale.isFinite()) return 1f
        return rawScale.coerceIn(1f, maxScale(fillScale))
    }

    fun snap(rawScale: Float, fillScale: Float, gestureStartScale: Float): Float {
        val fill = safeFill(fillScale)
        val raw = clampScale(rawScale, fill)
        if (fill <= 1.05f) {
            return if (raw >= 1.08f) raw else 1f
        }
        if (gestureStartScale <= 1.05f) {
            return if (raw >= 1.08f) fill else 1f
        }
        if (raw >= fill) return raw
        return if (raw >= fill * 0.72f) fill else 1f
    }

    fun fittedContentSize(
        containerWidth: Float,
        containerHeight: Float,
        videoAspect: Float,
    ): Pair<Float, Float> {
        if (!containerWidth.isFinite() || !containerHeight.isFinite() ||
            containerWidth <= 0f || containerHeight <= 0f
        ) {
            return 0f to 0f
        }
        val aspect = if (videoAspect.isFinite() && videoAspect > 0f) videoAspect else DEFAULT_VIDEO_ASPECT
        val containerAspect = containerWidth / containerHeight
        return if (containerAspect > aspect) {
            (containerHeight * aspect) to containerHeight
        } else {
            containerWidth to (containerWidth / aspect)
        }
    }

    fun maxTranslationX(
        scale: Float,
        containerWidth: Float,
        containerHeight: Float,
        videoAspect: Float,
    ): Float {
        if (scale <= 1f || !scale.isFinite()) return 0f
        val (fitW, _) = fittedContentSize(containerWidth, containerHeight, videoAspect)
        val value = (fitW * scale - containerWidth) / 2f
        return if (value.isFinite()) max(0f, value) else 0f
    }

    fun maxTranslationY(
        scale: Float,
        containerWidth: Float,
        containerHeight: Float,
        videoAspect: Float,
    ): Float {
        if (scale <= 1f || !scale.isFinite()) return 0f
        val (_, fitH) = fittedContentSize(containerWidth, containerHeight, videoAspect)
        val value = (fitH * scale - containerHeight) / 2f
        return if (value.isFinite()) max(0f, value) else 0f
    }

    fun clampOffset(
        x: Float,
        y: Float,
        scale: Float,
        containerWidth: Float,
        containerHeight: Float,
        videoAspect: Float,
    ): Pair<Float, Float> {
        val maxX = maxTranslationX(scale, containerWidth, containerHeight, videoAspect)
        val maxY = maxTranslationY(scale, containerWidth, containerHeight, videoAspect)
        val safeX = if (x.isFinite()) x.coerceIn(-maxX, maxX) else 0f
        val safeY = if (y.isFinite()) y.coerceIn(-maxY, maxY) else 0f
        return safeX to safeY
    }

    fun isAtFit(scale: Float): Boolean = scale <= 1f + 0.001f
}
