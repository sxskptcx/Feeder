package com.example.feeder.discovery

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntitySeedImporter
import com.example.feeder.graph.GraphQueryCandidate
import com.example.feeder.graph.GraphQueryDedupePolicy
import com.example.feeder.graph.JdbcSqlDriver
import com.example.feeder.graph.QueryTextKey
import com.example.feeder.graph.SeedImportResult
import com.example.feeder.menu.MenuPolicy
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import com.example.feeder.storage.TimeRange
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import java.util.zip.GZIPInputStream
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/**
 * Phase 6.1 READ-ONLY diagnostics: subreddit ranking on the real bundled asset
 * and a 3-consecutive-Refeed query trace over the real 402k entity seed.
 * Does not mutate app scoring/routing code or frozen benchmark/archive files.
 */
class Phase6DiagnosticsHostTest {

    // ------------------------------------------------------------------
    // 1. SubredditMatcher diagnostics
    // ------------------------------------------------------------------

    private data class DiagForm(val raw: String, val compact: String, val canonical: String, val direct: Boolean)
    private data class DiagProfile(
        val directForms: List<String>,
        val aliasForms: List<String>,
        val forms: List<String>,
        val formInfos: List<DiagForm>,
        val tokens: List<String>,
        val longTokens: List<String>,
        val category: String,
    )

    private fun diagTokens(raw: String): List<String> = raw.lowercase()
        .replace("&", " and ")
        .split(NON_ALNUM)
        .map { it.trim() }
        .filter { it.length >= 2 && it !in DIAG_STOP_WORDS }

    private fun diagCompact(raw: String): String {
        val out = StringBuilder(raw.length)
        for (ch in raw) {
            if (ch == '&') out.append("and")
            else if (ch.isLetterOrDigit()) out.append(ch.lowercaseChar())
        }
        return out.toString()
    }

    private fun diagProfile(target: SubredditMenuTarget): DiagProfile {
        val direct = LinkedHashSet<String>()
        for (part in listOf(target.itemText, target.subcategory).map { it.trim() }) {
            if (part.isEmpty()) continue
            val base = part.lowercase()
            direct += base
            diagCompact(base).takeIf { it.isNotEmpty() }?.let { direct += it }
        }
        val directList = direct.toList()
        val aliases = LinkedHashSet<String>()
        val rawParts = listOf(target.itemText, target.subcategory)
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
        fun addAliases(key: String) {
            DIAG_ALIASES[key]?.forEach { alias ->
                aliases += alias.lowercase()
                diagCompact(alias).takeIf { it.isNotEmpty() }?.let { aliases += it }
            }
        }
        for (base in rawParts + directList) {
            addAliases(base)
            addAliases(diagCompact(base))
        }
        addAliases(rawParts.joinToString(" "))
        aliases -= direct.toSet()
        val aliasList = aliases.toList()
        val forms = (directList + aliasList).distinct()
        val directSet = direct.toSet()
        val formInfos = forms.map { form ->
            val comp = diagCompact(form)
            val aliasListForForm = DIAG_ALIASES[comp] ?: DIAG_ALIASES[form.lowercase().trim()]
            val canonical = aliasListForForm?.firstOrNull()?.let { diagCompact(it) }
                .orEmpty()
                .ifEmpty { comp }
            DiagForm(form, comp, canonical, form in directSet)
        }
        val toks = listOf(target.itemText, target.subcategory)
            .flatMap { diagTokens(it) }
            .distinct()
        return DiagProfile(
            directForms = directList,
            aliasForms = aliasList,
            forms = forms,
            formInfos = formInfos,
            tokens = toks,
            longTokens = toks.filter { it.length >= 3 },
            category = target.category.trim(),
        )
    }

    private data class Breakdown(
        val lexical: Double,
        val kind: String,
        val detail: String,
        val exact: Double,
        val alias: Double,
        val prefix: Double,
        val token: Double,
        val tag: Double,
        val category: Double,
    )

