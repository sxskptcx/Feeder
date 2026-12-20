package com.example.feeder.feed

import kotlin.math.max

/**
 * Pure-JVM geometry and snap rules for the fullscreen video zoom.
 *
 * The player starts at "fit" (scale 1.0, letterboxed). A small pinch from fit
 * snaps to "fill" (scale = [fillScale], cropping only the letterbox bars like
 * YouTube). The user may then zoom further and that zoom stays on release.
 * Unzooming well below fill snaps back to fit; scrolling or exiting resets.
 */
object FullscreenZoomPolicy {

    const val FIT_SCALE: Float = 1f

    /** Aspect used until ExoPlayer reports the real video dimensions. */
    const val DEFAULT_VIDEO_ASPECT: Float = 16f / 9f

    /** Any pinch past this raw scale from fit snaps to fill on release. */
    const val SNAP_TO_FILL_THRESHOLD: Float = 1.08f

    /** From fill/above, unzooming below this fraction of fill snaps to fit. */
    const val RESET_FROM_FILL_RATIO: Float = 0.72f

    /** Extra zoom allowed beyond fill (so users can zoom even more). */
    const val MAX_FILL_MULTIPLIER: Float = 3f
    const val MAX_ZOOM_HEADROOM: Float = 1.5f

    /** Scale needed to cover the whole container while preserving aspect. */
    fun fillScale(
        containerWidth: Float,
        containerHeight: Float,
        videoWidth: Float,
        videoHeight: Float,
    ): Float {
        val aspect = if (videoWidth > 0f && videoHeight > 0f) {
            videoWidth / videoHeight
        } else {
            DEFAULT_VIDEO_ASPECT
        }
        return fillScaleForAspect(containerWidth, containerHeight, aspect)
    }

    fun fillScaleForAspect(
        containerWidth: Float,
        containerHeight: Float,
        videoAspect: Float,
    ): Float {
        if (!containerWidth.isFinite() || !containerHeight.isFinite() ||
            containerWidth <= 0f || containerHeight <= 0f
        ) {
            return FIT_SCALE
        }
        val aspect = if (videoAspect.isFinite() && videoAspect > 0f) {
            videoAspect
        } else {
            DEFAULT_VIDEO_ASPECT
        }
        val containerAspect = containerWidth / containerHeight
        return max(containerAspect / aspect, aspect / containerAspect)
            .coerceAtLeast(FIT_SCALE)
    }

    fun maxScale(fillScale: Float): Float {
        val fill = fillScale.coerceAtLeast(FIT_SCALE)
        return max(fill * MAX_FILL_MULTIPLIER, fill + MAX_ZOOM_HEADROOM)
    }

    fun clampScale(rawScale: Float, fillScale: Float): Float =
        if (!rawScale.isFinite()) FIT_SCALE
        else rawScale.coerceIn(FIT_SCALE, maxScale(fillScale))

    /**
     * Chooses the resting scale after a pinch ends.
     *
     * - starting from fit: a small pinch snaps to fill, barely touching returns fit;
     * - starting at fill or beyond: zooming further stays where released,
     *   unzooming snaps to fill until pulled well below it, then snaps to fit.
     */
    fun snap(rawScale: Float, fillScale: Float, gestureStartScale: Float): Float {
        val fill = fillScale.coerceAtLeast(FIT_SCALE)
        val raw = clampScale(rawScale, fill)
        if (fill <= 1.05f) {
            // The video already fills at scale 1: there is no letterbox to
            // snap away, so a deliberate pinch zooms freely and a small one
            // returns to fit.
            return if (raw >= SNAP_TO_FILL_THRESHOLD) raw else FIT_SCALE
        }
        if (gestureStartScale <= 1.05f) {
            return if (raw >= SNAP_TO_FILL_THRESHOLD) fill else FIT_SCALE
        }
        if (raw >= fill) return raw
        return if (raw >= fill * RESET_FROM_FILL_RATIO) fill else FIT_SCALE
    }

    /** Scaled content dimensions after fitting the video inside the container. */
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
        val aspect = if (videoAspect.isFinite() && videoAspect > 0f) {
            videoAspect
        } else {
            DEFAULT_VIDEO_ASPECT
        }
        val containerAspect = containerWidth / containerHeight
        return if (containerAspect > aspect) {
            // Height-limited fit (pillarboxed).
            (containerHeight * aspect) to containerHeight
        } else {
            // Width-limited fit (letterboxed).
            containerWidth to (containerWidth / aspect)
        }
    }

    /** Maximum horizontal pan at [scale] without revealing container background. */
    fun maxTranslationX(
        scale: Float,
        containerWidth: Float,
        containerHeight: Float,
        videoAspect: Float,
    ): Float {
        if (scale <= FIT_SCALE || !scale.isFinite()) return 0f
        val (fitW, _) = fittedContentSize(containerWidth, containerHeight, videoAspect)
        return max(0f, (fitW * scale - containerWidth) / 2f)
    }

    /** Maximum vertical pan at [scale] without revealing container background. */
    fun maxTranslationY(
        scale: Float,
        containerWidth: Float,
        containerHeight: Float,
        videoAspect: Float,
    ): Float {
        if (scale <= FIT_SCALE || !scale.isFinite()) return 0f
        val (_, fitH) = fittedContentSize(containerWidth, containerHeight, videoAspect)
        return max(0f, (fitH * scale - containerHeight) / 2f)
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

    /** Keeps scale monotonic; exposed for tests/documentation. */
    fun isAtFit(scale: Float): Boolean = scale <= FIT_SCALE + 0.001f
}
