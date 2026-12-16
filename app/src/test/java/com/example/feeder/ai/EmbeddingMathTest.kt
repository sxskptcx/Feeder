package com.example.feeder.ai

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class EmbeddingMathTest {

    @Test
    fun `mean pooling ignores masked rows`() {
        val hidden = arrayOf(
            floatArrayOf(1f, 2f),
            floatArrayOf(3f, 4f),
            floatArrayOf(100f, 100f),
        )
        assertArrayEquals(floatArrayOf(2f, 3f), EmbeddingMath.meanPool(hidden, longArrayOf(1, 1, 0)), 0f)
    }

    @Test
    fun `an all-zero mask yields a zero vector`() {
        val hidden = arrayOf(floatArrayOf(1f, 2f))
        assertArrayEquals(floatArrayOf(0f, 0f), EmbeddingMath.meanPool(hidden, longArrayOf(0)), 0f)
        assertArrayEquals(floatArrayOf(0f, 0f), EmbeddingMath.meanPool(hidden, longArrayOf()), 0f)
    }

    @Test
    fun `a short mask ignores the remaining rows`() {
        val hidden = arrayOf(floatArrayOf(1f), floatArrayOf(9f))
        assertArrayEquals(floatArrayOf(1f), EmbeddingMath.meanPool(hidden, longArrayOf(1)), 0f)
    }

    @Test
    fun `non-finite hidden values count as zero`() {
        val hidden = arrayOf(floatArrayOf(Float.NaN, 2f, Float.POSITIVE_INFINITY))
        assertArrayEquals(
            floatArrayOf(0f, 2f, 0f),
            EmbeddingMath.meanPool(hidden, longArrayOf(1)),
            0f,
        )
    }

    @Test
    fun `empty hidden state yields an empty vector`() {
        assertEquals(0, EmbeddingMath.meanPool(emptyArray(), longArrayOf(1)).size)
    }

    @Test
    fun `normalization produces a unit vector`() {
        val normalized = EmbeddingMath.l2Normalize(floatArrayOf(3f, 4f))
        assertArrayEquals(floatArrayOf(0.6f, 0.8f), normalized, 1e-6f)
        assertEquals(1.0, sqrt(normalized.sumOf { (it * it).toDouble() }), 1e-6)
    }

    @Test
    fun `zero length zero and non-finite vectors normalize to zeros`() {
        assertArrayEquals(floatArrayOf(0f, 0f), EmbeddingMath.l2Normalize(floatArrayOf(0f, 0f)), 0f)
        assertEquals(0, EmbeddingMath.l2Normalize(floatArrayOf()).size)
        assertArrayEquals(
            floatArrayOf(0f, 1f),
            EmbeddingMath.l2Normalize(floatArrayOf(Float.NaN, 2f)),
            1e-6f,
        )
    }

    @Test
    fun `sentence vector is pooled then normalized`() {
        val hidden = arrayOf(
            floatArrayOf(3f, 0f),
            floatArrayOf(0f, 4f),
        )
        val vector = EmbeddingMath.sentenceVector(hidden, longArrayOf(1, 1))
        assertEquals(1.0, sqrt(vector.sumOf { (it * it).toDouble() }), 1e-6)
        assertArrayEquals(floatArrayOf(0.6f, 0.8f), vector, 1e-6f)
    }
}