    private fun diagBreakdown(target: SubredditMenuTarget, entry: SubredditEntry): Breakdown {
        val profile = diagProfile(target)
        val entryLower = entry.name.lowercase()
        val entryCompact = diagCompact(entry.name)
        val nameAliases = DIAG_ALIASES[entryCompact]
        val entryCanonical = if (nameAliases.isNullOrEmpty()) {
            entryCompact
        } else {
            diagCompact(nameAliases.first())
        }
        var exact = 0.0
        var alias = 0.0
        var prefix = 0.0
        var token = 0.0
        var tag = 0.0
        var category = 0.0
        var bestKind = "none"
        var bestDetail = ""
        fun consider(value: Double, kind: String, detail: String) {
            if (value > maxOf(exact, alias, prefix, token, tag, category)) {
                bestKind = kind
                bestDetail = detail
            }
            when (kind) {
                "exact_name" -> if (value > exact) exact = value
                "exact_alias" -> if (value > alias) alias = value
                "prefix" -> if (value > prefix) prefix = value
                "token" -> if (value > token) token = value
                "tag" -> if (value > tag) tag = value
                "category" -> if (value > category) category = value
            }
        }
        for (info in profile.formInfos) {
            val formCompact = info.compact
            if (formCompact.isEmpty()) continue
            if (formCompact == entryCompact ||
                info.compact == entryLower ||
                (!info.direct && info.canonical.isNotEmpty() && info.canonical == entryCanonical)
            ) {
                if (info.direct) consider(1.0, "exact_name", "form=${info.raw}") else
                    consider(0.95, "exact_alias", "form=${info.raw}->canonical=${info.canonical}")
                continue
            }
            if (entryCompact.length >= 4 && formCompact.length >= 4) {
                val ceiling = if (info.direct) 1.0 else 0.88
                when {
                    entryCompact.startsWith(formCompact) -> consider(
                        minOf(0.86, ceiling),
                        "prefix",
                        "entry.startsWith(form=${info.raw})",
                    )
                    formCompact.startsWith(entryCompact) -> consider(
                        minOf(0.82, ceiling),
                        "prefix",
                        "form=${info.raw}.startsWith(entry)",
                    )
                    entryCompact.contains(formCompact) -> consider(
                        minOf(0.78, ceiling),
                        "prefix",
                        "entry.contains(form=${info.raw})",
                    )
                }
            }
        }
        val queryTokens = profile.longTokens
        if (queryTokens.isNotEmpty()) {
            val hits = queryTokens.filter { entryLower.contains(it) }
            if (hits.isNotEmpty()) {
                val coverage = hits.size.toDouble() / queryTokens.size.toDouble()
                val score = when {
                    coverage >= 0.999 -> 0.84
                    coverage >= 0.5 -> 0.55 + 0.25 * coverage
                    else -> 0.42 + 0.18 * coverage
                }
                consider(score, "token", "coverage=$hits/${queryTokens.size}")
            }
            val keywordHits = queryTokens.count { entry.keywords.contains(it, ignoreCase = true) }
            val categoryHits = queryTokens.count { entry.category.contains(it, ignoreCase = true) }
            val tagSignal = (keywordHits.toDouble() / queryTokens.size) * 0.22 +
                (categoryHits.toDouble() / queryTokens.size) * 0.12
            if (tagSignal > 0.0) {
                consider(
                    minOf(0.44, tagSignal),
                    "tag",
                    "kw=$keywordHits/${queryTokens.size} cat=$categoryHits/${queryTokens.size}",
                )
            }
            if (entry.category.isNotBlank() && profile.category.isNotEmpty() &&
                entry.category.equals(profile.category, ignoreCase = true)
            ) {
                val categoryWords = diagTokens(profile.category)
                if (categoryWords.isNotEmpty() &&
                    categoryWords.all { word ->
                        profile.tokens.any { it == word } ||
                            profile.forms.any { it.contains(word, ignoreCase = true) }
                    }
                ) {
                    consider(0.72, "category", "category=${profile.category}")
                }
            }
        }
        val lexical = SubredditMatcher.lexicalScore(target, entry)
        // The production score is the maximum of these branches; keep a guard so
        // this diagnostic table can never drift silently from production.
        val branchMax = maxOf(exact, alias, prefix, token, tag, category)
        if (kotlin.math.abs(lexical - branchMax) > 1e-9) {
            bestKind = "mismatch"
            bestDetail = "prod=$lexical branch=$branchMax"
        }
        return Breakdown(lexical, bestKind, bestDetail, exact, alias, prefix, token, tag, category)
    }

