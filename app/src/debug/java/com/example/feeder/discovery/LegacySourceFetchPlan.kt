package com.example.feeder.discovery

import com.example.feeder.discovery.SourceFetchPlanPolicy.EndpointCapabilities
import com.example.feeder.discovery.SourceFetchPlanPolicy.FetchDials
import com.example.feeder.discovery.SourceFetchPlanPolicy.SourceFetchPlan
import com.example.feeder.graph.EntityQueryGuards
import com.example.feeder.language.LanguagePolicy
import kotlin.random.Random

    private const val MAX_OVERFETCH = 180
    private const val MAX_X_QUERIES = 14
    private const val MAX_EXPANSION_MENU_QUERIES = 18

    private val WHITESPACE = Regex("\\s+")

    private val SHORT_FORM_SOURCES = setOf("TIKTOK", "INSTAGRAM", "X")
    private val LONG_ONLY_SUFFIXES = setOf("documentary", "full", "breakdown", "history", "tutorial", "guide")
    private val CRISP_SUFFIX_WORDS = LONG_ONLY_SUFFIXES + setOf(
        "shorts", "clips", "highlights", "moments", "edit", "compilation",
        "gameplay", "review", "reaction", "mods", "challenge",
    )

    /**
     * Quota-fill topic modifiers beyond the strict category list. Coherent for
     * gaming topics (e.g. Fortnite gameplay/clips/highlights/funny/tournament/
     * guide/edits) without inventing sentences or filler prefixes.
     */
    private val GAMING_SHORTFALL_MODIFIERS = listOf(
        "gameplay", "clips", "highlights", "funny", "tournament", "guide",
        "edits", "montage", "moments", "shorts", "tips", "tricks", "compilation",
        "challenge", "speedrun", "build", "reaction", "lore",
    )


    private fun cleanText(raw: String): String =
        raw.trim().replace(WHITESPACE, " ").take(QueryMixPolicy.MAX_QUERY_CHARS).trim()

    /** User-entered menu topic text/combos are proper nouns, not generated junk. */
    private fun isMenuOwnedQuery(text: String, menuItem: String): Boolean =
        menuItem.isNotBlank() && text.startsWith(menuItem.trim(), ignoreCase = true)

    private fun queryAllowed(
        text: String,
        allowedLanguages: List<String>,
        blocked: List<String>,
        tombstones: MenuTopicTombstones,
        menuItem: String = "",
    ): Boolean {
        if (text.isBlank() || !QueryMixPolicy.isRealQuery(text)) return false
        if (!EntityQueryGuards.screenGeneratedQuery(
                text,
                allowedLanguages,
                menuOwned = isMenuOwnedQuery(text, menuItem),
            )
        ) return false
        if (allowedLanguages.isNotEmpty() && !LanguagePolicy.allowsText(text, allowedLanguages)) return false
        val lower = text.lowercase()
        if (blocked.any { lower.contains(it) }) return false
        if (tombstones.matchesQuery(text)) return false
        return true
    }

    private fun buildMenuExpansionGroups(
        menuTopics: List<RedditDiscoveryPolicy.MenuTopic>,
        allowedLanguages: List<String>,
        blocked: List<String>,
        tombstones: MenuTopicTombstones,
        random: Random,
        weight: Double,
        perItemLimit: Int = 32,
    ): Map<String, List<QueryMixPolicy.Query>> {
        if (menuTopics.isEmpty() || perItemLimit <= 0 || weight <= 0.0) return emptyMap()
        val out = LinkedHashMap<String, MutableList<QueryMixPolicy.Query>>()
        val seenKeys = HashSet<String>()
        for (topic in menuTopics) {
            val base = cleanText(topic.query)
            if (base.isEmpty()) continue
            if (tombstones.matchesTopic(topic.menuItem) || tombstones.matchesTopic(base)) continue
            val label = topic.menuItem.ifBlank { base }
            val groupKey = MenuBalancePolicy.normalizedKey(label).ifEmpty { base.lowercase() }
            val group = out.getOrPut(groupKey) { ArrayList() }
            fun add(text: String) {
                if (group.size >= perItemLimit) return
                val clean = cleanText(text)
                if (!queryAllowed(clean, allowedLanguages, blocked, tombstones, menuItem = label)) return
                val key = QueryHistoryCodec.normalizedKey(clean)
                if (key.isEmpty() || !seenKeys.add(key)) return
                group += QueryMixPolicy.Query(
                    text = clean,
                    weight = weight,
                    reason = QueryMixPolicy.REASON_MENU,
                    menuItem = label,
                    itemWeight = 1.0,
                    menuSubcategory = topic.subcategory,
                    provenance = QueryMixPolicy.QueryProvenance(
                        source = QueryMixPolicy.QueryProvenance.MENU,
                    ),
                )
            }
            add(base)
            val words = base.split(' ').count { it.isNotBlank() }
            if (words <= 3) {
                val canonical = TopicSuffixPolicy.resolveCategory(topic.category, base)
                val suffixes = LinkedHashSet<String>()
                suffixes += TopicSuffixPolicy.suffixesFor(topic.category, base)
                suffixes += TopicSuffixPolicy.UNIVERSAL_SUFFIXES
                if (canonical == "Gaming") suffixes += GAMING_SHORTFALL_MODIFIERS
                for (suffix in suffixes.shuffled(random)) {
                    if (group.size >= perItemLimit) break
                    val suffixWords = suffix.split(' ').count { it.isNotBlank() }
                    if (words + suffixWords > 4) continue
                    if (base.contains(suffix, ignoreCase = true)) continue
                    add("$base $suffix")
                }
            }
        }
        return out
    }


