package com.example.feeder.ai

import com.example.feeder.storage.EmbeddingTable

/**
 * Phase 3.0c - the read side of the semantic profile: a small, immutable
 * index of normalized [SemanticInterest] vectors plus the matching rule.
 *
 * Matching is exact cosine: with at most [SemanticProfilePolicy.MAX_INTERESTS]
 * entries of 384 floats it costs microseconds, so an approximate index (LSH /
 * HNSW) would only add recall risk. The "index" that matters is the one on the
 * expensive side - candidate vectors are cached, never recomputed per pass
 * ([SemanticVectorCache]).
 *
 * Pure JVM and immutable: safe to snapshot once per feed pass.
 */
class SemanticIndex private constructor(val interests: List<SemanticInterest>) {

    val size: Int get() = interests.size

    fun isEmpty(): Boolean = interests.isEmpty()

    /**
     * Best match for [vector]. Returns an empty match for a null, malformed or
     * mismatched vector - a corrupt candidate must never crash the curator.
     */
    fun match(vector: FloatArray?): SemanticMatch {
        if (interests.isEmpty()) return SemanticMatch()
        val candidate = SemanticProfilePolicy.normalize(vector) ?: return SemanticMatch()
        var bestCosine = -1.0
        var best: SemanticInterest? = null
        val scored = ArrayList<Pair<SemanticInterest, Double>>(interests.size)
        for (interest in interests) {
            val cosine = EmbeddingTable.cosine(candidate, interest.vector)
            if (!cosine.isFinite()) continue
            scored += interest to cosine
            if (cosine > bestCosine) {
                bestCosine = cosine
                best = interest
            }
        }
        val winner = best ?: return SemanticMatch()
        val similarity = SemanticProfilePolicy.matchScore(bestCosine)
        val labels = scored
            .filter { it.second > SemanticProfilePolicy.NOISE_FLOOR }
            .sortedWith(
                compareByDescending<Pair<SemanticInterest, Double>> { it.second }
                    .thenBy { it.first.key },
            )
            .map { it.first.label }
            .distinct()
            .take(SemanticProfilePolicy.MAX_TOP_LABELS)
        return SemanticMatch(
            similarity = similarity,
            cosine = bestCosine,
            label = winner.label,
            key = winner.key,
            labels = if (similarity > 0.0) labels else emptyList(),
        )
    }

    companion object {
        val EMPTY = SemanticIndex(emptyList())

        /**
         * Sanitizes [interests] into an index: normalizes vectors, clamps
         * weights, drops blank/invalid rows, dedupes by key, caps by weight.
         */
        fun of(
            interests: List<SemanticInterest>,
            max: Int = SemanticProfilePolicy.MAX_INTERESTS,
        ): SemanticIndex {
            val rows = interests.asSequence()
                .filter { it.key.isNotBlank() && it.label.isNotBlank() }
                .mapNotNull { interest ->
                    val vector = SemanticProfilePolicy.normalize(interest.vector)
                        ?: return@mapNotNull null
                    val weight = if (interest.weight.isFinite()) {
                        interest.weight.coerceIn(0.0, 1.0)
                    } else {
                        0.0
                    }
                    if (weight <= 0.0) null else interest.copy(vector = vector, weight = weight)
                }
                .distinctBy { it.key }
                .sortedWith(
                    compareByDescending<SemanticInterest> { it.weight }.thenBy { it.key },
                )
                .take(max.coerceAtLeast(0))
                .toList()
            return SemanticIndex(rows)
        }
    }
}

/**
 * Phase 3.0c - the session-bounded cache of candidate vectors.
 *
 * Each 384-d vector costs ~25 ms of ONNX inference, so a vector is computed at
 * most once per session and never persisted (the unplayed pool is unbounded;
 * storing a vector per candidate would grow the embedding document without
 * bound). Access-order eviction keeps the hottest pages while capping memory
 * at [maxEntries] x ~1.5 KB.
 *
 * Thread-safe: the feed pipeline reads while the background matcher writes.
 */
class SemanticVectorCache(private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {

    private val entries = object : LinkedHashMap<String, FloatArray>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, FloatArray>?,
        ): Boolean = size > maxEntries.coerceAtLeast(1)
    }

    @Synchronized
    fun get(key: String): FloatArray? = if (key.isBlank()) null else entries[key]

    /** Stores [vector]; returns the value it replaced, if any. */
    @Synchronized
    fun put(key: String, vector: FloatArray): FloatArray? {
        if (key.isBlank() || vector.isEmpty()) return null
        return entries.put(key, vector)
    }

    @Synchronized
    fun contains(key: String): Boolean = key.isNotBlank() && entries.containsKey(key)

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun keys(): Set<String> = entries.keys.toSet()

    @Synchronized
    fun clear() = entries.clear()

    companion object {
        /** Default cap: 512 vectors is well under 1 MB of float data. */
        const val DEFAULT_MAX_ENTRIES = 512
    }
}
