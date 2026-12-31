package com.example.feeder.discovery.instagram

/**
 * Consecutive-failure gate for Instagram 401/403 responses on same-origin
 * www.instagram.com WebView fetches. A single 401/403 is treated as a
 * per-request anomaly; repeated failures within the window expire the session.
 */
internal class InstagramAuthFailureGate(
    private val threshold: Int = DEFAULT_THRESHOLD,
    private val windowMs: Long = DEFAULT_WINDOW_MS,
) {
    private var count: Int = 0
    private var firstAtMs: Long = 0L

    @Synchronized
    fun recordFailure(nowMs: Long): Boolean {
        if (firstAtMs == 0L || nowMs - firstAtMs > windowMs) {
            firstAtMs = nowMs
            count = 0
        }
        count += 1
        return count >= threshold.coerceAtLeast(1)
    }

    @Synchronized
    fun reset() {
        count = 0
        firstAtMs = 0L
    }

    @Synchronized
    fun count(): Int = count

    companion object {
        const val DEFAULT_THRESHOLD = 3
        const val DEFAULT_WINDOW_MS = 180_000L
    }
}
