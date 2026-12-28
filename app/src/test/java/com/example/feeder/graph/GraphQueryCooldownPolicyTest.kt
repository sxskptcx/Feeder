package com.example.feeder.graph

import com.example.feeder.discovery.QueryHistoryEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GraphQueryCooldownPolicyTest {

    private fun candidate(
        query: String,
        seedId: Long = 1L,
        targetId: Long = 1L,
        topic: String = "Minecraft",
        path: String = EntitySamplingPath.SEED,
        hopDepth: Int = 0,
    ): GraphQueryCandidate = GraphQueryCandidate(
        query = query,
        seedEntityId = seedId,
        targetEntityId = targetId,
        matchedTopic = topic,
        hopDepth = hopDepth,
        viaPredicate = "",
        kind = EntityKinds.GAME,
        domain = "Gaming",
        popularityScore = 0.5,
        releaseYear = 2020,
        source = "seed",
        templateId = GraphQueryTemplates.SEED_SUFFIX,
        samplingPath = path,
    )

    @Test
    fun `exact normalized query cooldown expires with injectable nowMs`() {
        val config = GraphCooldownConfig(
            exactQueryCooldownMs = 1_000L,
            nearDuplicateCooldownMs = 0L,
            targetEntityCooldownMs = 0L,
            seedEntityCooldownMs = 0L,
            matchedTopicCooldownMs = 0L,
        )
        val entries = listOf(
            QueryHistoryEntry(
                query = "Inmost   Gameplay",
                lastUsedAtMs = 10_000L,
                seedEntityId = 5,
                targetEntityId = 5,
                matchedTopic = "Inmost",
                domain = "Gaming",
            ),
        )
        val matcher = GraphQueryCooldownMatcher(entries, config)
        val fire = candidate("inmost gameplay", seedId = 9, targetId = 9, topic = "Other")
        val hit = matcher.match(fire, nowMs = 10_500L)
        assertNotNull(hit)
        assertEquals(GraphCooldownReason.EXACT_QUERY, hit!!.reason)
        assertNull(matcher.match(fire, nowMs = 11_000L))
    }

    @Test
    fun `near duplicate stems and suffix variations cool down together`() {
        val config = GraphCooldownConfig(
            exactQueryCooldownMs = 10_000L,
            nearDuplicateCooldownMs = 5_000L,
            targetEntityCooldownMs = 0L,
            seedEntityCooldownMs = 0L,
            matchedTopicCooldownMs = 0L,
        )
        val entries = listOf(
            QueryHistoryEntry(
                query = "inmost gameplay",
                lastUsedAtMs = 1_000L,
                targetEntityId = 42,
                matchedTopic = "Inmost",
                domain = "Gaming",
            ),
            QueryHistoryEntry(
                query = "radiohead album",
                lastUsedAtMs = 1_000L,
                targetEntityId = 43,
                matchedTopic = "Radiohead",
                domain = "Music",
            ),
        )
        val matcher = GraphQueryCooldownMatcher(entries, config)
        val inmostReview = candidate(
            query = "inmost review",
            seedId = 7,
            targetId = 42,
            topic = "Inmost",
            path = EntitySamplingPath.HOP1,
            hopDepth = 1,
        )
        val inmostHit = matcher.match(inmostReview, nowMs = 2_000L)
        assertNotNull(inmostHit)
        assertEquals(GraphCooldownReason.NEAR_DUPLICATE, inmostHit!!.reason)
        assertNull(matcher.match(inmostReview, nowMs = 6_000L))

        val radioheadBare = candidate(
            query = "radiohead",
            seedId = 8,
            targetId = 43,
            topic = "Radiohead",
            path = EntitySamplingPath.HOP1,
            hopDepth = 1,
        )
        assertEquals(
            GraphCooldownReason.NEAR_DUPLICATE,
            matcher.match(radioheadBare, nowMs = 2_000L)?.reason,
        )
        // Distinct well-separated query for another entity is not blocked.
        val distinct = candidate(
            query = "delta force review",
            seedId = 9,
            targetId = 44,
            topic = "Delta Force",
            path = EntitySamplingPath.HOP1,
            hopDepth = 1,
        )
        assertNull(matcher.match(distinct, nowMs = 2_000L))

        assertTrue(GraphQueryDedupePolicy.isNearDuplicate("minecraft gameplay", "minecraft review", sameEntity = true))
        assertTrue(GraphQueryDedupePolicy.isNearDuplicate("radiohead albums", "radiohead album", sameEntity = false))
        assertTrue(!GraphQueryDedupePolicy.isNearDuplicate("minecraft gameplay", "minecraft dungeons review", sameEntity = false))
    }

    @Test
    fun `entity and matched topic cooldown expire independently across nowMs`() {
        val config = GraphCooldownConfig(
            exactQueryCooldownMs = 100_000L,
            nearDuplicateCooldownMs = 100_000L,
            targetEntityCooldownMs = 2_000L,
            seedEntityCooldownMs = 4_000L,
            matchedTopicCooldownMs = 1_000L,
        )
        val entries = listOf(
            QueryHistoryEntry(
                query = "inmost gameplay",
                lastUsedAtMs = 10_000L,
                seedEntityId = 100,
                targetEntityId = 200,
                matchedTopic = "Inmost",
                domain = "Gaming",
            ),
        )
        val matcher = GraphQueryCooldownMatcher(entries, config)

        // Target entity cooldown (different query so exact/near query do not mask it).
        val neighborTarget = candidate(
            query = "delta force review",
            seedId = 300,
            targetId = 200,
            topic = "Delta Force",
            path = EntitySamplingPath.HOP2,
            hopDepth = 2,
        )
        assertEquals(
            GraphCooldownReason.TARGET_ENTITY,
            matcher.match(neighborTarget, nowMs = 11_000L)?.reason,
        )
        assertNull(matcher.match(neighborTarget, nowMs = 12_000L))

        // Direct seed near-query duplicate is reported before entity/topic reasons.
        val direct = candidate(
            query = "inmost review",
            seedId = 100,
            targetId = 200,
            topic = "Inmost",
            path = EntitySamplingPath.SEED,
            hopDepth = 0,
        )
        assertEquals(
            GraphCooldownReason.NEAR_DUPLICATE,
            matcher.match(direct, nowMs = 10_500L)?.reason,
        )

        // Different seed entity id isolates the matched-topic window (1s).
        val topicOnly = candidate(
            query = "inmost delta",
            seedId = 101,
            targetId = 101,
            topic = "Inmost",
            path = EntitySamplingPath.SEED,
            hopDepth = 0,
        )
        assertEquals(
            GraphCooldownReason.MATCHED_TOPIC,
            matcher.match(topicOnly, nowMs = 10_500L)?.reason,
        )
        assertNull(matcher.match(topicOnly, nowMs = 11_000L))

        // Different matched topic isolates the seed entity window (4s, expires at 14s).
        val seedOnly = candidate(
            query = "inmost omega",
            seedId = 100,
            targetId = 100,
            topic = "Other Show",
            path = EntitySamplingPath.SEED,
            hopDepth = 0,
        )
        assertEquals(
            GraphCooldownReason.SEED_ENTITY,
            matcher.match(seedOnly, nowMs = 11_000L)?.reason,
        )
        assertNull(matcher.match(seedOnly, nowMs = 14_000L))

        // Graph neighbors for the same seed topic are not blocked by seed/topic windows.
        val neighborSameTopic = candidate(
            query = "delta force review",
            seedId = 100,
            targetId = 201,
            topic = "Inmost",
            path = EntitySamplingPath.HOP1,
            hopDepth = 1,
        )
        assertNull(matcher.match(neighborSameTopic, nowMs = 10_500L))
    }
}
