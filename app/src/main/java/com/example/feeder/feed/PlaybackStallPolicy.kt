package com.example.feeder.feed

/**
 * Pure watchdog rule for a player stuck in buffering with no error event.
 *
 * Loading a stream normally reaches READY in a few seconds. If it stays in
 * BUFFERING for longer than the bounded stall window while foregrounded, the
 * UI treats it as a runtime playback error so the zero-error feed advances
 * instead of showing a black spinner forever.
 */
object PlaybackStallPolicy {

    /** Bounded wait for initial buffering before skipping a hung stream. */
    const val STALL_TIMEOUT_MS: Long = 20_000L

    fun isStalled(
        startedAtMs: Long,
        nowMs: Long,
        timeoutMs: Long = STALL_TIMEOUT_MS,
    ): Boolean {
        if (startedAtMs <= 0L) return false
        val timeout = timeoutMs.coerceAtLeast(1_000L)
        return nowMs - startedAtMs >= timeout
    }
}
