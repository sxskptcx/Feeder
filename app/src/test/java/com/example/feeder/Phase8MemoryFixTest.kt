package com.example.feeder

import com.example.feeder.discovery.PrefetchBufferPolicy
import com.example.feeder.discovery.PrefetchBufferState
import com.example.feeder.discovery.PrefetchBufferedEntry
import com.example.feeder.discovery.QueryHistoryCodec
import com.example.feeder.discovery.QueryHistoryEntry
import com.example.feeder.discovery.decodeHtmlEntities
import com.example.feeder.discovery.readBoundedText
import com.example.feeder.feed.PlayerMemoryPolicy
import com.example.feeder.storage.FeedItem
import com.example.feeder.util.MemoryPressureActions
import com.example.feeder.util.MemoryPressureCoordinator
import com.example.feeder.util.MemoryPressurePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import com.example.feeder.graph.EntityTextPolicy
import com.example.feeder.graph.GraphQueryCooldownMatcher
import com.example.feeder.graph.GraphQueryCandidate
import com.example.feeder.graph.EntitySamplingPath
import com.example.feeder.discovery.DiscoveryFillPolicy
import com.example.feeder.discovery.FetchResult
import com.example.feeder.discovery.SourceWeightPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.StringReader

/** Phase 8.0a: player/buffer caps, trim-memory hygiene, prefetch pressure gate, codecs. */
class Phase8MemoryFixTest {

    @Test
    fun `single shared player uses bounded time and byte buffers`() {
        assertEquals(1, PlayerMemoryPolicy.MAX_CONCURRENT_PLAYERS)
        val config = PlayerMemoryPolicy.BUFFER_CONFIG
        assertTrue(PlayerMemoryPolicy.isBounded(config))
        assertEquals(24 * 1024 * 1024, config.targetBufferBytes)
        assertFalse(config.prioritizeTimeOverSizeThresholds)
        assertTrue(config.maxBufferMs <= 12_000)
        assertTrue(PlayerMemoryPolicy.MAX_VIDEO_WIDTH <= 1280)
        assertTrue(PlayerMemoryPolicy.MAX_VIDEO_HEIGHT <= 1280)
        assertTrue(PlayerMemoryPolicy.MAX_VIDEO_BITRATE <= 4_000_000)
    }

    @Test
    fun `image cache bytes stay inside bounded share of memory class`() {
        assertEquals(8L * 1024 * 1024, MemoryPressurePolicy.imageCacheBytes(64))
        assertEquals(MemoryPressurePolicy.MIN_IMAGE_CACHE_BYTES, MemoryPressurePolicy.imageCacheBytes(16))
        assertEquals(MemoryPressurePolicy.MAX_IMAGE_CACHE_BYTES, MemoryPressurePolicy.imageCacheBytes(512))
        val mid = MemoryPressurePolicy.imageCacheBytes(128)
        assertTrue(mid in MemoryPressurePolicy.MIN_IMAGE_CACHE_BYTES..MemoryPressurePolicy.MAX_IMAGE_CACHE_BYTES)
    }

    private class RecordingActions : MemoryPressureActions {
        val events = ArrayList<String>()
        override fun releaseBackgroundPlayback() { events += "release_playback" }
        override fun trimImageCache(clear: Boolean) { events += "trim_image:$clear" }
        override fun clearNetworkCaches() { events += "clear_network" }
        override fun dropPlannerCaches() { events += "drop_planner" }
    }

    @Test
    fun `trim memory releases background playback, caches and planner state by level`() {
        var now = 1_000L
        val coordinator = MemoryPressureCoordinator { now }
        val actions = RecordingActions()

        coordinator.onTrimMemory(MemoryPressurePolicy.TRIM_RUNNING_MODERATE, actions)
        assertEquals(listOf("trim_image:false"), actions.events)
        assertFalse(coordinator.shouldDeferPrefetch(foreground = true, nowMs = now))

        actions.events.clear()
        coordinator.onTrimMemory(MemoryPressurePolicy.TRIM_UI_HIDDEN, actions)
        assertEquals(
            listOf("release_playback", "trim_image:true", "clear_network", "drop_planner"),
            actions.events,
        )
        // UI_HIDDEN is not a RAM pressure trim and must not defer prefetch by itself.
        assertFalse(coordinator.shouldDeferPrefetch(foreground = true, nowMs = now))

        actions.events.clear()
        coordinator.onTrimMemory(MemoryPressurePolicy.TRIM_RUNNING_LOW, actions)
        assertEquals(
            listOf("release_playback", "trim_image:true", "clear_network", "drop_planner"),
            actions.events,
        )
        assertTrue(coordinator.shouldDeferPrefetch(foreground = true, nowMs = now + 1_000))
        assertFalse(
            coordinator.shouldDeferPrefetch(
                foreground = true,
                nowMs = now + 1_000 + MemoryPressurePolicy.PRESSURE_WINDOW_MS + 1,
            ),
        )
        assertTrue(
            coordinator.shouldDeferPrefetch(
                foreground = false,
                nowMs = now + 1_000 + MemoryPressurePolicy.PRESSURE_WINDOW_MS + 1,
            ),
        )
    }

