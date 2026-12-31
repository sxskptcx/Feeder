package com.example.feeder.discovery

import kotlin.math.floor

/**
 * Pure, deterministic planner for subreddit-scoped search queries.
 *
 * Effective queries for a subreddit r/S are the case-insensitive deduplicated
 * union of:
 *  - queries attached directly to r/S (`subredditQueries`), and
 *  - active normal topics with `searchInSubreddits == true`.
 *
 * Each subreddit's allocation is split roughly half between a normal browse
 * slot and rotated scoped-search slots. When only one slot is allocated, the
 * planner alternates browse vs. search across runs using [RotationState] so
 * neither mode is permanently starved; scoped queries also rotate round-robin.
 */
object RedditSlotPlanner {

    const val SLOT_BROWSE = RedditDiscoveryPolicy.SLOT_MENU_SUBREDDIT
    const val SLOT_SEARCH = RedditDiscoveryPolicy.SLOT_MENU_PAIRED

    /** Tunable mix: fraction of a multi-slot subreddit allocation used for browse. */
    const val BROWSE_SHARE = 0.5

    data class RotationState(
        val lastSearchIndexBySub: Map<String, Int> = emptyMap(),
        val lastModeSearchBySub: Map<String, Boolean> = emptyMap(),
    )

    data class ScopedSlot(
        val subreddit: String,
        val kind: String,
        val query: String,
        val label: String,
        val weight: Double,
    )

    data class ScopedPlan(
        val slots: List<ScopedSlot> = emptyList(),
        val nextRotation: RotationState = RotationState(),
        val effectiveQueriesBySub: Map<String, List<String>> = emptyMap(),
        val browseAllocationBySub: Map<String, Int> = emptyMap(),
        val searchAllocationBySub: Map<String, Int> = emptyMap(),
    )

    fun normalizeSub(value: String): String =
        RedditDiscoveryPolicy.normalizeSubreddit(value)

    fun effectiveScopedQueries(
        explicit: List<String>,
        topicQueries: List<String>,
    ): List<String> {
        val out = LinkedHashMap<String, String>()
        for (raw in explicit + topicQueries) {
            val clean = RedditDiscoveryPolicy.normalizeQuery(raw)
            if (clean.isEmpty() || !QueryMixPolicy.isRealQuery(clean)) continue
            val key = QueryHistoryCodec.normalizedKey(clean)
            if (key.isEmpty()) continue
            out.putIfAbsent(key, clean)
            if (out.size >= 15) break
        }
        return out.values.toList()
    }

