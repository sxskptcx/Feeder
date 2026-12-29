package com.example.feeder.discovery

import com.example.feeder.language.LanguagePolicy
import com.example.feeder.storage.TimeRange
import kotlin.random.Random

/**
 * Pure-JVM per-source fetch plan: stratified keyword selection, native
 * platform parameter mapping (YouTube duration/sort/language), request caps,
 * over-fetch target and deadline.
 *
 * Queries are NEVER mangled with filler words ("niche", "popular",
 * "documentary") on platforms without native parameters. Bare menu keywords
 * (when present in the slice) are placed first so every platform searches the
 * user's exact topic directly.
 */
object SourceFetchPlanPolicy {

    /**
     * Single source of truth for the fixed 100-slot discovery pool.
     * YouTube and Reddit lead (31/30); TikTok/Instagram/X get 13 each
     * (matching X's realistic query-only video yield).
     */
    val FIXED_QUOTAS: Map<String, Int> = linkedMapOf(
        "YOUTUBE" to 31,
        "REDDIT" to 30,
        "X" to 13,
        "INSTAGRAM" to 13,
        "TIKTOK" to 13,
    )

    data class EndpointCapabilities(
        val supportsDurationParam: Boolean = false,
        val supportsSortParam: Boolean = false,
        val supportsLanguageParam: Boolean = false,
        val requestCap: Int = 8,
        val overFetchFactor: Int = 3,
        val deadlineMs: Long = FetchBudgetPolicy.SOURCE_DEADLINE_MS,
    )

    data class FetchDials(
        val formatMix: Double = 0.5,
        val popularityMix: Double = 0.5,
        val allowedLanguages: List<String> = emptyList(),
        val timeRange: TimeRange = TimeRange.YEAR,
        /** Epoch ms cutoff computed by the worker; 0 = not supplied. */
        val timeRangeCutoffMs: Long = 0L,
    )

    data class SourceFetchPlan(
        val source: String,
        val quota: Int,
        val overFetchTarget: Int,
        val requestCap: Int,
        val deadlineMs: Long,
        val queries: List<QueryMixPolicy.Query>,
        /** Native platform request params (duration, sort, hl). */
        val params: Map<String, String>,
        val queryModifiersApplied: Boolean = false,
        val reasonCounts: Map<String, Int>,
        /** Epoch ms cutoff; items older than this are excluded client-side. */
        val cutoffEpochMs: Long = 0L,
        /** Updated Reddit scoped-query rotation to persist after this plan. */
        val redditNextRotation: RedditSlotPlanner.RotationState? = null,
    )

    /**
     * Live-probed InnerTube WEB Search upload-date filter tokens (connected
     * test device, 2026-12-21). Do NOT use the removed Last-hour token here; the Time
     * Dial starts at Day.
     */
    fun youtubeUploadDateToken(range: TimeRange): String? = when (range) {
        TimeRange.DAY -> "EgIIAg=="   // Today
        TimeRange.WEEK -> "EgIIAw=="  // This week
        TimeRange.MONTH -> "EgIIBA==" // This month
        TimeRange.YEAR -> "EgIIBQ=="  // This year
        TimeRange.ALL -> null         // no upload-date restriction
    }

    private const val MAX_OVERFETCH = 180

    private val WHITESPACE = Regex("\\s+")

    private val SHORT_FORM_SOURCES = setOf("TIKTOK", "INSTAGRAM", "X")
    private val LONG_ONLY_SUFFIXES = setOf("documentary", "full", "breakdown", "history", "tutorial", "guide")
    private val CRISP_SUFFIX_WORDS = LONG_ONLY_SUFFIXES + setOf(
        "shorts", "clips", "highlights", "moments", "edit", "compilation",
        "gameplay", "review", "reaction", "mods", "challenge",
    )

