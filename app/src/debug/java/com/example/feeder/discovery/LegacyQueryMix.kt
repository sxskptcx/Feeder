package com.example.feeder.discovery

import com.example.feeder.graph.EntityTextPolicy
import com.example.feeder.graph.GraphQueryCandidate
import com.example.feeder.language.LanguagePolicy
import kotlin.math.roundToInt
import kotlin.random.Random
import com.example.feeder.discovery.QueryMixPolicy.MenuSeed
import com.example.feeder.discovery.QueryMixPolicy.Mix
import com.example.feeder.discovery.QueryMixPolicy.Query
import com.example.feeder.discovery.QueryMixPolicy.MenuSelectionStats
import com.example.feeder.discovery.QueryMixPolicy.QueryProvenance

    private data class MenuEntry(
        val text: String,
        val weight: Double,
        val menuItem: String = "",
        val bare: Boolean = false,
        val menuSubcategory: String = "",
    )

    private data class Draft(
        val text: String,
        val reason: String,
        val itemWeight: Double = 1.0,
        val menuItem: String = "",
        val bare: Boolean = false,
        val menuSubcategory: String = "",
        val provenance: QueryProvenance = QueryProvenance(),
    )

    /**
     * Expands one menu topic into clean keyword queries ONLY:
     *  1. The bare topic itself (e.g. "minecraft") with [QueryMixPolicy.BARE_TOPIC_BOOST].
     *  2. Short 2-3 word keyword combos (e.g. "minecraft speedrun",
     *     "minecraft shorts", "minecraft build").
     * Never adds filler prefixes, sentences, years, or era/decade junk.
     */
    private fun menuForms(
        topic: String,
        weight: Double,
        category: String,
        formatMix: Double,
        random: Random,
        subcategory: String = "",
        normalizedKeys: Boolean = true,
    ): List<MenuEntry> {
        val forms = LinkedHashMap<String, MenuEntry>()
        fun add(text: String, bare: Boolean = false) {
            val clean = QueryMixPolicy.cleanQuery(text)
            if (!QueryMixPolicy.isRealQuery(clean)) return
            val key = if (normalizedKeys) QueryHistoryCodec.normalizedKey(clean) else clean.lowercase()
            if (key.isEmpty() || key in forms) return
            forms[key] = MenuEntry(
                text = clean,
                weight = if (bare) weight * QueryMixPolicy.BARE_TOPIC_BOOST else weight,
                menuItem = topic,
                bare = bare,
                menuSubcategory = subcategory,
            )
        }
        // Always include the exact bare menu term first.
        add(topic, bare = true)

        val topicWords = EntityTextPolicy.tokenCount(topic)
        // Keep combos concise (2-3 words total). Suffixes are guarded by the
        // topic's domain category; unknown/open topics use only safe universal
        // suffixes and never get gameplay/tutorial blindly.
        if (topicWords <= QueryMixPolicy.MAX_MENU_QUERY_WORDS) {
            val domainSuffixes = TopicSuffixPolicy.suffixesFor(category, topic)
            // Safe universal suffixes may extend any topic without breaking
            // domain sense; gameplay/tutorial are never universal.
            val allSuffixes = (domainSuffixes + TopicSuffixPolicy.UNIVERSAL_SUFFIXES)
                .distinct()
            fun wordCount(value: String) =
                value.split(' ').count { it.isNotBlank() }
            val ordered = when {
                formatMix <= 0.4 -> allSuffixes.sortedBy { wordCount(it) }
                formatMix >= 0.6 -> allSuffixes.sortedByDescending { wordCount(it) }
                else -> allSuffixes.shuffled(random)
            }
            val keywords = (ordered + allSuffixes.shuffled(random)).distinct()
            for (kw in keywords) {
                if (topic.lowercase().contains(kw.lowercase())) continue
                val kwWords = kw.split(' ').count { it.isNotBlank() }
                if (topicWords + kwWords > QueryMixPolicy.MAX_MENU_QUERY_WORDS) continue
                add("$topic $kw")
            }
            val cleanCategory = QueryMixPolicy.cleanQuery(category).lowercase()
            if (cleanCategory.isNotBlank() &&
                QueryMixPolicy.isRealQuery(cleanCategory) &&
                TopicSuffixPolicy.normalizeCategory(cleanCategory) != null &&
                !topic.lowercase().contains(cleanCategory) &&
                cleanCategory.split(' ').size == 1
            ) {
                add("$topic $cleanCategory")
            }
        }
        return forms.values.toList()
    }

    /** True when a query has at least [MIN_QUERY_LETTERS] letters. */

