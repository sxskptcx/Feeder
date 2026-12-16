package com.example.feeder.ai

import kotlin.math.sqrt

/**
 * Phase 3.0b - pure vector math for the embedding runtime.
 *
 * The pinned all-MiniLM-L6-v2 ONNX graph only outputs `last_hidden_state`
 * (batch, sequence, 384); sentence-transformers computes the sentence vector
 * with masked mean pooling followed by L2 normalization. Keeping that math
 * here (and not inside the ONNX glue) makes it unit-testable on the JVM and
 * independent of the inference engine.
 */
object EmbeddingMath {

    /**
     * Averages the token rows of [hidden] that [attentionMask] marks as real
     * (mask value != 0), like `(h * mask).sum(1) / mask.sum(1)` in numpy.
     *
     * Defensive: non-finite values count as 0, a missing row or an all-zero
     * mask yields a zero vector, and a dimension mismatch only uses the rows
     * and columns that exist - a corrupt model output must never crash the
     * backfill.
     */
    fun meanPool(hidden: Array<FloatArray>, attentionMask: LongArray): FloatArray {
        if (hidden.isEmpty()) return FloatArray(0)
        val dim = hidden[0].size
        val sum = DoubleArray(dim)
        var count = 0
        for (i in hidden.indices) {
            if (i >= attentionMask.size || attentionMask[i] == 0L) continue
            val row = hidden[i]
            count++
            for (d in 0 until minOf(dim, row.size)) {
                val value = row[d].toDouble()
                if (value.isFinite()) sum[d] += value
            }
        }
        if (count == 0) return FloatArray(dim)
        return FloatArray(dim) { (sum[it] / count).toFloat() }
    }

    /**
     * Scales [vector] to unit length. A zero, empty or non-finite vector
     * returns zeros instead of NaN, so cosine similarity stays meaningful.
     */
    fun l2Normalize(vector: FloatArray): FloatArray {
        var norm = 0.0
        for (value in vector) {
            val v = value.toDouble()
            if (v.isFinite()) norm += v * v
        }
        if (norm <= 0.0) return FloatArray(vector.size)
        val inverse = (1.0 / sqrt(norm)).toFloat()
        return FloatArray(vector.size) {
            val v = vector[it]
            if (v.isFinite()) v * inverse else 0f
        }
    }

    /** Masked mean pooling + normalization in one step (the MiniLM recipe). */
    fun sentenceVector(hidden: Array<FloatArray>, attentionMask: LongArray): FloatArray =
        l2Normalize(meanPool(hidden, attentionMask))
}
