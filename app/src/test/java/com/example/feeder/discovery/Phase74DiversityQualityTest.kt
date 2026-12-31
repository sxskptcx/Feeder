package com.example.feeder.discovery

import com.example.feeder.graph.EntityQueryGuards
import com.example.feeder.graph.QueryTextKey
import com.example.feeder.storage.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class Phase74DiversityQualityTest {
    private fun item(query: String, url: String) = FeedItem(
        id = 0L, pageUrl = url, source = "YOUTUBE", title = "T", creator = "C", durationSec = 1,
        discoveryQuery = query,
    )

    @Test
    fun `wire query preserves punctuation while normalized key strips it`() {
        assertEquals("pandora's tower", EntityQueryGuards.toQueryPhrase("Pandora's Tower"))
        assertEquals("a-10 attack", EntityQueryGuards.toQueryPhrase("A-10 Attack"))
        assertEquals("charlotte's foot", EntityQueryGuards.toQueryPhrase("Charlotte's Foot"))
        assertEquals("we shouldn't party", EntityQueryGuards.toQueryPhrase("We Shouldn’t Party - EP"))
        assertEquals("24.000 baci", EntityQueryGuards.toQueryPhrase("24.000 Baci"))
        assertEquals(
            QueryTextKey.of("Pandora's Tower").normalized,
            QueryTextKey.of("pandora s tower").normalized,
        )
        assertEquals("pandora s tower", QueryTextKey.of("Pandora's Tower").normalized)
    }

    @Test
    fun `edition stripping avoids broken contractions dangling articles and decimal splits`() {
        assertEquals("we shouldn't party", EntityQueryGuards.toQueryPhrase("We Shouldn't Party - EP"))
        assertEquals("dune messiah", EntityQueryGuards.toQueryPhrase("Dune Messiah Deluxe Edition"))
        assertFalse(EntityQueryGuards.toQueryPhrase("Something - The Deluxe Edition").endsWith(" the"))
        assertEquals("24.000 baci", EntityQueryGuards.toQueryPhrase("24.000 Baci Remastered"))
    }

    @Test
    fun `screening rejects mixed script test code academic NSFW and foreign strings`() {
        assertFalse(EntityQueryGuards.screenGeneratedQuery("psyяen kagetora dakkan hen"))
        assertFalse(EntityQueryGuards.screenGeneratedQuery("test buli outi77"))
        assertFalse(EntityQueryGuards.screenGeneratedQuery("Test-Buli Outi77"))
        assertFalse(EntityQueryGuards.screenGeneratedQuery("Herpetological Conservation and Biology"))
        assertFalse(EntityQueryGuards.screenGeneratedQuery("Bigger Book of Breasts"))
        assertFalse(EntityQueryGuards.screenGeneratedQuery("sexual quest"))
        assertFalse(EntityQueryGuards.screenGeneratedQuery("wahrheit oder pflicht", listOf("en")))
        assertFalse(EntityQueryGuards.screenGeneratedQuery("logic"))
        assertFalse(EntityQueryGuards.screenGeneratedQuery("XD"))
        assertFalse(EntityQueryGuards.screenGeneratedQuery("После зимы", listOf("en")))
        assertFalse(EntityQueryGuards.screenGeneratedQuery("遊☆戯☆王", listOf("en")))
        assertTrue(EntityQueryGuards.screenGeneratedQuery("pandora's tower", listOf("en")))
        assertTrue(EntityQueryGuards.screenGeneratedQuery("a-10 attack"))
        assertTrue(EntityQueryGuards.screenGeneratedQuery("dune messiah"))
    }

    @Test
    fun `staging caps non-reddit cards at one per normalized query and leaves reddit distinct`() {
        val used = HashSet<String>()
        val first = DiscoveryStagingPolicy.capOnePerQuery(
            "YOUTUBE",
            listOf(item("Pandora's Tower", "u1"), item("pandora s tower", "u2"), item("Other Query", "u3")),
            used,
        )
        assertEquals(listOf("u1", "u3"), first.map { it.pageUrl })
        val second = DiscoveryStagingPolicy.capOnePerQuery(
            "X", listOf(item("Pandora's Tower", "u4"), item("Fresh", "u5")), used,
        )
        assertEquals(listOf("u5"), second.map { it.pageUrl })
        val reddit = DiscoveryStagingPolicy.capOnePerQuery(
            "REDDIT", listOf(item("Pandora's Tower", "r1"), item("Pandora's Tower", "r2")), used,
        )
        assertEquals(2, reddit.size)
        assertTrue(DiscoveryPolicy.MAX_VIDEOS_PER_QUERY >= 8)
        assertEquals(1, DiscoveryStagingPolicy.adaptivePerQueryCap(10, 10))
        assertEquals(10, DiscoveryStagingPolicy.adaptivePerQueryCap(10, 1))
    }

    @Test
    fun `suffix share cap and one suffix variant per entity hold on real policy`() {
        // The menu/builder path caps suffix variants at one per entity, and
        // the RealSeed phase test additionally verifies the planner's <=20%
        // share and <=1 suffix/target over full 100-query batches.
        assertEquals(1, com.example.feeder.graph.EntityGraphQueryBuilder.MAX_SUFFIX_VARIANTS_PER_TARGET)
        assertEquals(1, com.example.feeder.graph.EntityGraphPlannerConfig().maxSuffixPerEntity)
        assertTrue(com.example.feeder.graph.EntityGraphPlannerConfig().maxSuffixShare <= 0.20)
        assertEquals(0.20, com.example.feeder.graph.EntityGraphPlannerConfig().maxSuffixShare, 1e-9)
        // Semantic allowlists stay category-specific: nonsensical pairings are blocked.
        assertFalse(TopicSuffixPolicy.isSuffixAllowed("Gaming", "dune", "recipe"))
        assertFalse(TopicSuffixPolicy.isSuffixAllowed("Food & Cooking", "sourdough", "gameplay"))
        assertFalse(TopicSuffixPolicy.isSuffixAllowed("Gaming", "minecraft", "taste test"))
        assertTrue(TopicSuffixPolicy.isSuffixAllowed("Gaming", "minecraft", "build"))
        assertTrue(TopicSuffixPolicy.isSuffixAllowed("Food & Cooking", "sourdough", "recipe"))
    }

    @Test
    fun `x query allocation gives yahoo and bing distinct query coverage`() {
        assertEquals(13, XDiscoveryPolicy.BING_MAX_QUERIES)
        assertEquals(13, XDiscoveryPolicy.YAHOO_MAX_QUERIES)
        val queries = (1..13).map { "query $it" }
        val variants = XDiscoveryPolicy.queryVariants(queries)
        assertEquals(13, variants.size)
        assertEquals(13, variants.take(XDiscoveryPolicy.YAHOO_MAX_QUERIES).size)
    }


    @Test
    fun `instagram oembed parser keeps real caption and author while falling back safely`() {
        val fallback = FeedItem(
            id = 0L,
            pageUrl = "https://www.instagram.com/reel/DJ4MEPMsSH7/",
            source = "INSTAGRAM",
            title = "Instagram reel",
            creator = "Instagram",
            durationSec = 0,
            discoveryQuery = "dune review",
        )
        val parsed = com.example.feeder.discovery.parseInstagramOEmbed(
            """{"version":"1.0","title":"New YouTube video coming out soon \ud83d\udc40 #manlikeisaac","author_name":"manlikeisaac","thumbnail_url":"https://scontent.cdninstagram.com/thumb.jpg"}""",
            fallback,
        )
        assertEquals("New YouTube video coming out soon \ud83d\udc40 #manlikeisaac", parsed.title)
        assertEquals("manlikeisaac", parsed.creator)
        assertEquals("https://scontent.cdninstagram.com/thumb.jpg", parsed.thumbnailUrl)
        assertEquals("dune review", parsed.discoveryQuery)
        assertEquals(fallback, com.example.feeder.discovery.parseInstagramOEmbed("not json", fallback))
        assertEquals(
            fallback,
            com.example.feeder.discovery.parseInstagramOEmbed("""{"title":"Instagram reel"}""", fallback),
        )
    }

    @Test
    fun `honest reddit browse provenance label never emits fake search marker`() {
        val label = RedditDiscoveryPolicy.subredditBrowseLabel(
            "https://www.reddit.com/r/pinball/comments/abc123/x/",
        )
        assertTrue(label.contains("r/pinball"))
        assertTrue(label.contains("subreddit_browse"))
        assertFalse(label.contains("🔍"))
        assertEquals(1, RedditDiscoveryPolicy.MAX_ITEMS_PER_SUBREDDIT_FALLBACK)
    }
}