    fun capabilitiesFor(source: String): EndpointCapabilities = when (source.uppercase()) {
        "YOUTUBE" -> EndpointCapabilities(
            supportsDurationParam = true,
            supportsSortParam = true,
            supportsLanguageParam = true,
            requestCap = 8,
            overFetchFactor = 3,
            deadlineMs = FetchBudgetPolicy.sourceDeadlineMs("YOUTUBE"),
        )
        "REDDIT" -> EndpointCapabilities(
            supportsLanguageParam = true,
            requestCap = 5,
            overFetchFactor = 3,
            deadlineMs = FetchBudgetPolicy.sourceDeadlineMs("REDDIT"),
        )
        "X" -> EndpointCapabilities(
            supportsLanguageParam = true,
            requestCap = 10,
            overFetchFactor = 3,
            deadlineMs = FetchBudgetPolicy.sourceDeadlineMs("X"),
        )
        "INSTAGRAM" -> EndpointCapabilities(
            supportsLanguageParam = true,
            requestCap = 6,
            overFetchFactor = 4,
            deadlineMs = FetchBudgetPolicy.sourceDeadlineMs("INSTAGRAM"),
        )
        "TIKTOK" -> EndpointCapabilities(
            supportsLanguageParam = true,
            requestCap = 6,
            overFetchFactor = 3,
            deadlineMs = FetchBudgetPolicy.sourceDeadlineMs("TIKTOK"),
        )
        else -> EndpointCapabilities(
            supportsLanguageParam = true,
            requestCap = 6,
            overFetchFactor = 3,
            deadlineMs = FetchBudgetPolicy.sourceDeadlineMs(source),
        )
    }

    /** Native YouTube duration hint from the format dial. */
    fun durationFor(formatMix: Double): String = when {
        !formatMix.isFinite() -> "any"
        formatMix <= 0.35 -> "short"
        formatMix >= 0.65 -> "long"
        else -> "any"
    }

    /** Native sort ordering from the popularity dial. */
    fun sortFor(popularityMix: Double): String = when {
        !popularityMix.isFinite() -> "relevance"
        popularityMix >= 0.65 -> "view_count"
        popularityMix <= 0.35 -> "upload_date"
        else -> "relevance"
    }

    fun languageHintFor(allowedLanguages: Collection<String>): String? =
        allowedLanguages.asSequence()
            .map { it.trim().lowercase() }
            .firstOrNull { it.isNotEmpty() }

    fun plan(
        source: String,
        quota: Int,
        queries: List<QueryMixPolicy.Query>,
        dials: FetchDials = FetchDials(),
        capabilities: EndpointCapabilities = capabilitiesFor(source),
        random: Random = Random.Default,
        attemptedQueries: Collection<String> = emptySet(),
        menuSubreddits: List<RedditDiscoveryPolicy.MenuSubreddit> = emptyList(),
        menuTopics: List<RedditDiscoveryPolicy.MenuTopic> = emptyList(),
        redditRotation: RedditSlotPlanner.RotationState = RedditSlotPlanner.RotationState(),
    ): SourceFetchPlan {
        val safeQuota = quota.coerceAtLeast(0)
        val format = if (dials.formatMix.isFinite()) dials.formatMix.coerceIn(0.0, 1.0) else 0.5
        val popularity = if (dials.popularityMix.isFinite()) {
            dials.popularityMix.coerceIn(0.0, 1.0)
        } else {
            0.5
        }
        val allowed = dials.allowedLanguages
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }

