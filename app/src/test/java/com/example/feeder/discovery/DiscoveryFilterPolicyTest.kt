package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryFilterPolicyTest {

    private fun reddit(id: Int, sub: String, nsfw: Boolean = false, ai: Boolean = false) = FeedItem(
        id = id.toLong(),
        pageUrl = "https://www.reddit.com/r/$sub/comments/p$id/clip/",
        source = "REDDIT",
        title = if (ai) "Made with AI" else "Normal clip $id",
        creator = "u/test",
        durationSec = 10,
        isNsfw = nsfw,
        isAiGenerated = ai,
    )

    private fun other(id: Int, source: String, ai: Boolean = false, nsfw: Boolean = false) = FeedItem(
        id = id.toLong(),
        pageUrl = "https://example.com/$source/$id",
        source = source,
        title = if (ai) "Clip #sora2" else "Safe $source $id",
        creator = "creator",
        durationSec = 10,
        isNsfw = nsfw,
        isAiGenerated = ai,
    )

    @Test
    fun `hide nsfw drops only Reddit nsfw and hide ai drops all platforms`() {
        val items = listOf(
            reddit(1, "nature"),
            reddit(2, "gonewild", nsfw = true),
            reddit(3, "nature", ai = true),
            other(4, "YOUTUBE", ai = true),
            other(5, "X", ai = true),
            other(6, "TIKTOK", ai = true),
            other(7, "INSTAGRAM", ai = true),
            other(8, "YOUTUBE", nsfw = true),
        )
        val settings = DiscoveryFilterSettings(hideRedditNsfw = true, hideAiGenerated = true)
        val kept = DiscoveryFilterPolicy.filterQueue(items, settings)
        assertEquals(listOf(1L, 8L), kept.map { it.id })
    }

    @Test
    fun `nsfw allowed caps share and avoids back to back in queue`() {
        val items = (1..40).flatMap { index ->
            listOf(
                reddit(index * 2, if (index % 2 == 0) "gonewild" else "nature", nsfw = index % 2 == 0),
                reddit(index * 2 + 1, "nature"),
            )
        }
        val kept = DiscoveryFilterPolicy.filterQueue(
            items,
            DiscoveryFilterSettings(hideRedditNsfw = false, hideAiGenerated = false),
        )
        val nsfwCount = kept.count { RedditNsfwPolicy.isNsfw(it) }
        assertTrue(nsfwCount <= RedditNsfwPolicy.capFor(items.size))
        for (i in 1 until kept.size) {
            assertFalse(
                RedditNsfwPolicy.isNsfw(kept[i - 1]) && RedditNsfwPolicy.isNsfw(kept[i]),
            )
        }
    }

    @Test
    fun `protected currently playing head is preserved and upcoming filtered in place`() {
        val head = listOf(
            reddit(1, "gonewild", nsfw = true, ai = true),
            other(2, "YOUTUBE", ai = true, nsfw = true),
        )
        val upcoming = listOf(
            reddit(3, "gonewild", nsfw = true),
            other(4, "TIKTOK", ai = true),
            reddit(5, "nature"),
        )
        val settings = DiscoveryFilterSettings(hideRedditNsfw = true, hideAiGenerated = true)
        val kept = DiscoveryFilterPolicy.filterUpcoming(head, upcoming, settings)
        assertEquals(listOf(5L), kept.map { it.id })
        // Protected head is never modified by the filter.
        assertEquals(listOf(1L, 2L), head.map { it.id })
    }
}
