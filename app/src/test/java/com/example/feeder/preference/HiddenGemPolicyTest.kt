package com.example.feeder.preference

import com.example.feeder.storage.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class HiddenGemPolicyTest {

    private fun item(viewCount: Long, title: String, creator: String = "Unknown"): FeedItem =
        FeedItem(
            id = 1L,
            pageUrl = "https://example.com/$title",
            source = "YOUTUBE",
            title = title,
            creator = creator,
            durationSec = 60,
            viewCount = viewCount,
        )

    @Test
    fun `low view count videos qualify as hidden gems`() {
        val candidates = listOf(
            item(500, "obscure video", "Unknown Creator"),
            item(5000, "popular video", "Popular Creator"),
        )
        // With an empty menu, everything is an "unknown topic", so both qualify
        // (one for low views, one for unknown topic).
        val gems = HiddenGemPolicy.selectHiddenGems(candidates, emptyList(), 10, Random(1))
        assertEquals(2, gems.size)
        // The low-view one should be among them.
        assertTrue(gems.any { it.viewCount == 500L })
    }

    @Test
    fun `unknown topics qualify as hidden gems even with high views`() {
        val candidates = listOf(
            item(10_000, "documentary about bangladesh", "Filmmaker"),
            item(10_000, "underground cloud rap mixtape", "MC Underground"),
        )
        val gems = HiddenGemPolicy.selectHiddenGems(candidates, emptyList(), 10, Random(1))
        assertEquals(2, gems.size)
    }

    @Test
    fun `known menu topics are excluded from hidden gems when not low-view`() {
        // High-view video matching a known menu topic should NOT be a gem.
        val candidates = listOf(
            item(10_000, "rain world speedrun", "IndieGamer"),
            item(10_000, "minecraft tutorial", "Crafter"),
        )
        val gems = HiddenGemPolicy.selectHiddenGems(
            candidates, listOf("rain world", "minecraft"), 10, Random(1),
        )
        assertEquals(0, gems.size)
    }

    @Test
    fun `low-view video still qualifies even if its topic is known`() {
        // Low-view videos always qualify as hidden gems regardless of topic.
        val candidates = listOf(
            item(500, "minecraft tutorial", "Crafter"),
        )
        val gems = HiddenGemPolicy.selectHiddenGems(
            candidates, listOf("minecraft"), 10, Random(1),
        )
        assertEquals(1, gems.size)
    }

    @Test
    fun `unknown view count is not treated as low-view`() {
        // 0 means "platform does not expose views", not "zero views". A known
        // topic with unknown views must not be pulled in as a hidden gem.
        val candidates = listOf(
            item(0, "minecraft tutorial", "Crafter"),
        )
        val gems = HiddenGemPolicy.selectHiddenGems(
            candidates, listOf("minecraft"), 10, Random(1),
        )
        assertEquals(0, gems.size)
    }

    @Test
    fun `hiddenGemSlotCount reserves at least 1 slot`() {
        assertEquals(1, HiddenGemPolicy.hiddenGemSlotCount(1))
        assertEquals(1, HiddenGemPolicy.hiddenGemSlotCount(5))
        assertEquals(1, HiddenGemPolicy.hiddenGemSlotCount(10))
        assertEquals(2, HiddenGemPolicy.hiddenGemSlotCount(20)) // 20 * 0.12 = 2.4 -> 2
    }

    @Test
    fun `hiddenGemSlotCount does not exceed total slots`() {
        assertEquals(1, HiddenGemPolicy.hiddenGemSlotCount(1))
        assertEquals(1, HiddenGemPolicy.hiddenGemSlotCount(2)) // 2 * 0.12 = 0.24 -> max(1, 0) = 1
    }
}
