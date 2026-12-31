package com.example.feeder.discovery

/**
 * Discovery source health contract.
 *
 * Instagram discovery is opt-in: [com.example.feeder.discovery.instagram.InstagramCookiePolicy.shouldFetch]
 * returns true only for the CONNECTED session state, so LOGGED_OUT and
 * EXPIRED_OR_CHALLENGED sessions make zero network requests. Playback of
 * already discovered media is handled by the feed resolver; individual bad
 * posts are quarantined without disabling the platform or redistributing its
 * quota unless the user disables it.
 */
object SourceHealthPolicy {

    /** Diagnostic classifier for legacy persisted error strings (no auto-pause). */
    fun isInstagramLoginWall(reason: String?): Boolean {
        val lower = reason.orEmpty().lowercase()
        return lower.contains("instagram-login-wall") ||
            (lower.contains("instagram") && lower.contains("login") && lower.contains("required"))
    }

    fun isInstagramUnavailable(reason: String?): Boolean =
        isInstagramLoginWall(reason) || reason.orEmpty().contains("instagram-resolve-timeout", true)

    /** No automatic source lockout: Instagram only turns off if the user mutes it. */
    @Suppress("UNUSED_PARAMETER")
    fun isInstagramPaused(diagnostics: DiscoveryDiagnostics): Boolean = false

    /**
     * Source weights follow the user's configured toggles, except Instagram
     * is opt-in: when no logged-in session exists it is removed from active
     * discovery (weight 0.0) so the app never probes dead login walls or
     * churns stale IG rows/timeouts.
     */
    @Suppress("UNUSED_PARAMETER")
    fun discoveryWeights(
        weights: Map<String, Double>,
        diagnostics: DiscoveryDiagnostics,
        nowMs: Long = 0L,
        instagramConnected: Boolean = true,
    ): Map<String, Double> {
        if (instagramConnected) return weights
        val current = weights["INSTAGRAM"] ?: return weights
        if (!current.isFinite() || current <= 0.0) return weights
        return LinkedHashMap(weights).apply { put("INSTAGRAM", 0.0) }
    }

    /** No paused label is ever shown. */
    @Suppress("UNUSED_PARAMETER")
    fun pausedLabel(diagnostics: DiscoveryDiagnostics): String? = null
}
