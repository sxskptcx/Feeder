package com.example.feeder.ai

import com.example.feeder.storage.EmbeddingTable
import com.example.feeder.storage.StoredEmbedding
import com.example.feeder.storage.StoredMenuItem
import kotlin.math.sqrt

/**
 * One weighted interest vector of the aggregated user profile (Phase 3.0c).
 *
 * [vector] is already L2-normalized, so matching is a plain dot product.
 * [weight] is a 0..1 evidence strength (menu frequency, facet weight or a
 * fixed prior for a raw eat), used only to order and cap the index.
 */
data class SemanticInterest(
    val key: String,
    val label: String,
    val kind: String,
    val weight: Double,
    val vector: FloatArray,
)

/**
 * The best interest a candidate vector matched.
 *
 * [cosine] is the raw cosine; [similarity] is the mapped 0..1 score the
 * curator consumes ([SemanticProfilePolicy.matchScore]). [labels] are the
 * closest distinct interest labels, for the "Why this video" panel.
 */
data class SemanticMatch(
    val similarity: Double = 0.0,
    val cosine: Double = 0.0,
    val label: String = "",
    val key: String = "",
    val labels: List<String> = emptyList(),
) {
    val isMatch: Boolean get() = similarity > 0.0
}

/**
 * Supplies a candidate vector that was already computed off the UI thread.
 * The feed's session cache implements it; keeping it an interface lets
 * [com.example.feeder.preference.CurationPolicy] stay pure JVM and testable.
 */
fun interface CandidateVectorSource {
    fun vectorFor(pageUrl: String): FloatArray?
}

/**
 * Phase 3.0c - the multi-interest semantic profile.
 *
 * Pure JVM on purpose: no ONNX, no Android, no watchtime. It aggregates the
 * derived vector table into a bounded set of interest vectors and defines how
 * a raw cosine becomes a 0..1 match score.
 *
 * Inputs are ONLY explicit signals: menu topics (learned from eats or edited by
 * the user), user-image facets (also derived from eats) and the vectors of
 * eaten videos. Nothing here can see watchtime, completion or scroll depth.
 *
 * Invariants:
 *  - only rows from one vector space (same model id + dimension) are mixed;
 *  - corrupt, non-finite, zero or mismatched vectors are skipped, never fatal;
 *  - near-duplicate interests are merged, then the index is capped by weight,
 *    so matching stays O(cap) per candidate;
 *  - output order is deterministic (weight desc, then key).
 */
object SemanticProfilePolicy {

    const val KIND_TOPIC = "topic"
    const val KIND_FACET = "facet"
    const val KIND_VIDEO = "video"

    /** Hard cap on indexed interests; matching cost is linear in it. */
    const val MAX_INTERESTS = 32

    /** Two interests at least this similar collapse into one. */
    const val MERGE_SIMILARITY = 0.92

    /**
     * Cosine below this is embedding noise (unrelated sentences sit around
     * 0.0-0.2 with MiniLM), so it maps to a 0 match.
     */
    const val NOISE_FLOOR = 0.20

    /** Cosine at (or above) this is a full match. */
    const val FULL_MATCH = 0.80

    const val MAX_LABEL_CHARS = 60
    const val MAX_TEXT_CHARS = 512
    const val MAX_TOP_LABELS = 3

    /** Prior weight of a raw eat vector before recency is applied. */
    const val VIDEO_WEIGHT = 0.30

    fun topicKey(menuItemId: String): String = "$KIND_TOPIC:$menuItemId"

    fun facetKey(facetId: String): String = "$KIND_FACET:$facetId"

    fun videoKey(pageUrl: String): String = "$KIND_VIDEO:$pageUrl"

