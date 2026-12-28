package com.example.feeder.graph

import com.example.feeder.discovery.QueryHistoryCodec
import com.example.feeder.discovery.QueryHistoryEntry

/** Configurable time windows (milliseconds) for graph query cooldown matching. */
data class GraphCooldownConfig(
    val exactQueryCooldownMs: Long = 24L * 60L * 60L * 1000L,
    val nearDuplicateCooldownMs: Long = 12L * 60L * 60L * 1000L,
    val targetEntityCooldownMs: Long = 6L * 60L * 60L * 1000L,
    val seedEntityCooldownMs: Long = 2L * 60L * 60L * 1000L,
    /** Deliberately shorter than exact query cooldown so favorites can revisit via a different neighbor. */
    val matchedTopicCooldownMs: Long = 45L * 60L * 1000L,
) {
    fun sanitized(): GraphCooldownConfig = copy(
        exactQueryCooldownMs = exactQueryCooldownMs.coerceAtLeast(0L),
        nearDuplicateCooldownMs = nearDuplicateCooldownMs.coerceAtLeast(0L),
        targetEntityCooldownMs = targetEntityCooldownMs.coerceAtLeast(0L),
        seedEntityCooldownMs = seedEntityCooldownMs.coerceAtLeast(0L),
        matchedTopicCooldownMs = matchedTopicCooldownMs.coerceAtLeast(0L),
    )
}

enum class GraphCooldownReason(val id: String) {
    EXACT_QUERY("exact_query"),
    NEAR_DUPLICATE("near_duplicate"),
    TARGET_ENTITY("target_entity"),
    SEED_ENTITY("seed_entity"),
    MATCHED_TOPIC("matched_topic"),
    ;
}

data class GraphCooldownHit(
    val reason: GraphCooldownReason,
    val lastUsedAtMs: Long,
    val matchedEntryQuery: String,
)

/** Normalized query text features shared by cooldown and in-batch dedupe checks. */
data class QueryTextKey(
    val normalized: String,
    val tokens: List<String>,
    val stems: List<String>,
    /** First significant token (articles skipped) used for per-batch head-flood caps. */
    val headToken: String,
) {
    companion object {
        private val ARTICLES = setOf("the", "a", "an", "of")

        fun of(raw: String): QueryTextKey {
            val normalized = EntityTextPolicy.normalizeName(raw)
            val tokens = if (normalized.isEmpty()) emptyList() else normalized.split(' ').filter { it.isNotEmpty() }
            return QueryTextKey(
                normalized = normalized,
                tokens = tokens,
                stems = tokens.map(::stem),
                headToken = tokens.firstOrNull { it !in ARTICLES } ?: tokens.firstOrNull().orEmpty(),
            )
        }

        fun stem(token: String): String {
            val clean = token.lowercase()
            return when {
                clean.length > 4 && clean.endsWith("ies") -> clean.dropLast(3) + "y"
                clean.length > 4 && clean.endsWith("es") && clean[clean.length - 3] in "sxzch" ->
                    clean.dropLast(2)
                clean.length > 3 && clean.endsWith("s") && !clean.endsWith("ss") -> clean.dropLast(1)
                else -> clean
            }
        }
    }
}

/** Pure near-duplicate/stem overlap policy shared by cooldown history and in-batch dedupe. */
object GraphQueryDedupePolicy {
    fun isNearDuplicate(a: QueryTextKey, b: QueryTextKey, sameEntity: Boolean): Boolean {
        if (a.normalized.isEmpty() || b.normalized.isEmpty()) return false
        if (a.normalized == b.normalized) return true
        if (a.stems.isEmpty() || b.stems.isEmpty()) return false
        val setA = a.stems.toSet()
        val setB = b.stems.toSet()
        val shared = setA.count { it in setB }
        if (shared == 0) return false
        val minSize = minOf(setA.size, setB.size)
        val unionSize = setA.size + setB.size - shared
        val containment = shared.toDouble() / minSize.coerceAtLeast(1)
        val jaccard = shared.toDouble() / unionSize.coerceAtLeast(1)
        // One query is a token subset of the other ("radiohead" vs "radiohead album").
        if (containment >= 1.0) return true
        if (jaccard >= 0.66) return true
        // Same entity suffix variants ("inmost gameplay" vs "inmost review").
        val sameHead = a.headToken.isNotEmpty() && a.headToken == b.headToken
        if (sameEntity && sameHead && containment >= 0.5) return true
        return false
    }

