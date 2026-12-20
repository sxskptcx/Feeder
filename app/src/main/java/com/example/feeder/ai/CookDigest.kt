package com.example.feeder.ai

import kotlin.math.roundToInt

/**
 * Phase 3.1e - the hybrid digest.
 *
 * The model should not have to read hundreds of raw titles. The on-device
 * MiniLM embeddings (already used for semantic ranking) group the eaten videos
 * into interests, and this policy renders one compact line per interest with
 * its size, representative titles, tags, creators, languages and typical
 * length. The LLM then sees ALL eats through ~10-25 grounded lines.
 *
 * Pure JVM: vectors come in as FloatArray, no ONNX, no Android, no watchtime.
 */
object CookDigest {

    const val MAX_EATS: Int = 500
    const val MAX_CLUSTERS: Int = 24
    /** Cosine above which an eat joins an existing interest. */
    const val JOIN_THRESHOLD: Double = 0.55
    /** Cosine above which two interests are merged. */
    const val MERGE_THRESHOLD: Double = 0.80
    const val MAX_LINE_CHARS: Int = 240
    const val MAX_DIGEST_CHARS: Int = 6_000
    const val MAX_TITLES: Int = 3
    const val MAX_TAGS: Int = 6
    const val MAX_CREATORS: Int = 3

    data class Eat(
        val vector: FloatArray = FloatArray(0),
        val title: String,
        val creator: String = "",
        val platform: String = "",
        val tags: List<String> = emptyList(),
        val language: String = "",
        val durationSec: Int = 0,
    )

    data class Cluster(
        val size: Int,
        val centroid: FloatArray,
        val titles: List<String>,
        val creators: List<String>,
        val tags: List<String>,
        val languages: List<String>,
        val platforms: List<String>,
        val averageDurationSec: Int,
    )

    data class Digest(
        val eats: Int,
        val clustered: Int,
        val withoutVector: Int,
        val clusters: List<Cluster>,
        val text: String,
    )

    /**
     * Greedy cosine clustering in input order, capped at [maxClusters]:
     * beyond the cap an eat joins its nearest cluster even below the
     * threshold, so no eat is ever dropped from the digest.
     */
    fun cluster(eats: List<Eat>, maxClusters: Int = MAX_CLUSTERS): List<Cluster> {
        if (eats.isEmpty()) return emptyList()
        val cap = maxClusters.coerceAtLeast(1)

        class Acc(val centroid: FloatArray) {
            val members = ArrayList<Pair<Eat, FloatArray>>()
        }

        val clusters = ArrayList<Acc>()
        var dimension = 0
        var skipped = 0
        for (eat in eats) {
            val vector = normalize(eat.vector)
            if (vector == null) {
                skipped++
                continue
            }
            if (dimension == 0) dimension = vector.size
            if (vector.size != dimension) {
                skipped++
                continue
            }
            var best = -1
            var bestScore = -1.0
            for (index in clusters.indices) {
                val score = dot(clusters[index].centroid, vector)
                if (score > bestScore) {
                    bestScore = score
                    best = index
                }
            }
            if (best >= 0 && (bestScore >= JOIN_THRESHOLD || clusters.size >= cap)) {
                val acc = clusters[best]
                acc.members += eat to vector
                val count = acc.members.size
                for (d in acc.centroid.indices) {
                    acc.centroid[d] =
                        ((acc.centroid[d] * (count - 1)) + vector[d]) / count
                }
                normalizeInPlace(acc.centroid)
            } else {
                clusters += Acc(vector.copyOf()).also { it.members += eat to vector }
            }
        }

        // Merge near-identical interests (greedy, bounded by the cluster count).
        var merged = true
        while (merged && clusters.size > 1) {
            merged = false
            outer@ for (i in clusters.indices) {
                for (j in i + 1 until clusters.size) {
                    if (dot(clusters[i].centroid, clusters[j].centroid) >= MERGE_THRESHOLD) {
                        clusters[i].members += clusters[j].members
                        val members = clusters[i].members
                        for (d in clusters[i].centroid.indices) {
                            clusters[i].centroid[d] =
                                (clusters[i].centroid[d] + clusters[j].centroid[d]) / 2.0f
                        }
                        normalizeInPlace(clusters[i].centroid)
                        clusters.removeAt(j)
                        merged = true
                        break@outer
                    }
                }
            }
        }

        return clusters
            .map { buildCluster(it.members) }
            .sortedWith(
                compareByDescending<Cluster> { it.size }
                    .thenBy { it.titles.firstOrNull().orEmpty() },
            )
    }

