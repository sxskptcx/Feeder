package com.example.feeder.preference

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class DiscoveryKeywordGeneratorTest {

    @Test
    fun `randomQueries produces the requested number of queries`() {
        val queries = DiscoveryKeywordGenerator.randomQueries(5, Random(42))
        assertEquals(5, queries.size)
        assertTrue(queries.all { it.isNotEmpty() })
    }

    @Test
    fun `randomQueries are non-deterministic across seeds`() {
        val a = DiscoveryKeywordGenerator.randomQueries(10, Random(42))
        val b = DiscoveryKeywordGenerator.randomQueries(10, Random(99))
        assertNotEquals(a, b)
    }

    @Test
    fun `randomQueries are deterministic with the same seed`() {
        val a = DiscoveryKeywordGenerator.randomQueries(10, Random(42))
        val b = DiscoveryKeywordGenerator.randomQueries(10, Random(42))
        assertEquals(a, b)
    }

    @Test
    fun `randomCommunityHints produces single-word hints`() {
        val hints = DiscoveryKeywordGenerator.randomCommunityHints(5, Random(1))
        assertEquals(5, hints.size)
        assertTrue(hints.all { it.isNotEmpty() && it.contains(" ") == false })
    }

    @Test
    fun `randomAccountHints produces account-style hints`() {
        val hints = DiscoveryKeywordGenerator.randomAccountHints(5, Random(1))
        assertEquals(5, hints.size)
        assertTrue(hints.all { it.isNotEmpty() })
    }

    @Test
    fun `randomTags produces tag-style hints`() {
        val tags = DiscoveryKeywordGenerator.randomTags(5, Random(1))
        assertEquals(5, tags.size)
        assertTrue(tags.all { it.isNotEmpty() })
    }
}