        val sourceUpper = source.uppercase()
        val languageEligible = queries.filter { query ->
            query.text.isNotBlank() &&
                (allowed.isEmpty() || LanguagePolicy.allowsText(query.text, allowed))
        }
        // On short-form/social platforms (TikTok, Instagram, X), avoid sending
        // format-modified combos like "Minecraft documentary" or "coffee clips"
        // so bare/crisp entity queries stay clean unless the user's own menu
        // item contains that word or nothing else is available.
        val eligible = if (sourceUpper in SHORT_FORM_SOURCES) {
            val crisp = languageEligible.filter { q ->
                if (q.text.equals(q.menuItem, ignoreCase = true) && q.menuItem.isNotBlank()) {
                    true
                } else {
                    val itemLower = q.menuItem.lowercase()
                    if (q.reason == QueryMixPolicy.REASON_MENU && q.menuItem.isNotBlank()) {
                        val lastWord = q.text.trim().substringAfterLast(' ', "").lowercase()
                        lastWord !in LONG_ONLY_SUFFIXES || itemLower.contains(lastWord)
                    } else {
                        val words = q.text.trim().split(' ').filter { it.isNotBlank() }
                        if (words.size <= 1) {
                            true
                        } else {
                            val lastWord = words.last().lowercase()
                            lastWord !in CRISP_SUFFIX_WORDS || itemLower.contains(lastWord)
                        }
                    }
                }
            }
            crisp.ifEmpty { languageEligible }
        } else {
            languageEligible
        }
        // Cross-round freshness: within one discovery run, Rounds 2+ must
        // advance through untried pool entries instead of replaying sparse or
        // failing Round-1 queries. Only wrap/reuse after fresh entries are
        // genuinely exhausted.
        val attempted = attemptedQueries
            .map { it.trim().replace(WHITESPACE, " ").lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
        val fresh = if (attempted.isEmpty()) {
            eligible
        } else {
            eligible.filter { it.text.trim().replace(WHITESPACE, " ").lowercase() !in attempted }
        }
        val selectionPool = fresh.ifEmpty { eligible }
        val distinctMenuItems = selectionPool
            .asSequence()
            .filter { it.reason == QueryMixPolicy.REASON_MENU && it.menuItem.isNotBlank() }
            .map { it.menuItem.lowercase() }
            .distinct()
            .count()
        val effectiveCap = maxOf(
            capabilities.requestCap.coerceAtLeast(0),
            minOf(if (sourceUpper == "REDDIT") 6 else 10, distinctMenuItems),
        )
        val queryCount = minOf(
            effectiveCap,
            maxOf(1, safeQuota),
        )
        val sampled = if (safeQuota <= 0 || queryCount <= 0 || selectionPool.isEmpty()) {
            emptyList()
        } else {
            QuerySamplingPolicy.sampleStratified(selectionPool, queryCount, random)
        }
        // Guarantee that bare menu keywords (e.g. "Minecraft") for the menu
        // items present in this slice are included and searched FIRST, rather
        // than relying on random chance to draw the bare term.
        val withBareGuaranteed = if (sampled.isEmpty()) {
            emptyList()
        } else {
            val bareByItem = selectionPool
                .filter {
                    it.reason == QueryMixPolicy.REASON_MENU &&
                        it.menuItem.isNotBlank() &&
                        it.text.equals(it.menuItem, ignoreCase = true)
                }
                .associateBy { it.menuItem.lowercase() }
            val result = sampled.toMutableList()
            val presentTexts = result.mapTo(HashSet()) { it.text.lowercase() }
            val menuItemsInSlice = result
                .filter { it.reason == QueryMixPolicy.REASON_MENU && it.menuItem.isNotBlank() }
                .sortedByDescending { it.itemWeight }
                .map { it.menuItem.lowercase() }
                .distinct()
            for (itemKey in menuItemsInSlice) {
                val bare = bareByItem[itemKey] ?: continue
                if (bare.text.lowercase() in presentTexts) continue
                val replaceIdx = result.indexOfLast {
                    it.reason == QueryMixPolicy.REASON_MENU &&
                        it.menuItem.equals(bare.menuItem, ignoreCase = true)
                }
                if (replaceIdx >= 0) {
                    presentTexts.remove(result[replaceIdx].text.lowercase())
                    result[replaceIdx] = bare
                    presentTexts.add(bare.text.lowercase())
                }
            }
            result
        }
        val orderedSampled = withBareGuaranteed.sortedWith(
            compareByDescending<QueryMixPolicy.Query> {
                it.reason == QueryMixPolicy.REASON_MENU &&
                    it.menuItem.isNotBlank() &&
                    it.text.equals(it.menuItem, ignoreCase = true)
            }.thenByDescending { it.weight },
        )
        val scopedPlan = if (sourceUpper == "REDDIT" && menuSubreddits.isNotEmpty()) {
            RedditSlotPlanner.plan(
                menuSubreddits = menuSubreddits,
                menuTopics = menuTopics,
                quota = safeQuota,
                maxQueries = maxOf(effectiveCap, 6).coerceAtMost(8),
                rotation = redditRotation,
            )
        } else {
            RedditSlotPlanner.ScopedPlan()
        }
        // Overlapping scoped work dedupe: when a topic also opts into
        // `searchInSubreddits` and that same query is already covered by a
        // user subreddit (explicit chip or topic injection), do not also emit
        // a redundant standalone global search slot for it in the same Refeed.
        val scopedSearchKeys = scopedPlan.slots
            .filter { it.kind == RedditSlotPlanner.SLOT_SEARCH }
            .mapTo(HashSet()) { QueryHistoryCodec.normalizedKey(it.query) }
        val coveredTopicKeys = if (scopedSearchKeys.isEmpty()) {
            emptySet()
        } else {
            menuTopics.asSequence()
                .filter { it.searchInSubreddits }
                .map { QueryHistoryCodec.normalizedKey(it.query) }
                .filter { it in scopedSearchKeys }
                .toSet()
        }
        // Menu-topic queries already enter through the routed mix now; adding a
        // separate standalone global topic slot here would re-run the same bare
        // query on Reddit every Refeed regardless of platform rotation. Scoped
        // subreddit searches are still supplied by RedditSlotPlanner above.
        val pairing = RedditDiscoveryPolicy.MenuPairingPlan()
        val plannedQueries = if (sourceUpper == "REDDIT") {
            // Subreddit matching is per menu item. Preserve the comfort-driven
            // menu/free counts, but replace duplicate same-item menu queries
            // with bare queries for missing active menu items so a multi-item
            // Menu splits subreddits fairly across items (not only item #1).
            val result = orderedSampled.toMutableList()
            val menuIndices = result.indices.filter {
                result[it].reason == QueryMixPolicy.REASON_MENU &&
                    result[it].menuItem.isNotBlank()
            }
            val presentItems = menuIndices.mapTo(HashSet()) {
                result[it].menuItem.lowercase()
            }
            val bareByItem = selectionPool.asSequence()
                .filter {
                    it.reason == QueryMixPolicy.REASON_MENU &&
                        it.menuItem.isNotBlank() &&
                        it.text.equals(it.menuItem, ignoreCase = true)
                }
                .sortedByDescending { it.itemWeight }
                .distinctBy { it.menuItem.lowercase() }
                .toList()
            for (bare in bareByItem) {
                val key = bare.menuItem.lowercase()
                if (key in presentItems) continue
                if (presentItems.size >= result.size) break
                // Prefer replacing a duplicate same-item menu query; if every
                // menu item is already unique, replace a free-slot query ONLY
                // when at least one menu query is present (comfort > 0).
                val replaceIdx = result.indices.lastOrNull { idx ->
                    result[idx].reason == QueryMixPolicy.REASON_MENU &&
                        result[idx].menuItem.isNotBlank() &&
                        result.count {
                            it.reason == QueryMixPolicy.REASON_MENU &&
                                it.menuItem.equals(result[idx].menuItem, ignoreCase = true)
                        } > 1
                } ?: if (presentItems.isNotEmpty()) {
                    result.indices.lastOrNull { idx ->
                        result[idx].reason != QueryMixPolicy.REASON_MENU
                    }
                } else {
                    null
                } ?: continue
                result[replaceIdx] = bare
                presentItems += key
            }
            if (scopedPlan.slots.isNotEmpty() || pairing.all.isNotEmpty()) {
                // Scoped subreddit slots (mixed browse + rotated scoped
                // searches) come first, then one standalone topic, then
                // sampled free/random queries so random discovery keeps
                // running alongside explicit menu slots.
                val scopedSlots = scopedPlan.slots.map { RedditSlotPlanner.toQuery(it) }
                val maxPlanQueries = maxOf(
                    effectiveCap + scopedSlots.size + pairing.all.size,
                    6,
                ).coerceAtMost(8)
                val merged = ArrayList<QueryMixPolicy.Query>(maxPlanQueries)
                fun keyOf(q: QueryMixPolicy.Query) =
                    "${RedditDiscoveryPolicy.slotKindOf(q)}|" +
                        "${RedditDiscoveryPolicy.normalizeSubreddit(q.targetSubreddit)}|" +
                        QueryHistoryCodec.normalizedKey(q.text)
                val usedKeys = HashSet<String>()
                fun offer(q: QueryMixPolicy.Query): Boolean {
                    if (merged.size >= maxPlanQueries) return false
                    if (!usedKeys.add(keyOf(q))) return false
                    merged += q
                    return true
                }
                scopedSlots.forEach(::offer)
                pairing.standaloneSubreddits.forEach(::offer)
                pairing.standaloneTopics.forEach(::offer)
                for (q in result) {
                    if (merged.size >= maxPlanQueries) break
                    if (q.reason == QueryMixPolicy.REASON_MENU &&
                        QueryHistoryCodec.normalizedKey(q.text) in coveredTopicKeys
                    ) {
                        // Already searched inside the user's subreddit(s) this Refeed.
                        continue
                    }
                    val normalized = if (RedditDiscoveryPolicy.slotKindOf(q) == RedditDiscoveryPolicy.SLOT_MENU_TOPIC) {
                        q.copy(slotKind = RedditDiscoveryPolicy.SLOT_MENU_TOPIC)
                    } else {
                        q.copy(slotKind = RedditDiscoveryPolicy.SLOT_RANDOM)
                    }
                    offer(normalized)
                }
                // Always keep at least one free/random seed when the mix has
                // one: it lets Reddit expand random-slot browse and top up the
                // remaining quota after scoped/menu searches.
                if (merged.none { RedditDiscoveryPolicy.slotKindOf(it) == RedditDiscoveryPolicy.SLOT_RANDOM }) {
                    val freeSeed = result.firstOrNull { it.reason != QueryMixPolicy.REASON_MENU }
                        ?: selectionPool.firstOrNull { it.reason != QueryMixPolicy.REASON_MENU }
                    if (freeSeed != null) {
                        val normalized = freeSeed.copy(slotKind = RedditDiscoveryPolicy.SLOT_RANDOM)
                        if (merged.size >= maxPlanQueries && merged.isNotEmpty()) {
                            val removeAt = merged.indexOfLast {
                                it.reason == QueryMixPolicy.REASON_MENU &&
                                    it.slotKind != RedditDiscoveryPolicy.SLOT_MENU_PAIRED &&
                                    it.slotKind != RedditDiscoveryPolicy.SLOT_MENU_SUBREDDIT
                            }.takeIf { it >= 0 } ?: merged.lastIndex
                            merged.removeAt(removeAt)
                            usedKeys.clear()
                            merged.forEach { usedKeys += keyOf(it) }
                        }
                        offer(normalized)
                    }
                }
                merged
            } else {
                result
            }
        } else {
            orderedSampled
        }

        val params = LinkedHashMap<String, String>()
        if (capabilities.supportsDurationParam) {
            params["duration"] = durationFor(format)
            youtubeUploadDateToken(dials.timeRange)?.let { params["uploadDate"] = it }
        }
        if (capabilities.supportsSortParam) {
            params["sort"] = sortFor(popularity)
        }
        if (capabilities.supportsLanguageParam) {
            LanguagePolicy.localeFor(allowed)?.let { locale ->
                params["hl"] = locale.hl
                params["gl"] = locale.gl
                params["mkt"] = locale.mkt
                params["vl"] = locale.yahooVl
            }
        }
        val overFetch = (safeQuota.toLong() * capabilities.overFetchFactor.coerceAtLeast(1))
            .coerceAtMost(MAX_OVERFETCH.toLong())
            .toInt()
        // Final intra-plan guard: a multi-slot fetch round must never dispatch
        // the same query text twice even if a sampler/replacement path changed.
        // Reddit menu-pairing slots are keyed by slot kind + target too (the
        // same user topic can be paired with a subreddit and also searched
        // standalone), while every random/free slot keeps unique query text.
        val uniqueQueries = if (sourceUpper == "REDDIT") {
            plannedQueries.distinctBy {
                "${RedditDiscoveryPolicy.slotKindOf(it)}|" +
                    "${RedditDiscoveryPolicy.normalizeSubreddit(it.targetSubreddit)}|" +
                    QueryHistoryCodec.normalizedKey(it.text)
            }
        } else {
            plannedQueries.distinctBy { QueryHistoryCodec.normalizedKey(it.text) }
        }
        return SourceFetchPlan(
            source = source.uppercase(),
            quota = safeQuota,
            overFetchTarget = overFetch,
            requestCap = capabilities.requestCap,
            deadlineMs = capabilities.deadlineMs.coerceIn(1_000L, FetchBudgetPolicy.HARD_DEADLINE_MS),
            queries = uniqueQueries,
            params = params,
            queryModifiersApplied = false,
            reasonCounts = QuerySamplingPolicy.reasonCounts(uniqueQueries),
            cutoffEpochMs = dials.timeRangeCutoffMs.coerceAtLeast(0L),
            redditNextRotation = if (sourceUpper == "REDDIT") scopedPlan.nextRotation else null,
        )
    }
}
