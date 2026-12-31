package com.example.feeder.feed

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResolverLanePolicyTest {

    @Test
    fun `fast lane covers tiktok x and reddit while youtube instagram use ytdlp`(): Unit {
        assertEquals(ResolverLane.FAST, ResolverLanePolicy.laneFor("https://www.tiktok.com/@a/video/1234567890123456789"))
        assertEquals(ResolverLane.FAST, ResolverLanePolicy.laneFor("https://x.com/nasa/status/123456789"))
        assertEquals(ResolverLane.FAST, ResolverLanePolicy.laneFor("https://www.reddit.com/r/cars/comments/abc/x/"))
        assertEquals(ResolverLane.FAST, ResolverLanePolicy.laneFor("https://v.redd.it/abc123/HLSPlaylist.m3u8"))
        assertEquals(ResolverLane.YTDLP, ResolverLanePolicy.laneFor("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals(ResolverLane.YTDLP, ResolverLanePolicy.laneFor("https://youtu.be/dQw4w9WgXcQ"))
        assertEquals(ResolverLane.YTDLP, ResolverLanePolicy.laneFor("https://www.instagram.com/reel/abc/"))
    }

    @Test
    fun `priority orders visible above next ahead behind and background`() {
        assertEquals(ResolvePriority.VISIBLE, ResolverLanePolicy.priorityFor(5, 5))
        assertEquals(ResolvePriority.NEXT, ResolverLanePolicy.priorityFor(5, 6))
        assertEquals(ResolvePriority.AHEAD, ResolverLanePolicy.priorityFor(5, 7))
        assertEquals(ResolvePriority.AHEAD, ResolverLanePolicy.priorityFor(5, 8))
        assertEquals(ResolvePriority.BEHIND, ResolverLanePolicy.priorityFor(5, 4))
        assertEquals(ResolvePriority.BACKGROUND, ResolverLanePolicy.priorityFor(5, 3))
        assertEquals(ResolvePriority.BACKGROUND, ResolverLanePolicy.priorityFor(5, 12))
        assertTrue(
            ResolvePriority.VISIBLE.rank < ResolvePriority.NEXT.rank &&
                ResolvePriority.NEXT.rank < ResolvePriority.AHEAD.rank &&
                ResolvePriority.AHEAD.rank < ResolvePriority.BEHIND.rank,
        )
    }

    @Test
    fun `window keeps current-1 through current+4 and cancels stale jobs outside`() {
        assertFalse(ResolverLanePolicy.shouldCancelStale(10, 9))
        assertFalse(ResolverLanePolicy.shouldCancelStale(10, 10))
        assertFalse(ResolverLanePolicy.shouldCancelStale(10, 14))
        assertTrue(ResolverLanePolicy.shouldCancelStale(10, 8))
        assertTrue(ResolverLanePolicy.shouldCancelStale(10, 15))
        assertEquals(ResolverLanePolicy.VISIBLE_TIMEOUT_MS, ResolverLanePolicy.timeoutFor(ResolvePriority.VISIBLE))
        assertEquals(ResolverLanePolicy.PREFETCH_TIMEOUT_MS, ResolverLanePolicy.timeoutFor(ResolvePriority.AHEAD))
        assertTrue(ResolverLanePolicy.VISIBLE_TIMEOUT_MS <= 8_000L)
        assertTrue(ResolverLanePolicy.PREFETCH_TIMEOUT_MS in 10_000L..12_000L)
        assertEquals(
            ResolverLanePolicy.PREFETCH_TIMEOUT_MS,
            ResolverLanePolicy.timeoutFor(ResolvePriority.AHEAD, "https://www.instagram.com/reel/abc/"),
        )
        assertEquals(
            ResolverLanePolicy.VISIBLE_TIMEOUT_MS,
            ResolverLanePolicy.timeoutFor(ResolvePriority.VISIBLE, "https://www.instagram.com/reel/abc/"),
        )
        assertEquals(
            ResolverLanePolicy.YOUTUBE_YTDLP_TIMEOUT_MS,
            ResolverLanePolicy.timeoutFor(ResolvePriority.AHEAD, "https://www.youtube.com/watch?v=abc"),
        )
        assertEquals(
            ResolverLanePolicy.PREFETCH_TIMEOUT_MS,
            ResolverLanePolicy.timeoutFor(ResolvePriority.AHEAD, "https://www.instagram.com/reel/abc/"),
        )
    }

    @Test
    fun `stalled ytdlp lane never blocks fast lane resolves`(): Unit = runBlocking {
        val fast = PriorityPermitLane(ResolverLanePolicy.FAST_CONCURRENCY, "fast")
        val ytdlp = PriorityPermitLane(ResolverLanePolicy.YTDLP_CONCURRENCY, "ytdlp")
        val release = CompletableDeferred<Unit>()
        coroutineScope {
            // Saturate both yt-dlp permits with a fake 25s stall.
            repeat(ResolverLanePolicy.YTDLP_CONCURRENCY) {
                launch {
                    ytdlp.withPermit(ResolvePriority.NEXT.rank) { release.await() }
                }
            }
            delay(100)
            assertEquals(ResolverLanePolicy.YTDLP_CONCURRENCY, ytdlp.activeCount)
            // Fast lane resolves TikTok/X/Reddit immediately despite stall.
            val started = System.currentTimeMillis()
            val results = (1..4).map {
                launch {
                    fast.withPermit(ResolvePriority.VISIBLE.rank) { delay(20) }
                }
            }
            withTimeout(1_000L) { results.forEach { it.join() } }
            assertTrue("fast lane took too long", System.currentTimeMillis() - started < 500L)
            // The 4 fast permits were available independently of yt-dlp.
            assertTrue(fast.activeCount <= ResolverLanePolicy.FAST_CONCURRENCY)
            release.complete(Unit)
        }
    }

    @Test
    fun `cancelling queued waiter removes it and releasing permit wakes next priority`(): Unit = runBlocking {
        val lane = PriorityPermitLane(1, "ytdlp")
        val gate = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        coroutineScope {
            val active = launch {
                lane.withPermit(ResolvePriority.VISIBLE.rank) {
                    order += "active"
                    gate.await()
                }
            }
            delay(50)
            val low = launch {
                lane.withPermit(ResolvePriority.BACKGROUND.rank) { order += "background" }
            }
            delay(50)
            val high = launch {
                lane.withPermit(ResolvePriority.VISIBLE.rank) { order += "visible" }
            }
            delay(50)
            assertEquals(2, lane.queuedCount)
            low.cancel()
            delay(50)
            assertEquals(1, lane.queuedCount)
            gate.complete(Unit)
            active.join()
            withTimeout(1_000L) { high.join() }
            assertEquals(listOf("active", "visible"), order)
        }
    }
}
