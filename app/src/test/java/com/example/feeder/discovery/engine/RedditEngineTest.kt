package com.example.feeder.discovery.engine

import com.example.feeder.discovery.SubredditEntry
import com.example.feeder.storage.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RedditEngineTest {

    private fun entry(
        name: String,
        category: String = "Nature",
        keywords: String = "",
        subs: Long = 1000,
        over18: Boolean = false,
    ) = SubredditEntry(name, category, keywords, subs, over18)

    @Test
    fun `subreddit ranking finds matching nature subreddits and excludes nsfw when hidden`() {
        val entries = listOf(
            entry("nature", "Art", "nature,share,fascinating links", 200_000),
            entry("NatureIsFuckingLit", "Nature", "nature,awesome,majesty", 1_500_000),
            entry("NatureTimelapse", "Nature", "nature,timelapses,mushrooms", 8_000),
            entry("coffee", "Food", "coffee,espresso", 500_000),
            entry("NatureNudes", "Nature", "nature,nudes", 90_000, over18 = true),
            entry("r/natureporn", "Nature", "nature,porn", 325_000, over18 = true),
        )
        val store = SubredditYieldStore(InMemoryEngineKeyValueStore(), clockMs = { 10L })
        val ranked = SubredditDiscovery.rank(entries, "nature", allowNsfw = false, stats = store, limit = 10)
        val names = ranked.map { it.name.lowercase() }
        assertTrue(names.contains("nature"))
        assertTrue(names.contains("natureisfuckinglit"))
        assertTrue(names.contains("naturetimelapse"))
        assertFalse(names.contains("coffeeshop") || names.contains("coffee"))
        assertFalse(names.contains("naturenudes"))
        assertFalse(names.contains("natureporn"))
        assertTrue(ranked.first().score > ranked.last().score)
    }

    @Test
    fun `video yield scoring lifts video-rich subs above empty text subs and caches topic map`() {
        val kv = InMemoryEngineKeyValueStore()
        val store = SubredditYieldStore(kv, clockMs = { 10L })
        // Simulate probes: text-only nature sub yields zero 3 times; video sub yields videos.
        repeat(3) { store.recordFetch("nature", "nature", 1, postsSeen = 24, produced = 0, lastSort = "hot") }
        repeat(2) { store.recordFetch("NatureIsFuckingLit", "nature", 1, postsSeen = 24, produced = 12, lastSort = "hot") }
        assertEquals(listOf("NatureIsFuckingLit"), store.knownSubredditsForTopic("nature"))
        val boostLit = store.yieldAdjustment("NatureIsFuckingLit")
        val boostNature = store.yieldAdjustment("nature")
        assertTrue("video-rich should get positive boost $boostLit", boostLit > 0.5)
        assertTrue("zero-yield should get penalty $boostNature", boostNature < 0)

        val entries = listOf(
            entry("nature", "Art", "nature,share", 200_000),
            entry("NatureIsFuckingLit", "Nature", "nature,awesome", 1_500_000),
        )
        val ranked = SubredditDiscovery.rank(
            entries, "nature", allowNsfw = false, stats = store,
            knownFromTopic = store.knownSubredditsForTopic("nature"), limit = 5,
        )
        assertEquals("NatureIsFuckingLit", ranked.first().name)
    }

    @Test
    fun `reddit parser extracts live subreddit mentions`() {
        val html = """
            <a href="https://www.reddit.com/r/NatureIsFuckingLit/comments/abc/">x</a>
            <a href="https://reddit.com/r/natureismetal/">y</a>
            <span>reddit.com/r/nature</span>
            <a href="https://www.reddit.com/r/popular/">skip</a>
        """.trimIndent()
        val subs = SubredditDiscovery.extractSubredditMentions(html)
        assertEquals(listOf("NatureIsFuckingLit", "natureismetal", "nature"), subs)
    }

    @Test
    fun `explicit subreddit schedule covers hot new and top week month year across rotations`() {
        val round1 = RedditEngine.feedVariantsForRound(1)
        assertEquals(listOf("hot", "new", "top_week", "top_month", "top_year"), round1)
        val round2 = RedditEngine.feedVariantsForRound(2)
        assertEquals(5, round2.toSet().size)
        assertNotEquals(round1, round2)
        assertTrue(round2.containsAll(listOf("hot", "new", "top_week", "top_month", "top_year")))
        // Every rotation includes every sort/timeframe exactly once.
        val all = (1..5).flatMap { RedditEngine.feedVariantsForRound(it) }.toSet()
        assertEquals(setOf("hot", "new", "top_week", "top_month", "top_year"), all)
    }

    @Test
    fun `canonical dedupe collapses youtu be and youtube watch and native v reddit ids`() {
        assertEquals(
            "https://www.youtube.com/watch?v=abc123XYZ",
            RedditEngine.canonicalExternalVideoUrl("https://youtu.be/abc123XYZ?t=30"),
        )
        assertEquals(
            "https://www.youtube.com/watch?v=abc123XYZ",
            RedditEngine.canonicalExternalVideoUrl("https://www.youtube.com/watch?v=abc123XYZ&list=x"),
        )
        assertEquals(
            "https://www.youtube.com/watch?v=abc123XYZ",
            RedditEngine.canonicalExternalVideoUrl("https://youtube.com/shorts/abc123XYZ"),
        )
        val a = FeedItem(0, "https://www.reddit.com/r/videos/comments/p1/title/", "REDDIT", "t", "u/x", 0,
            mediaUrl = "https://youtu.be/abc123XYZ")
        val b = FeedItem(0, "https://www.reddit.com/r/videos/comments/p2/title/", "REDDIT", "t", "u/y", 0,
            mediaUrl = "https://www.youtube.com/watch?v=abc123XYZ")
        assertEquals(RedditEngine.canonicalDedupeKey(a), RedditEngine.canonicalDedupeKey(b))
        val native1 = FeedItem(0, "https://www.reddit.com/r/nature/comments/p3/title/", "REDDIT", "t", "u/x", 0,
            mediaUrl = "https://v.redd.it/xyz123/HLSPlaylist.m3u8")
        val native2 = FeedItem(0, "https://www.reddit.com/r/nature/comments/p3/title/?utm=1", "REDDIT", "t", "u/x", 0,
            mediaUrl = "https://v.redd.it/xyz123/DASH_720.mp4")
        assertEquals(RedditEngine.canonicalDedupeKey(native1), RedditEngine.canonicalDedupeKey(native2))
        assertTrue(RedditEngine.canonicalDedupeKey(native1).startsWith("reddit-video:"))
    }

    @Test
    fun `subreddit yield store persists bounded stats and topic caches`() {
        val kv = InMemoryEngineKeyValueStore()
        val store = SubredditYieldStore(kv, clockMs = { 42L })
        store.recordFetch("r/NatureIsFuckingLit", "nature", 1, 24, 12, "top_week")
        val stat = store.stat("NatureIsFuckingLit")!!
        assertEquals(1, stat.attempts)
        assertEquals(12, stat.videos)
        assertEquals("top_week", stat.lastSort)
        assertEquals(12.0, stat.yieldEwma, 0.001)
        assertTrue(kv.getString("subreddit_discovery_v2")!!.contains("NatureIsFuckingLit"))
    }

    @Test
    fun `reddit post search classes are removed from production source`() {
        val root = generateSequence(java.io.File("").absoluteFile) { it.parentFile }
            .firstOrNull { java.io.File(it, "settings.gradle.kts").exists() } ?: error("root")
        val searchFile = java.io.File(
            root,
            "app/src/main/java/com/example/feeder/discovery/reddit/SearchEngineRedditSource.kt",
        )
        assertFalse("Reddit post-search source must be removed", searchFile.exists())
        val protocol = java.io.File(
            root,
            "app/src/main/java/com/example/feeder/discovery/reddit/ShredditProtocol.kt",
        ).readText()
        assertFalse("Shreddit search routes must be removed", protocol.contains("fun searchRoutes"))
        val legacyHelper = java.io.File(
            root,
            "app/src/main/java/com/example/feeder/discovery/RedditDiscoveryFetchers.kt",
        )
        assertFalse("Legacy RedditDiscoveryFetchers helper must be removed", legacyHelper.exists())
        val fetchFiles = listOf(
            "app/src/main/java/com/example/feeder/discovery/CreatorFetcher.kt",
            "app/src/main/java/com/example/feeder/discovery/reddit/EmbedRedditSource.kt",
            "app/src/main/java/com/example/feeder/discovery/reddit/ShredditWebViewSource.kt",
        )
        for (rel in fetchFiles) {
            val f = java.io.File(root, rel)
            if (f.exists()) {
                val text = f.readText()
                assertFalse("$rel must not call Shreddit search", text.contains("ShredditProtocol.searchRoutes"))
                assertFalse("$rel must not use has_video:1 search", text.contains("has_video:1"))
                assertFalse("$rel must not use SearchEngineRedditSource", text.contains("SearchEngineRedditSource"))
            }
        }
    }
}
