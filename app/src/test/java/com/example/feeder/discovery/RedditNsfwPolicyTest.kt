package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedditNsfwPolicyTest {

    private fun item(
        id: Int,
        source: String = "REDDIT",
        sub: String = "nature",
        isNsfw: Boolean = false,
        over18Flag: Boolean = false,
        description: String = "",
        title: String = "Nature clip $id",
    ): FeedItem = FeedItem(
        id = id.toLong(),
        pageUrl = if (source == "REDDIT") {
            "https://www.reddit.com/r/$sub/comments/p$id/clip/"
        } else {
            "https://example.com/$source/$id"
        },
        source = source,
        title = title,
        creator = "u/test",
        durationSec = 10,
        description = description,
        isNsfw = over18Flag,
    )

    @Test
    fun `ratio cap constant is in target band and cap scales by reddit count`() {
        assertTrue(RedditNsfwPolicy.MAX_REDDIT_NSFW_RATIO in 0.12..0.15)
        assertEquals(0, RedditNsfwPolicy.capFor(0))
        assertEquals(0, RedditNsfwPolicy.capFor(6))
        assertEquals(1, RedditNsfwPolicy.capFor(7))
        assertEquals(2, RedditNsfwPolicy.capFor(14))
    }

    @Test
    fun `nsfw detector reads over18 flag known sub flair and marker but ignores non reddit`() {
        assertTrue(RedditNsfwPolicy.isNsfw(item(1, over18Flag = true)))
        assertTrue(RedditNsfwPolicy.isNsfw(item(2, sub = "gonewild")))
        assertTrue(RedditNsfwPolicy.isNsfw(item(3, description = "nsfw")))
        assertTrue(RedditNsfwPolicy.isNsfw(item(4, description = "NSFW\ncaption")))
        assertTrue(RedditNsfwPolicy.isNsfw(item(5, title = "Clip [NSFW]")))

        val nonReddit = item(6, source = "YOUTUBE", isNsfw = true, title = "NSFW title")
        assertFalse(RedditNsfwPolicy.isNsfw(nonReddit))
        assertFalse(RedditNsfwPolicy.isNsfw(item(7, sub = "nature")))
    }

    @Test
    fun `hide nsfw drops only Reddit nsfw and leaves all other platforms untouched`() {
        val items = listOf(
            item(1, sub = "nature"),
            item(2, sub = "gonewild", isNsfw = true),
            item(3, source = "YOUTUBE", isNsfw = true),
            item(4, source = "X", isNsfw = true),
            item(5, source = "TIKTOK", isNsfw = true),
            item(6, source = "INSTAGRAM", isNsfw = true),
            item(7, sub = "cooking", description = "NSFW"),
        )
        val kept = RedditNsfwPolicy.filterRedditBatch(items, hideRedditNsfw = true)
        assertEquals(listOf(1L, 3L, 4L, 5L, 6L), kept.map { it.id })
    }

    @Test
    fun `allowed nsfw enforces ratio cap and never places nsfw back to back`() {
        val allNsfw = (1..50).map { item(it, sub = "gonewild", isNsfw = true) }
        val kept = RedditNsfwPolicy.applyRatioCap(allNsfw)
        assertTrue("kept=${kept.size}", kept.size <= RedditNsfwPolicy.capFor(50))
        assertTrue(kept.all { RedditNsfwPolicy.isNsfw(it) })
        for (i in 1 until kept.size) {
            assertFalse(
                RedditNsfwPolicy.isNsfw(kept[i - 1]) && RedditNsfwPolicy.isNsfw(kept[i]),
            )
        }

        val alternating = (1..28).flatMap { index ->
            listOf(
                item(index * 2, sub = if (index % 2 == 0) "gonewild" else "nature", isNsfw = index % 2 == 0),
                item(index * 2 + 1, sub = "nature"),
            )
        }
        val mixed = RedditNsfwPolicy.applyRatioCap(alternating)
        val nsfwKept = mixed.count { RedditNsfwPolicy.isNsfw(it) }
        assertTrue(nsfwKept <= RedditNsfwPolicy.capFor(alternating.size))
        for (i in 1 until mixed.size) {
            assertFalse(
                RedditNsfwPolicy.isNsfw(mixed[i - 1]) && RedditNsfwPolicy.isNsfw(mixed[i]),
            )
        }
        val nonRedditCount = mixed.count { it.source != "REDDIT" }
        assertEquals(0, nonRedditCount)
    }
}
