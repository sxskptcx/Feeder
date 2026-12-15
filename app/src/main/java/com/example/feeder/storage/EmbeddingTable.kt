package com.example.feeder.storage

import kotlinx.serialization.Serializable
import kotlin.math.sqrt
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/**
 * One dense vector for a video or a menu topic.
 *
 * [vector] is base64 of little-endian float32 values (see [EmbeddingTable]).
 * Storing the bytes as text keeps the whole document inside the existing
 * checksummed JSON envelope and SAF text backend, while a 384-dimensional
 * vector still costs ~2 KB instead of ~8 KB of decimal JSON.
 */
@Serializable
data class StoredEmbedding(
    val key: String,
    val kind: String = "video",
    val model: String = "",
    val dim: Int = 0,
    val vector: String = "",
    val updatedAt: Long = 0,
)

/** On-disk wrapper for the embedding table (a Feeder data document). */
@Serializable
data class StoredEmbeddingDocument(
    val format: String = EmbeddingTable.FORMAT,
    val version: Int = EmbeddingTable.VERSION,
    val model: String = "",
    val dim: Int = 0,
    val items: List<StoredEmbedding> = emptyList(),
)

/**
 * Phase 2.8 - the embedding table contract for the Phase 3 semantic ranker.
 *
 * Nothing populates it yet: this is the stable format and the pure operations
 * (upsert, lookup, cosine similarity, bounded pruning) so the model work can
 * focus on inference instead of inventing a storage format. Vectors are
 * derived data: they can always be recomputed from the eat log and the menu.
 *
 * Pure JVM (java.util.Base64 is available on API 26) and unit-tested
 * (EmbeddingTableTest).
 */
object EmbeddingTable {

    const val FORMAT = "feeder-embeddings"
    const val VERSION = 1

    /** Encodes little-endian float32 values as base64 text. */
    fun encodeVector(values: FloatArray): String {
        val buffer = ByteBuffer.allocate(values.size * Float.SIZE_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
        for (value in values) buffer.putFloat(value)
        return Base64.getEncoder().encodeToString(buffer.array())
    }

    /**
     * Decodes [text] back to floats. Returns null for malformed base64, a
     * byte length that is not a multiple of 4, or a dimension mismatch - a
     * corrupt vector must never crash the ranker.
     */
    fun decodeVector(text: String, expectedDim: Int? = null): FloatArray? {
        if (text.isBlank()) return null
        val bytes = try {
            Base64.getDecoder().decode(text)
        } catch (_: Exception) {
            return null
        }
        if (bytes.isEmpty() || bytes.size % Float.SIZE_BYTES != 0) return null
        if (expectedDim != null && bytes.size / Float.SIZE_BYTES != expectedDim) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.size / Float.SIZE_BYTES) { buffer.float }
    }

    /** Cosine similarity in [-1, 1]; 0 for empty, mismatched or non-finite input. */
    fun cosine(a: FloatArray, b: FloatArray): Double {
        if (a.isEmpty() || a.size != b.size) return 0.0
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            val x = a[i].toDouble()
            val y = b[i].toDouble()
            if (!x.isFinite() || !y.isFinite()) return 0.0
            dot += x * y
            normA += x * x
            normB += y * y
        }
        if (normA <= 0.0 || normB <= 0.0) return 0.0
        return dot / (sqrt(normA) * sqrt(normB))
    }

    /**
     * Replaces the row with the same key, preserving order; appends otherwise.
     * Rows from a different model or dimension are dropped: mixing
     * incompatible vector spaces would make cosine similarity meaningless.
     */
    fun upsert(
        items: List<StoredEmbedding>,
        newItem: StoredEmbedding,
    ): List<StoredEmbedding> {
        val rows = LinkedHashMap<String, StoredEmbedding>(items.size + 1)
        for (item in items) {
            if (item.model == newItem.model && item.dim == newItem.dim) rows[item.key] = item
        }
        rows[newItem.key] = newItem
        return rows.values.toList()
    }

    fun find(items: List<StoredEmbedding>, key: String): StoredEmbedding? =
        items.firstOrNull { it.key == key }

    /**
     * Drops rows whose key is not in [keepKeys] (when given) and, optionally,
     * the oldest rows above [maxItems]. Both are opt-in: by default the table
     * is unbounded, matching the rest of Phase 2.8.
     */
    fun prune(
        items: List<StoredEmbedding>,
        keepKeys: Set<String>? = null,
        maxItems: Int? = null,
    ): List<StoredEmbedding> {
        var rows = if (keepKeys == null) items else items.filter { it.key in keepKeys }
        if (maxItems != null && rows.size > maxItems) {
            val keep = rows
                .sortedWith(compareByDescending<StoredEmbedding> { it.updatedAt }.thenBy { it.key })
                .take(maxItems.coerceAtLeast(0))
                .mapTo(HashSet()) { it.key }
            rows = rows.filter { it.key in keep }
        }
        return rows
    }
}
