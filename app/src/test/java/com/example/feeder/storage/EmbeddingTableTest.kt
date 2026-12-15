package com.example.feeder.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbeddingTableTest {

    private fun embedding(key: String, updatedAt: Long = 0) = StoredEmbedding(
        key = key,
        model = "test-model",
        dim = 3,
        vector = EmbeddingTable.encodeVector(floatArrayOf(1f, 2f, 3f)),
        updatedAt = updatedAt,
    )

    @Test
    fun `vectors round-trip exactly`() {
        val values = floatArrayOf(0f, -1.5f, 3.25f, 1e-6f, -1e6f)
        val text = EmbeddingTable.encodeVector(values)
        assertArrayEquals(values, EmbeddingTable.decodeVector(text, values.size), 0f)
        assertArrayEquals(values, EmbeddingTable.decodeVector(text), 0f)
    }

    @Test
    fun `decode rejects malformed input and dimension mismatches`() {
        assertNull(EmbeddingTable.decodeVector(""))
        assertNull(EmbeddingTable.decodeVector("not base64!!"))
        // 3 bytes is not a whole float.
        assertNull(EmbeddingTable.decodeVector(java.util.Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))))
        val valid = EmbeddingTable.encodeVector(floatArrayOf(1f, 2f))
        assertNull(EmbeddingTable.decodeVector(valid, expectedDim = 3))
    }

    @Test
    fun `cosine handles identical orthogonal mismatched and degenerate vectors`() {
        assertEquals(1.0, EmbeddingTable.cosine(floatArrayOf(1f, 2f), floatArrayOf(1f, 2f)), 1e-9)
        assertEquals(0.0, EmbeddingTable.cosine(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f)), 1e-9)
        assertEquals(0.0, EmbeddingTable.cosine(floatArrayOf(1f), floatArrayOf(1f, 2f)), 1e-9)
        assertEquals(0.0, EmbeddingTable.cosine(floatArrayOf(0f, 0f), floatArrayOf(1f, 2f)), 1e-9)
        assertEquals(0.0, EmbeddingTable.cosine(floatArrayOf(Float.NaN), floatArrayOf(1f)), 1e-9)
        assertEquals(0.0, EmbeddingTable.cosine(floatArrayOf(), floatArrayOf()), 1e-9)
    }

    @Test
    fun `upsert replaces by key, preserves order and drops incompatible models`() {
        val rows = listOf(embedding("a", 1), embedding("b", 2))
        val updated = EmbeddingTable.upsert(rows, embedding("a", 9))
        assertEquals(listOf("a", "b"), updated.map { it.key })
        assertEquals(9L, updated.first().updatedAt)

        val incompatible = EmbeddingTable.upsert(
            listOf(embedding("old").copy(model = "other-model")),
            embedding("new"),
        )
        assertEquals(listOf("new"), incompatible.map { it.key })
    }

    @Test
    fun `find returns the row or null`() {
        val rows = listOf(embedding("a"))
        assertEquals("a", EmbeddingTable.find(rows, "a")?.key)
        assertNull(EmbeddingTable.find(rows, "missing"))
    }

    @Test
    fun `prune can keep referenced keys only`() {
        val rows = listOf(embedding("a"), embedding("b"), embedding("c"))
        assertEquals(
            listOf("a", "c"),
            EmbeddingTable.prune(rows, keepKeys = setOf("a", "c")).map { it.key },
        )
    }

    @Test
    fun `prune can bound by newest rows`() {
        val rows = listOf(
            embedding("old", 1),
            embedding("new", 3),
            embedding("middle", 2),
        )
        val pruned = EmbeddingTable.prune(rows, maxItems = 2)
        assertEquals(listOf("new", "middle"), pruned.map { it.key })
        assertTrue(EmbeddingTable.prune(rows, maxItems = 10).size == 3)
    }
}