fun QueryMixPolicy.mix(
        menu: List<MenuSeed>,
        comfort: Double,
        formatMix: Double,
        blacklist: Collection<String> = emptyList(),
        count: Int = MAX_QUERIES,
        random: Random = Random(0),
        allowedLanguages: Collection<String> = emptyList(),
        popularityMix: Double = 0.5,
        recentQueries: Collection<String> = emptyList(),
        /**
         * Full rich history window (up to 600 entries) used for menu/free
         * cooldown filtering. Legacy [recentQueries] remains supported.
         */
        recentEntries: Collection<QueryHistoryEntry> = emptyList(),
        /** Epoch ms used to evaluate rich-history cooldowns; 0 treats entries as recent. */
        nowMs: Long = 0L,
        menuCooldownMs: Long = MENU_COOLDOWN_MS,
        fallbackCooldownMs: Long = FALLBACK_COOLDOWN_MS,
        /**
         * Optional pure graph candidate pool from [GraphQueryProvider]. Null
         * keeps the deterministic fallback-only mix and benchmark callers
         * byte-for-byte unchanged; SQLite never enters this policy.
         */
        graphPool: GraphQueryPool? = null,
        tombstones: MenuTopicTombstones = MenuTopicTombstones.EMPTY,
        /**
         * Live worker under-quota mode: if fresh menu/free forms are exhausted,
         * reuse the least-recently-used cooled forms instead of collapsing the
         * mix to a handful of cards. Pure benchmark/test callers keep the
         * strict no-repeat default (`false`).
         */
        relaxCooldowns: Boolean = false,
        /**
         * Preserve the old flat step-1 menu selection byte-for-byte for the
         * pure offline benchmark baseline. Live discovery always uses the
         * shuffled balanced allocation below.
         */
        legacyFlatMenuMix: Boolean = false,
    ): Mix {
        val total = count.coerceIn(1, MAX_QUERIES)
        val c = if (comfort.isFinite()) comfort.coerceIn(0.0, 1.0) else 0.5
        val format = if (formatMix.isFinite()) formatMix.coerceIn(0.0, 1.0) else 0.5
        val blocked = blacklist.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val languages = allowedLanguages
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }

        fun allowed(text: String): Boolean {
            val lower = text.lowercase()
            return lower.isNotBlank() &&
                isRealQuery(text) &&
                blocked.none { lower.contains(it) } &&
                !tombstones.matchesQuery(text)
        }

        fun allowedLanguage(text: String): Boolean =
            languages.isEmpty() || LanguagePolicy.allowsText(text, languages)

        fun activeEntry(entry: QueryHistoryEntry, windowMs: Long): Boolean {
            val last = entry.lastUsedAtMs
            if (last <= 0L) return false
            if (nowMs <= 0L) return true
            return nowMs < last + windowMs.coerceAtLeast(0L)
        }

        val menuCooldownKeys = HashSet<String>()
        val recentFreeKeys = HashSet<String>()
        val lastUsedByKey = HashMap<String, Long>()
        for (entry in recentEntries) {
            val key = QueryHistoryCodec.entryKey(entry)
            if (key.isEmpty()) continue
            val last = entry.lastUsedAtMs
            if (last > 0L && (lastUsedByKey[key] == null || last > lastUsedByKey.getValue(key))) {
                lastUsedByKey[key] = last
            }
            if (activeEntry(entry, menuCooldownMs)) menuCooldownKeys += key
            if (activeEntry(entry, fallbackCooldownMs)) recentFreeKeys += key
        }
        for (raw in recentQueries) {
            val key = QueryHistoryCodec.normalizedKey(raw)
            if (key.isEmpty()) continue
            menuCooldownKeys += key
            recentFreeKeys += key
        }

        // Rich menu cooldown/rotation is enabled for live/worker runs (nowMs
        // supplied or rich history present). Pure benchmark callers that pass
        // neither preserve the captured baseline mix byte-for-byte.
        val useRichMenu = nowMs > 0L || recentEntries.isNotEmpty() || recentQueries.isNotEmpty()
        fun dedupeKey(text: String): String =
            if (useRichMenu) QueryHistoryCodec.normalizedKey(text) else cleanQuery(text).lowercase()

        // --- Menu keyword pool (bare terms + clean 2-3 word combos) ---
        data class MenuItemPool(
            val topic: String,
            val weight: Double,
            val forms: List<MenuEntry>,
        )
        val menuPools = ArrayList<MenuItemPool>()
        for (seed in menu) {
            val topic = EntityTextPolicy.collapseWhitespace(seed.topic).trim()
            if (topic.isEmpty() || !isRealQuery(topic)) continue
            val weight = seedWeight(seed)
            val forms = menuForms(
                topic = topic,
                weight = weight,
                category = seed.category,
                formatMix = format,
                random = random,
                subcategory = seed.subcategory,
                normalizedKeys = useRichMenu,
            ).filter { allowed(it.text) && allowedLanguage(it.text) }
            if (forms.isNotEmpty()) menuPools += MenuItemPool(topic, weight, forms)
        }

        val targetMenuCount = (c * total).roundToInt().coerceIn(0, total)
        val targetFreeCount = (total - targetMenuCount).coerceAtLeast(0)

        val picked = ArrayList<Draft>()
        val seen = HashSet<String>()
        fun addDraft(
            text: String,
            reason: String,
            itemWeight: Double = 1.0,
            menuItem: String = "",
            bare: Boolean = false,
            menuSubcategory: String = "",
            provenance: QueryProvenance = QueryProvenance(),
        ): Boolean {
            if (picked.size >= total) return false
            val key = dedupeKey(text)
            if (key.isEmpty() || !seen.add(key)) return false
            picked += Draft(
                text,
                reason,
                itemWeight,
                menuItem,
                bare,
                menuSubcategory,
                provenance,
            )
            return true
        }

        // 1-2. Rotate a bounded menu variant window per run. Bare topics stay
        // eligible (router rotates which platform receives each bare topic),
        // while combos honor the persistent rich-history cooldown and only
        // fall back to the oldest cooled combo when the fresh pool is exhausted.
        var cooledSkipped = 0
        var fallbackRepeats = 0
        var menuExhausted = 0
        val fallbackReasons = LinkedHashSet<String>()
        if (targetMenuCount > 0 && menuPools.isNotEmpty() && legacyFlatMenuMix && !useRichMenu) {
            var menuDrawnLegacy = 0
            val bareMenuPool = menuPools.flatMap { pool -> pool.forms.filter { it.bare } }
            val comboMenuPool = menuPools.flatMap { pool -> pool.forms.filterNot { it.bare } }
            for (entry in bareMenuPool.sortedByDescending { it.weight }) {
                if (menuDrawnLegacy >= targetMenuCount) break
                if (addDraft(
                        entry.text,
                        REASON_MENU,
                        entry.weight / BARE_TOPIC_BOOST,
                        entry.menuItem,
                        bare = true,
                        menuSubcategory = entry.menuSubcategory,
                        provenance = QueryProvenance(source = QueryProvenance.MENU),
                    )
                ) {
                    menuDrawnLegacy++
                }
            }
            val unvisited = comboMenuPool.toMutableList()
            while (menuDrawnLegacy < targetMenuCount && unvisited.isNotEmpty() && picked.size < total) {
                val index = weightedIndex(unvisited.map { it.weight }, random)
                val entry = unvisited.removeAt(index)
                if (addDraft(
                        entry.text,
                        REASON_MENU,
                        entry.weight,
                        entry.menuItem,
                        bare = false,
                        menuSubcategory = entry.menuSubcategory,
                        provenance = QueryProvenance(source = QueryProvenance.MENU),
                    )
                ) {
                    menuDrawnLegacy++
                }
            }
        } else if (targetMenuCount > 0 && menuPools.isNotEmpty()) {
            val itemCount = menuPools.size
            val menuBudget = when {
                itemCount == 1 -> minOf(targetMenuCount, MENU_SINGLE_ITEM_CAP)
                else -> minOf(
                    targetMenuCount,
                    maxOf(itemCount * 4, MENU_MULTI_ITEM_MIN_BUDGET),
                )
            }
            // Shuffled balanced round-robin: every active menu item gets
            // floor(budget / itemCount) slots; the remainder lands on distinct
            // randomly chosen items each cycle. Each item's own variants are
            // shuffled and the selected sequence is interleaved across items.
            val quotas = MenuBalancePolicy.balancedCounts(itemCount, menuBudget, random)
            val selectedByItem: Array<List<MenuEntry>> = Array(itemCount) { emptyList() }
            for ((index, pool) in menuPools.withIndex()) {
                val quota = quotas.getOrElse(index) { 0 }.coerceAtLeast(0)
                if (quota <= 0) continue
                val selected = ArrayList<MenuEntry>(quota)
                val bare = pool.forms.firstOrNull { it.bare }
                val bareKey = bare?.let { QueryHistoryCodec.normalizedKey(it.text) }
                if (bare != null && bareKey !in menuCooldownKeys) {
                    selected += bare
                } else if (bare != null) {
                    cooledSkipped++
                }
                val combos = pool.forms.filter { !it.bare }
                val freshCombos = combos
                    .filter { QueryHistoryCodec.normalizedKey(it.text) !in menuCooldownKeys }
                    .shuffled(random)
                val cooledCombos = combos
                    .filter { QueryHistoryCodec.normalizedKey(it.text) in menuCooldownKeys }
                for (entry in freshCombos) {
                    if (selected.size >= quota) break
                    selected += entry
                }
                cooledSkipped += cooledCombos.size
                var relaxedForItem = 0
                if (selected.size < quota && relaxCooldowns) {
                    // Relax the cooldown per item, oldest-first, so one item's
                    // cooled backlog can never absorb the whole menu budget.
                    val cooledBare = bare?.takeIf { bareKey in menuCooldownKeys }
                    if (cooledBare != null && selected.size < quota) {
                        selected += cooledBare
                        fallbackRepeats++
                        relaxedForItem++
                    }
                    val cooledSorted = cooledCombos
                        .shuffled(random)
                        .sortedBy { entry ->
                            lastUsedByKey[QueryHistoryCodec.normalizedKey(entry.text)] ?: Long.MIN_VALUE
                        }
                    for (entry in cooledSorted) {
                        if (selected.size >= quota) break
                        selected += entry
                        fallbackRepeats++
                        relaxedForItem++
                    }
                    if (relaxedForItem > 0) {
                        fallbackReasons += "relaxed_menu_cooldown(r=${pool.topic})"
                    }
                }
                val addedForItem = selected.size.coerceAtMost(quota)
                if (addedForItem < quota) {
                    menuExhausted += quota - addedForItem
                    fallbackReasons += "exhausted_menu_pool(r=${pool.topic},fresh=0)"
                }
                // Multi-item menus shuffle each item's own variants too; the
                // single-item order keeps the bare keyword first for the UI/test
                // contract while its combos are already shuffled above.
                val orderedForItem = if (itemCount > 1) {
                    selected.shuffled(random)
                } else {
                    selected
                }
                selectedByItem[index] = orderedForItem
            }
            val itemOrder = (0 until itemCount).shuffled(random)
            val queues = ArrayDeque<ArrayDeque<MenuEntry>>()
            for (index in itemOrder) {
                val list = selectedByItem[index]
                if (list.isNotEmpty()) queues += ArrayDeque(list)
            }
            while (queues.any { it.isNotEmpty() }) {
                for (queue in queues) {
                    if (queue.isEmpty()) continue
                    val entry = queue.removeFirst()
                    val itemAdded = addDraft(
                        entry.text,
                        REASON_MENU,
                        if (entry.bare) entry.weight / BARE_TOPIC_BOOST else entry.weight,
                        entry.menuItem,
                        bare = entry.bare,
                        menuSubcategory = entry.menuSubcategory,
                        provenance = QueryProvenance(source = QueryProvenance.MENU),
                    )
                    if (!itemAdded) {
                        // Duplicate across items: account as exhausted slot.
                        menuExhausted += 1
                    }
                }
            }
        }
        val menuDrawn = picked.size

        // 3. Free share fills all remaining slots for comfort < 1.0 (so a
        //    capped menu variant window never shrinks the mix), or stays empty
        //    at comfort=1.0 (pure menu mode).
        val freeAllowance = when {
            menuDrawn <= 0 -> total
            c >= 1.0 -> if (relaxCooldowns) (total - menuDrawn).coerceAtLeast(0) else 0
            else -> (total - menuDrawn).coerceAtLeast(0)
        }
        var freeDrawn = 0
        val legacyRecent = recentQueries
            .map { cleanQuery(it).lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
        val recent = if (useRichMenu) recentFreeKeys else legacyRecent
        val graphCandidates = graphPool?.candidates.orEmpty()
        val hasGraphPool = graphCandidates.isNotEmpty()

        // 3a. Graph-connected candidates first; deterministic fallback pads any
        //     shortfall below so discovery never stalls on a small/empty graph.
        if (hasGraphPool && freeDrawn < freeAllowance && picked.size < total) {
            val usedKeys = picked.mapTo(HashSet()) { dedupeKey(it.text) }
            for (candidate in graphCandidates) {
                if (freeDrawn >= freeAllowance || picked.size >= total) break
                if (tombstones.matchesEntityId(candidate.targetEntityId) ||
                    tombstones.matchesTopic(candidate.matchedTopic) ||
                    tombstones.matchesTopic(candidate.targetEntityName)
                ) continue
                val text = cleanQuery(candidate.query)
                val key = dedupeKey(text)
                if (key.isEmpty() || key in recent || key in usedKeys) continue
                if (!allowed(text) || !allowedLanguage(text)) continue
                if (addDraft(
                        text = text,
                        reason = REASON_GRAPH,
                        provenance = QueryProvenance.fromCandidate(candidate),
                    )
                ) {
                    usedKeys += key
                    freeDrawn++
                }
            }
        }

        // 3b. Deterministic fallback pool for empty/unready graphs and shortfall.
        if (freeDrawn < freeAllowance && picked.size < total) {
            val remainingSlots = minOf(freeAllowance - freeDrawn, total - picked.size)
                .coerceAtLeast(0)
            val fallbackAll = if (hasGraphPool) {
                // Graph shortfalls are tiny; avoid building the full multi-thousand
                // expanded pool (expensive on device) just to fill a few slots.
                FallbackQueryPolicy.compactPool(
                    formatMix = format,
                    random = random,
                    limit = (remainingSlots * 12).coerceIn(48, 240),
                    tombstones = tombstones,
                ).filter { allowed(it) }
            } else {
                FallbackQueryPolicy.pool(
                    formatMix = format,
                    random = random,
                    popularityMix = popularityMix,
                    tombstones = tombstones,
                ).filter { allowed(it) }
            }
            // Never bypass the language filter or resurrect cooled fallbacks.
            val filtered = fallbackAll.filter { allowedLanguage(it) }
            val base = filtered.distinctBy { dedupeKey(it) }
            val freshBase = if (recent.isEmpty()) {
                base
            } else {
                base.filter { dedupeKey(it) !in recent }
            }
            val fresh = if (hasGraphPool) {
                val used = picked.mapTo(HashSet()) { dedupeKey(it.text) }
                freshBase.filter { dedupeKey(it) !in used }
            } else {
                freshBase
            }
            val selected = FallbackQueryPolicy.mixedSelection(
                pool = fresh,
                count = remainingSlots,
                random = random,
                weirdShare = FallbackQueryPolicy.WEIRD_SHARE,
            )
            for (text in selected) {
                if (freeDrawn >= freeAllowance || picked.size >= total) break
                if (addDraft(
                        text = text,
                        reason = REASON_FALLBACK,
                        provenance = QueryProvenance(source = QueryProvenance.FALLBACK),
                    )
                ) {
                    freeDrawn++
                }
            }
            // Still short under quota after fresh graph+fallback: reuse the
            // least-recently-used cooled fallback forms instead of returning a
            // 4-query menu-only mix. Never bypasses language/blacklist filters.
            if (relaxCooldowns && freeDrawn < freeAllowance && picked.size < total) {
                val usedKeys = picked.mapTo(HashSet()) { dedupeKey(it.text) }
                val cooledPool = base
                    .filter { dedupeKey(it) !in usedKeys }
                    .sortedBy { lastUsedByKey[dedupeKey(it)] ?: Long.MIN_VALUE }
                val need = minOf(freeAllowance - freeDrawn, total - picked.size)
                for (text in FallbackQueryPolicy.mixedSelection(
                    pool = cooledPool,
                    count = need,
                    random = random,
                    weirdShare = FallbackQueryPolicy.WEIRD_SHARE,
                )) {
                    if (freeDrawn >= freeAllowance || picked.size >= total) break
                    if (addDraft(
                            text = text,
                            reason = REASON_FALLBACK,
                            provenance = QueryProvenance(source = QueryProvenance.FALLBACK),
                        )
                    ) {
                        freeDrawn++
                        fallbackRepeats++
                    }
                }
            }
        }
        // Cooled graph candidates as a last resort when fallback is short too.
        if (relaxCooldowns && freeDrawn < freeAllowance && picked.size < total && hasGraphPool) {
            val usedKeys = picked.mapTo(HashSet()) { dedupeKey(it.text) }
            val relaxedGraph = graphCandidates.asSequence().mapNotNull { candidate ->
                if (tombstones.matchesEntityId(candidate.targetEntityId) ||
                    tombstones.matchesTopic(candidate.matchedTopic) ||
                    tombstones.matchesTopic(candidate.targetEntityName)
                ) {
                    return@mapNotNull null
                }
                val text = cleanQuery(candidate.query)
                val key = dedupeKey(text)
                if (key.isEmpty() || key in usedKeys) return@mapNotNull null
                if (!allowed(text) || !allowedLanguage(text)) return@mapNotNull null
                text to candidate
            }.sortedBy { (text, _) ->
                lastUsedByKey[dedupeKey(text)] ?: Long.MIN_VALUE
            }.toList()
            for ((text, candidate) in relaxedGraph) {
                if (freeDrawn >= freeAllowance || picked.size >= total) break
                if (addDraft(
                        text = text,
                        reason = REASON_GRAPH,
                        provenance = QueryProvenance.fromCandidate(candidate),
                    )
                ) {
                    freeDrawn++
                    fallbackRepeats++
                }
            }
        }

        // --- Weight assignment ---
        // Menu share honors the comfort dial directly when both menu & free
        // queries are present; bare menu terms carry BARE_TOPIC_BOOST within
        // their menu item's mass so they are sampled first and most often.
        val menuDrafts = picked.filter { it.reason == REASON_MENU }
        val freeDrafts = picked.filter { it.reason != REASON_MENU }
        val menuShare = when {
            menuDrafts.isEmpty() -> 0.0
            freeDrafts.isEmpty() -> 1.0
            // If 100% comfort had to fall back to free discovery after the
            // bounded menu variants ran dry, give the free queries real weight
            // instead of zero-weight drafts.
            c >= 1.0 -> menuDrafts.size.toDouble() / (menuDrafts.size + freeDrafts.size)
            else -> c
        }
        val freeShare = (1.0 - menuShare).coerceAtLeast(0.0)

        val menuGroups = menuDrafts.groupBy { it.menuItem }
        val menuItemWeightTotal = menuGroups.values.sumOf { drafts ->
            drafts.first().itemWeight.coerceAtLeast(0.0)
        }
        val groupInternalTotal = menuGroups.mapValues { (_, drafts) ->
            drafts.sumOf { if (it.bare) BARE_TOPIC_BOOST else 1.0 }
        }

        val raw = picked.map { query ->
            val weight = if (query.reason == REASON_MENU) {
                val group = menuGroups[query.menuItem]
                val itemWeight = (group?.firstOrNull()?.itemWeight ?: query.itemWeight)
                    .coerceAtLeast(0.0)
                val itemMass = if (menuItemWeightTotal > 0.0) {
                    menuShare * itemWeight / menuItemWeightTotal
                } else {
                    menuShare / menuDrafts.size.coerceAtLeast(1)
                }
                val internalSum = groupInternalTotal[query.menuItem] ?: 1.0
                val localShare = (if (query.bare) BARE_TOPIC_BOOST else 1.0) / internalSum
                itemMass * localShare
            } else if (freeDrafts.isNotEmpty()) {
                freeShare / freeDrafts.size
            } else {
                0.0
            }
            Query(
                text = query.text,
                weight = weight,
                reason = query.reason,
                menuItem = query.menuItem,
                itemWeight = query.itemWeight,
                menuSubcategory = query.menuSubcategory,
                provenance = query.provenance,
            )
        }
        val sum = raw.sumOf { it.weight }
        val queries = if (sum > 0.0) {
            raw.map { it.copy(weight = it.weight / sum) }
        } else {
            raw.map { it.copy(weight = 1.0 / raw.size.coerceAtLeast(1)) }
        }
        return Mix(
            queries = queries,
            menuShare = queries.filter { it.reason == REASON_MENU }.sumOf { it.weight },
            fallbackShare = queries.filter { it.reason == REASON_FALLBACK }.sumOf { it.weight },
            graphShare = queries.filter { it.reason == REASON_GRAPH }.sumOf { it.weight },
            menuStats = MenuSelectionStats(
                cooledSkipped = cooledSkipped,
                fallbackRepeats = fallbackRepeats,
                fallbackReason = if (fallbackRepeats > 0 || menuExhausted > 0) {
                    fallbackReasons.joinToString(";")
                } else {
                    ""
                },
                selectedBare = picked.count { it.reason == REASON_MENU && it.bare },
                selectedCombos = picked.count { it.reason == REASON_MENU && !it.bare },
                historyEntries = recentEntries.size,
                menuExhausted = menuExhausted,
            ),
        )
    }

    /**
     * Graph-neighbor expansion queries for the active menu entity/entities
     * (hopDepth > 0). Used only when the menu topic itself still hasn't filled
     * the platform quota; neighbors keep their GRAPH reason so they are not
     * dropped by the menu-token relevance gate.
     */