    /**
     * Text handed to the embedding model for one candidate. Bounded exactly
     * like an eat so a very long description cannot slow the session down.
     */
    fun candidateText(title: String, creator: String, description: String = ""): String {
        val parts = ArrayList<String>(3)
        if (title.isNotBlank()) parts += title
        if (creator.isNotBlank()) parts += "by $creator"
        if (description.isNotBlank()) parts += description
        return parts.joinToString(" ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(MAX_TEXT_CHARS)
    }

    /**
     * Maps a raw cosine to the 0..1 score the curator uses.
     * Linear between [NOISE_FLOOR] (0) and [FULL_MATCH] (1); NaN/Infinity -> 0.
     */
    fun matchScore(cosine: Double): Double {
        if (!cosine.isFinite()) return 0.0
        return ((cosine - NOISE_FLOOR) / (FULL_MATCH - NOISE_FLOOR)).coerceIn(0.0, 1.0)
    }

    /**
     * L2-normalizes [vector]; null for empty, zero, non-finite or hostile input.
     */
    fun normalize(vector: FloatArray?): FloatArray? {
        if (vector == null || vector.isEmpty()) return null
        var norm = 0.0
        for (value in vector) {
            if (!value.isFinite()) return null
            norm += value.toDouble() * value
        }
        if (norm <= 1e-12) return null
        val scale = (1.0 / sqrt(norm)).toFloat()
        return FloatArray(vector.size) { vector[it] * scale }
    }

    /** Trimmed, bounded label; null when nothing printable remains. */
    fun cleanLabel(raw: String): String? = raw
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(MAX_LABEL_CHARS)
        .ifEmpty { null }

    /**
     * Builds the interest index from the vector table.
     *
     * @param menuItems labeled topics; a topic row whose item vanished is
     *   skipped (the backfill prunes it on the next run).
     * @param facets user-image facets; only ACTIVE ones are indexed.
     * @param eatLabels pageUrl -> eat title, so a raw eat vector is readable.
     * @param nowMs when > 0, old eat vectors are down-weighted by the profile
     *   half-life; tests pass 0 for a time-independent result.
     */
    fun aggregate(
        rows: List<StoredEmbedding>,
        menuItems: List<StoredMenuItem> = emptyList(),
        facets: List<UserFacet> = emptyList(),
        eatLabels: Map<String, String> = emptyMap(),
        modelId: String = "",
        dim: Int = 0,
        maxInterests: Int = MAX_INTERESTS,
        nowMs: Long = 0L,
    ): List<SemanticInterest> {
        if (modelId.isBlank() || dim <= 0) return emptyList()
        val menuById = menuItems.filter { it.id.isNotBlank() }.associateBy { it.id }
        val facetById = facets.filter { it.id.isNotBlank() }.associateBy { it.id }

        val base = ArrayList<SemanticInterest>()
        for (row in rows) {
            if (row.key.isBlank() || row.model != modelId || row.dim != dim) continue
            val vector = normalize(EmbeddingTable.decodeVector(row.vector, dim)) ?: continue
            val interest = when {
                row.key.startsWith("$KIND_TOPIC:") -> {
                    val item = menuById[row.key.removePrefix("$KIND_TOPIC:")] ?: continue
                    interestOf(row.key, item.topic, KIND_TOPIC, item.weight, vector)
                }

                row.key.startsWith("$KIND_FACET:") -> {
                    val facet = facetById[row.key.removePrefix("$KIND_FACET:")] ?: continue
                    if (facet.state != FacetState.ACTIVE) continue
                    interestOf(row.key, facet.label, KIND_FACET, facet.weight, vector)
                }

                row.key.startsWith("$KIND_VIDEO:") -> {
                    val title = eatLabels[row.key.removePrefix("$KIND_VIDEO:")].orEmpty()
                    val weight = if (nowMs > 0 && row.updatedAt > 0) {
                        VIDEO_WEIGHT * UserImagePolicy.recency(row.updatedAt, nowMs)
                    } else {
                        VIDEO_WEIGHT
                    }
                    interestOf(row.key, title, KIND_VIDEO, weight, vector)
                }

                else -> null
            }
            if (interest != null) base += interest
        }
        return merge(base, maxInterests.coerceAtLeast(0))
    }

    private fun interestOf(
        key: String,
        rawLabel: String,
        kind: String,
        rawWeight: Double,
        vector: FloatArray,
    ): SemanticInterest? {
        val label = cleanLabel(rawLabel) ?: return null
        val weight = if (rawWeight.isFinite()) rawWeight.coerceIn(0.0, 1.0) else 0.0
        if (weight <= 0.0) return null
        return SemanticInterest(key, label, kind, weight, vector)
    }

    /**
     * Greedy merge of near-duplicates (highest weight first), then cap.
     * The merged vector is the weight-averaged direction; the label follows a
     * stable kind priority (menu topic > facet > raw eat), so a noisy facet
     * can never rename a topic the user actually sees in the menu.
     */
    private fun merge(base: List<SemanticInterest>, max: Int): List<SemanticInterest> {
        if (max <= 0 || base.isEmpty()) return emptyList()
        val sorted = base.sortedWith(
            compareByDescending<SemanticInterest> { it.weight }.thenBy { it.key },
        )
        val kept = ArrayList<SemanticInterest>(minOf(max, sorted.size))
        for (interest in sorted) {
            var merged = false
            for (i in kept.indices) {
                val existing = kept[i]
                if (EmbeddingTable.cosine(existing.vector, interest.vector) < MERGE_SIMILARITY) {
                    continue
                }
                val total = existing.weight + interest.weight
                val combined = FloatArray(existing.vector.size)
                for (d in combined.indices) {
                    combined[d] = (
                        (existing.vector[d] * existing.weight + interest.vector[d] * interest.weight) /
                            total
                        ).toFloat()
                }
                kept[i] = existing.copy(
                    weight = maxOf(existing.weight, interest.weight),
                    vector = normalize(combined) ?: existing.vector,
                    label = if (labelRank(interest.kind) > labelRank(existing.kind)) {
                        interest.label
                    } else {
                        existing.label
                    },
                    kind = if (labelRank(interest.kind) > labelRank(existing.kind)) {
                        interest.kind
                    } else {
                        existing.kind
                    },
                )
                merged = true
                break
            }
            if (!merged && kept.size < max) kept += interest
        }
        return kept.sortedWith(
            compareByDescending<SemanticInterest> { it.weight }.thenBy { it.key },
        )
    }

    /** Label trust: an explicit menu topic beats a heuristic facet beats an eat. */
    private fun labelRank(kind: String): Int = when (kind) {
        KIND_TOPIC -> 3
        KIND_FACET -> 2
        KIND_VIDEO -> 1
        else -> 0
    }
}
