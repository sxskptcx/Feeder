package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TikTokSnowballPolicyTest {

    @Test
    fun handlesAreNormalized() {
        assertEquals("user", TikTokSnowballPolicy.handle("@User"))
        assertEquals("user", TikTokSnowballPolicy.handle("user"))
        assertEquals(
            "user",
            TikTokSnowballPolicy.handle("https://www.tiktok.com/@user/video/7418621174009105694"),
        )
        assertNull(TikTokSnowballPolicy.handle(""))
        assertNull(TikTokSnowballPolicy.handle("bad handle!"))
        assertNull(TikTokSnowballPolicy.handle("x".repeat(31)))
    }

    @Test
    fun tagsAreNormalizedAndFiltered() {
        assertEquals("minecraft", TikTokSnowballPolicy.tag("#Minecraft"))
        assertEquals("dog cat", TikTokSnowballPolicy.tag(" dog cat "))
        assertNull(TikTokSnowballPolicy.tag("#"))
        assertNull(TikTokSnowballPolicy.tag("bad<script>"))
    }

    @Test
    fun mergeCountsHitsAndDedupes() {
        var graph = TikTokSnowballPolicy.Graph()
        graph = TikTokSnowballPolicy.merge(graph, listOf("@a", "b", "A"), listOf("#x", "y", "x"))
        assertEquals(listOf("a", "b"), graph.creators.map { it.handle })
        assertEquals(2, graph.creators.first { it.handle == "a" }.hits)
        assertEquals(listOf("x", "y"), graph.tags)
    }

    @Test
    fun graphIsBounded() {
        var graph = TikTokSnowballPolicy.Graph()
        graph = TikTokSnowballPolicy.merge(
            graph,
            (1..600).map { "creator$it" },
            (1..400).map { "tag$it" },
        )
        assertEquals(TikTokSnowballPolicy.MAX_CREATORS, graph.creators.size)
        assertEquals(TikTokSnowballPolicy.MAX_TAGS, graph.tags.size)
    }

    @Test
    fun nextCreatorsPrefersHitsThenLeastRecentlyPolled() {
        val graph = TikTokSnowballPolicy.Graph(
            creators = listOf(
                TikTokSnowballPolicy.Creator("a", hits = 1, lastPolledAt = 10),
                TikTokSnowballPolicy.Creator("b", hits = 5, lastPolledAt = 99),
                TikTokSnowballPolicy.Creator("c", hits = 1, lastPolledAt = 5),
                TikTokSnowballPolicy.Creator("dead", hits = 9, consecutiveEmpty = 6),
            ),
        )
        assertEquals(listOf("b", "c", "a"), TikTokSnowballPolicy.nextCreators(graph, 3).map { it.handle })
    }

    @Test
    fun pollingUpdatesHealth() {
        val graph = TikTokSnowballPolicy.Graph(
            creators = listOf(TikTokSnowballPolicy.Creator("a")),
        )
        val found = TikTokSnowballPolicy.recordPoll(graph, "@A", 100, foundVideos = 3)
        assertEquals(100, found.creators.first().lastPolledAt)
        assertEquals(3, found.creators.first().playable)
        assertEquals(0, found.creators.first().consecutiveEmpty)
        val empty = TikTokSnowballPolicy.recordPoll(found, "a", 200, foundVideos = 0)
        assertEquals(1, empty.creators.first().consecutiveEmpty)
    }

    @Test
    fun sanitizeRepairsHostileGraphs() {
        val hostile = TikTokSnowballPolicy.Graph(
            creators = listOf(
                TikTokSnowballPolicy.Creator("A", hits = -5, lastPolledAt = -1, consecutiveEmpty = 99),
                TikTokSnowballPolicy.Creator("a", hits = 2, playable = 4),
                TikTokSnowballPolicy.Creator("bad handle!"),
            ),
            tags = listOf("#X", "x", "bad<script>"),
        )
        val clean = TikTokSnowballPolicy.sanitize(hostile)
        assertEquals(1, clean.creators.size)
        val a = clean.creators.first()
        assertEquals("a", a.handle)
        assertEquals(2, a.hits)
        assertEquals(4, a.playable)
        assertEquals(0, a.lastPolledAt)
        assertEquals(6, a.consecutiveEmpty)
        assertEquals(listOf("x"), clean.tags)
        assertTrue(TikTokSnowballPolicy.sanitize(TikTokSnowballPolicy.Graph()).creators.isEmpty())
    }
}
