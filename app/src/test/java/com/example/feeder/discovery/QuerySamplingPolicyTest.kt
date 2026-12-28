package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class QuerySamplingPolicyTest {

    private fun query(text: String, weight: Double, reason: String = QueryMixPolicy.REASON_MENU) =
        QueryMixPolicy.Query(text = text, weight = weight, reason = reason)

    @Test
    fun weightedSampleFavorsTheHeavierQuery() {
        val queries = listOf(
            query("heavy", 0.9),
            query("light", 0.1),
        )
        var heavyFirst = 0
        var lightFirst = 0
        for (seed in 0 until 200) {
            val picked = QuerySamplingPolicy.sample(queries, 1, Random(seed))
            if (picked.single().text == "heavy") heavyFirst++ else lightFirst++
        }
        assertTrue("heavy=$heavyFirst light=$lightFirst", heavyFirst > lightFirst * 3)
    }

    @Test
    fun sampleKeepsWeightReasonAndOrderWithinRequestedCount() {
        val queries = listOf(
            query("a", 0.4, QueryMixPolicy.REASON_FALLBACK),
            query("b", 0.5, QueryMixPolicy.REASON_MENU),
            query("c", 0.1, QueryMixPolicy.REASON_FALLBACK),
        )
        val picked = QuerySamplingPolicy.sample(queries, 2, Random(1))
        assertEquals(2, picked.size)
        assertEquals(2, picked.distinctBy { it.text }.size)
        val source = queries.associateBy { it.text }
        for (item in picked) {
            val original = source.getValue(item.text)
            assertEquals(original.weight, item.weight, 1e-9)
            assertEquals(original.reason, item.reason)
        }
    }

    @Test
    fun sampleDedupesCaseInsensitivelyAndHandlesHostileWeights() {
        val queries = listOf(
            query("Rain  World", Double.NaN),
            query("rain world", 1.0),
            query("", 1.0),
            query("valid", -2.0),
        )
        val picked = QuerySamplingPolicy.sample(queries, 10, Random(2))
        assertEquals(2, picked.size)
        assertTrue(picked.all { it.text.isNotBlank() })
    }

    @Test
    fun zeroOrNegativeCountReturnsEmpty() {
        val queries = listOf(query("a", 1.0))
        assertTrue(QuerySamplingPolicy.sample(queries, 0).isEmpty())
        assertTrue(QuerySamplingPolicy.sample(queries, -1).isEmpty())
        assertTrue(QuerySamplingPolicy.sample(emptyList(), 3).isEmpty())
    }

    @Test
    fun interleaveKeepsBothTagsAndRoutedQueries() {
        val merged = QuerySamplingPolicy.interleave(
            tags = listOf("minecraft", "gaming", "shorts"),
            queries = listOf("minecraft speedrun", "gaming setup"),
        )
        assertEquals(
            listOf("minecraft", "minecraft speedrun", "gaming", "gaming setup", "shorts"),
            merged,
        )
    }

    @Test
    fun interleaveDedupesAndHandlesEmptySide() {
        assertEquals(
            listOf("Minecraft", "Kotlin"),
            QuerySamplingPolicy.interleave(
                tags = listOf("Minecraft", "  "),
                queries = listOf("minecraft", "Kotlin"),
            ),
        )
        assertEquals(listOf("a", "b"), QuerySamplingPolicy.interleave(listOf("a", "b"), emptyList()))
        assertEquals(listOf("x", "y"), QuerySamplingPolicy.interleave(emptyList(), listOf("x", "y")))
    }
}