fun SourceFetchPlanPolicy.plan(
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
        recentHistoryEntries: Collection<QueryHistoryEntry> = emptyList(),
        nowMs: Long = 0L,
        /** Full platform target quota (defaults to deficit [quota]). */
        targetQuota: Int = quota,
        /** Worker under-quota mode: expand topic variants/related/free queries. */
        shortfallExpansion: Boolean = false,
        /** Related graph neighbor queries for the active menu entity. */
        relatedQueries: List<QueryMixPolicy.Query> = emptyList(),
        blacklist: Collection<String> = emptyList(),
        tombstones: MenuTopicTombstones = MenuTopicTombstones.EMPTY,
        round: Int = 1,
    ): SourceFetchPlan {
        val safeQuota = quota.coerceAtLeast(0)
        val safeTarget = targetQuota.coerceAtLeast(safeQuota)
        val format = if (dials.formatMix.isFinite()) dials.formatMix.coerceIn(0.0, 1.0) else 0.5
        val popularity = if (dials.popularityMix.isFinite()) {
            dials.popularityMix.coerceIn(0.0, 1.0)
        } else {
            0.5
        }
        val allowed = dials.allowedLanguages
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
        val blocked = blacklist.map { it.trim().lowercase() }.filter { it.isNotEmpty() }

        val sourceUpper = source.uppercase()
        val platformQueries = if (sourceUpper == "REDDIT") {
            queries
        } else {
            queries.mapNotNull { query ->
                val normalized = PlatformQueryHygiene.normalizeForSource(sourceUpper, query.text)
                if (normalized.isBlank()) null else query.copy(text = normalized)
            }
        }
        val languageScreened = platformQueries.filter { query ->
            val menuLabel = if (query.reason == QueryMixPolicy.REASON_MENU) query.menuItem else ""
            val normalizedMenuLabel = PlatformQueryHygiene.normalizeForSource(sourceUpper, menuLabel)
            EntityQueryGuards.screenGeneratedQuery(
                query.text,
                allowed,
                menuOwned = menuLabel.isNotBlank() &&
                    isMenuOwnedQuery(query.text, normalizedMenuLabel),
            )
        }
        val languageEligible = languageScreened.filter { query ->
            query.text.isNotBlank() &&
                (allowed.isEmpty() || LanguagePolicy.allowsText(query.text, allowed))
        }
        fun isCrispForShortForm(q: QueryMixPolicy.Query): Boolean {
            if (q.text.equals(q.menuItem, ignoreCase = true) && q.menuItem.isNotBlank()) {
                return true
            }
            val itemLower = q.menuItem.lowercase()
            if (q.reason == QueryMixPolicy.REASON_MENU && q.menuItem.isNotBlank()) {
                val lastWord = q.text.trim().substringAfterLast(' ', "").lowercase()
                return lastWord !in LONG_ONLY_SUFFIXES || itemLower.contains(lastWord)
            }
            val words = q.text.trim().split(' ').filter { it.isNotBlank() }
            if (words.size <= 1) return true
            val lastWord = words.last().lowercase()
            return lastWord !in CRISP_SUFFIX_WORDS || itemLower.contains(lastWord)
        }
        // On short-form/social platforms (TikTok, Instagram, X), avoid sending
        // format-modified combos like "Minecraft documentary" or "coffee clips"
        // so bare/crisp entity queries stay clean. Crisp queries are prioritized
        // ahead of non-crisp ones so a 23-query fan-out still fills the quota.
        val eligible = if (sourceUpper in SHORT_FORM_SOURCES) {
            val crisp = languageEligible.filter(::isCrispForShortForm)
            val rest = languageEligible.filterNot(::isCrispForShortForm)
            crisp + rest
        } else {
            languageEligible
        }
        // Cross-round freshness: within one Refeed, Rounds 2+ advance through
        // untried normalized-stem keys and stop when the fresh pool is empty.
        // Never wrap around to re-dispatch an already-attempted query unless
        // shortfallExpansion is enabled and the fresh pool is genuinely empty.
        val attempted = attemptedQueries
            .map { QueryHistoryCodec.normalizedKey(it) }
            .filter { it.isNotEmpty() }
            .toSet()
        val fresh = if (attempted.isEmpty()) {
            eligible
        } else {
            eligible.filter { QueryHistoryCodec.normalizedKey(it.text) !in attempted }
        }
        val selectionPool: List<QueryMixPolicy.Query> = if (!shortfallExpansion) {
            fresh
        } else {
            val freshByKey = LinkedHashMap<String, QueryMixPolicy.Query>()
            for (query in fresh) {
                val key = QueryHistoryCodec.normalizedKey(query.text)
                if (key.isNotEmpty()) freshByKey.putIfAbsent(key, query)
            }
            val cooledMenuKeys = if (nowMs > 0L) {
                QueryHistoryCodec.activeCooldownKeys(
                    recentHistoryEntries,
                    QueryHistoryCodec.MENU_COOLDOWN_MS,
                    nowMs,
                )
            } else {
                emptySet()
            }
            val cooledFreeKeys = if (nowMs > 0L) {
                QueryHistoryCodec.activeCooldownKeys(
                    recentHistoryEntries,
                    QueryMixPolicy.FALLBACK_COOLDOWN_MS,
                    nowMs,
                )
            } else {
                emptySet()
            }
            val comfort = if (dials.comfortMix.isFinite()) {
                dials.comfortMix.coerceIn(0.0, 1.0)
            } else {
                0.6
            }
            val historyLastUsed = HashMap<String, Long>()
            for (entry in recentHistoryEntries) {
                val key = QueryHistoryCodec.entryKey(entry)
                if (key.isEmpty()) continue
                val stamp = entry.lastUsedAtMs.coerceAtLeast(0L)
                val previous = historyLastUsed[key]
                if (previous == null || stamp > previous) historyLastUsed[key] = stamp
            }
            val expansionMenuGroupsAll = if (comfort > 0.0) {
                buildMenuExpansionGroups(
                    menuTopics = menuTopics,
                    allowedLanguages = allowed,
                    blocked = blocked,
                    tombstones = tombstones,
                    random = random,
                    weight = 1.0,
                )
            } else {
                emptyMap()
            }
            val expansionItemKeys = expansionMenuGroupsAll.keys.toList()
            val expansionOrderedByItem = LinkedHashMap<String, List<QueryMixPolicy.Query>>()
            val freshExpansionKeys = HashSet<String>()
            for ((itemKey, list) in expansionMenuGroupsAll) {
                val freshList = list.filter { query ->
                    val key = QueryHistoryCodec.normalizedKey(query.text)
                    key.isNotEmpty() && key !in attempted && key !in cooledMenuKeys
                }.shuffled(random)
                for (query in freshList) {
                    freshExpansionKeys += QueryHistoryCodec.normalizedKey(query.text)
                }
                val cooledList = list.filter { query ->
                    val key = QueryHistoryCodec.normalizedKey(query.text)
                    key.isNotEmpty() && key !in attempted && key in cooledMenuKeys
                }.shuffled(random).sortedBy { query ->
                    historyLastUsed[QueryHistoryCodec.normalizedKey(query.text)] ?: Long.MIN_VALUE
                }
                expansionOrderedByItem[itemKey] = freshList + cooledList
            }
            val expansionCaps = IntArray(expansionItemKeys.size) { index ->
                expansionOrderedByItem[expansionItemKeys[index]]?.size ?: 0
            }
            val expansionCounts = MenuBalancePolicy.balancedCountsCapped(
                count = expansionItemKeys.size,
                budget = MAX_EXPANSION_MENU_QUERIES,
                caps = expansionCaps,
                random = random,
            )
            val expansionSelectedByItem = HashMap<String, List<QueryMixPolicy.Query>>()
            for ((index, itemKey) in expansionItemKeys.withIndex()) {
                val want = expansionCounts.getOrElse(index) { 0 }
                if (want <= 0) continue
                val ordered = expansionOrderedByItem[itemKey].orEmpty()
                if (ordered.isNotEmpty()) {
                    expansionSelectedByItem[itemKey] = ordered.take(want)
                }
            }
            val expansionOrder = MenuBalancePolicy.shuffledOrder(expansionItemKeys.size, random)
                .map { expansionItemKeys[it] }
                .filter { it in expansionSelectedByItem }
            val menuOrdered = MenuBalancePolicy.interleave(
                expansionSelectedByItem,
                expansionOrder,
                MAX_EXPANSION_MENU_QUERIES,
            )
            for (query in menuOrdered) {
                val key = QueryHistoryCodec.normalizedKey(query.text)
                if (key.isEmpty()) continue
                val weight = (if (key in freshExpansionKeys) 0.05 else 0.035) * comfort
                val weighted = query.copy(weight = weight)
                val existing = freshByKey[key]
                if (existing == null) {
                    freshByKey[key] = weighted
                } else if (existing.reason == QueryMixPolicy.REASON_MENU &&
                    existing.weight < weight
                ) {
                    // Routed 100%-comfort fallback mixes give menu queries a
                    // small weight; under quota keep topic attempts prominent.
                    freshByKey[key] = existing.copy(weight = weight)
                }
            }
            val relatedFresh = if (comfort > 0.0) relatedQueries.filter { query ->
                val text = cleanText(query.text)
                val key = QueryHistoryCodec.normalizedKey(text)
                key.isNotEmpty() && key !in attempted && key !in cooledFreeKeys &&
                    queryAllowed(text, allowed, blocked, tombstones)
            } else {
                emptyList()
            }
            for (query in relatedFresh) {
                val key = QueryHistoryCodec.normalizedKey(query.text)
                if (key.isNotEmpty()) {
                    freshByKey.putIfAbsent(
                        key,
                        query.copy(weight = 0.02 * comfort),
                    )
                }
            }
            val fallbackFresh = FallbackQueryPolicy.compactPool(
                formatMix = format,
                random = random,
                limit = (maxOf(safeQuota, safeTarget.coerceAtMost(12)) * 6).coerceIn(48, 160),
                tombstones = tombstones,
            ).asSequence()
                .map(::cleanText)
                .filter { queryAllowed(it, allowed, blocked, tombstones) }
                .filter { QueryHistoryCodec.normalizedKey(it) !in attempted }
                .filter { QueryHistoryCodec.normalizedKey(it) !in cooledFreeKeys }
                .map { text ->
                    QueryMixPolicy.Query(
                        text = text,
                        // Low weight: normal discovery only fills shortfall
                        // after the bounded topic-scoped attempts run dry.
                        weight = 0.002,
                        reason = QueryMixPolicy.REASON_FALLBACK,
                        provenance = QueryMixPolicy.QueryProvenance(
                            source = QueryMixPolicy.QueryProvenance.FALLBACK,
                        ),
                    )
                }
                .toList()
            for (query in fallbackFresh) {
                if (freshByKey.size >= MAX_X_QUERIES * 2) break
                val key = QueryHistoryCodec.normalizedKey(query.text)
                if (key.isNotEmpty()) freshByKey.putIfAbsent(key, query)
            }
            if (freshByKey.isNotEmpty()) {
                freshByKey.values.toList()
            } else {
                // Genuinely no fresh uncooled query remains while the source is
                // still under quota: bounded relax of no-wrap/cooldown, oldest
                // history entries first so rotations do not stick.
                val reuseByKey = LinkedHashMap<String, QueryMixPolicy.Query>()
                for (query in eligible) {
                    val key = QueryHistoryCodec.normalizedKey(query.text)
                    if (key.isNotEmpty()) reuseByKey.putIfAbsent(key, query)
                }
                for (group in expansionMenuGroupsAll.values) {
                    for (query in group) {
                        val key = QueryHistoryCodec.normalizedKey(query.text)
                        if (key.isNotEmpty()) reuseByKey.putIfAbsent(key, query)
                    }
                }
                for (query in relatedQueries) {
                    val text = cleanText(query.text)
                    if (!queryAllowed(text, allowed, blocked, tombstones)) continue
                    val key = QueryHistoryCodec.normalizedKey(text)
                    if (key.isNotEmpty()) reuseByKey.putIfAbsent(key, query.copy(text = text))
                }
                val relaxedFree = FallbackQueryPolicy.compactPool(
                    formatMix = format,
                    random = random,
                    limit = (maxOf(safeQuota, safeTarget) * 8).coerceIn(64, 200),
                    tombstones = tombstones,
                ).asSequence()
                    .map(::cleanText)
                    .filter { queryAllowed(it, allowed, blocked, tombstones) }
                    .map { text ->
                        QueryMixPolicy.Query(
                            text = text,
                            weight = 0.002,
                            reason = QueryMixPolicy.REASON_FALLBACK,
                            provenance = QueryMixPolicy.QueryProvenance(
                                source = QueryMixPolicy.QueryProvenance.FALLBACK,
                            ),
                        )
                    }
                    .toList()
                for (query in relaxedFree) {
                    val key = QueryHistoryCodec.normalizedKey(query.text)
                    if (key.isNotEmpty()) reuseByKey.putIfAbsent(key, query)
                }
                val rotation = (round - 1).coerceAtLeast(0)
                reuseByKey.values.toList().sortedWith(
                    compareBy<QueryMixPolicy.Query> { query ->
                        val key = QueryHistoryCodec.normalizedKey(query.text)
                        historyLastUsed[key] ?: Long.MIN_VALUE
                    }.thenBy { query ->
                        // Stable rotation offset so repeated relaxed rounds do
                        // not always pick the exact same prefix.
                        val key = QueryHistoryCodec.normalizedKey(query.text)
                        ((key.hashCode() + rotation) and Int.MAX_VALUE)
                    },
                )
            }
        }
        val distinctMenuItems = selectionPool
            .asSequence()
            .filter { it.reason == QueryMixPolicy.REASON_MENU && it.menuItem.isNotBlank() }
            .map { it.menuItem.lowercase() }
            .distinct()
            .count()
        val effectiveCap = if (sourceUpper == "REDDIT") {
            val base = maxOf(
                capabilities.requestCap.coerceAtLeast(0),
                minOf(6, distinctMenuItems),
            )
            if (shortfallExpansion) maxOf(base, minOf(safeTarget, 10)) else base
        } else {
            maxOf(capabilities.requestCap.coerceAtLeast(0), safeQuota)
        }
        val queryCount = when {
            safeQuota <= 0 || selectionPool.isEmpty() -> 0
            // IG/TikTok search yield is sparse per query under 1-card-per-query
            // staging; fan out up to 2x the quota queries (when routes supply
            // them) while still staging only the quota cards.
            sourceUpper == "X" -> minOf(
                selectionPool.size,
                maxOf(1, safeQuota) * 3,
                MAX_X_QUERIES,
            )
            sourceUpper in setOf("INSTAGRAM", "TIKTOK") -> minOf(
                selectionPool.size,
                maxOf(1, safeQuota) * 2,
            )
            else -> minOf(effectiveCap, maxOf(1, safeQuota))
        }
        val sampled = if (queryCount <= 0) {
            emptyList()
        } else if (sourceUpper in SHORT_FORM_SOURCES) {
            QuerySamplingPolicy.sampleStratified(
                queries = selectionPool,
                count = queryCount,
                random = random,
                prefer = ::isCrispForShortForm,
            )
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
        val orderedSampled = run {
            val menuByItem = LinkedHashMap<String, MutableList<QueryMixPolicy.Query>>()
            val nonMenu = ArrayList<QueryMixPolicy.Query>()
            for (query in withBareGuaranteed) {
                if (query.reason == QueryMixPolicy.REASON_MENU) {
                    val key = query.menuItem.trim().lowercase().ifEmpty { "_" }
                    menuByItem.getOrPut(key) { ArrayList() } += query
                } else {
                    nonMenu += query
                }
            }
            if (menuByItem.isEmpty()) {
                withBareGuaranteed
            } else {
                val itemKeys = menuByItem.keys.toList()
                val prepared = LinkedHashMap<String, List<QueryMixPolicy.Query>>()
                for ((key, group) in menuByItem) {
                    val bare = group.filter {
                        it.menuItem.isNotBlank() &&
                            it.text.equals(it.menuItem, ignoreCase = true)
                    }
                    val rest = group.filterNot {
                        it.menuItem.isNotBlank() &&
                            it.text.equals(it.menuItem, ignoreCase = true)
                    }.shuffled(random)
                    prepared[key] = bare + rest
                }
                val itemOrder = MenuBalancePolicy.shuffledOrder(itemKeys.size, random)
                    .map { itemKeys[it] }
                val menuOrdered = MenuBalancePolicy.interleave(
                    prepared,
                    itemOrder,
                    withBareGuaranteed.size,
                )
                menuOrdered + nonMenu
            }
        }
        val scopedPlan = if (sourceUpper == "REDDIT" && menuSubreddits.isNotEmpty()) {
            RedditSlotPlanner.plan(
                menuSubreddits = menuSubreddits,
                menuTopics = menuTopics,
                quota = safeQuota,
                maxQueries = maxOf(effectiveCap, 6).coerceAtMost(8),
                rotation = redditRotation,
                recentHistoryEntries = recentHistoryEntries,
                nowMs = nowMs,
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
            if (scopedPlan.slots.isNotEmpty()) {
                // Scoped subreddit slots (mixed browse + rotated scoped
                // searches) come first, then one standalone topic, then
                // sampled free/random queries so random discovery keeps
                // running alongside explicit menu slots.
                val scopedSlots = scopedPlan.slots.map { RedditSlotPlanner.toQuery(it) }
                val maxPlanQueries = maxOf(
                    effectiveCap + scopedSlots.size,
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
            val baseSort = sortFor(popularity)
            params["sort"] = if (sourceUpper == "YOUTUBE" && round > 1) {
                val sorts = listOf("relevance", "view_count", "upload_date")
                val start = sorts.indexOf(baseSort).coerceAtLeast(0)
                sorts[(start + (round - 1)) % sorts.size]
            } else {
                baseSort
            }
        }
        if (capabilities.supportsLanguageParam) {
            LanguagePolicy.localeFor(allowed)?.let { locale ->
                params["hl"] = locale.hl
                params["gl"] = locale.gl
                params["mkt"] = locale.mkt
                params["vl"] = locale.yahooVl
            }
        }
        val overFetchBase = if (sourceUpper == "X") maxOf(safeQuota, safeTarget) else safeQuota
        val overFetch = (overFetchBase.toLong() * capabilities.overFetchFactor.coerceAtLeast(1))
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
            targetQuota = safeTarget,
            shortfallExpanded = shortfallExpansion,
        )
    }
