package com.example.feeder.discovery

import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntitySamplingPath
import com.example.feeder.graph.GraphQueryCandidate
import com.example.feeder.graph.GraphSamplingProfile
import com.example.feeder.graph.PopularityTierPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QueryLabComparisonTest {

    private fun candidate(
        query: String,
        domain: String = "Gaming",
        hopDepth: Int = 1,
        path: String = EntitySamplingPath.HOP1,
    ): GraphQueryCandidate = GraphQueryCandidate(
        query = query,
        seedEntityId = 10L,
        targetEntityId = 20L,
        matchedTopic = "Minecraft",
        hopDepth = hopDepth,
        viaPredicate = "genre",
        kind = EntityKinds.GAME,
        domain = domain,
        popularityScore = 0.2,
        releaseYear = 2020,
        source = "steam",
        templateId = "test",
        popularityTier = PopularityTierPolicy.OBSCURE,
        noveltyTier = "MODERN",
        samplingPath = path,
        hubEntityId = 30L,
    )

    @Test
    fun `compare shows before fallback and after graph provenance`() {
        val pool = GraphQueryPool(
            candidates = listOf(
                candidate("minecraft adventure game", path = EntitySamplingPath.HOP1),
            ),
            profile = GraphSamplingProfile(popularityMix = 0.5, noveltyMix = 0.5, referenceYear = 2026),
            elapsedMs = 42L,
        )
        val result = QueryLabComparison.compare(
            menu = listOf(QueryMixPolicy.MenuSeed("Minecraft", 0.8, "Gaming")),
            comfort = 0.5,
            formatMix = 0.5,
            blacklist = emptyList(),
            popularityMix = 0.5,
            seed = 7,
            graphPool = pool,
        )
        assertTrue(result.text.contains("Before:"))
        assertTrue(result.text.contains("After:"))
        assertTrue(result.text.contains("graph=1 fallback=49"))
        assertTrue(result.text.contains("paths=seed=0,hop1=1,hop2=0,bucket_fallback=0"))
        assertTrue(result.text.contains("minecraft adventure game"))
        assertTrue(result.beforeRouting.total > 0)
        assertTrue(result.afterRouting.total > 0)
        assertTrue(result.before.queries.isNotEmpty())
        assertEquals(result.before.queries.size, result.after.queries.size)
    }

    @Test
    fun `missing graph pool reports fallback reason and identical mixes`() {
        val pool = GraphQueryPool(fallbackReason = "missing")
        val result = QueryLabComparison.compare(
            menu = listOf(QueryMixPolicy.MenuSeed("Minecraft", 0.8, "Gaming")),
            comfort = 0.5,
            formatMix = 0.5,
            blacklist = emptyList(),
            popularityMix = 0.5,
            seed = 9,
            graphPool = pool,
        )
        assertTrue(result.text.contains("fallbackReason=missing"))
        assertTrue(result.text.contains("graph=0 fallback="))
        assertEquals(
            result.before.queries.map { it.text },
            result.after.queries.map { it.text },
        )
    }
}
