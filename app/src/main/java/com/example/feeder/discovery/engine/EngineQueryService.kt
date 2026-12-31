package com.example.feeder.discovery.engine

import com.example.feeder.discovery.QueryHistoryCodec
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.random.Random

/**
 * Orchestrates dynamic query selection for each platform/round:
 *  - refreshes live suggestions + dictionary classification into topic memory,
 *  - builds layered candidates (exact + suggest + co-occurrence + safe facets),
 *  - rotates least-recently-used / unattempted queries fairly across eligible
 *    generic items (equal randomized split) and platform-scoped topics only.
 */
class EngineQueryService(
    private val suggest: SuggestClient = SuggestClient(),
    private val memory: TopicMemoryStore,
    private val rotation: QueryRotationStore,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {

    suspend fun queriesFor(
        plan: PlatformPlan,
        round: Int,
        count: Int = plan.queryBudget,
        attempted: Set<String>,
        formatMix: Double = 0.5,
        languageHints: List<String> = emptyList(),
        random: Random = Random(clockMs() + round * 31L + plan.source.hashCode()),
    ): List<EngineQuery> {
        if (count <= 0 || plan.source.equals("REDDIT", ignoreCase = true)) return emptyList()
        if (plan.openDiscovery) {
            return openQueries(plan, round, count, attempted, random)
        }
        val generic = plan.genericItems
        val scopedTopics = plan.explicitItems.filter { it.scopeKind == ScopeKind.SCOPED_TOPIC }
        if (generic.isEmpty() && scopedTopics.isEmpty()) return emptyList()

        // Enrich every searchable item concurrently (bounded per-call timeouts
        // inside SuggestClient). Failures degrade to cached/exact queries.
        val enriched = enrichItems(generic + scopedTopics, languageHints)

        // Split total query budget between generic topics and scoped topics
        // proportionally to their slot quotas so neither starves the other.
        val genBudget: Int
        val scopedBudget: Int
        when {
            scopedTopics.isEmpty() -> { genBudget = count; scopedBudget = 0 }
            generic.isEmpty() -> { genBudget = 0; scopedBudget = count }
            else -> {
                val totalSlots = (plan.genericQuota + plan.explicitQuota).coerceAtLeast(1)
                scopedBudget = (count.toDouble() * plan.explicitQuota / totalSlots)
                    .toInt().coerceIn(1, (count - 1).coerceAtLeast(1))
                genBudget = count - scopedBudget
            }
        }
        val out = ArrayList<EngineQuery>(count)
        if (genBudget > 0 && generic.isNotEmpty()) {
            val allocations = DiscoveryPlanner.balancedCounts(genBudget, generic.size, random)
            val ordered = generic.indices.shuffled(random)
            for ((pos, idx) in ordered.withIndex()) {
                val item = generic[idx]
                val want = allocations[idx]
                if (want <= 0) continue
                out += pickForItem(
                    item = item,
                    source = plan.source,
                    want = want,
                    origin = QueryOrigin.GENERIC_TOPIC,
                    enriched = enriched[item.id] ?: EnrichedItem(item, emptyList(), emptyList(), TopicClass.PROPER),
                    attempted = attempted,
                    formatMix = formatMix,
                    random = Random(random.nextInt() xor (round * 7919) xor pos),
                    round = round,
                )
            }
        }
        if (scopedBudget > 0 && scopedTopics.isNotEmpty()) {
            val allocations = DiscoveryPlanner.balancedCounts(scopedBudget, scopedTopics.size, random)
            val ordered = scopedTopics.indices.shuffled(random)
            for ((pos, idx) in ordered.withIndex()) {
                val item = scopedTopics[idx]
                val want = allocations[idx]
                if (want <= 0) continue
                out += pickForItem(
                    item = item,
                    source = plan.source,
                    want = want,
                    origin = QueryOrigin.SCOPED_TOPIC,
                    enriched = enriched[item.id] ?: EnrichedItem(item, emptyList(), emptyList(), TopicClass.PROPER),
                    attempted = attempted,
                    formatMix = formatMix,
                    random = Random(random.nextInt() xor (round * 104729) xor pos),
                    round = round,
                )
            }
        }
        // Fair interleave so ordering does not systematically favor one item.
        return interleaveByMenuItem(out, random).take(count)
    }

    private data class EnrichedItem(
        val item: DiscoveryMenuItem,
        val suggestions: List<String>,
        val terms: List<String>,
        val topicClass: TopicClass,
    )

    private suspend fun enrichItems(
        items: List<DiscoveryMenuItem>,
        languageHints: List<String>,
    ): Map<String, EnrichedItem> = coroutineScope {
        items.map { item ->
            async {
                val topic = item.topic.trim()
                val snapshot = memory.snapshot(topic)
                val hl = languageHints.firstOrNull { it.isNotBlank() }
                    ?.substringBefore('-')?.lowercase()
                    ?: "en"
                var commonWord = snapshot.commonWord
                val needsProbe = commonWord == null &&
                    TopicClassifier.heuristic(topic) == TopicClass.UNKNOWN &&
                    memory.needsDictionaryProbe(topic)
                var suggestions = snapshot.suggestions
                val needsSuggest = memory.needsSuggestions(topic)
                // Run the dictionary probe and live suggestions concurrently;
                // suggestions are selected/filtered by the resulting topic class.
                val probeDeferred = if (needsProbe) {
                    async {
                        try {
                            suggest.dictionaryCommon(topic)
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            null
                        }
                    }
                } else null
                val suggestDeferred = if (needsSuggest) {
                    async {
                        try {
                            suggest.fetch(topic, hl)
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            SuggestClient.SuggestionBundle()
                        }
                    }
                } else null
                if (probeDeferred != null) {
                    val probed = probeDeferred.await()
                    memory.recordDictionaryProbe(topic, probed)
                    if (probed != null) commonWord = probed
                }
                val topicClass = TopicClassifier.classify(topic, commonWord)
                if (suggestDeferred != null) {
                    val bundle = suggestDeferred.await()
                    val selected = suggest.selectForClass(bundle, topicClass)
                    memory.recordSuggestions(topic, selected)
                    suggestions = selected
                }
                val latest = memory.snapshot(topic)
                item.id to EnrichedItem(
                    item = item,
                    suggestions = suggestions.ifEmpty { latest.suggestions },
                    terms = latest.terms,
                    topicClass = topicClass,
                )
            }
        }.awaitAll().toMap()
    }

    private fun pickForItem(
        item: DiscoveryMenuItem,
        source: String,
        want: Int,
        origin: QueryOrigin,
        enriched: EnrichedItem,
        attempted: Set<String>,
        formatMix: Double,
        random: Random,
        round: Int,
    ): List<EngineQuery> {
        val topic = item.topic.trim()
        val candidates = DynamicQueryEngine.candidates(
            topic = topic,
            platform = source,
            topicClass = enriched.topicClass,
            suggestions = enriched.suggestions,
            memoryTerms = enriched.terms,
            formatMix = formatMix,
        )
        if (candidates.isEmpty()) return emptyList()
        val baseOrdered = DynamicQueryEngine.orderCandidates(candidates, random)
        val ordered = if (source in setOf("TIKTOK", "INSTAGRAM", "X")) {
            // Short-form platforms favor crisp 1-3 word searches over long
            // academic/filler phrases; exact stays first.
            baseOrdered.sortedWith(
                compareBy<QueryCandidate> { if (it.origin == "exact") 0 else 1 }
                    .thenBy { c ->
                        val words = c.text.trim().split(Regex("\\s+")).size
                        if (words > 3) 1 else 0
                    }
                    .thenBy { c -> if (c.text.length > 34) 1 else 0 },
            )
        } else baseOrdered
        val now = clockMs()
        val score = ordered.mapIndexed { idx, c ->
            val key = QueryRotationStore.key(source, item.id, c.text)
            val last = rotation.lastUsed(key)
            val attemptedKey = QueryHistoryCodec.normalizedKey(c.text)
            Triple(c, last, attemptedKey)
        }
        // Priority: never-used + unattempted → not-attempted oldest → all oldest.
        val fresh = score.filter { (_, last, attemptedKey) ->
            last == 0L && attemptedKey !in attempted
        }
        val oldestUnattempted = score.filter { (_, last, attemptedKey) ->
            last > 0L && attemptedKey !in attempted
        }.sortedBy { it.second }
        val fallbackOldest = score.filter { (_, _, attemptedKey) ->
            attemptedKey in attempted
        }.sortedBy { it.second }
        val chosen = ArrayList<EngineQuery>(want)
        val pickedKeys = HashSet<String>()
        for (bucket in listOf(fresh, oldestUnattempted, fallbackOldest)) {
            for ((c, _, _) in bucket) {
                if (chosen.size >= want) break
                val k = c.text.lowercase()
                if (!pickedKeys.add(k)) continue
                chosen += EngineQuery(
                    source = source,
                    text = c.text,
                    menuItemId = item.id,
                    menuItemLabel = item.label,
                    origin = origin,
                    targetHandle = item.targetHandle,
                    round = round,
                )
                if (chosen.size >= want) break
            }
            if (chosen.size >= want) break
        }
        // Guarantee at least the exact topic when nothing else exists.
        if (chosen.isEmpty() && candidates.isNotEmpty()) {
            val first = candidates.first()
            chosen += EngineQuery(
                source = source,
                text = first.text,
                menuItemId = item.id,
                menuItemLabel = item.label,
                origin = origin,
                targetHandle = item.targetHandle,
                round = round,
            )
        }
        // Refresh LRU timestamp for chosen queries? Caller marks after dispatch.
        return chosen
    }

    private fun openQueries(
        plan: PlatformPlan,
        round: Int,
        count: Int,
        attempted: Set<String>,
        random: Random,
    ): List<EngineQuery> {
        val out = ArrayList<EngineQuery>(count)
        val items = plan.genericItems
        if (items.isEmpty()) return emptyList()
        val allocations = DiscoveryPlanner.balancedCounts(count, items.size, random)
        val order = items.indices.shuffled(random)
        val used = HashSet<String>()
        for ((pos, idx) in order.withIndex()) {
            val item = items[idx]
            val want = allocations[idx]
            if (want <= 0) continue
            val candidates = DynamicQueryEngine.candidates(
                topic = item.topic,
                platform = plan.source,
                topicClass = TopicClassifier.classify(item.topic, dictionaryCommon = true),
                formatMix = 0.5,
            )
            val pool = DynamicQueryEngine.orderCandidates(candidates, Random(random.nextInt() xor (round * 131)))
            val fresh = pool.filterNot { it.text.lowercase() in attempted || it.text.lowercase() in used }
            val chosen = (fresh + pool).distinctBy { it.text.lowercase() }.take(want)
            for (c in chosen) {
                used += c.text.lowercase()
                out += EngineQuery(
                    source = plan.source,
                    text = c.text,
                    menuItemId = item.id,
                    menuItemLabel = item.label,
                    origin = QueryOrigin.OPEN_DISCOVERY,
                    round = round,
                )
            }
        }
        return out
    }

    private fun interleaveByMenuItem(queries: List<EngineQuery>, random: Random): List<EngineQuery> {
        if (queries.size <= 1) return queries
        val buckets = LinkedHashMap<String, ArrayDeque<EngineQuery>>()
        for (q in queries) {
            buckets.getOrPut(q.menuItemId) { ArrayDeque() }.addLast(q)
        }
        val order = buckets.keys.shuffled(random)
        val out = ArrayList<EngineQuery>(queries.size)
        while (out.size < queries.size) {
            var progressed = false
            for (key in order) {
                val q = buckets.getValue(key)
                if (q.isNotEmpty()) {
                    out += q.removeFirst()
                    progressed = true
                }
            }
            if (!progressed) break
        }
        return out
    }

    fun markDispatched(queries: List<EngineQuery>, nowMs: Long = clockMs()) {
        if (queries.isEmpty()) return
        rotation.markUsed(
            queries.map { QueryRotationStore.key(it.source, it.menuItemId, it.text) },
            nowMs,
        )
    }
}
