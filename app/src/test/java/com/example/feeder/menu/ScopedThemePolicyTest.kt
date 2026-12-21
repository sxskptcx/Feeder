package com.example.feeder.menu

import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.ScopedTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScopedThemePolicyTest {

    private fun item(
        id: Int,
        title: String,
        description: String = "",
        publishedAt: Long = 1_000L,
    ) = FeedItem(
        id = id.toLong(),
        pageUrl = "https://example.com/$id",
        source = "YOUTUBE",
        title = title,
        creator = "@FiFqoYT",
        durationSec = 60,
        description = description,
        publishedAt = publishedAt,
    )

    @Test
    fun `matches description and collapsed hashtag when title omits theme`() {
        val viaDescription = item(
            1,
            "Na Toto Sme Čakali 3 ROKY?",
            "Clash Royale UŽ DOSŤ",
        )
        val viaHashtag = item(
            2,
            "NEZNÁŠAM TÚTO HRU",
            "new video #clashroyale #gaming",
        )
        val other = item(3, "VÁNOČNÍ TRHY V BRNĚ", "merry christmas")

        assertTrue(ScopedThemePolicy.match(viaDescription, "Clash Royale").matched)
        assertEquals("description", ScopedThemePolicy.match(viaDescription, "Clash Royale").reason)
        assertTrue(ScopedThemePolicy.match(viaHashtag, "Clash Royale").matched)
        assertEquals("hashtag", ScopedThemePolicy.match(viaHashtag, "Clash Royale").reason)
        assertFalse(ScopedThemePolicy.match(other, "Clash Royale").matched)
        // Title match reason is reported transparently.
        assertTrue(ScopedThemePolicy.match(item(4, "CLASH ROYALE NEW UPDATE"), "clash royale").matched)
        assertEquals("title", ScopedThemePolicy.match(item(4, "CLASH ROYALE NEW UPDATE"), "clash royale").reason)
        // Plural light stemming.
        assertTrue(ScopedThemePolicy.match(item(5, "Funny videos compilation"), "video").matched)
    }

    @Test
    fun `mostly soft mix is about 75 percent matches plus 25 percent other`() {
        val candidates = (1..4).map { item(it, "Clash Royale clip $it") } +
            (5..12).map { item(it, "Other video $it") }
        val result = ScopedThemePolicy.apply(
            candidates = candidates,
            scopedThemes = listOf(ScopedTheme("Clash Royale", onlyThisTheme = false)),
            baseLabel = "@FiFqoYT",
            limit = 8,
        )
        // Only 4 matches exist, so fill gracefully with others from the same creator.
        assertEquals(8, result.items.size)
        assertEquals(4, result.matchedCount)
        assertEquals(4, result.otherCount)
        assertTrue(result.items.filter { it.sourceLabel.contains("Clash Royale") }.size == 4)
        assertTrue(result.items.filter { it.sourceLabel == "@FiFqoYT" }.size == 4)

        val manyMatches = (1..12).map { item(it, "Clash Royale clip $it") } +
            (13..20).map { item(it, "Other video $it") }
        val soft = ScopedThemePolicy.apply(
            candidates = manyMatches,
            scopedThemes = listOf(ScopedTheme("Clash Royale")),
            baseLabel = "@FiFqoYT",
            limit = 8,
        )
        assertEquals(8, soft.items.size)
        assertEquals(6, soft.matchedCount)
        assertEquals(2, soft.otherCount)
        assertTrue(soft.items.any { it.sourceLabel == "@FiFqoYT · Clash Royale" })
        assertTrue(soft.items.any { it.sourceLabel == "@FiFqoYT" })
    }

    @Test
    fun `mostly mix falls back gracefully when no matches exist`() {
        val candidates = (1..5).map { item(it, "Other video $it") }
        val result = ScopedThemePolicy.apply(
            candidates = candidates,
            scopedThemes = listOf(ScopedTheme("Clash Royale", false)),
            baseLabel = "@FiFqoYT",
            limit = 8,
        )
        assertEquals(5, result.items.size)
        assertEquals(0, result.matchedCount)
        assertEquals(5, result.otherCount)
        assertTrue(result.items.all { it.sourceLabel == "@FiFqoYT" })
    }

    @Test
    fun `only strict hard gate never leaks off-theme videos`() {
        val candidates = (1..3).map { item(it, "Clash Royale clip $it") } +
            (4..10).map { item(it, "Other video $it") }
        val result = ScopedThemePolicy.apply(
            candidates = candidates,
            scopedThemes = listOf(ScopedTheme("Clash Royale", onlyThisTheme = true)),
            baseLabel = "r/videos",
            limit = 8,
        )
        assertEquals(3, result.items.size)
        assertTrue(result.items.all { it.sourceLabel == "r/videos · Clash Royale (only)" })
        assertTrue(result.items.none { it.title.startsWith("Other") })

        // 0 matching videos -> honest empty result, never leak off-theme items.
        val empty = ScopedThemePolicy.apply(
            candidates = (4..10).map { item(it, "Other video $it") },
            scopedThemes = listOf(ScopedTheme("nature", onlyThisTheme = true)),
            baseLabel = "r/videos",
            limit = 8,
        )
        assertTrue(empty.items.isEmpty())
        assertTrue(empty.status.contains("0/"))
    }

    @Test
    fun `checked only themes gate even when unchecked mostly themes exist`() {
        val candidates = listOf(
            item(1, "Nature documentary"),
            item(2, "Random cooking video"),
        )
        val result = ScopedThemePolicy.apply(
            candidates = candidates,
            scopedThemes = listOf(
                ScopedTheme("nature", onlyThisTheme = true),
                ScopedTheme("cooking", onlyThisTheme = false),
            ),
            baseLabel = "r/videos",
            limit = 8,
        )
        assertEquals(1, result.items.size)
        assertEquals("Nature documentary", result.items.single().title)
        assertEquals("r/videos · nature (only)", result.items.single().sourceLabel)
    }
}
