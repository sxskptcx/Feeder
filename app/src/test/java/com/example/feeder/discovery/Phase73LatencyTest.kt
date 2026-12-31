package com.example.feeder.discovery

import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntitySamplingPath
import com.example.feeder.graph.GraphCooldownConfig
import com.example.feeder.graph.GraphCooldownHit
import com.example.feeder.graph.GraphCooldownReason
import com.example.feeder.graph.GraphQueryCandidate
import com.example.feeder.graph.GraphQueryCooldownMatcher
import com.example.feeder.graph.GraphQueryDedupePolicy
import com.example.feeder.graph.QueryTextKey
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class Phase73LatencyTest {

    private fun feedItem(url: String) = FeedItem(
        id = 1L,
        pageUrl = url,
        source = "X",
        title = "video",
        creator = "creator",
        durationSec = 10,
    )

    @Test
    fun `fx timeout caps reserve vx fallback budget`() {
        val now = 10_000L
        val (connect, read) = XResolverPolicy.fxRequestTimeouts(
            connectCapMs = 5_000,
            readCapMs = 7_000,
            deadlineAtMs = now + 3_000L,
            nowMs = now,
        )!!
        val usable = 3_000L - XResolverPolicy.MIN_VX_FALLBACK_MS - XResolverPolicy.FX_RESERVE_MARGIN_MS
        assertTrue(connect <= usable)
        assertTrue(read <= usable)
        assertEquals(usable.toInt(), read)
        // Not enough budget to start Fx while reserving vx.
        assertNull(
            XResolverPolicy.fxRequestTimeouts(
                5_000, 7_000, deadlineAtMs = now + 1_900L, nowMs = now,
            ),
        )
        // No deadline -> original caps.
        assertEquals(
            5_000 to 7_000,
            XResolverPolicy.fxRequestTimeouts(5_000, 7_000, null, now),
        )
        // vx only starts with its minimum budget left.
        assertNotNull(XResolverPolicy.vxRequestTimeouts(3_000, 5_000, now + 800L, now))
        assertNull(XResolverPolicy.vxRequestTimeouts(3_000, 5_000, now + 799L, now))
        val (vc, vr) = XResolverPolicy.vxRequestTimeouts(3_000, 5_000, now + 1_000L, now)!!
        assertTrue(vc <= 1_000 && vr <= 1_000)
    }

    @Test
    fun `hedge race prefers fast fx and cancels pending vx`() = runBlocking {
        var vxCalled = false
        val started = System.currentTimeMillis()
        val outcome = XResolverPolicy.hedgeRace(
            hedgeDelayMs = 200L,
            fx = { XResolverPolicy.AttemptResult.Video(feedItem("https://x.com/a/status/1")) },
            vx = {
                vxCalled = true
                XResolverPolicy.AttemptResult.Video(feedItem("https://x.com/a/status/1"))
            },
        )
        val elapsed = System.currentTimeMillis() - started
        assertTrue(outcome.fxWon)
        assertFalse(outcome.vxWon)
        assertFalse(outcome.hedgeStarted)
        assertFalse(vxCalled)
        assertTrue("elapsed=$elapsed", elapsed < 150L)
    }

    @Test
    fun `hedge race cancels stalled fx when vx wins with a valid video`() = runBlocking {
        val started = System.currentTimeMillis()
        val outcome = XResolverPolicy.hedgeRace(
            hedgeDelayMs = 50L,
            fx = {
                delay(1_500L)
                XResolverPolicy.AttemptResult.Video(feedItem("https://x.com/a/status/1"))
            },
            vx = { XResolverPolicy.AttemptResult.Video(feedItem("https://x.com/a/status/1")) },
        )
        val elapsed = System.currentTimeMillis() - started
        assertTrue(outcome.vxWon)
        assertTrue(outcome.vxUsed)
        assertTrue(outcome.hedgeStarted)
        assertEquals("fx", outcome.cancelled)
        assertTrue("elapsed=$elapsed", elapsed < 500L)
    }

    @Test
    fun `hedge race launches vx immediately when fx fails fast and keeps terminal fx negatives`() = runBlocking {
        var vxCalls = 0
        val fallback = XResolverPolicy.hedgeRace(
            hedgeDelayMs = 500L,
            fx = { XResolverPolicy.AttemptResult.Failed(timedOut = true) },
            vx = {
                vxCalls++
                XResolverPolicy.AttemptResult.Video(feedItem("https://x.com/a/status/1"))
            },
        )
        assertTrue(fallback.vxWon)
        assertTrue(fallback.vxUsed)
        assertEquals(1, vxCalls)

        val negative = XResolverPolicy.hedgeRace(
            hedgeDelayMs = 50L,
            fx = { XResolverPolicy.AttemptResult.Negative(XStatusResolutionCache.NegativeKind.NON_VIDEO) },
            vx = {
                vxCalls++
                XResolverPolicy.AttemptResult.Video(feedItem("https://x.com/a/status/1"))
            },
        )
        assertEquals("terminal Fx negative must cancel the hedge before it starts", 1, vxCalls)
        assertTrue(negative.result is XResolverPolicy.AttemptResult.Negative)
    }

    @Test
    fun `resolve impossible even cap fix lets queued allocated attempts proceed`() {
        // maxResolves=16, 2 surfaces -> 8 each = 16 total (previously triggered
        // allocations >= maxResolves and dropped queued work).
        val a = XDiscoveryPolicy.allocateResolveSlots(
            freshCount = 20,
            limit = 25,
            currentItems = 0,
            allocationsUsed = 0,
            surfaceSpent = 0,
            surfaceCount = 2,
            maxResolves = 16,
        )
        assertEquals(8, a.take)
        val b = XDiscoveryPolicy.allocateResolveSlots(
            freshCount = 20,
            limit = 25,
            currentItems = 0,
            allocationsUsed = a.allocatedTotal,
            surfaceSpent = 0,
            surfaceCount = 2,
            maxResolves = 16,
        )
        assertEquals(8, b.take)
        assertEquals(16, b.allocatedTotal)
        // Surface cap reached: no extra allocation from the same surface.
        val c = XDiscoveryPolicy.allocateResolveSlots(
            freshCount = 20,
            limit = 25,
            currentItems = 0,
            allocationsUsed = b.allocatedTotal,
            surfaceSpent = b.surfaceSpent,
            surfaceCount = 2,
            maxResolves = 16,
        )
        assertEquals(0, c.take)
        // Allocations at the cap must NOT make queued allocated attempts impossible.
        assertFalse(XDiscoveryPolicy.isResolveImpossible(false, false, 16, 1, 0))
        assertFalse(XDiscoveryPolicy.isResolveImpossible(false, false, 16, 1, 15))
        // Genuine breaker conditions still stop queued work.
        assertTrue(XDiscoveryPolicy.isResolveImpossible(false, false, 6, 0, 6))
        assertTrue(XDiscoveryPolicy.isResolveImpossible(true, false, 0, 0, 0))
        assertTrue(XDiscoveryPolicy.isResolveImpossible(false, true, 0, 0, 0))
    }

    @Test
    fun `latency histogram reports min p50 p95 max`() {
        val histogram = XDiscoveryPolicy.LatencyHistogram.from(listOf(5L, 1L, 10L, 3L, 8L, 20L, 2L, 7L, 4L, 6L))
        assertEquals(10, histogram.count)
        assertEquals(1L, histogram.minMs)
        assertEquals(5L, histogram.p50Ms)
        assertEquals(20L, histogram.maxMs)
        assertTrue(histogram.p95Ms >= 10L)
        assertEquals("n0/-/-/-/-", XDiscoveryPolicy.LatencyHistogram().format())
    }

    @Test
    fun `direct empty menu deck draw yields unique subs honoring exclusions`() {
        val pool = (1..100).map { SubredditEntry("sub$it", "Test") }
        val deck = SubredditDeckPolicy.Deck(
            sfwPool = pool,
            cooldown = setOf("sub1", "sub2"),
            failedSubreddits = setOf("sub3"),
            random = Random(42),
        )
        val drawn = SubredditDeckPolicy.drawDirectBrowse(
            deck = deck,
            count = 32,
            exclude = setOf("sub4", "sub5", "r/sub6"),
        )
        assertEquals(32, drawn.size)
        assertEquals(32, drawn.distinct().size)
        assertTrue(drawn.none { it in setOf("sub1", "sub2", "sub3", "sub4", "sub5", "sub6") })
        // Small pool degrades gracefully without duplicates.
        val tiny = (1..4).map { SubredditEntry("tiny$it", "Test") }
        val tinyDeck = SubredditDeckPolicy.Deck(sfwPool = tiny, random = Random(7))
        assertEquals(4, SubredditDeckPolicy.drawDirectBrowse(tinyDeck, 10).distinct().size)
    }

    private fun candidate(
        query: String,
        targetId: Long = 1L,
        seedId: Long = 1L,
        topic: String = "Topic",
        entityName: String = topic,
        path: String = EntitySamplingPath.BUCKET_FALLBACK,
    ): GraphQueryCandidate = GraphQueryCandidate(
        query = query,
        seedEntityId = seedId,
        targetEntityId = targetId,
        matchedTopic = topic,
        hopDepth = 0,
        viaPredicate = "",
        kind = EntityKinds.GAME,
        domain = "Gaming",
        popularityScore = 0.5,
        releaseYear = 2020,
        source = "seed",
        templateId = "t",
        samplingPath = path,
        targetEntityName = entityName,
    )

    private fun linearReference(
        entries: List<QueryHistoryEntry>,
        candidate: GraphQueryCandidate,
        key: QueryTextKey,
        nowMs: Long,
        config: GraphCooldownConfig,
        ignoreSeed: Boolean,
        ignoreTarget: Boolean,
    ): GraphCooldownHit? {
        val c = config.sanitized()
        fun active(last: Long, window: Long) = window > 0L && last > 0L && nowMs < last + window
        fun norm(raw: String): String =
            com.example.feeder.graph.EntityTextPolicy.normalizeName(
                com.example.feeder.graph.EntityQueryGuards.stripEditionJunk(raw.trim()),
            )
        val directSeed = candidate.samplingPath == EntitySamplingPath.SEED ||
            candidate.samplingPath == EntitySamplingPath.BUCKET_FALLBACK ||
            (candidate.samplingPath.isEmpty() && candidate.hopDepth == 0)
        val candTopic = norm(candidate.matchedTopic)
        val candEntity = norm(candidate.targetEntityName).ifEmpty {
            if (candidate.samplingPath == EntitySamplingPath.BUCKET_FALLBACK) norm(candidate.matchedTopic) else ""
        }
        var best: GraphCooldownHit? = null
        var bestPriority = Int.MAX_VALUE
        fun consider(reason: GraphCooldownReason, raw: QueryHistoryEntry, priority: Int) {
            if (priority >= bestPriority) return
            bestPriority = priority
            best = GraphCooldownHit(reason, raw.lastUsedAtMs, raw.query)
        }
        for (raw in entries) {
            val last = raw.lastUsedAtMs
            val q = raw.query
            val eKey = QueryTextKey.of(q)
            val sameEntity = raw.targetEntityId == 0L || raw.targetEntityId == candidate.targetEntityId
            if (eKey.normalized == key.normalized && active(last, c.exactQueryCooldownMs)) {
                consider(GraphCooldownReason.EXACT_QUERY, raw, 0); continue
            }
            if (active(last, c.nearDuplicateCooldownMs) &&
                GraphQueryDedupePolicy.isNearDuplicate(key, eKey, sameEntity)) {
                consider(GraphCooldownReason.NEAR_DUPLICATE, raw, 1); continue
            }
            if (!ignoreTarget && raw.targetEntityId != 0L &&
                raw.targetEntityId == candidate.targetEntityId &&
                active(last, c.targetEntityCooldownMs)) {
                consider(GraphCooldownReason.TARGET_ENTITY, raw, 2); continue
            }
            val eName = norm(raw.normalizedEntityName).ifEmpty { norm(raw.matchedTopic) }
            if (candEntity.isNotEmpty() && eName == candEntity &&
                active(last, c.matchedTopicCooldownMs)) {
                consider(GraphCooldownReason.ENTITY_NAME, raw, 3); continue
            }
            if (!ignoreSeed && directSeed) {
                if (raw.seedEntityId != 0L && raw.seedEntityId == candidate.seedEntityId &&
                    active(last, c.seedEntityCooldownMs)) {
                    consider(GraphCooldownReason.SEED_ENTITY, raw, 4); continue
                }
                if (candTopic.isNotEmpty() && norm(raw.matchedTopic) == candTopic &&
                    active(last, c.matchedTopicCooldownMs)) {
                    consider(GraphCooldownReason.MATCHED_TOPIC, raw, 5)
                }
            }
        }
        return best
    }

    @Test
    fun `indexed cooldown matcher matches linear reference across entries and candidates`() {
        val now = 1_800_000_000_000L
        val entries = listOf(
            QueryHistoryEntry("inmost gameplay", now - 1_000, 1, 11, "Inmost", "Gaming", origin = "graph"),
            QueryHistoryEntry("radiohead album", now - 2_000, 2, 12, "Radiohead", "Music", origin = "graph"),
            QueryHistoryEntry("samsung review", now - 3_000, 3, 13, "Samsung", "Tech", origin = "graph"),
            QueryHistoryEntry("philosophy of mathematics analysis", now - 4_000, 4, 14, "Philosophy of mathematics", "History", origin = "graph"),
            QueryHistoryEntry("dune book", now - 26L * 60L * 60L * 1000L, 5, 15, "Dune", "Books", origin = "graph"),
        )
        val matcher = GraphQueryCooldownMatcher(entries)
        val queries = listOf(
            candidate("inmost review", 11, 1, "Inmost", "Inmost", EntitySamplingPath.HOP1),
            candidate("radiohead", 12, 2, "Radiohead", "Radiohead", EntitySamplingPath.HOP1),
            candidate("samsung documentary", 13, 3, "Samsung", "Samsung", EntitySamplingPath.BUCKET_FALLBACK),
            candidate("philosophy of mathematics build", 99, 6, "Philosophy of mathematics", "Philosophy of mathematics", EntitySamplingPath.BUCKET_FALLBACK),
            candidate("inmost lore", 77, 1, "Inmost", "Inmost", EntitySamplingPath.SEED),
            candidate("unrelated fresh query", 88, 8, "Other", "Other", EntitySamplingPath.HOP1),
        )
        for (cand in queries) {
            val key = QueryTextKey.of(cand.query)
            val indexed = matcher.match(cand, key, now)
            val ref = linearReference(entries, cand, key, now, GraphCooldownConfig(), false, false)
            assertEquals("reason for ${cand.query}", ref?.reason, indexed?.reason)
            assertEquals("query for ${cand.query}", ref?.matchedEntryQuery, indexed?.matchedEntryQuery)
        }
    }
}
