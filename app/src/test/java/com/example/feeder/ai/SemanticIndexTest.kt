package com.example.feeder.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SemanticIndexTest {

    private fun interest(
        label: String,
        vector: FloatArray,
        weight: Double = 1.0,
        key: String = "topic:$label",
    ) = SemanticInterest(key, label, SemanticProfilePolicy.KIND_TOPIC, weight, vector)

    // ------------------------------------------------------------------
    // Matching
    // ------------------------------------------------------------------

    @Test
    fun `empty index never matches`() {
        val match = SemanticIndex.EMPTY.match(floatArrayOf(1f, 0f, 0f))
        assertEquals(0.0, match.similarity, 0.0)
        assertTrue(match.labels.isEmpty())
        assertFalse(match.isMatch)
    }

    @Test
    fun `best interest wins and is reported`() {
        val index = SemanticIndex.of(
            listOf(
                interest("rain world", floatArrayOf(1f, 0f, 0f)),
                interest("cooking", floatArrayOf(0f, 1f, 0f)),
            ),
        )
        val match = index.match(floatArrayOf(1f, 0f, 0f))
        assertEquals("rain world", match.label)
        assertEquals(1.0, match.similarity, 1e-6)
        assertEquals(1.0, match.cosine, 1e-6)
        assertEquals(listOf("rain world"), match.labels)
        assertTrue(match.isMatch)
    }

    @Test
    fun `closest distinct labels are bounded and ordered`() {
        val index = SemanticIndex.of(
            listOf(
                interest("a", floatArrayOf(1f, 0f, 0f)),
                interest("b", floatArrayOf(0.9f, 0.1f, 0f)),
                interest("c", floatArrayOf(0.8f, 0.2f, 0f)),
                interest("d", floatArrayOf(0.7f, 0.3f, 0f)),
            ),
        )
        val match = index.match(floatArrayOf(1f, 0f, 0f))
        assertEquals(SemanticProfilePolicy.MAX_TOP_LABELS, match.labels.size)
        assertEquals("a", match.labels.first())
    }

    @Test
    fun `vectors below the noise floor score zero`() {
        val index = SemanticIndex.of(listOf(interest("a", floatArrayOf(1f, 0f, 0f))))
        val match = index.match(floatArrayOf(0f, 1f, 0f))
        assertEquals(0.0, match.similarity, 0.0)
        assertTrue(match.labels.isEmpty())
    }

    @Test
    fun `mismatched malformed and hostile vectors are rejected`() {
        val index = SemanticIndex.of(listOf(interest("a", floatArrayOf(1f, 0f, 0f))))
        assertEquals(0.0, index.match(floatArrayOf(1f, 0f)).similarity, 0.0)
        assertEquals(0.0, index.match(FloatArray(0)).similarity, 0.0)
        assertEquals(0.0, index.match(null).similarity, 0.0)
        assertEquals(0.0, index.match(floatArrayOf(Float.NaN, 0f, 0f)).similarity, 0.0)
        assertEquals(0.0, index.match(floatArrayOf(0f, 0f, 0f)).similarity, 0.0)
    }

    @Test
    fun `of sanitizes dedupes normalizes and caps`() {
        val index = SemanticIndex.of(
            listOf(
                interest("dup", floatArrayOf(3f, 4f), weight = 0.9, key = "k1"),
                interest("dup again", floatArrayOf(1f, 0f), weight = 0.5, key = "k1"),
                interest("nan weight", floatArrayOf(1f, 0f), weight = Double.NaN, key = "k2"),
                interest("zero weight", floatArrayOf(1f, 0f), weight = 0.0, key = "k3"),
                interest("", floatArrayOf(1f, 0f), key = "k4"),
                interest("blank key", floatArrayOf(1f, 0f), key = " "),
                interest("kept", floatArrayOf(0f, 2f), weight = 0.4, key = "k5"),
            ),
            max = 2,
        )
        assertEquals(2, index.size)
        assertEquals(listOf("k1", "k5"), index.interests.map { it.key })
        assertEquals(0.9, index.interests[0].weight, 1e-9)
        assertEquals(0.6f, index.interests[0].vector[0], 1e-6f)
        assertEquals(0.8f, index.interests[0].vector[1], 1e-6f)
    }

    // ------------------------------------------------------------------
    // Session cache
    // ------------------------------------------------------------------

    @Test
    fun `cache is bounded and evicts the least recently used entry`() {
        val cache = SemanticVectorCache(maxEntries = 2)
        cache.put("a", floatArrayOf(1f))
        cache.put("b", floatArrayOf(2f))
        // Touch "a" so "b" becomes the least recently used.
        assertEquals(1f, cache.get("a")!![0], 0f)
        cache.put("c", floatArrayOf(3f))
        assertEquals(2, cache.size())
        assertTrue(cache.contains("a"))
        assertTrue(cache.contains("c"))
        assertFalse(cache.contains("b"))
        assertNull(cache.get("b"))
    }

    @Test
    fun `cache ignores blank keys and empty vectors and reports replacements`() {
        val cache = SemanticVectorCache(maxEntries = 4)
        assertNull(cache.put(" ", floatArrayOf(1f)))
        assertNull(cache.put("a", FloatArray(0)))
        assertNull(cache.put("a", floatArrayOf(1f)))
        assertEquals(1f, cache.put("a", floatArrayOf(2f))!![0], 0f)
        assertNull(cache.get(""))
        assertEquals(setOf("a"), cache.keys())
        cache.clear()
        assertEquals(0, cache.size())
        // A hostile bound still keeps at least one entry.
        val one = SemanticVectorCache(maxEntries = 0)
        one.put("x", floatArrayOf(1f))
        one.put("y", floatArrayOf(1f))
        assertEquals(1, one.size())
    }
}
