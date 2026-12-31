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
    ENTITY_NAME("entity_name"),
    SEED_ENTITY("seed_entity"),
    MATCHED_TOPIC("matched_topic"),
    ;
}

data class GraphCooldownHit(
    val reason: GraphCooldownReason,
    val lastUsedAtMs: Long,
    val matchedEntryQuery: String,
)

/** Pure near-duplicate/stem overlap policy shared by cooldown history and in-batch dedupe. */
object GraphQueryDedupePolicy {
    fun isNearDuplicate(a: QueryTextKey, b: QueryTextKey, sameEntity: Boolean): Boolean {
        if (a.normalized.isEmpty() || b.normalized.isEmpty()) return false
        if (a.normalized == b.normalized) return true
        if (a.stems.isEmpty() || b.stems.isEmpty()) return false
        var shared = 0
        for (x in a.stems) if (x in b.stems) shared++
        if (shared == 0) return false
        val sizeA = a.stems.size
        val sizeB = b.stems.size
        val minSize = minOf(sizeA, sizeB)
        val unionSize = sizeA + sizeB - shared
        val containment = shared.toDouble() / minSize.coerceAtLeast(1)
        if (containment >= 1.0) return true
        val jaccard = shared.toDouble() / unionSize.coerceAtLeast(1)
        if (jaccard >= 0.66) return true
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
        val ordinal: Int,
        val entry: QueryHistoryEntry,
        val key: QueryTextKey,
        val normalizedTopic: String,
        val normalizedEntityName: String,
    )

    private val prepared: List<PreparedEntry> = entries.mapIndexedNotNull { ordinal, raw ->
        val query = QueryHistoryCodec.cleanQuery(raw.query)
        if (query.isEmpty()) return@mapIndexedNotNull null
        val topic = normalizeTopic(raw.matchedTopic)
        val entityName = normalizeEntityName(raw.normalizedEntityName)
            .ifEmpty { normalizeEntityName(raw.matchedTopic) }
        PreparedEntry(
            ordinal = ordinal,
            entry = raw.copy(query = query),
            key = QueryTextKey.of(query),
            normalizedTopic = topic,
            normalizedEntityName = entityName,
        )
    }

    /**
     * Incremental lookup indexes: instead of scanning the full 2,000-entry
     * history for every one of ~300 candidates (and again for every widen
     * stage), exact/near-stem/target/entity-name/seed/topic lookups touch only
     * the matching buckets, preserving the original priority and order.
     */
    private val exactByKey: Map<String, List<PreparedEntry>> =
        prepared.filter { it.key.normalized.isNotEmpty() }.groupBy { it.key.normalized }
    private val byStem: Map<String, List<PreparedEntry>> = run {
        val map = HashMap<String, MutableList<PreparedEntry>>()
        for (item in prepared) {
            for (stem in item.key.stems.distinct()) {
                map.getOrPut(stem) { ArrayList() }.add(item)
            }
        }
        map
    }
    private val byTarget: Map<Long, List<PreparedEntry>> =
        prepared.filter { it.entry.targetEntityId != 0L }.groupBy { it.entry.targetEntityId }
    private val byEntityName: Map<String, List<PreparedEntry>> =
        prepared.filter { it.normalizedEntityName.isNotEmpty() }.groupBy { it.normalizedEntityName }
    private val bySeed: Map<Long, List<PreparedEntry>> =
        prepared.filter { it.entry.seedEntityId != 0L }.groupBy { it.entry.seedEntityId }
    private val byTopic: Map<String, List<PreparedEntry>> =
        prepared.filter { it.normalizedTopic.isNotEmpty() }.groupBy { it.normalizedTopic }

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

        exactByKey[key.normalized]?.firstOrNull {
            isActive(it.entry.lastUsedAtMs, config.exactQueryCooldownMs, nowMs)
        }?.let { entry ->
            return GraphCooldownHit(
                reason = GraphCooldownReason.EXACT_QUERY,
                lastUsedAtMs = entry.entry.lastUsedAtMs,
                matchedEntryQuery = entry.entry.query,
            )
        }

        if (config.nearDuplicateCooldownMs > 0L && key.stems.isNotEmpty()) {
            var nearCandidates: ArrayList<PreparedEntry>? = null
            val seenOrdinals = HashSet<Int>()
            for (stem in key.stems.distinct()) {
                val bucket = byStem[stem] ?: continue
                for (item in bucket) {
                    if (item.ordinal in seenOrdinals) continue
                    seenOrdinals += item.ordinal
                    if (!isActive(item.entry.lastUsedAtMs, config.nearDuplicateCooldownMs, nowMs)) {
                        continue
                    }
                    if (nearCandidates == null) nearCandidates = ArrayList()
                    nearCandidates!!.add(item)
                }
            }
            nearCandidates?.sortBy { it.ordinal }
            nearCandidates?.firstOrNull { item ->
                val sameEntity = item.entry.targetEntityId == 0L ||
                    item.entry.targetEntityId == candidate.targetEntityId
                GraphQueryDedupePolicy.isNearDuplicate(key, item.key, sameEntity)
            }?.let { entry ->
                return GraphCooldownHit(
                    reason = GraphCooldownReason.NEAR_DUPLICATE,
                    lastUsedAtMs = entry.entry.lastUsedAtMs,
                    matchedEntryQuery = entry.entry.query,
                )
            }
        }