    @Test
    fun `subreddit top 10 breakdown and timing on real bundled asset`() = runBlocking {
        val started = System.nanoTime()
        val entries = loadSubredditAsset()
        val parseAndReadMs = (System.nanoTime() - started) / 1_000_000L
        val indexStarted = System.nanoTime()
        val index = FastSubredditIndex(entries)
        val indexBuildMs = (System.nanoTime() - indexStarted) / 1_000_000L
        println(
            "P6DIAG subreddit cold_load entries=${entries.size} " +
                "parseAndReadMs=$parseAndReadMs indexBuildMs=$indexBuildMs " +
                "totalMs=${parseAndReadMs + indexBuildMs}",
        )

        val topics = listOf(
            "Fortnite",
            "Minecraft",
            "Rust",
            "Apex",
            "Dune",
            "Go",
            "Counter-Strike",
            "League of Legends",
        )
        for (topic in topics) {
            val target = SubredditMenuTarget(topic)
            val profile = diagProfile(target)
            val ids = index.candidates(profile.forms, profile.tokens)
            data class RankedDiag(
                val entry: SubredditEntry,
                val breakdown: Breakdown,
                val subsBoost: Double,
                val dominanceBonus: Double,
                val total: Double,
            )

            val prelim = ids.map { id ->
                val entry = entries[id]
                val breakdown = diagBreakdown(target, entry)
                entry to breakdown
            }.filter { it.second.lexical > 0.05 }
            val bestExactNameSubscribers = prelim.maxOfOrNull { (entry, b) ->
                if (b.lexical >= 0.999) entry.subscribers else 0L
            } ?: 0L
            val scored = prelim.map { (entry, breakdown) ->
                val subsBoost = SubredditMatcher.subscriberBoost(entry)
                val dominance = SubredditMatcher.dominanceBonus(
                    breakdown.lexical,
                    entry.subscribers,
                    bestExactNameSubscribers,
                )
                RankedDiag(
                    entry = entry,
                    breakdown = breakdown,
                    subsBoost = subsBoost,
                    dominanceBonus = dominance,
                    total = breakdown.lexical + subsBoost + dominance,
                )
            }.sortedWith(
                compareByDescending<RankedDiag> { it.total }
                    .thenByDescending { it.entry.subscribers }
                    .thenBy { it.entry.name.lowercase() },
            )
            println(
                "P6DIAG subreddit topic=\"$topic\" forms=${profile.forms} " +
                    "tokens=${profile.tokens} candidatePool=${ids.size} scored=${scored.size} " +
                    "bestExactNameSubs=$bestExactNameSubscribers",
            )
            scored.take(10).forEachIndexed { rank, diag ->
                val entry = diag.entry
                val b = diag.breakdown
                println(
                    String.format(
                        Locale.US,
                        "P6DIAG subreddit_rank topic=\"%s\" rank=%d name=%s subs=%d category=%s " +
                            "tags=\"%s\" exact=%.3f alias=%.3f prefix=%.3f token=%.3f tag=%.3f " +
                            "categoryScore=%.3f lexical=%.3f subsBoost=%.3f dominance=%.3f total=%.3f " +
                            "branch=%s detail=\"%s\" eligible=%s",
                        topic,
                        rank + 1,
                        entry.name,
                        entry.subscribers,
                        entry.category,
                        entry.keywords.substringBefore(' '),
                        b.exact,
                        b.alias,
                        b.prefix,
                        b.token,
                        b.tag,
                        b.category,
                        b.lexical,
                        diag.subsBoost,
                        diag.dominanceBonus,
                        diag.total,
                        b.kind,
                        b.detail,
                        b.lexical >= SubredditMatcher.MIN_LEXICAL_SCORE,
                    ),
                )
            }
            val results = SubredditMatcher.match(entries, target, limit = 4)
            println(
                "P6DIAG subreddit_match topic=\"$topic\" result=" +
                    results.joinToString(", ") {
                        String.format(
                            Locale.US,
                            "r/%s(subs=%d,score=%.3f)",
                            it.entry.name,
                            it.entry.subscribers,
                            it.score,
                        )
                    },
            )

            // Warm up then measure 30 matches for this topic.
            repeat(3) { SubredditMatcher.match(entries, target, limit = 4) }
            val times = ArrayList<Long>(30)
            repeat(30) {
                val t0 = System.nanoTime()
                SubredditMatcher.match(entries, target, limit = 4)
                times += (System.nanoTime() - t0) / 1000L // microseconds
            }
            val sorted = times.sorted()
            println(
                String.format(
                    Locale.US,
                    "P6DIAG subreddit_timing topic=\"%s\" runs=%d minUs=%d medianUs=%d " +
                        "avgUs=%.1f p95Us=%d maxUs=%d",
                    topic,
                    times.size,
                    sorted.first(),
                    sorted[sorted.size / 2],
                    times.average(),
                    sorted[(sorted.size * 95) / 100],
                    sorted.last(),
                ),
            )
        }
    }

    @Test
    fun `reddit planning hot path timing on real subreddit asset`() = runBlocking {
        val entries = loadSubredditAsset()
        suspend fun timed(label: String, block: suspend () -> String) {
            val started = System.nanoTime()
            val detail = block()
            val ms = (System.nanoTime() - started) / 1_000_000L
            println("P6DIAG reddit_hotpath step=$label ms=$ms $detail")
        }
        var sfwSize = 0
        var nsfwSize = 0
        timed("sfwPool") {
            sfwSize = SubredditDeckPolicy.sfwPool(entries).size
            "size=$sfwSize"
        }
        timed("nsfwPool") {
            nsfwSize = SubredditDeckPolicy.nsfwPool(entries).size
            "size=$nsfwSize"
        }
        var poolSize = 0
        timed("fallbackExpandedPool") {
            poolSize = FallbackQueryPolicy.expandedPool(0.5, 0.5).size
            "size=$poolSize"
        }
        timed("selectRandomQueries36") {
            val selected = RedditDiscoveryPolicy.selectRandomQueries(
                seedQueries = emptyList(),
                count = 36,
                formatMix = 0.5,
                random = Random(6101),
            )
            "selected=${selected.size} sample=${selected.take(3).map { it.text }}"
        }
        timed("selectRandomQueries3") {
            val selected = RedditDiscoveryPolicy.selectRandomQueries(
                seedQueries = emptyList(),
                count = 3,
                formatMix = 0.5,
                random = Random(6102),
            )
            "selected=${selected.size}"
        }
        timed("selectRandomQueries36_cached") {
            val selected = RedditDiscoveryPolicy.selectRandomQueries(
                seedQueries = emptyList(),
                count = 36,
                formatMix = 0.5,
                random = Random(6103),
            )
            "selected=${selected.size} fallbackCache=${FallbackQueryPolicy.expandedPoolCacheSize()} " +
                "auditCache=${TopicSuffixPolicy.auditCacheSize()} " +
                "auditedCache=${RedditDiscoveryPolicy.auditedFallbackCacheSize()}"
        }
    }