    @Test
    fun `low memory clears everything and defers prefetch cleanly`() {
        var now = 500L
        val coordinator = MemoryPressureCoordinator { now }
        val actions = RecordingActions()
        coordinator.onLowMemory(actions)
        assertEquals(
            listOf("release_playback", "trim_image:true", "clear_network", "drop_planner"),
            actions.events,
        )
        assertTrue(coordinator.shouldDeferPrefetch(foreground = true, nowMs = now))
        now += MemoryPressurePolicy.PRESSURE_WINDOW_MS + 1
        assertFalse(coordinator.shouldDeferPrefetch(foreground = true, nowMs = now))
    }

    @Test
    fun `bounded reader truncates without buffering the whole stream`() {
        assertEquals("abc", readBoundedText(StringReader("abcdef"), maxChars = 3))
        assertEquals("", readBoundedText(StringReader("abcdef"), maxChars = 0))
        assertEquals("abcdef", readBoundedText(StringReader("abcdef"), maxChars = 100))
    }

    @Test
    fun `manual html entity decoder matches named numeric and malformed inputs`() {
        assertEquals("A & B < C > D \" '", decodeHtmlEntities("A &amp; B &lt; C &gt; D &quot; &#39;"))
        assertEquals("caf\u00e9 \uD83D\uDE00", decodeHtmlEntities("caf&#233; &#x1F600;"))
        assertEquals("&bogus; &amp", decodeHtmlEntities("&bogus; &amp"))
        // Longer than maxLength truncates without scanning the tail.
        assertEquals("abcdef", decodeHtmlEntities("abcdefghij", maxLength = 6))
    }

    @Test
    fun `prefetch codec repairs lone surrogates before persistence`() {
        val broken = "Title \uD83D"
        val item = FeedItem(
            id = 1L,
            pageUrl = "https://example.com/\uD83D",
            source = "YOUTUBE",
            title = broken,
            creator = "c",
            durationSec = 0,
        )
        val state = PrefetchBufferState(
            menuRevision = 0L,
            fingerprint = "f",
            builtAtMs = 1L,
            updatedAtMs = 2L,
            expiresAtMs = 3L,
            capacity = 1,
            items = listOf(
                PrefetchBufferedEntry(
                    item = item,
                    historyEntries = listOf(
                        QueryHistoryEntry(query = "q \uD83D", wireQuery = "q \uD83D"),
                    ),
                ),
            ),
        )
        val decoded = PrefetchBufferPolicy.decode(PrefetchBufferPolicy.encode(state))
        assertEquals("Title \uFFFD", decoded.items.single().item.title)
        assertEquals("https://example.com/\uFFFD", decoded.items.single().item.pageUrl)
        assertEquals("q \uFFFD", decoded.items.single().historyEntries.single().query)
        assertEquals("q \uFFFD", decoded.items.single().historyEntries.single().wireQuery)
    }

