package com.example.feeder.preference

import com.example.feeder.discovery.SourceWeightPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceMixPolicyTest {

    private data class Entry(val id: Int, val source: String)

    private fun pool(perSource: Int, sources: List<String> = SourceWeightPolicy.SOURCES): List<Entry> =
        buildList {
            var id = 0
            for (source in sources) {
                repeat(perSource) {
                    add(Entry(id++, source))
                }
            }
        }

    private fun sourcesOf(list: List<Entry>): List<String> = list.map { it.source }

    @Test
    fun `equal weights serve roughly equal shares over twenty pages`() {
        val input = pool(perSource = 30)
        val mixed = SourceMixPolicy.mix(input, SourceWeightPolicy.EQUAL) { it.source }
        val first20 = sourcesOf(mixed.take(20))
        val counts = first20.groupingBy { it }.eachCount()
        assertEquals(SourceWeightPolicy.SOURCES.toSet(), counts.keys)
        SourceWeightPolicy.SOURCES.forEach { source ->
            assertEquals("source=$source counts=$counts", 4, counts[source])
        }
        // Equal weights should interleave sources instead of serving long runs.
        assertTrue(first20.zipWithNext().none { (a, b) -> a == b })
        assertEquals(input.size, mixed.size)
    }

    @Test
    fun `empty weights default to balanced 25 25 25 12_5 12_5 mixing`() {
        val input = pool(perSource = 20)
        val mixed = SourceMixPolicy.mix(input, emptyMap()) { it.source }
        val counts = sourcesOf(mixed.take(20)).groupingBy { it }.eachCount()
        assertEquals(5, counts["YOUTUBE"])
        assertEquals(5, counts["REDDIT"])
        assertEquals(5, counts["X"])
        val tail = (counts["INSTAGRAM"] ?: 0) + (counts["TIKTOK"] ?: 0)
        assertEquals(5, tail)
        assertTrue((counts["INSTAGRAM"] ?: 0) >= 2)
        assertTrue((counts["TIKTOK"] ?: 0) >= 2)
    }

    @Test
    fun `non-strict weighted sources get proportional served shares`() {
        val weights = mapOf("YOUTUBE" to 0.75, "REDDIT" to 0.25)
        val input = pool(perSource = 40, sources = listOf("YOUTUBE", "REDDIT"))
        val mixed = SourceMixPolicy.mix(input, weights) { it.source }
        val counts = sourcesOf(mixed.take(20)).groupingBy { it }.eachCount()
        assertEquals(15, counts["YOUTUBE"])
        assertEquals(5, counts["REDDIT"])
        // Zero-weight platforms from the default catalog never appear.
        assertTrue(mixed.none { it.source !in weights.keys })
    }

    @Test
    fun `strict single source returns only that source`() {
        val strict = mapOf(
            "YOUTUBE" to 0.0,
            "REDDIT" to 0.0,
            "X" to 0.0,
            "INSTAGRAM" to 0.0,
            "TIKTOK" to 1.0,
        )
        val input = pool(perSource = 10)
        val mixed = SourceMixPolicy.mix(input, strict) { it.source }
        assertEquals(10, mixed.size)
        assertTrue(mixed.all { it.source == "TIKTOK" })
    }

    @Test
    fun `strict source with no candidates yields empty not other sources`() {
        val strict = mapOf("TIKTOK" to 1.0)
        val input = pool(perSource = 5, sources = listOf("YOUTUBE", "REDDIT"))
        assertTrue(SourceMixPolicy.mix(input, strict) { it.source }.isEmpty())
    }

    @Test
    fun `exhausted sources are redistributed without dropping items`() {
        val weights = mapOf("YOUTUBE" to 1.0, "REDDIT" to 1.0, "X" to 1.0)
        val input = listOf(
            Entry(1, "YOUTUBE"),
            Entry(2, "REDDIT"), Entry(3, "REDDIT"), Entry(4, "REDDIT"),
            Entry(5, "X"), Entry(6, "X"), Entry(7, "X"),
        )
        val mixed = SourceMixPolicy.mix(input, weights) { it.source }
        assertEquals(input.size, mixed.size)
        assertEquals(input.map { it.id }.toSet(), mixed.map { it.id }.toSet())
        assertEquals(1, mixed.count { it.source == "YOUTUBE" })
        // Per-source order is preserved.
        assertEquals(listOf(2, 3, 4), mixed.filter { it.source == "REDDIT" }.map { it.id })
        assertEquals(listOf(5, 6, 7), mixed.filter { it.source == "X" }.map { it.id })
    }

    @Test
    fun `unknown and zero weight sources are excluded`() {
        val weights = mapOf("YOUTUBE" to 1.0, "REDDIT" to 1.0, "TIKTOK" to 0.0)
        val input = pool(perSource = 4, sources = listOf("YOUTUBE", "REDDIT", "TIKTOK", "OTHER"))
        val mixed = SourceMixPolicy.mix(input, weights) { it.source }
        assertEquals(8, mixed.size)
        assertTrue(mixed.none { it.source == "TIKTOK" || it.source == "OTHER" })
    }

    @Test
    fun `batch picker rotates all five platforms including instagram and tiktok`() {
        val input = pool(perSource = 10)
        val scheduled = LinkedHashMap<String, Int>()
        val picked = ArrayList<Entry>()
        repeat(15) {
            val batch = SourceMixPolicy.pickBatch(
                items = input.filter { entry -> entry !in picked },
                weights = SourceWeightPolicy.BALANCED,
                sourceOf = { it.source },
                scheduledCounts = scheduled,
                count = 3,
            )
            picked += batch
            batch.forEach { entry ->
                val key = entry.source.uppercase()
                scheduled[key] = (scheduled[key] ?: 0) + 1
            }
        }
        val firstFive = picked.take(5).map { it.source }.toSet()
        assertTrue("first5=$firstFive", firstFive.containsAll(SourceWeightPolicy.SOURCES))
        val counts = picked.groupingBy { it.source }.eachCount()
        SourceWeightPolicy.SOURCES.forEach { source ->
            assertTrue("source=$source counts=$counts", (counts[source] ?: 0) >= 1)
        }
        // Balanced weights: the three 25% core sources should be picked more
        // often than the two 12.5% tail sources, while all five are present.
        val core = (counts["YOUTUBE"] ?: 0) + (counts["REDDIT"] ?: 0) + (counts["X"] ?: 0)
        val tail = (counts["INSTAGRAM"] ?: 0) + (counts["TIKTOK"] ?: 0)
        assertTrue("core=$core tail=$tail", core > tail)
        // Zero-weight and strict settings still behave.
        val strict = mapOf("TIKTOK" to 1.0)
        val strictPicked = SourceMixPolicy.pickBatch(
            input,
            strict,
            { it.source },
            emptyMap(),
            5,
        )
        assertEquals(5, strictPicked.size)
        assertTrue(strictPicked.all { it.source == "TIKTOK" })
        val zeroed = mapOf("YOUTUBE" to 1.0, "INSTAGRAM" to 0.0, "TIKTOK" to 0.0)
        val zeroPicked = SourceMixPolicy.pickBatch(
            input,
            zeroed,
            { it.source },
            emptyMap(),
            5,
        )
        assertTrue(zeroPicked.all { it.source == "YOUTUBE" })
    }

    @Test
    fun `single and empty inputs are safe`() {
        assertTrue(SourceMixPolicy.mix(emptyList<Entry>(), SourceWeightPolicy.EQUAL) { it.source }.isEmpty())
        val single = listOf(Entry(1, "YOUTUBE"))
        assertEquals(single, SourceMixPolicy.mix(single, SourceWeightPolicy.EQUAL) { it.source })
    }
}
