package com.example.feeder.feed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackStallPolicyTest {

    @Test
    fun bufferingPastTheBoundedTimeoutIsAStall() {
        assertFalse(PlaybackStallPolicy.isStalled(1_000L, 1_000L))
        assertFalse(PlaybackStallPolicy.isStalled(1_000L, 20_999L))
        assertTrue(PlaybackStallPolicy.isStalled(1_000L, 21_000L))
        assertTrue(PlaybackStallPolicy.isStalled(1_000L, 65_000L))
    }

    @Test
    fun invalidStartOrTinyTimeoutIsSafe() {
        assertFalse(PlaybackStallPolicy.isStalled(0L, 100_000L))
        assertFalse(PlaybackStallPolicy.isStalled(-5L, 100_000L))
        // A non-positive timeout clamps to 1s rather than firing immediately.
        assertFalse(PlaybackStallPolicy.isStalled(1_000L, 1_500L, timeoutMs = 0L))
        assertTrue(PlaybackStallPolicy.isStalled(1_000L, 2_000L, timeoutMs = 0L))
        assertTrue(PlaybackStallPolicy.STALL_TIMEOUT_MS >= 10_000L)
    }
}