    @Test
    fun `incremental history merge applies early-swap entries without stale repeats`() {
        val base = listOf(
            QueryHistoryEntry(
                query = "Fortnite edit",
                lastUsedAtMs = 10_000L,
                normalizedKey = QueryHistoryCodec.normalizedKey("Fortnite edit"),
            ),
            QueryHistoryEntry(
                query = "Dune review",
                lastUsedAtMs = 11_000L,
                normalizedKey = QueryHistoryCodec.normalizedKey("Dune review"),
            ),
        )
        val merged = QueryHistoryCodec.mergeSanitized(
            base,
            listOf(
                QueryHistoryEntry(
                    query = "  fortnite   EDITS ",
                    lastUsedAtMs = 20_000L,
                    normalizedKey = QueryHistoryCodec.normalizedKey("fortnite edits"),
                ),
                QueryHistoryEntry(
                    query = "New swap query",
                    lastUsedAtMs = 20_001L,
                    normalizedKey = QueryHistoryCodec.normalizedKey("New swap query"),
                ),
            ),
        )
        assertEquals(3, merged.size)
        assertEquals(1, merged.count { QueryHistoryCodec.entryKey(it) == QueryHistoryCodec.normalizedKey("Fortnite edit") })
        assertEquals(1, merged.count { QueryHistoryCodec.entryKey(it) == QueryHistoryCodec.normalizedKey("New swap query") })
        // Expired early-swap entries are dropped and never block future candidates.
        val pruned = QueryHistoryCodec.pruneSanitized(
            merged,
            nowMs = 20_002L + QueryHistoryCodec.TTL_MS,
            ttlMs = QueryHistoryCodec.TTL_MS,
        )
        assertTrue(pruned.isEmpty())
        // A fresh incremental append after a generation bump still works (no stale cache).
        val next = QueryHistoryCodec.mergeSanitized(
            merged,
            listOf(QueryHistoryEntry(query = "New swap query", lastUsedAtMs = 30_000L)),
        )
        assertEquals(3, next.size)
        val matcher = GraphQueryCooldownMatcher(next)
        val candidate = GraphQueryCandidate(
            query = "New swap query",
            seedEntityId = 1L,
            targetEntityId = 2L,
            matchedTopic = "New swap",
            hopDepth = 0,
            viaPredicate = "",
            kind = "game",
            domain = "Games",
            popularityScore = 0.5,
            releaseYear = 2020,
            source = "wikidata",
            templateId = "bucket_bare",
            popularityTier = "MID",
            noveltyTier = "MODERN",
            samplingPath = EntitySamplingPath.BUCKET_FALLBACK,
            hubEntityId = 0L,
            hubName = "",
            targetEntityName = "New swap",
        )
        assertTrue(matcher.match(candidate, nowMs = 30_001L) != null)
    }

    @Test
    fun `manual whitespace and token helpers match regex semantics without ICU`() {
        assertEquals(" a b c ", EntityTextPolicy.collapseWhitespace("  a\t\n b   c "))
        assertEquals("Dune", EntityTextPolicy.collapseWhitespace("Dune"))
        assertEquals(
            listOf("Don't", "stop", "24", "000"),
            EntityTextPolicy.tokenList("Don't-stop 24.000!", allowApostrophe = true),
        )
        assertEquals(4, EntityTextPolicy.tokenCount("one two_three four", allowApostrophe = true))
    }

    @Test
    fun `history cleanQuery repairs lone surrogates`() {
        assertEquals("hello \uFFFD", QueryHistoryCodec.cleanQuery(" hello  \uD83D "))
    }

    @Test
    fun `prestarted Reddit fetch is consumed in parallel without duplicate fetch call`() = runBlocking {
        val redditItems = (1..15).map { index ->
            FeedItem(
                id = 0L,
                pageUrl = "https://www.reddit.com/r/test/comments/$index/",
                source = "REDDIT",
                title = "reddit $index",
                creator = "u/t",
                durationSec = 10,
            )
        }
        val prestarted = CompletableDeferred(
            FetchResult(source = "REDDIT", items = redditItems, requested = 15),
        )
        val calls = ArrayList<String>()
        val commit = DiscoveryFillPolicy.fill(
            weights = SourceWeightPolicy.EQUAL,
            currentCounts = emptyMap(),
            maxRounds = 1,
            prestarted = mapOf("REDDIT" to prestarted),
            fetch = { source, quota, _ ->
                synchronized(calls) { calls += source }
                val items = if (source == "REDDIT") {
                    emptyList()
                } else {
                    (1..quota).map { index ->
                        FeedItem(
                            id = 0L,
                            pageUrl = "https://example.com/${source.lowercase()}/$index",
                            source = source,
                            title = "$source $index",
                            creator = "c",
                            durationSec = 10,
                        )
                    }
                }
                FetchResult(source = source, items = items, requested = quota)
            },
        )
        assertEquals(13, commit.itemsBySource["REDDIT"]?.size)
        assertTrue("REDDIT must not be fetched twice", calls.none { it == "REDDIT" })
        assertTrue(calls.contains("YOUTUBE"))
    }
}