fun QueryMixPolicy.relatedNeighborQueries(
        graphPool: GraphQueryPool?,
        menuTopics: Collection<String>,
        limit: Int = 24,
        random: Random = Random.Default,
    ): List<Query> {
        if (graphPool == null || limit <= 0) return emptyList()
        val topics = menuTopics.asSequence()
            .map { EntityTextPolicy.collapseWhitespace(it).trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        if (topics.isEmpty()) return emptyList()
        val topicSet = topics.toSet()
        // Group graph neighbors per menu item so item #1's hop-1/2 candidates
        // cannot fill the bounded expansion list before item #2 is visited.
        val grouped = LinkedHashMap<String, MutableList<Pair<GraphQueryCandidate, Query>>>()
        for (topic in topics) grouped[topic] = ArrayList()
        val candidates = graphPool.candidates.asSequence()
            .filter { candidate ->
                candidate.hopDepth > 0 &&
                    EntityTextPolicy.collapseWhitespace(candidate.matchedTopic)
                        .trim().lowercase() in topicSet
            }
            .sortedWith(
                compareBy<GraphQueryCandidate> { it.hopDepth }
                    .thenByDescending { it.popularityScore },
            )
        val seen = HashSet<String>()
        for (candidate in candidates) {
            val topic = EntityTextPolicy.collapseWhitespace(candidate.matchedTopic)
                .trim().lowercase()
            val text = cleanQuery(candidate.query)
            if (text.isEmpty() || !isRealQuery(text)) continue
            val key = QueryHistoryCodec.normalizedKey(text)
            if (key.isEmpty() || !seen.add(key)) continue
            grouped[topic]?.add(
                candidate to Query(
                    text = text,
                    weight = 0.03,
                    reason = REASON_GRAPH,
                    menuItem = "",
                    itemWeight = 1.0,
                    provenance = QueryProvenance.fromCandidate(candidate),
                ),
            )
        }
        val order = topics.shuffled(random)
        val out = ArrayList<Query>(minOf(limit, 64))
        var index = 0
        while (out.size < limit) {
            var progressed = false
            for (topic in order) {
                val item = grouped[topic]?.getOrNull(index) ?: continue
                if (out.size >= limit) break
                out += item.second
                progressed = true
            }
            if (!progressed) break
            index++
        }
        return out
    }

    private fun seedWeight(seed: MenuSeed): Double =
        if (seed.weight.isFinite()) seed.weight.coerceIn(0.05, 1.0) else 0.5

    /** Weighted menu-variant budget allocation with a floor of 1 when possible. */
    private fun allocateMenuQuotas(weights: List<Double>, total: Int): List<Int> {
        val count = weights.size
        if (count == 0 || total <= 0) return List(count) { 0 }
        val clean = weights.map { if (it.isFinite() && it > 0.0) it else 0.0 }
        val minEach = if (total >= count) 1 else 0
        val remaining = (total - minEach * count).coerceAtLeast(0)
        val sum = clean.sum()
        val raw = if (sum > 0.0) {
            clean.map { minEach + remaining.toDouble() * it / sum }
        } else {
            clean.map { minEach + remaining.toDouble() / count }
        }
        val out = raw.map { it.toInt() }.toMutableList()
        var left = total - out.sum()
        val order = raw.indices.sortedWith(
            compareByDescending<Int> { raw[it] - raw[it].toInt() }
                .thenByDescending { clean[it] }
                .thenBy { it },
        )
        var cursor = 0
        while (left > 0 && order.isNotEmpty()) {
            val idx = order[cursor % order.size]
            if (out[idx] < total) {
                out[idx] = out[idx] + 1
                left--
            }
            cursor++
            if (cursor > order.size * (total + 1)) break
        }
        return out
    }

    private fun weightedIndex(weights: List<Double>, random: Random): Int {
        if (weights.isEmpty()) return 0
        val total = weights.sumOf { it.coerceAtLeast(0.0) }
        if (total <= 0.0) return random.nextInt(weights.size)
        var target = random.nextDouble() * total
        for (index in weights.indices) {
            target -= weights[index].coerceAtLeast(0.0)
            if (target <= 0.0) return index
        }
        return weights.lastIndex
    }