        if (!ignoreTargetEntityCooldown && candidate.targetEntityId != 0L) {
            byTarget[candidate.targetEntityId]?.firstOrNull {
                isActive(it.entry.lastUsedAtMs, config.targetEntityCooldownMs, nowMs)
            }?.let { entry ->
                return GraphCooldownHit(
                    reason = GraphCooldownReason.TARGET_ENTITY,
                    lastUsedAtMs = entry.entry.lastUsedAtMs,
                    matchedEntryQuery = entry.entry.query,
                )
            }
        }

        val candidateEntityName = normalizeEntityName(candidate.targetEntityName)
            .ifEmpty {
                if (candidate.samplingPath == EntitySamplingPath.BUCKET_FALLBACK) {
                    normalizeEntityName(candidate.matchedTopic)
                } else {
                    ""
                }
            }
        if (candidateEntityName.isNotEmpty()) {
            byEntityName[candidateEntityName]?.firstOrNull {
                isActive(it.entry.lastUsedAtMs, config.matchedTopicCooldownMs, nowMs)
            }?.let { entry ->
                return GraphCooldownHit(
                    reason = GraphCooldownReason.ENTITY_NAME,
                    lastUsedAtMs = entry.entry.lastUsedAtMs,
                    matchedEntryQuery = entry.entry.query,
                )
            }
        }

        if (!ignoreSeedTopicCooldown && directSeed) {
            if (candidate.seedEntityId != 0L) {
                bySeed[candidate.seedEntityId]?.firstOrNull {
                    isActive(it.entry.lastUsedAtMs, config.seedEntityCooldownMs, nowMs)
                }?.let { entry ->
                    return GraphCooldownHit(
                        reason = GraphCooldownReason.SEED_ENTITY,
                        lastUsedAtMs = entry.entry.lastUsedAtMs,
                        matchedEntryQuery = entry.entry.query,
                    )
                }
            }
            val candidateTopic = normalizeTopic(candidate.matchedTopic)
            if (candidateTopic.isNotEmpty()) {
                byTopic[candidateTopic]?.firstOrNull {
                    isActive(it.entry.lastUsedAtMs, config.matchedTopicCooldownMs, nowMs)
                }?.let { entry ->
                    return GraphCooldownHit(
                        reason = GraphCooldownReason.MATCHED_TOPIC,
                        lastUsedAtMs = entry.entry.lastUsedAtMs,
                        matchedEntryQuery = entry.entry.query,
                    )
                }
            }
        }
        return null
    }

    /**
     * Oldest active relaxable entity/topic cooldown timestamp for a candidate, or null.
     * Uses the indexed buckets instead of rescanning the whole history.
     */
    fun oldestRelaxableCooldownAt(
        candidate: GraphQueryCandidate,
        nowMs: Long,
        includeTargetEntity: Boolean,
        includeSeedAndTopic: Boolean,
    ): Long? {
        if (!includeTargetEntity && !includeSeedAndTopic) return null
        var oldest: Long? = null
        fun consider(item: PreparedEntry, windowMs: Long) {
            val last = item.entry.lastUsedAtMs
            val current = oldest
            if (isActive(last, windowMs, nowMs) && (current == null || last < current)) {
                oldest = last
            }
        }
        if (includeTargetEntity && candidate.targetEntityId != 0L) {
            byTarget[candidate.targetEntityId]?.forEach {
                consider(it, config.targetEntityCooldownMs)
            }
        }
        if (includeSeedAndTopic && isDirectSeedCandidate(candidate)) {
            if (candidate.seedEntityId != 0L) {
                bySeed[candidate.seedEntityId]?.forEach {
                    consider(it, config.seedEntityCooldownMs)
                }
            }
            val candidateTopic = normalizeTopic(candidate.matchedTopic)
            if (candidateTopic.isNotEmpty()) {
                byTopic[candidateTopic]?.forEach {
                    consider(it, config.matchedTopicCooldownMs)
                }
            }
        }
        return oldest
    }

    private fun isActive(lastUsedAtMs: Long, windowMs: Long, nowMs: Long): Boolean =
        windowMs > 0L && lastUsedAtMs > 0L && nowMs < lastUsedAtMs + windowMs

    private fun isDirectSeedCandidate(candidate: GraphQueryCandidate): Boolean =
        candidate.samplingPath == EntitySamplingPath.SEED ||
            candidate.samplingPath == EntitySamplingPath.BUCKET_FALLBACK ||
            (candidate.samplingPath.isEmpty() && candidate.hopDepth == 0)

    private fun normalizeTopic(raw: String): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return ""
        return EntityTextPolicy.normalizeName(EntityQueryGuards.stripEditionJunk(clean))
    }

    private fun normalizeEntityName(raw: String): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return ""
        return EntityTextPolicy.normalizeName(EntityQueryGuards.stripEditionJunk(clean))
    }
}
