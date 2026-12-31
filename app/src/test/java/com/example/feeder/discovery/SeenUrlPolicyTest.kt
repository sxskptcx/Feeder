package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SeenUrlPolicyTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val now = 10_000_000_000L

    private fun item(url: String, source: String = "YOUTUBE"): FeedItem = FeedItem(
        id = url.hashCode().toLong(),
        pageUrl = url,
        source = source,
        title = "t",
        creator = "",
        durationSec = 0,
    )

    @Test
    fun legacyV1MigrationInfersSourceAndDropsExpired() {
        val legacy = """
            [
              {"url":"https://www.youtube.com/watch?v=a","seenAtMs":${now - 1000}},
              {"url":"https://www.reddit.com/r/x/comments/1","seenAtMs":${now - 2000}},
              {"url":"https://www.tiktok.com/@x/video/1","seenAtMs":${now - 3 * 24 * 3600 * 1000L}},
              {"url":"https://www.instagram.com/reel/abc/","seenAtMs":${now - 8 * 24 * 3600 * 1000L}},
              {"url":"","seenAtMs":${now - 5000}}
            ]
        """.trimIndent()
        val decoded = SeenUrlPolicy.decodeLegacyV1(legacy, json)
        assertEquals(5, decoded.size)
        assertEquals("YOUTUBE", decoded[0].source)
        assertEquals("REDDIT", decoded[1].source)
        assertEquals("TIKTOK", decoded[2].source)
        assertEquals("INSTAGRAM", decoded[3].source)

        val pruned = SeenUrlPolicy.prune(decoded, now)
        assertEquals(3, pruned.size)
        assertTrue(pruned.none { it.url.contains("instagram") || it.url.isBlank() })
        // Round-trip through v2 codec preserves source metadata.
        val roundTrip = SeenUrlPolicy.decodeV2(json.encodeToString(pruned), json)
        assertEquals(pruned, roundTrip)
    }

    @Test
    fun capAndTtlEvictionKeepsNewestAndNoDuplicates() {
        val entries = (0 until SeenUrlPolicy.MAX_URLS + 150).map { i ->
            SeenUrlEntry(
                url = "https://www.youtube.com/watch?v=$i",
                seenAtMs = now - 100_000 + i,
                source = "YOUTUBE",
            )
        } + listOf(
            SeenUrlEntry("https://www.youtube.com/watch?v=0", seenAtMs = now - 10, source = "YOUTUBE"),
            SeenUrlEntry("https://www.youtube.com/watch?v=old", seenAtMs = now - SeenUrlPolicy.TTL_MS - 1, source = "YOUTUBE"),
        )
        val pruned = SeenUrlPolicy.prune(entries.toList(), now)
        assertEquals(SeenUrlPolicy.MAX_URLS, pruned.size)
        assertTrue(pruned.any { it.url == "https://www.youtube.com/watch?v=${SeenUrlPolicy.MAX_URLS + 149}" })
        assertTrue(pruned.any { it.url == "https://www.youtube.com/watch?v=0" })
        assertTrue(pruned.none { it.url.endsWith("?v=old") })
        // Duplicate URL keeps the newest timestamp (v=0 appears at now-10 and early index).
        val zero = pruned.first { it.url.endsWith("?v=0") }
        assertEquals(now - 10, zero.seenAtMs)
    }

    @Test
    fun multiTopicNoRepeatBlocksRecentAcrossPlatforms() {
        val entries = listOf(
            SeenUrlEntry("https://www.youtube.com/watch?v=a", now - 60_000, "YOUTUBE"),
            SeenUrlEntry("https://www.tiktok.com/@x/video/1", now - 60_000, "TIKTOK"),
            SeenUrlEntry("https://www.reddit.com/r/nature/comments/1", now - 8 * 24 * 3600_000L, "REDDIT"),
        )
        val recent = SeenUrlPolicy.recentSeenUrls(entries, now)
        assertEquals(setOf("https://www.youtube.com/watch?v=a", "https://www.tiktok.com/@x/video/1"), recent)

        val stale = SeenUrlPolicy.staleEligible(entries, "REDDIT", now, hardBlocked = emptySet())
        assertEquals(setOf("https://www.reddit.com/r/nature/comments/1"), stale.keys)
        // Stale entries are not eligible for the wrong platform.
        assertTrue(SeenUrlPolicy.staleEligible(entries, "YOUTUBE", now, emptySet()).isEmpty())

        val items = listOf(
            item("https://www.tiktok.com/@x/video/1", "TIKTOK"),
            item("https://www.youtube.com/watch?v=a", "YOUTUBE"),
            item("https://www.youtube.com/watch?v=fresh", "YOUTUBE"),
        )
        val selected = SeenUrlGate.selectForStaging(
            items = items,
            hardBlocked = recent,
            staleEligible = stale,
            remaining = 5,
        )
        assertEquals(listOf("https://www.youtube.com/watch?v=fresh"), selected.map { it.pageUrl })
    }

    @Test
    fun repeatedSingleItemRefeedRecoversFromStaleWithoutRepeatingActive() {
        val activeUrl = "https://www.youtube.com/watch?v=active"
        val staleUrl = "https://www.youtube.com/watch?v=stale"
        val entries = listOf(
            SeenUrlEntry(activeUrl, now - 10_000, "YOUTUBE"),
            SeenUrlEntry(staleUrl, now - 30 * 60_000, "YOUTUBE"),
        )
        val strict = setOf(activeUrl)
        val stale = SeenUrlPolicy.staleEligible(entries, "YOUTUBE", now, strict)
        assertEquals(setOf(staleUrl), stale.keys)

        // 1-item source returns both the active card and a stale card:
        // active must stay excluded, stale fills the deficit so no stall.
        val items = listOf(item(activeUrl), item(staleUrl))
        val first = SeenUrlGate.selectForStaging(items, strict, stale, remaining = 10)
        assertEquals(listOf(staleUrl), first.map { it.pageUrl })

        // Next refeed: staleUrl is now recent/active, a third old entry is stale.
        val thirdUrl = "https://www.youtube.com/watch?v=third"
        val nextEntries = listOf(
            SeenUrlEntry(activeUrl, now - 10_000, "YOUTUBE"),
            SeenUrlEntry(staleUrl, now, "YOUTUBE"),
            SeenUrlEntry(thirdUrl, now - 40 * 60_000, "YOUTUBE"),
        )
        val nextStrict = setOf(activeUrl, staleUrl)
        val nextStale = SeenUrlPolicy.staleEligible(nextEntries, "YOUTUBE", now, nextStrict)
        val nextSelected = SeenUrlGate.selectForStaging(
            listOf(item(activeUrl), item(staleUrl), item(thirdUrl)),
            nextStrict,
            nextStale,
            remaining = 10,
        )
        assertEquals(listOf(thirdUrl), nextSelected.map { it.pageUrl })
    }

    @Test
    fun activePoolAndRejectedAreNeverRecycledEvenWhenOld() {
        val rejected = "https://www.reddit.com/r/x/comments/rejected"
        val active = "https://www.reddit.com/r/x/comments/active"
        val stale = "https://www.reddit.com/r/x/comments/stale"
        val entries = listOf(
            SeenUrlEntry(rejected, now - 24 * 3600_000L, "REDDIT"),
            SeenUrlEntry(active, now - 24 * 3600_000L, "REDDIT"),
            SeenUrlEntry(stale, now - 24 * 3600_000L, "REDDIT"),
        )
        val hardBlocked = setOf(rejected, active)
        val eligible = SeenUrlPolicy.staleEligible(entries, "REDDIT", now, hardBlocked)
        assertEquals(setOf(stale), eligible.keys)

        val selected = SeenUrlGate.selectForStaging(
            items = listOf(item(rejected, "REDDIT"), item(active, "REDDIT"), item(stale, "REDDIT")),
            hardBlocked = hardBlocked,
            staleEligible = eligible,
            remaining = 10,
        )
        assertEquals(listOf(stale), selected.map { it.pageUrl })
    }

    @Test
    fun staleWindowIsFifteenMinutesWithExactBoundary() {
        assertEquals(15L * 60L * 1000L, SeenUrlPolicy.STALE_RECYCLE_AGE_MS)
        assertEquals(
            SeenUrlPolicy.STALE_RECYCLE_AGE_MS,
            45 * RefeedCooldownPolicy.MIN_INTERVAL_MS,
        )
        val fiveMinUrl = "https://www.youtube.com/watch?v=five"
        val boundaryUrl = "https://www.youtube.com/watch?v=boundary"
        val youngerUrl = "https://www.youtube.com/watch?v=younger"
        val olderUrl = "https://www.youtube.com/watch?v=older"
        val entries = listOf(
            SeenUrlEntry(fiveMinUrl, now - 5 * 60_000L, "YOUTUBE"),
            SeenUrlEntry(boundaryUrl, now - SeenUrlPolicy.STALE_RECYCLE_AGE_MS, "YOUTUBE"),
            SeenUrlEntry(youngerUrl, now - SeenUrlPolicy.STALE_RECYCLE_AGE_MS + 1, "YOUTUBE"),
            SeenUrlEntry(olderUrl, now - SeenUrlPolicy.STALE_RECYCLE_AGE_MS - 1, "YOUTUBE"),
        )
        val recent = SeenUrlPolicy.recentSeenUrls(entries, now)
        assertTrue(fiveMinUrl in recent)
        assertTrue(youngerUrl in recent)
        assertFalse(boundaryUrl in recent)
        assertFalse(olderUrl in recent)

        val stale = SeenUrlPolicy.staleEligible(entries, "YOUTUBE", now, emptySet())
        assertFalse(fiveMinUrl in stale)
        assertFalse(youngerUrl in stale)
        assertTrue(boundaryUrl in stale)
        assertTrue(olderUrl in stale)
    }

    @Test
    fun staleFallbackOnlyOnDeficitOldestFirstAndPrioritizedScopeStaysPrimary() {
        val fresh = "https://www.youtube.com/watch?v=fresh"
        val staleOld = "https://www.youtube.com/watch?v=stale-old"
        val staleNew = "https://www.youtube.com/watch?v=stale-new"
        val creatorStale = "https://www.youtube.com/watch?v=creator-stale"
        val entries = listOf(
            SeenUrlEntry(staleOld, now - 20 * 60_000L, "YOUTUBE"),
            SeenUrlEntry(staleNew, now - 16 * 60_000L, "YOUTUBE"),
            SeenUrlEntry(creatorStale, now - 20 * 60_000L, "YOUTUBE"),
        )
        val stale = SeenUrlPolicy.staleEligible(entries, "YOUTUBE", now, emptySet())
        val items = listOf(
            item(staleNew),
            item(fresh),
            item(staleOld),
            item(creatorStale).copy(sourceLabel = "@creator · Topic"),
        )
        val partition = SeenUrlGate.partitionForStaging(items, emptySet(), stale)
        assertEquals(listOf(fresh, creatorStale), partition.primary.map { it.pageUrl })
        assertEquals(listOf(staleNew, staleOld), partition.staleFallback.map { it.pageUrl })

        val freshEnough = SeenUrlGate.selectForStaging(items, emptySet(), stale, remaining = 2)
        assertEquals(listOf(fresh, creatorStale), freshEnough.map { it.pageUrl })

        val deficit = SeenUrlGate.selectForStaging(items, emptySet(), stale, remaining = 3)
        assertEquals(listOf(fresh, creatorStale, staleOld), deficit.map { it.pageUrl })
    }

    @Test
    fun recordRefreshesTimestampAndSource() {
        val prior = listOf(
            SeenUrlEntry("https://www.youtube.com/watch?v=a", now - 1000, "YOUTUBE"),
        )
        val updated = SeenUrlPolicy.record(
            existing = prior,
            urlToSource = mapOf("https://www.youtube.com/watch?v=a" to "youtube"),
            nowMs = now,
        )
        assertEquals(1, updated.size)
        assertEquals(now, updated[0].seenAtMs)
        assertEquals("YOUTUBE", updated[0].source)
    }
}
