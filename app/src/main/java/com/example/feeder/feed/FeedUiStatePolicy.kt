package com.example.feeder.feed

/**
 * Pure-JVM state contracts for persistent fullscreen mode and the collapsible
 * unfolded side menu. The feed keeps fullscreen as a feed-level boolean (not
 * keyed by page/item) and keeps VerticalPager scrolling enabled in both modes.
 */
object FullscreenModePolicy {

    /** Fullscreen requires a playable direct stream; embed pages stay in-page. */
    fun canEnter(hasStream: Boolean, hasEmbed: Boolean): Boolean =
        hasStream && !hasEmbed

    fun toggle(current: Boolean, canEnter: Boolean): Boolean =
        if (current) false else canEnter

    /** Scrolling to another video must never clear an active fullscreen state. */
    fun persistsAcrossPageChange(current: Boolean): Boolean = current

    /** The pager remains vertically scrollable while fullscreen is active. */
    fun pagerScrollEnabled(fullscreenActive: Boolean): Boolean = true

    enum class BackTarget { CLOSE_SHEET, CLOSE_OVERLAY, EXIT_FULLSCREEN, PLATFORM }

    /**
     * Back precedence: modal/action sheet -> Saved/Settings/Menu overlay ->
     * exit fullscreen if active -> platform back.
     */
    fun backTarget(
        sheetOpen: Boolean,
        overlayOpen: Boolean,
        fullscreenActive: Boolean,
    ): BackTarget = when {
        sheetOpen -> BackTarget.CLOSE_SHEET
        overlayOpen -> BackTarget.CLOSE_OVERLAY
        fullscreenActive -> BackTarget.EXIT_FULLSCREEN
        else -> BackTarget.PLATFORM
    }
}

object InfoPanelMotionPolicy {

    /** Share of the unfolded width occupied by the right InfoPanel. */
    const val PANEL_WIDTH_FRACTION: Float = 0.4f

    /** Left-edge drag strip width in dp (strictly on the panel's left boundary). */
    const val EDGE_DRAG_WIDTH_DP: Int = 32

    /** Collapsed right-edge pull notch dimensions. */
    const val NOTCH_WIDTH_DP: Int = 22
    const val NOTCH_HEIGHT_DP: Int = 64

    /** Velocity (as a fraction of panel width per second) that forces a snap. */
    const val FLING_FRACTION_PER_SECOND: Float = 0.75f

    /** Fraction of the panel visible: 1 = fully open, 0 = fully hidden. */
    fun fractionForDrag(startFraction: Float, dragX: Float, panelWidthPx: Float): Float {
        if (!startFraction.isFinite() || !dragX.isFinite() || panelWidthPx <= 0f) {
            return startFraction.coerceIn(0f, 1f)
        }
        return (startFraction - dragX / panelWidthPx).coerceIn(0f, 1f)
    }

    /**
     * Snap rule on drag end. dragX positive = right (panel collapses),
     * negative = left (panel opens). A strong fling wins over position.
     */
    fun shouldStayOpen(
        fraction: Float,
        dragVelocityPxPerSec: Float,
        panelWidthPx: Float,
    ): Boolean {
        val safeFraction = if (fraction.isFinite()) fraction.coerceIn(0f, 1f) else 1f
        if (panelWidthPx > 0f && dragVelocityPxPerSec.isFinite()) {
            val velocityFraction = dragVelocityPxPerSec / panelWidthPx
            if (velocityFraction >= FLING_FRACTION_PER_SECOND) return false
            if (velocityFraction <= -FLING_FRACTION_PER_SECOND) return true
        }
        return safeFraction >= 0.5f
    }

    /** Video pane width fraction as the side panel slides; expands to 1.0. */
    fun videoWidthFraction(panelFraction: Float): Float {
        val fraction = if (panelFraction.isFinite()) panelFraction.coerceIn(0f, 1f) else 1f
        return 1f - PANEL_WIDTH_FRACTION * fraction
    }

    fun panelLeftFraction(panelFraction: Float): Float = videoWidthFraction(panelFraction)

    fun shouldShowNotch(panelFraction: Float): Boolean {
        val fraction = if (panelFraction.isFinite()) panelFraction.coerceIn(0f, 1f) else 1f
        return fraction < 0.98f
    }

    /**
     * Dynamic top clearance for the unfolded InfoPanel. When the debug bar is
     * visible its measured height (already including status/cutout insets and
     * its own padding, so larger font scales grow it) is added to the normal
     * 16dp margin. With the bar OFF (or fullscreen) the base margin alone is
     * returned, preserving the zero-extra-spacer behavior.
     */
    fun panelTopPaddingDp(
        debugBarVisible: Boolean,
        measuredDebugBarHeightDp: Float,
        basePaddingDp: Float = 16f,
    ): Float {
        val base = if (basePaddingDp.isFinite()) basePaddingDp.coerceAtLeast(0f) else 16f
        if (!debugBarVisible) return base
        val measured = if (measuredDebugBarHeightDp.isFinite()) {
            measuredDebugBarHeightDp.coerceAtLeast(0f)
        } else {
            0f
        }
        return base + measured
    }
}