    fun isNearDuplicate(a: String, b: String, sameEntity: Boolean = true): Boolean =
        isNearDuplicate(QueryTextKey.of(a), QueryTextKey.of(b), sameEntity)
}

/**
 * Deterministic cooldown matcher driven by an injected `nowMs`.
 *
 * - Exact normalized query and near-duplicate/stem overlap cooldowns always apply.
 * - Target entity cooldown applies to every candidate targeting a recently used entity.
 * - Seed entity + matched topic cooldowns apply to direct seed-hop candidates only, so a
 *   favorite seeded topic can still be revisited via a different graph neighbor.
 * - Legacy entries without a timestamp (`lastUsedAtMs == 0`) decode fine but are treated
 *   as expired until re-recorded with a timestamp.
 */
class GraphQueryCooldownMatcher(
    entries: Collection<QueryHistoryEntry>,
    config: GraphCooldownConfig = GraphCooldownConfig(),
) {
    val config: GraphCooldownConfig = config.sanitized()

    private data class PreparedEntry(
        val entry: QueryHistoryEntry,
        val key: QueryTextKey,
        val normalizedTopic: String,
    )

    private val prepared: List<PreparedEntry> = entries.mapNotNull { raw ->
        val query = QueryHistoryCodec.cleanQuery(raw.query)
        if (query.isEmpty()) return@mapNotNull null
        PreparedEntry(
            entry = raw.copy(query = query),
            key = QueryTextKey.of(query),
            normalizedTopic = normalizeTopic(raw.matchedTopic),
        )
    }

    fun match(
        candidate: GraphQueryCandidate,
        nowMs: Long,
        ignoreSeedTopicCooldown: Boolean = false,
        ignoreTargetEntityCooldown: Boolean = false,
    ): GraphCooldownHit? = match(
        candidate = candidate,
        key = QueryTextKey.of(candidate.query),
        nowMs = nowMs,
        ignoreSeedTopicCooldown = ignoreSeedTopicCooldown,
        ignoreTargetEntityCooldown = ignoreTargetEntityCooldown,
    )

    internal fun match(
        candidate: GraphQueryCandidate,
        key: QueryTextKey,
        nowMs: Long,
        ignoreSeedTopicCooldown: Boolean = false,
        ignoreTargetEntityCooldown: Boolean = false,
    ): GraphCooldownHit? {
        if (key.normalized.isEmpty()) return null
        val directSeed = isDirectSeedCandidate(candidate)
        val candidateTopic = normalizeTopic(candidate.matchedTopic)
        var best: GraphCooldownHit? = null
        var bestPriority = Int.MAX_VALUE

        fun consider(reason: GraphCooldownReason, entry: PreparedEntry) {
            val priority = when (reason) {
                GraphCooldownReason.EXACT_QUERY -> 0
                GraphCooldownReason.NEAR_DUPLICATE -> 1
                GraphCooldownReason.TARGET_ENTITY -> 2
                GraphCooldownReason.SEED_ENTITY -> 3
                GraphCooldownReason.MATCHED_TOPIC -> 4
            }
            if (priority >= bestPriority) return
            bestPriority = priority
            best = GraphCooldownHit(
                reason = reason,
                lastUsedAtMs = entry.entry.lastUsedAtMs,
                matchedEntryQuery = entry.entry.query,
            )
        }

        for (entry in prepared) {
            val lastUsed = entry.entry.lastUsedAtMs
            if (entry.key.normalized == key.normalized &&
                isActive(lastUsed, config.exactQueryCooldownMs, nowMs)
            ) {
                consider(GraphCooldownReason.EXACT_QUERY, entry)
                continue
            }
            val sameEntity = entry.entry.targetEntityId == 0L ||
                entry.entry.targetEntityId == candidate.targetEntityId
            if (isActive(lastUsed, config.nearDuplicateCooldownMs, nowMs) &&
                GraphQueryDedupePolicy.isNearDuplicate(key, entry.key, sameEntity)
            ) {
                consider(GraphCooldownReason.NEAR_DUPLICATE, entry)
                continue
            }
            if (!ignoreTargetEntityCooldown &&
                entry.entry.targetEntityId != 0L &&
                entry.entry.targetEntityId == candidate.targetEntityId &&
                isActive(lastUsed, config.targetEntityCooldownMs, nowMs)
            ) {
                consider(GraphCooldownReason.TARGET_ENTITY, entry)
                continue
            }
            if (!ignoreSeedTopicCooldown && directSeed) {
                if (entry.entry.seedEntityId != 0L &&
                    entry.entry.seedEntityId == candidate.seedEntityId &&
                    isActive(lastUsed, config.seedEntityCooldownMs, nowMs)
                ) {
                    consider(GraphCooldownReason.SEED_ENTITY, entry)
                    continue
                }
                if (candidateTopic.isNotEmpty() &&
                    entry.normalizedTopic == candidateTopic &&
                    isActive(lastUsed, config.matchedTopicCooldownMs, nowMs)
                ) {
                    consider(GraphCooldownReason.MATCHED_TOPIC, entry)
                }
            }
        }
        return best
    }

    /**
     * Oldest active relaxable entity/topic cooldown timestamp for a candidate, or null.
     * Used to honor "relax entity/topic cooldown oldest first" during soft relaxation.
     */
    fun oldestRelaxableCooldownAt(
        candidate: GraphQueryCandidate,
        nowMs: Long,
        includeTargetEntity: Boolean,
        includeSeedAndTopic: Boolean,
    ): Long? {
        if (!includeTargetEntity && !includeSeedAndTopic) return null
        val directSeed = isDirectSeedCandidate(candidate)
        val candidateTopic = normalizeTopic(candidate.matchedTopic)
        var oldest: Long? = null
        for (entry in prepared) {
            val lastUsed = entry.entry.lastUsedAtMs
            if (includeTargetEntity &&
                entry.entry.targetEntityId != 0L &&
                entry.entry.targetEntityId == candidate.targetEntityId &&
                isActive(lastUsed, config.targetEntityCooldownMs, nowMs)
            ) {
                if (oldest == null || lastUsed < oldest) oldest = lastUsed
            }
            if (includeSeedAndTopic && directSeed) {
                if (entry.entry.seedEntityId != 0L &&
                    entry.entry.seedEntityId == candidate.seedEntityId &&
                    isActive(lastUsed, config.seedEntityCooldownMs, nowMs)
                ) {
                    if (oldest == null || lastUsed < oldest) oldest = lastUsed
                }
                if (candidateTopic.isNotEmpty() &&
                    entry.normalizedTopic == candidateTopic &&
                    isActive(lastUsed, config.matchedTopicCooldownMs, nowMs)
                ) {
                    if (oldest == null || lastUsed < oldest) oldest = lastUsed
                }
            }
        }
        return oldest
    }

    private fun isActive(lastUsedAtMs: Long, windowMs: Long, nowMs: Long): Boolean =
        windowMs > 0L && lastUsedAtMs > 0L && nowMs < lastUsedAtMs + windowMs

    private fun isDirectSeedCandidate(candidate: GraphQueryCandidate): Boolean =
        candidate.samplingPath == EntitySamplingPath.SEED ||
            (candidate.samplingPath.isEmpty() && candidate.hopDepth == 0)

    private fun normalizeTopic(raw: String): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return ""
        return EntityTextPolicy.normalizeName(EntityQueryGuards.stripEditionJunk(clean))
    }
}