    // ------------------------------------------------------------------
    // 2. 3 consecutive Refeed query trace on real 402k seed
    // ------------------------------------------------------------------

    private data class MenuCase(val label: String, val topics: List<String>)

    private data class PlannedSlot(
        val run: Int,
        val source: String,
        val text: String,
        val reason: String,
        val provenanceSource: String,
        val targetEntityId: Long,
        val seedEntityId: Long,
        val matchedTopic: String,
    )

    @Test
    fun `three consecutive refeeds trace menu Fornite and three item menu on real seed`() = runBlocking {
        val cases = listOf(
            MenuCase("fortnite_only", listOf("Fortnite")),
            MenuCase("three_item", listOf("Fortnite", "Minecraft", "Dune")),
        )
        for (case in cases) {
            simulateRefeeds(case)
        }
    }

    private suspend fun simulateRefeeds(case: MenuCase) {
        val baseNow = 1_800_000_000_000L
        val seedBase = 6100
        val menuItems = case.topics.mapIndexed { index, topic ->
            StoredMenuItem(
                id = "p6_${index}_${topic.lowercase().replace(Regex("[^a-z0-9]+"), "_")}",
                topic = topic,
                weight = 1.0,
                source = "USER",
                locked = true,
            )
        }
        val profile = StoredUserProfile(
            menuItems = menuItems,
            comfortMix = 0.5,
            formatMix = 0.5,
            popularityMix = 0.5,
            noveltyMix = 0.5,
        )
        var history: List<QueryHistoryEntry> = emptyList()
        var clockNow = baseNow
        val provider = GraphQueryProvider(
            openCore = { core },
            isGraphBusy = { false },
            historyReader = { history },
            historyAppender = { incoming -> history = QueryHistoryCodec.merge(history, incoming) },
            clock = { clockNow },
            referenceYear = 2026,
        )
        val allSlots = ArrayList<PlannedSlot>()
        val queryToCandidate = HashMap<String, GraphQueryCandidate>()
        val targetIdByText = HashMap<String, Long>()

        println("P6DIAG query_trace case=${case.label} menu=${case.topics} baseNow=$baseNow")
        for (run in 1..3) {
            val now = baseNow + (run - 1) * 60_000L
            clockNow = now
            val recentEntries = history
            val menuRotationOffset = run - 1
            val randomPlan = Random(seedBase + run * 13)
            val randomMix = Random(seedBase + run * 13 + 101)
            val randomRoute = Random(seedBase + run * 13 + 202)
            val pool = provider.planForProfile(
                profile = profile,
                blacklist = emptyList(),
                targetCount = QueryMixPolicy.MAX_QUERIES,
                noveltyMix = profile.noveltyMix,
                referenceYear = 2026,
                nowMs = now,
                random = randomPlan,
            )
            val mix = QueryMixPolicy.mix(
                menu = profile.menuItems.map {
                    QueryMixPolicy.MenuSeed(
                        topic = MenuPolicy.searchTopic(it),
                        weight = it.weight,
                        category = it.category,
                        subcategory = it.subcategory,
                    )
                },
                comfort = profile.comfortMix,
                formatMix = profile.formatMix,
                blacklist = emptyList(),
                allowedLanguages = listOf("en"),
                popularityMix = profile.popularityMix,
                random = randomMix,
                recentEntries = recentEntries,
                nowMs = now,
                graphPool = pool,
            )
            val fallbacks = mix.queries.filter { it.reason == QueryMixPolicy.REASON_FALLBACK }
                .map { it.text }

            val routes = SourceQueryRouter.route(
                queries = mix.queries,
                weights = SourceWeightPolicy.BALANCED,
                available = SourceWeightPolicy.SOURCES.toSet(),
                allowedLanguages = listOf("en"),
                random = randomRoute,
                menuRotationOffset = menuRotationOffset,
                preferDistinctVariants = true,
            ).routes
            // Mirrors DiscoveryWorker.loadSnapshot: record routed menu/fallback
            // queries through the rich history path, then routed graph only.
            val dispatchedMenuFallback = routes.values.flatten()
                .filter {
                    it.reason == QueryMixPolicy.REASON_MENU ||
                        it.reason == QueryMixPolicy.REASON_FALLBACK
                }
                .distinctBy { QueryHistoryCodec.normalizedKey(it.text) }
                .map { query ->
                    QueryHistoryEntry(
                        query = QueryHistoryCodec.cleanQuery(query.text),
                        lastUsedAtMs = now,
                        matchedTopic = if (query.reason == QueryMixPolicy.REASON_MENU) {
                            query.menuItem
                        } else {
                            ""
                        },
                    )
                }
            history = QueryHistoryCodec.merge(history, dispatchedMenuFallback)
            val candidateByText = HashMap<String, GraphQueryCandidate>()
            for (candidate in pool.candidates) {
                candidateByText.putIfAbsent(
                    QueryHistoryCodec.normalizedKey(candidate.query),
                    candidate,
                )
                queryToCandidate[QueryHistoryCodec.normalizedKey(candidate.query)] = candidate
            }
            val dispatchedGraph = routes.values.flatten()
                .filter { it.provenance.source == QueryMixPolicy.QueryProvenance.GRAPH }
                .distinctBy { QueryHistoryCodec.normalizedKey(it.text) }
                .mapNotNull { query ->
                    candidateByText[QueryHistoryCodec.normalizedKey(query.text)]
                }
            val graphInRoutes = routes.values.flatten()
                .count { it.provenance.source == QueryMixPolicy.QueryProvenance.GRAPH }
            val graphInMix = mix.queries.count { it.provenance.source == QueryMixPolicy.QueryProvenance.GRAPH }
            provider.recordDispatched(pool, dispatchedGraph)
            val graphRecorded = history.count {
                it.lastUsedAtMs == now && it.targetEntityId != 0L
            }

            val stats = pool.stats
            println(
                "P6DIAG query_run case=${case.label} run=$run now=$now " +
                    "graphAvailable=${pool.fallbackReason.isBlank()} fallbackReason=\"${pool.fallbackReason}\" " +
                    "graphCandidates=${pool.candidates.size} graphInMix=$graphInMix " +
                    "graphInRoutes=$graphInRoutes graphRecordedDistinct=$graphRecorded " +
                    "mixSize=${mix.queries.size} menu=${mix.queries.count { it.reason == QueryMixPolicy.REASON_MENU }} " +
                    "graph=${mix.queries.count { it.reason == QueryMixPolicy.REASON_GRAPH }} " +
                    "fallback=${fallbacks.size} " +
                    "menuShare=${String.format(Locale.US, "%.3f", mix.menuShare)} " +
                    "graphShare=${String.format(Locale.US, "%.3f", mix.graphShare)} " +
                    "fallbackShare=${String.format(Locale.US, "%.3f", mix.fallbackShare)} " +
                    "poolSize=${stats?.poolSize ?: 0} skippedCooldown=${stats?.skippedCooldown ?: 0} " +
                    "skippedDedupe=${stats?.skippedDedupe ?: 0} skippedQuota=${stats?.skippedQuota ?: 0} " +
                    "relaxation=${stats?.relaxationStepsUsed ?: emptyList<String>()} " +
                    "domains=${stats?.countsByDomain ?: emptyMap<String, Int>()} " +
                    "paths=${stats?.countsBySamplingPath ?: emptyMap<String, Int>()} " +
                    "planElapsedMs=${pool.elapsedMs} " +
                    "menuBare=${mix.menuStats.selectedBare} menuCombos=${mix.menuStats.selectedCombos} " +
                    "menuCooledSkipped=${mix.menuStats.cooledSkipped} " +
                    "menuFallbackRepeats=${mix.menuStats.fallbackRepeats} " +
                    "menuFallbackReason=\"${mix.menuStats.fallbackReason}\" " +
                    "historyEntries=${history.size}",
            )
            val routedCounts = routes.mapValues { it.value.size }
            println("P6DIAG query_run_routes case=${case.label} run=$run routes=$routedCounts")
            val dispatchedGraphKeys = dispatchedGraph
                .mapTo(HashSet()) { QueryHistoryCodec.normalizedKey(it.query) }
            val unrecordedGraph = pool.candidates.filter { candidate ->
                QueryHistoryCodec.normalizedKey(candidate.query) !in dispatchedGraphKeys
            }
            println(
                "P6DIAG query_run_unrecorded case=${case.label} run=$run " +
                    "graphCandidatesNotDispatched=${unrecordedGraph.size} " +
                    "fallbackNotInRecordEmitted=${fallbacks.size} " +
                    "fallbackSamples=${fallbacks.take(5)} " +
                    "graphUnrecordedSamples=${unrecordedGraph.take(5).map { it.query }}",
            )

            val queryByText = mix.queries.associateBy { it.text.trim().lowercase() }
            val plansByText = HashMap<String, SourceFetchPlanPolicy.SourceFetchPlan>()
            SourceWeightPolicy.SOURCES.forEachIndexed { sourceIndex, source ->
                val quota = SourceFetchPlanPolicy.FIXED_QUOTAS[source] ?: 0
                val plan = SourceFetchPlanPolicy.plan(
                    source = source,
                    quota = quota,
                    queries = routes[source].orEmpty(),
                    dials = SourceFetchPlanPolicy.FetchDials(
                        formatMix = profile.formatMix,
                        popularityMix = profile.popularityMix,
                        allowedLanguages = listOf("en"),
                        timeRange = TimeRange.YEAR,
                        timeRangeCutoffMs = 0L,
                    ),
                    random = Random(seedBase + run * 100 + sourceIndex),
                    attemptedQueries = emptySet(),
                    menuSubreddits = emptyList(),
                    menuTopics = profile.menuItems.map {
                        RedditDiscoveryPolicy.MenuTopic(
                            query = MenuPolicy.searchTopic(it),
                            menuItem = it.topic,
                            category = it.category,
                            subcategory = it.subcategory,
                            weight = it.weight,
                        )
                    },
                )
                plansByText[source] = plan
                for (q in plan.queries) {
                    val key = QueryHistoryCodec.normalizedKey(q.text)
                    val candidate = candidateByText[key] ?: queryToCandidate[key]
                    val targetId = candidate?.targetEntityId
                        ?: q.provenance.targetEntityId.takeIf { it != 0L }
                        ?: 0L
                    if (targetId != 0L) targetIdByText[key] = targetId
                    allSlots += PlannedSlot(
                        run = run,
                        source = source,
                        text = q.text,
                        reason = q.reason,
                        provenanceSource = q.provenance.source,
                        targetEntityId = targetId,
                        seedEntityId = candidate?.seedEntityId ?: q.provenance.seedEntityId,
                        matchedTopic = candidate?.matchedTopic.orEmpty(),
                    )
                }
                println(
                    "P6DIAG query_plan case=${case.label} run=$run source=$source quota=$quota " +
                        "planSize=${plan.queries.size} reasonCounts=${plan.reasonCounts} " +
                        "queries=${plan.queries.joinToString(" | ") { "${it.text}[${it.reason}/${it.provenance.source}]" }}",
                )
            }

            // Intra-run exact repeats across platforms.
            val runSlots = allSlots.filter { it.run == run }
            val byText = runSlots.groupBy { it.text.trim().lowercase() }
            val multiPlatform = byText.filterValues { slots ->
                slots.map { it.source }.distinct().size >= 2
            }
            println(
                "P6DIAG query_run_cross_platform case=${case.label} run=$run " +
                    "plannedSlots=${runSlots.size} distinctTexts=${byText.size} " +
                    "multiPlatformTextCount=${multiPlatform.size} " +
                    "multiPlatformSamples=" + multiPlatform.entries.take(12).joinToString(" ; ") { (text, slots) ->
                        "\"$text\"->${slots.map { it.source }.distinct().sorted()}"
                    },
            )
            // Target entity repeats within the run.
            val runTargets = runSlots.filter { it.targetEntityId != 0L }
            val byTarget = runTargets.groupBy { it.targetEntityId }
            val repeatedTargets = byTarget.filterValues { it.size > 1 }
            println(
                "P6DIAG query_run_targets case=${case.label} run=$run " +
                    "graphPlannedSlots=${runTargets.size} distinctTargets=${byTarget.size} " +
                    "repeatedTargetEntities=${repeatedTargets.size} " +
                    "repeatedTargetSamples=" + repeatedTargets.entries.take(8).joinToString(" ; ") { (id, slots) ->
                        "id=$id(${slots.map { it.text }.distinct()})"
                    },
            )
        }

        // Cross-run repeats per platform and overall.
        val bySourceText = allSlots.groupBy { it.source to it.text.trim().lowercase() }
        val exactRepeats = bySourceText.filterValues { it.map { slot -> slot.run }.distinct().size > 1 }
        val byText = allSlots.groupBy { it.text.trim().lowercase() }
        val crossRunTexts = byText.filterValues { it.map { slot -> slot.run }.distinct().size > 1 }
        val exactDistinctTexts = byText.size
        println(
            "P6DIAG query_repeats case=${case.label} totalPlannedSlots=${allSlots.size} " +
                "distinctTexts=$exactDistinctTexts exactRepeatedDistinctTexts=${crossRunTexts.size} " +
                "samePlatformCrossRunRepeats=${exactRepeats.size}",
        )
        println(
            "P6DIAG query_repeats_exact case=${case.label} " +
                crossRunTexts.entries.take(30).joinToString(" ; ") { (text, slots) ->
                    "\"$text\"->runs=${slots.map { it.run }.distinct().sorted()} " +
                        "platforms=${slots.map { it.source }.distinct().sorted()} " +
                        "reasons=${slots.map { it.reason }.distinct()}"
                },
        )
        println(
            "P6DIAG query_repeats_same_platform case=${case.label} " +
                exactRepeats.entries.take(30).joinToString(" ; ") { (key, slots) ->
                    "${key.first}:\"${key.second}\" runs=${slots.map { it.run }.distinct().sorted()}"
                },
        )

        // Normalized-stem/root near repeats (distinct exact strings that share stems).
        val distinctTexts = allSlots.map { it.text }.distinctBy { it.trim().lowercase() }
        val keys = distinctTexts.map { it to QueryTextKey.of(it) }
        val stemRepeats = ArrayList<String>()
        val nearRepeats = ArrayList<String>()
        for (i in distinctTexts.indices) {
            for (j in i + 1 until distinctTexts.size) {
                val a = keys[i]
                val b = keys[j]
                val stemsA = a.second.stems.toSet()
                val stemsB = b.second.stems.toSet()
                val shared = stemsA.intersect(stemsB)
                if (shared.isNotEmpty() && a.second.normalized != b.second.normalized) {
                    val sameEntity = false
                    val near = GraphQueryDedupePolicy.isNearDuplicate(a.second, b.second, sameEntity)
                    if (near) {
                        nearRepeats += "${a.first} <> ${b.first} shared=$shared"
                    } else if (stemRepeats.size < 40) {
                        stemRepeats += "${a.first} <> ${b.first} shared=$shared"
                    }
                }
            }
        }
        println(
            "P6DIAG query_stem_repeats case=${case.label} distinctTexts=${distinctTexts.size} " +
                "nearDuplicatePairs=${nearRepeats.size} " +
                "nearDuplicateSamples=${nearRepeats.take(20)} " +
                "sharedStemNonNearSamples=${stemRepeats.take(20)}",
        )

        // Target entity repeats across all runs.
        val targetSlots = allSlots.filter { it.targetEntityId != 0L }
        val targetGroups = targetSlots.groupBy { it.targetEntityId }
        val repeatedTargetEntities = targetGroups.filterValues { slots ->
            slots.map { it.run }.distinct().size > 1 || slots.map { it.text.lowercase() }.distinct().size > 1
        }
        println(
            "P6DIAG query_target_repeats case=${case.label} graphPlannedSlots=${targetSlots.size} " +
                "distinctTargetEntities=${targetGroups.size} repeatedTargetEntities=${repeatedTargetEntities.size} " +
                "samples=" + repeatedTargetEntities.entries.take(15).joinToString(" ; ") { (id, slots) ->
                    "id=$id runs=${slots.map { it.run }.distinct().sorted()} " +
                        "queries=${slots.map { it.text }.distinct().take(4)}"
                },
        )

        // History summary and entry metadata coverage.
        val historyWithTarget = history.count { it.targetEntityId != 0L }
        val historyLegacy = history.count { it.targetEntityId == 0L }
        val historyFallbackKeys = history.filter { entry ->
            entry.targetEntityId == 0L && entry.query.lowercase() in
                QueryMixPolicy.mix(
                    menu = profile.menuItems.map {
                        QueryMixPolicy.MenuSeed(
                            topic = MenuPolicy.searchTopic(it),
                            weight = it.weight,
                            category = it.category,
                            subcategory = it.subcategory,
                        )
                    },
                    comfort = profile.comfortMix,
                    formatMix = profile.formatMix,
                    allowedLanguages = listOf("en"),
                    popularityMix = profile.popularityMix,
                    random = Random(1),
                    count = 100,
                ).queries.map { it.text.lowercase() }.toSet()
        }
        println(
            "P6DIAG query_history case=${case.label} totalEntries=${history.size} " +
                "withTargetEntity=$historyWithTarget legacyOrFallbackNoTarget=$historyLegacy " +
                "fallbackLikeEntries=${historyFallbackKeys.size} " +
                "capacity=${QueryHistoryCodec.MAX_ENTRIES} legacyRecentWindow=${QueryHistoryStore.COOLDOWN}",
        )

        // Multi-platform same topic string summary across all 3 runs.
        val allByText = allSlots.groupBy { it.text.trim().lowercase() }
        val multiPlatformAll = allByText.filterValues { slots ->
            slots.map { it.source }.distinct().size >= 2
        }
        val platformPairCounts = multiPlatformAll.values.flatMap { slots ->
            val sources = slots.map { it.source }.distinct()
            val pairs = ArrayList<String>()
            for (i in sources.indices) for (j in i + 1 until sources.size) {
                pairs += listOf(sources[i], sources[j]).sorted().joinToString("+")
            }
            pairs
        }.groupingBy { it }.eachCount().toSortedMap()
        println(
            "P6DIAG query_multi_platform_summary case=${case.label} " +
                "distinctTextsAcrossRuns=${allByText.size} multiPlatformTexts=${multiPlatformAll.size} " +
                "pairCounts=$platformPairCounts " +
                "samples=" + multiPlatformAll.entries.take(15).joinToString(" ; ") { (text, slots) ->
                    "\"$text\"->${slots.map { it.source }.distinct().sorted()}"
                },
        )
    }