    /** Clusters + the rendered text. Eats without usable vectors are counted. */
    fun render(
        eats: List<Eat>,
        maxChars: Int = MAX_DIGEST_CHARS,
    ): Digest {
        if (eats.isEmpty()) {
            return Digest(0, 0, 0, emptyList(), "")
        }
        val clusters = cluster(eats)
        val clustered = clusters.sumOf { it.size }
        val withoutVector = eats.size - clustered
        val text = renderClusters(clusters, eats.size, withoutVector, maxChars)
        return Digest(eats.size, clustered, withoutVector, clusters, text)
    }

    /** Renders only the supplied clusters (e.g. unmatched incremental clusters). */
    fun renderClusters(
        clusters: List<CookDigest.Cluster>,
        totalEats: Int = clusters.sumOf { it.size },
        withoutVector: Int = (totalEats - clusters.sumOf { it.size }).coerceAtLeast(0),
        maxChars: Int = MAX_DIGEST_CHARS,
    ): String {
        if (clusters.isEmpty() && totalEats == 0) return ""
        val lines = ArrayList<String>()
        lines += buildString {
            append("Clustered from ").append(totalEats).append(" eaten videos")
            if (withoutVector > 0) append(" (").append(withoutVector).append(" without embeddings)")
        }
        for (cluster in clusters) {
            lines += renderCluster(cluster)
        }
        return bound(lines.joinToString("\n"), maxChars)
    }

    fun renderCluster(cluster: Cluster): String = bound(
        buildString {
            append("- ").append(cluster.size)
            append(if (cluster.size == 1) " eat" else " eats")
            if (cluster.averageDurationSec > 0) {
                append(", ~").append(CookPolicy.durationLabel(cluster.averageDurationSec))
            }
            if (cluster.languages.isNotEmpty()) {
                append(", ").append(cluster.languages.joinToString("/"))
            }
            append(": ")
            append(cluster.titles.joinToString(" | ") { "\"$it\"" })
            if (cluster.tags.isNotEmpty()) {
                append(" tags=").append(cluster.tags.joinToString(","))
            }
            if (cluster.creators.isNotEmpty()) {
                append(" by ").append(cluster.creators.joinToString(","))
            }
        },
        MAX_LINE_CHARS,
    )

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun buildCluster(members: List<Pair<Eat, FloatArray>>): Cluster {
        val eats = members.map { it.first }
        val durations = eats.map { it.durationSec }.filter { it > 0 }
        return Cluster(
            size = eats.size,
            centroid = centroidOf(members.map { it.second }),
            titles = eats.map { it.title.replace(Regex("\\s+"), " ").trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .take(MAX_TITLES),
            creators = mostCommon(eats.map { it.creator }).take(MAX_CREATORS),
            tags = mostCommon(eats.flatMap { it.tags }).take(MAX_TAGS),
            languages = mostCommon(eats.map { it.language }).take(3),
            platforms = mostCommon(eats.map { it.platform }).take(2),
            averageDurationSec = if (durations.isEmpty()) 0 else
                durations.average().roundToInt(),
        )
    }

    private fun centroidOf(vectors: List<FloatArray>): FloatArray {
        if (vectors.isEmpty()) return FloatArray(0)
        val out = FloatArray(vectors.first().size)
        for (vector in vectors) {
            if (vector.size != out.size) continue
            for (i in out.indices) out[i] += vector[i]
        }
        for (i in out.indices) out[i] /= vectors.size
        normalizeInPlace(out)
        return out
    }

    private fun mostCommon(values: List<String>): List<String> = values
        .map { it.replace(Regex("\\s+"), " ").trim() }
        .filter { it.isNotEmpty() }
        .groupingBy { it }
        .eachCount()
        .entries
        .sortedWith(
            compareByDescending<Map.Entry<String, Int>> { it.value }
                .thenBy { it.key.lowercase() },
        )
        .map { it.key }

    /** Unit vector, or null for empty / non-finite / zero input. */
    fun normalize(vector: FloatArray): FloatArray? {
        if (vector.isEmpty()) return null
        var sum = 0.0
        for (value in vector) {
            if (!value.isFinite()) return null
            sum += value.toDouble() * value
        }
        if (sum <= 1e-12) return null
        val length = kotlin.math.sqrt(sum).toFloat()
        return FloatArray(vector.size) { vector[it] / length }
    }

    private fun normalizeInPlace(vector: FloatArray) {
        var sum = 0.0
        for (value in vector) sum += value.toDouble() * value
        if (sum <= 1e-12) return
        val length = kotlin.math.sqrt(sum).toFloat()
        for (i in vector.indices) vector[i] /= length
    }

    private fun dot(a: FloatArray, b: FloatArray): Double {
        val size = minOf(a.size, b.size)
        var sum = 0.0
        for (i in 0 until size) sum += a[i].toDouble() * b[i]
        return sum
    }

    private fun bound(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        var end = maxChars - 1
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
        return text.substring(0, end).trimEnd() + "…"
    }
}