    fun plan(
        menuSubreddits: List<RedditDiscoveryPolicy.MenuSubreddit>,
        menuTopics: List<RedditDiscoveryPolicy.MenuTopic>,
        quota: Int,
        maxQueries: Int,
        rotation: RotationState = RotationState(),
        recentHistoryEntries: Collection<QueryHistoryEntry> = emptyList(),
        nowMs: Long = 0L,
    ): ScopedPlan {
        val subs = menuSubreddits
            .mapNotNull { entry ->
                val clean = normalizeSub(entry.targetSubreddit)
                if (clean.isEmpty()) null else entry.copy(
                    targetSubreddit = clean,
                    weight = if (entry.weight.isFinite()) entry.weight.coerceIn(0.05, 1.0) else 0.5,
                )
            }
            .distinctBy { it.targetSubreddit }
        if (subs.isEmpty() || maxQueries <= 0) return ScopedPlan()
        // Cooldown awareness: scoped queries already dispatched within the menu
        // cooldown window are skipped instead of re-sent every Refeed.
        val cooledKeys = QueryHistoryCodec.activeMenuCooldownKeys(
            recentHistoryEntries,
            nowMs,
            QueryHistoryCodec.MENU_COOLDOWN_MS,
        )
        val topicQueries = menuTopics
            .filter { it.searchInSubreddits }
            .map { it.query }
            .filter { QueryHistoryCodec.normalizedKey(it) !in cooledKeys }
        val effectiveBySub = LinkedHashMap<String, List<String>>()
        for (sub in subs) {
            val freshExplicit = sub.subredditQueries.filter {
                QueryHistoryCodec.normalizedKey(it) !in cooledKeys
            }
            effectiveBySub[sub.targetSubreddit] = effectiveScopedQueries(
                explicit = freshExplicit,
                topicQueries = topicQueries,
            )
        }
        val totalWeight = subs.sumOf { it.weight }.coerceAtLeast(0.0001)
        val nextIndex = rotation.lastSearchIndexBySub.toMutableMap()
        val nextMode = rotation.lastModeSearchBySub.toMutableMap()
        val slots = ArrayList<ScopedSlot>()
        val browseAllocBySub = LinkedHashMap<String, Int>()
        val searchAllocBySub = LinkedHashMap<String, Int>()
        // Quota shapes how much room subreddit slots get inside maxQueries,
        // without ever exceeding the caller's plan cap.
        val quotaFactor: Double = when {
            quota <= 0 -> 1.0
            quota < 10 -> 0.5
            else -> 1.0
        }
        for (sub in subs) {
            val subName = sub.targetSubreddit
            val queries = effectiveBySub[subName].orEmpty()
            val weighted: Double = maxQueries * quotaFactor * (sub.weight / totalWeight)
            val allocation = floor(weighted).toInt().coerceIn(1, maxQueries)
            if (queries.isEmpty()) {
                browseAllocBySub[subName] = 1
                searchAllocBySub[subName] = 0
                nextMode[subName] = false
                slots += ScopedSlot(
                    subreddit = subName,
                    kind = SLOT_BROWSE,
                    query = "r/$subName",
                    label = sub.label.ifBlank { subName },
                    weight = sub.weight,
                )
                continue
            }
            if (allocation <= 1) {
                // One-slot allocation: alternate browse vs search per run.
                val previous = nextMode[subName]
                val useSearch = previous != null && !previous
                val startIdx = (nextIndex[subName] ?: 0).coerceAtLeast(0)
                if (useSearch) {
                    val picked = queries[startIdx % queries.size]
                    nextIndex[subName] = (startIdx + 1) % queries.size
                    browseAllocBySub[subName] = 0
                    searchAllocBySub[subName] = 1
                    slots += ScopedSlot(
                        subreddit = subName,
                        kind = SLOT_SEARCH,
                        query = picked,
                        label = sub.label.ifBlank { subName },
                        weight = sub.weight,
                    )
                } else {
                    browseAllocBySub[subName] = 1
                    searchAllocBySub[subName] = 0
                    slots += ScopedSlot(
                        subreddit = subName,
                        kind = SLOT_BROWSE,
                        query = "r/$subName",
                        label = sub.label.ifBlank { subName },
                        weight = sub.weight,
                    )
                }
                nextMode[subName] = useSearch
                continue
            }
            val browseAllocation = floor(allocation * BROWSE_SHARE).toInt().coerceAtLeast(1)
            val searchAllocation = (allocation - browseAllocation).coerceAtLeast(0)
            browseAllocBySub[subName] = browseAllocation
            searchAllocBySub[subName] = searchAllocation
            // One browse query slot represents the browse share (each browse
            // fetch yields several videos); scoped searches use distinct
            // rotated queries.
            slots += ScopedSlot(
                subreddit = subName,
                kind = SLOT_BROWSE,
                query = "r/$subName",
                label = sub.label.ifBlank { subName },
                weight = sub.weight,
            )
            val startIdx = (nextIndex[subName] ?: 0).coerceAtLeast(0)
            val take = minOf(searchAllocation, queries.size).coerceAtLeast(0)
            for (offset in 0 until take) {
                val picked = queries[(startIdx + offset) % queries.size]
                slots += ScopedSlot(
                    subreddit = subName,
                    kind = SLOT_SEARCH,
                    query = picked,
                    label = sub.label.ifBlank { subName },
                    weight = sub.weight,
                )
            }
            nextIndex[subName] = if (queries.isEmpty()) 0 else (startIdx + take) % queries.size
            nextMode[subName] = searchAllocation > 0
        }
        return ScopedPlan(
            slots = slots,
            nextRotation = RotationState(
                lastSearchIndexBySub = nextIndex,
                lastModeSearchBySub = nextMode,
            ),
            effectiveQueriesBySub = effectiveBySub,
            browseAllocationBySub = browseAllocBySub,
            searchAllocationBySub = searchAllocBySub,
        )
    }

    fun toQuery(slot: ScopedSlot): QueryMixPolicy.Query {
        val search = slot.kind == SLOT_SEARCH
        return QueryMixPolicy.Query(
            text = if (search) slot.query else slot.query,
            weight = slot.weight,
            reason = QueryMixPolicy.REASON_MENU,
            menuItem = slot.label,
            itemWeight = slot.weight,
            slotKind = slot.kind,
            targetSubreddit = "r/${slot.subreddit}",
            menuSubcategory = if (search) slot.query else "",
        )
    }
}