    companion object {
        private val NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")
        private val DIAG_STOP_WORDS = setOf(
            "the", "a", "an", "of", "for", "and", "or", "in", "on", "to", "at",
            "my", "your", "our", "with", "about", "best", "video", "videos",
            "is", "it", "be", "by", "as", "if", "no", "so", "up", "we", "he",
            "me", "us", "do", "am",
            "clip", "clips", "short", "shorts", "compilation", "compilations",
            "highlight", "highlights", "moment", "moments", "guide", "tutorial",
            "review", "history", "gameplay", "documentary", "documentaries",
            "full", "live", "new", "top", "vs", "edit", "edits", "4k", "hd",
        )
        private val DIAG_ALIASES: Map<String, List<String>> = mapOf(
            "f1" to listOf("formula1", "formula 1"),
            "formula 1" to listOf("formula1", "f1"),
            "formula1" to listOf("f1"),
            "big bang theory" to listOf("bigbangtheory"),
            "the big bang theory" to listOf("bigbangtheory"),
            "csgo" to listOf("counterstrike", "globaloffensive"),
            "counter strike" to listOf("counterstrike", "globaloffensive"),
            "counter-strike" to listOf("counterstrike", "globaloffensive"),
            "league of legends" to listOf("leagueoflegends"),
            "lol" to listOf("leagueoflegends"),
            "counter strike global offensive" to listOf("globaloffensive"),
            "pc building" to listOf("buildapc", "pcmasterrace"),
            "pc build" to listOf("buildapc", "pcmasterrace"),
            "the office" to listOf("dundermifflin", "theoffice"),
            "star wars" to listOf("starwars"),
            "star trek" to listOf("startrek"),
            "big bang" to listOf("bigbangtheory"),
            "dr who" to listOf("doctorwho"),
            "doctor who" to listOf("doctorwho"),
            "warhammer 40k" to listOf("warhammer40k"),
            "40k" to listOf("warhammer40k"),
            "dnd" to listOf("dnd", "dungeonsanddragons"),
            "dungeons and dragons" to listOf("dungeonsanddragons", "dnd"),
            "soccer" to listOf("soccer", "football"),
            "football" to listOf("soccer", "football", "nfl"),
            "fitness" to listOf("fitness", "bodybuilding", "workout"),
            "workout" to listOf("fitness", "bodybuilding", "weightroom"),
            "movies" to listOf("movies", "truefilm", "film"),
            "film" to listOf("movies", "truefilm", "film"),
            "tv" to listOf("television", "television", "tv"),
            "programming" to listOf("programming", "learnprogramming", "coding"),
            "coding" to listOf("programming", "learnprogramming", "coding"),
            "linux" to listOf("linux", "linuxmemes", "archlinux", "unixporn"),
            "opensource" to listOf("opensource", "linux", "selfhosted"),
            "diy" to listOf("diy", "woodworking", "crafts"),
            "cooking" to listOf("cooking", "food", "recipes", "foodporn", "cookingforbeginners"),
            "food" to listOf("food", "cooking", "foodporn", "recipes"),
            "space" to listOf("space", "astronomy", "spacex", "nasa"),
            "science" to listOf("science", "askscience", "physics", "chemistry"),
            "history" to listOf("history", "askhistorians", "historymemes"),
            "cars" to listOf("cars", "autos", "cartalk", "mechanicadvice"),
            "music" to listOf("music", "listentothis", "wearethemusicmakers"),
            "art" to listOf("art", "drawing", "painting", "digitalart"),
            "anime" to listOf("anime", "manga", "anime recommend"),
            "gaming" to listOf("gaming", "games", "pcgaming", "patientgamers"),
            "minecraft" to listOf("minecraft", "minecraftbuilds", "feedthebeast"),
            "chess" to listOf("chess", "chessbeginners", "chesspuzzles", "lichess"),
            "go" to listOf("golang", "gogame"),
        )

        private fun repoRoot(): File {
            var root = File("").absoluteFile
            while (!File(root, "settings.gradle.kts").exists()) {
                root = root.parentFile ?: break
            }
            return root
        }

        private fun loadSubredditAsset(): List<SubredditEntry> {
            val file = File(repoRoot(), "app/src/main/assets/subreddits_index.bin")
            GZIPInputStream(file.inputStream(), 1 shl 15).bufferedReader(Charsets.UTF_8).use { reader ->
                return SubredditIndex.parseLines(reader.lineSequence())
            }
        }

        private lateinit var dbFile: File
        private lateinit var driver: JdbcSqlDriver
        private lateinit var core: EntityGraphCore

        @JvmStatic
        @BeforeClass
        fun importRealSeedOnce() {
            dbFile = File.createTempFile("feeder_phase6_diag_seed_", ".db")
            dbFile.delete()
            File(dbFile.path + "-wal").delete()
            File(dbFile.path + "-shm").delete()
            driver = JdbcSqlDriver.file(dbFile)
            core = EntityGraphCore(driver)
            core.initialize()
            val started = System.nanoTime()
            val result = EntitySeedImporter(core, driver).import(
                FileInputStream(File(repoRoot(), "app/src/main/assets/entities_seed.bin")),
            )
            val elapsed = (System.nanoTime() - started) / 1_000_000L
            assertTrue("real seed import failed: $result", result is SeedImportResult.Imported)
            assertTrue(core.countEntities() >= 380_000L)
            println(
                "P6DIAG seed_import entities=${core.countEntities()} " +
                    "relations=${core.countRelations()} elapsedMs=$elapsed",
            )
        }

        @JvmStatic
        @AfterClass
        fun closeRealSeed() {
            if (::driver.isInitialized) driver.close()
            if (::dbFile.isInitialized) {
                dbFile.delete()
                File(dbFile.path + "-wal").delete()
                File(dbFile.path + "-shm").delete()
            }
        }
    }
}
