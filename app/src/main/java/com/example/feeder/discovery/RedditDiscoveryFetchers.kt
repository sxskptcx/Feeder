package com.example.feeder.discovery

import android.content.Context
import android.util.Log
import com.example.feeder.discovery.reddit.EmbedRedditSource
import com.example.feeder.discovery.reddit.RedditFetchOutcome
import com.example.feeder.discovery.reddit.RedditFetchResult as SourceFetchResult
import com.example.feeder.discovery.reddit.RedditSessionCallbacks
import com.example.feeder.discovery.reddit.RedditSessionStore
import com.example.feeder.discovery.reddit.RedditSourceChain
import com.example.feeder.discovery.reddit.RedditSourceMode
import com.example.feeder.discovery.reddit.SearchEngineRedditSource
import com.example.feeder.discovery.reddit.ShredditWebViewPool
import com.example.feeder.discovery.reddit.ShredditWebViewSource
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * Structured result of one Reddit fetch with per-item provenance so the worker
 * can log the exact backend, scope, wire query, assigned query, user-facing
 * query and target subreddit without inferring/mirroring targetSubreddit from
 * resultSubreddit.
 */
data class RedditFetchResult(
    val items: List<FeedItem> = emptyList(),
    val metaByUrl: Map<String, RedditDiscoveryPolicy.ItemProvenance> = emptyMap(),
    val queries: List<String> = emptyList(),
)

/**
 * Provider-chained Reddit discovery:
 *  - ShredditWebViewSource (authenticated same-origin WebView) primary when
 *    connected for both scoped search and browse.
 *  - EmbedRedditSource zero-login primary/fallback.
 *  - SearchEngineRedditSource zero-login scoped search fallback.
 *  - Menu slots (paired/scoped search, subreddit browse, standalone topic),
 *    random unique-subreddit slots, and resultSubreddit uniqueness gate.
 */
internal object RedditDiscoveryFetchers {
    private const val TAG = "PlatformFetchers"
    private const val MAX_RANDOM_REDDIT_SLOTS = 36
    private const val MAX_MENU_CANDIDATE_VERIFICATIONS = 6
    /** Max random slots that use authenticated Shreddit per run (bounded pacing). */
    private const val MAX_SHREDDIT_RANDOM_SLOTS = RedditFetchBudgetPolicy.MAX_SHREDDIT_RANDOM_SLOTS
    private const val EMBED_TOPUP_CONCURRENCY = RedditFetchBudgetPolicy.EMBED_TOPUP_CONCURRENCY

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var hideRedditNsfwForSources: Boolean = true

    @Volatile
    private var shredditSource: ShredditWebViewSource? = null

    private fun sourceChain(
        allowShreddit: Boolean,
        cutoffEpochMs: Long,
    ): RedditSourceChain {
        val ctx = appContext
        val shreddit = if (allowShreddit) shredditSource else null
        val embed = EmbedRedditSource()
        val searchEngine = SearchEngineRedditSource(allowNsfw = { !hideRedditNsfwForSources })
        val callbacks = if (ctx != null) {
            RedditSessionCallbacks(
                onHealthy = { RedditSessionStore.markHealthy(ctx) },
                onFailure = { outcome, code ->
                    RedditSessionStore.markFailure(ctx, outcome, code)
                },
            )
        } else {
            RedditSessionCallbacks()
        }
        return RedditSourceChain(
            shreddit = shreddit,
            embed = embed,
            searchEngine = searchEngine,
            callbacks = callbacks,
            logger = { Log.i(TAG, "Reddit source $it") },
            timeoutMs = 15_000L,
        )
    }

    /** Creator/subreddit slot fetch through the pluggable provider chain. */
    internal suspend fun fetchSubredditForCreator(
        subreddit: String,
        themes: List<com.example.feeder.storage.ScopedTheme>,
        limit: Int,
        deadlineAtMs: Long?,
        cutoffEpochMs: Long,
    ): List<FeedItem> {
        if (limit <= 0) return emptyList()
        val sub = RedditDiscoveryPolicy.normalizeSubreddit(subreddit)
        if (sub.isEmpty()) return emptyList()
        val out = LinkedHashMap<String, FeedItem>()
        if (themes.isNotEmpty()) {
            for (theme in themes) {
                if (deadlineReached(deadlineAtMs)) break
                val chain = sourceChain(allowShreddit = true, cutoffEpochMs = cutoffEpochMs)
                val result = chain.search(
                    subreddit = sub,
                    query = theme.query,
                    sort = "relevance",
                    timeWindow = timeWindowForCutoff(cutoffEpochMs),
                    limit = limit,
                    deadlineAtMs = deadlineAtMs,
                    cutoffEpochMs = cutoffEpochMs,
                )
                for (item in result.items) {
                    if (out.size >= limit) break
                    out.putIfAbsent(item.pageUrl, item)
                }
            }
            return out.values.toList()
        }
        val chain = sourceChain(allowShreddit = true, cutoffEpochMs = cutoffEpochMs)
        val result = chain.browse(
            subreddit = sub,
            sort = "hot",
            limit = limit,
            deadlineAtMs = deadlineAtMs,
            cutoffEpochMs = cutoffEpochMs,
        )
        for (item in result.items) {
            if (out.size >= limit) break
            out.putIfAbsent(item.pageUrl, item)
        }
        return out.values.toList()
    }

    private fun backendLabel(result: SourceFetchResult): String = when (result.mode) {
        RedditSourceMode.AUTHENTICATED_SHREDDIT -> "shreddit-webview"
        RedditSourceMode.EMBED -> "reddit-embed"
        RedditSourceMode.SEARCH_ENGINE -> "search-engine"
    }

    private fun postIdOf(url: String): String =
        Regex("""/comments/([a-z0-9]{4,12})""", RegexOption.IGNORE_CASE)
            .find(url)?.groupValues?.getOrNull(1)?.lowercase().orEmpty()

    private fun verifyMerge(candidate: FeedItem, verified: FeedItem): FeedItem =
        verified.copy(
            pageUrl = verified.pageUrl.ifBlank { candidate.pageUrl },
            title = candidate.title.takeIf { it.isNotBlank() && it != "(Reddit video)" }
                ?: verified.title,
            creator = candidate.creator.takeIf { it.isNotBlank() && it != "u/unknown" }
                ?: verified.creator,
            durationSec = verified.durationSec.takeIf { it > 0 } ?: candidate.durationSec,
            thumbnailUrl = verified.thumbnailUrl.ifBlank { candidate.thumbnailUrl },
            description = candidate.description.ifBlank { verified.description },
            publishedAt = verified.publishedAt.takeIf { it > 0L } ?: candidate.publishedAt,
            isNsfw = verified.isNsfw || candidate.isNsfw || verified.isNsfw,
        )

    @Volatile
    private var deckStore: SubredditDeckStore? = null

    private data class DeckPools(
        val sfw: List<SubredditEntry>,
        val nsfw: List<SubredditEntry>,
    )

    @Volatile
    private var cachedDeckPools: DeckPools? = null
    @Volatile
    private var cachedDeckEntries: List<SubredditEntry>? = null

    private fun deckPools(entries: List<SubredditEntry>): DeckPools {
        val existing = cachedDeckPools
        if (existing != null && cachedDeckEntries === entries) return existing
        return synchronized(this) {
            val again = cachedDeckPools
            if (again != null && cachedDeckEntries === entries) {
                again
            } else {
                val built = DeckPools(
                    sfw = SubredditDeckPolicy.sfwPool(entries),
                    nsfw = SubredditDeckPolicy.nsfwPool(entries),
                )
                cachedDeckEntries = entries
                cachedDeckPools = built
                built
            }
        }
    }


    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        RedditSessionStore.init(app)
        SubredditIndex.init(app)
        if (deckStore == null) deckStore = SubredditDeckStore(app)
        if (shredditSource == null) {
            shredditSource = ShredditWebViewSource(
                executor = ShredditWebViewPool.executor(app),
                sessionConnected = { RedditSessionStore.isConnectedNow() },
                allowNsfw = { !hideRedditNsfwForSources },
                logger = { Log.i(TAG, "Shreddit $it") },
            )
        }
    }

    private data class RedditSlot(
        val index: Int,
        val query: QueryMixPolicy.Query,
        val slotKind: String,
        val menuTargeted: Boolean,
        val wantNsfw: Boolean,
        @Volatile var targetSubreddit: String? = null,
        @Volatile var assignedQuery: String = "-",
        @Volatile var userFacingQuery: String = "",
        val failedTargets: MutableSet<String> = HashSet(),
    )

    private data class BackendResult(
        val items: List<FeedItem> = emptyList(),
        val meta: Map<String, RedditDiscoveryPolicy.ItemProvenance> = emptyMap(),
        val produced: Int = 0,
        val outcome: EndpointBudgetPolicy.Outcome = EndpointBudgetPolicy.Outcome.EMPTY,
        val outcomeLabel: String = "",
        val slotProduced: Map<Int, Boolean> = emptyMap(),
    )


    private data class EmbedFeedOutcome(
        val items: List<FeedItem> = emptyList(),
        val rawCount: Int = 0,
        val outcome: EndpointBudgetPolicy.Outcome = EndpointBudgetPolicy.Outcome.EMPTY,
        val outcomeLabel: String = "EMPTY",
    )



    private data class MenuExecutionResult(
        val items: List<FeedItem>,
        val meta: Map<String, RedditDiscoveryPolicy.ItemProvenance>,
        val produced: Int,
        val slotProduced: Map<Int, Boolean>,
        val pairedMiss: Int,
        val webHits: Int,
        val apiHits: Int,
        val filteredHits: Int,
    )

    suspend fun fetchRedditDetailed(
        limit: Int,
        queries: List<QueryMixPolicy.Query> = emptyList(),
        telemetry: DiscoveryTelemetrySink = DiscoveryTelemetrySink.NONE,
        plan: SourceFetchPlanPolicy.SourceFetchPlan? = null,
        endpointIds: List<String> = emptyList(),
        deadlineAtMs: Long? = null,
        hideRedditNsfw: Boolean = true,
        round: Int = 0,
        excludedSubreddits: Set<String> = emptySet(),
        attemptedQueries: Set<String> = emptySet(),
        excludedUrls: Set<String> = emptySet(),
    ): RedditFetchResult {
        if (limit <= 0) return RedditFetchResult()
        hideRedditNsfwForSources = hideRedditNsfw
        appContext?.let { ctx ->
            runCatching { RedditSessionStore.refresh(ctx) }
        }
        val effective = (plan?.queries?.takeIf { it.isNotEmpty() } ?: queries)
            .map { query ->
                val clean = RedditDiscoveryPolicy.normalizeQuery(query.text)
                query.copy(text = clean)
            }
            .filter { it.text.isNotBlank() && QueryMixPolicy.isRealQuery(it.text) }
            .distinctBy { query ->
                "${RedditDiscoveryPolicy.slotKindOf(query)}|" +
                    "${RedditDiscoveryPolicy.normalizeSubreddit(query.targetSubreddit)}|" +
                    RedditDiscoveryPolicy.queryKey(query.text)
            }
        if (effective.isEmpty()) {
            Log.i(TAG, "Reddit skipped: query-only discovery needs queries")
            return RedditFetchResult()
        }
        val cutoffEpochMs = plan?.cutoffEpochMs ?: 0L
        val store = deckStore
        val persisted = store?.load() ?: SubredditDeckStore.State()
        val entries = if (SubredditIndex.isLoaded()) SubredditIndex.entries() else emptyList()
        val pools = deckPools(entries)
        val deck = SubredditDeckPolicy.Deck(
            sfwPool = pools.sfw,
            nsfwPool = if (hideRedditNsfw) emptyList() else pools.nsfw,
            cooldown = persisted.cooldown,
            random = Random.Default,
            remainingSfw = persisted.remainingSfw,
            remainingNsfw = persisted.remainingNsfw,
        )
        val executedSlotQueries = ConcurrentHashMap<Int, String>()
        val recentWindowExcluded = excludedSubreddits +
            persisted.cooldown +
            persisted.failedSubreddits
        val excludedPostIds = excludedUrls
            .asSequence()
            .map(::postIdOf)
            .filter { it.isNotEmpty() }
            .toSet()
        val prePlanStartedMs = System.currentTimeMillis()
        try {
            var selectRandomQueriesMs = 0L
            val slots = planSlots(
                effective = effective,
                quota = plan?.quota ?: limit,
                hideRedditNsfw = hideRedditNsfw,
                deck = deck,
                entries = entries,
                random = Random.Default,
                attemptedQueries = attemptedQueries,
                excludedSubreddits = excludedSubreddits,
                onSelectTiming = { selectRandomQueriesMs = it },
            )
            val prePlanMs = (System.currentTimeMillis() - prePlanStartedMs).coerceAtLeast(0L)
            val searchWindowStartMs = System.currentTimeMillis()
            val searchDeadlineAtMs = RedditFetchBudgetPolicy.searchDeadlineAt(
                runStartedMs = searchWindowStartMs,
                sourceDeadlineAtMs = deadlineAtMs,
            )
            Log.i(
                TAG,
                "round=$round reddit prePlanMs=$prePlanMs " +
                    "selectRandomQueriesMs=$selectRandomQueriesMs slots=${slots.size}",
            )
            if (slots.isEmpty()) {
                Log.i(TAG, "Reddit slot planning produced 0 slots")
                return RedditFetchResult()
            }
            val menuSlots = slots.filter { it.menuTargeted }
            val randomSlots = slots.filter { !it.menuTargeted }
            Log.i(
                TAG,
                "Reddit slot plan: slots=${slots.size} menu=${menuSlots.size} " +
                    "paired=${menuSlots.count { it.slotKind == RedditDiscoveryPolicy.SLOT_MENU_PAIRED }} " +
                    "menuSubreddit=${menuSlots.count { it.slotKind == RedditDiscoveryPolicy.SLOT_MENU_SUBREDDIT }} " +
                    "menuTopic=${menuSlots.count { it.slotKind == RedditDiscoveryPolicy.SLOT_MENU_TOPIC }} " +
                    "random=${randomSlots.size} searchBudgetMs=${searchDeadlineAtMs - searchWindowStartMs}",
            )
            for (slot in menuSlots) {
                Log.i(
                    TAG,
                    "round=$round menu slot=${slot.index} slotKind=${slot.slotKind} " +
                        "targetSubreddit=${slot.targetSubreddit?.let { "r/${RedditDiscoveryPolicy.normalizeSubreddit(it)}" } ?: "-"} " +
                        "query=\"${slot.query.text}\" assignedQuery=\"${slot.assignedQuery}\" " +
                        "over18=${slot.wantNsfw}",
                )
            }

            // Run scoped/global menu searches and fast random browse
            // concurrently: scoped search gets a clean sub-budget, while
            // browse fills the remaining quota without waiting behind search.
            val requestedQuota = (plan?.quota ?: limit).coerceAtLeast(1)
            var searchPhaseMs = 0L
            var browsePhaseMs = 0L
            val (menuResult, primary) = coroutineScope {
                val menuDeferred = if (menuSlots.isNotEmpty()) {
                    async {
                        val phaseStart = System.currentTimeMillis()
                        try {
                            fetchMenuSlots(
                            slots = menuSlots,
                            limit = limit,
                            deadlineAtMs = deadlineAtMs,
                            searchDeadlineAtMs = searchDeadlineAtMs,
                            cutoffEpochMs = cutoffEpochMs,
                            telemetry = telemetry,
                            hideRedditNsfw = hideRedditNsfw,
                            round = round,
                            entries = entries,
                            deck = deck,
                            store = store,
                            excludedSubreddits = excludedSubreddits,
                            executedSlotQueries = executedSlotQueries,
                            excludedPostIds = excludedPostIds,
                            )
                        } finally {
                            searchPhaseMs = (System.currentTimeMillis() - phaseStart).coerceAtLeast(0L)
                        }
                    }
                } else {
                    null
                }
                val primaryDeferred = if (randomSlots.isNotEmpty()) {
                    async {
                        val phaseStart = System.currentTimeMillis()
                        try {
                            fetchRedditViaBrowseChain(
                            slots = randomSlots,
                            limit = limit,
                            deadlineAtMs = deadlineAtMs,
                            telemetry = telemetry,
                            cutoffEpochMs = cutoffEpochMs,
                            deck = deck,
                            store = store,
                            hideRedditNsfw = hideRedditNsfw,
                            round = round,
                            excludedSubreddits = excludedSubreddits,
                            executedSlotQueries = executedSlotQueries,
                            excludedUrls = excludedUrls,
                            )
                        } finally {
                            browsePhaseMs = (System.currentTimeMillis() - phaseStart).coerceAtLeast(0L)
                        }
                    }
                } else {
                    null
                }
                val m = menuDeferred?.await()
                    ?: MenuExecutionResult(emptyList(), emptyMap(), 0, emptyMap(), 0, 0, 0, 0)
                val p = primaryDeferred?.await() ?: BackendResult()
                m to p
            }
            Log.i(
                TAG,
                "round=$round reddit phases searchMs=${searchPhaseMs.coerceAtLeast(0L)} " +
                    "browseMs=${browsePhaseMs.coerceAtLeast(0L)} " +
                    "searchBudgetMs=${searchDeadlineAtMs - searchWindowStartMs}",
            )
            if (randomSlots.isNotEmpty()) {
                telemetry.endpointOutcome(EndpointBudgetPolicy.REDDIT_EMBED, primary.outcome)
                Log.i(
                    TAG,
                    "Reddit browse chain primary: slots=${randomSlots.size} " +
                        "subs=${randomSlots.count { it.targetSubreddit != null }} " +
                        "candidates=${primary.produced} outcome=${primary.outcomeLabel.ifBlank { primary.outcome.name }} " +
                        "sessionConnected=${RedditSessionStore.isConnectedNow()} " +
                        "shredditAvailable=${shredditSource?.isAvailable() == true}",
                )
            }
            val randomMode = randomSlots.isNotEmpty()
            val rawItems = ArrayList<FeedItem>(menuResult.items.size + primary.items.size)
            rawItems += menuResult.items
            rawItems += primary.items
            val preDedupeCount = rawItems.size
            val afterSeenFilter = if (excludedUrls.isEmpty()) {
                rawItems
            } else {
                rawItems.filterNot { it.pageUrl in excludedUrls }
            }
            val seenDropped = rawItems.size - afterSeenFilter.size
            val uniqueRaw = afterSeenFilter.distinctBy { it.pageUrl }
            val rawCount = uniqueRaw.size
            val provenance = LinkedHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
            provenance.putAll(menuResult.meta)
            provenance.putAll(primary.meta)

            val windowed = TimeWindowPolicy.filterByCutoff(uniqueRaw, cutoffEpochMs)
            if (cutoffEpochMs > 0L) {
                Log.i(
                    TAG,
                    "Reddit time window cutoff=$cutoffEpochMs kept=${windowed.kept.size} " +
                        "droppedOlder=${windowed.droppedOlder} unknownAge=${windowed.unknownAge}",
                )
            }
            val nsfwFiltered = RedditNsfwPolicy.filterRedditBatch(windowed.kept, hideRedditNsfw)
            val nsfwDropped = windowed.kept.size - nsfwFiltered.size
            val selectionLimit = requestedQuota.coerceAtMost(limit)
            val menuUrls = windowed.kept.asSequence()
                .filter { provenance[it.pageUrl]?.menuTargeted == true }
                .mapTo(HashSet()) { it.pageUrl }
            val normalizedExcluded = recentWindowExcluded
                .mapTo(HashSet()) { RedditDiscoveryPolicy.normalizeSubreddit(it) }
            val selection = RedditDiscoveryPolicy.enforceUniqueResultSubreddits(
                items = nsfwFiltered,
                limit = selectionLimit,
                excludedSubreddits = normalizedExcluded,
                randomMode = randomMode,
                menuQueries = emptySet(),
                menuItemUrls = menuUrls,
                allowSubReuseFallback = true,
            )
            if (selection.subReuseFallback) {
                Log.w(
                    TAG,
                    "Reddit subReuseFallback=true reason=\"${selection.reason}\" " +
                        "selected=${selection.items.size} requested=$selectionLimit",
                )
            }
            val finalItems = SubredditDeckPolicy.spreadBySubreddit(selection.items)
            val countsBySub = HashMap<String, Int>()
            for (item in finalItems) {
                if (provenance[item.pageUrl]?.menuTargeted == true) continue
                val sub = RedditDiscoveryPolicy.resultSubredditOf(item)
                if (sub.isNotEmpty()) countsBySub[sub] = (countsBySub[sub] ?: 0) + 1
            }
            val finalMeta = LinkedHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
            for (item in finalItems) {
                val base = provenance[item.pageUrl] ?: RedditDiscoveryPolicy.ItemProvenance(
                    slot = -1,
                    backend = "unknown",
                    searchScope = RedditDiscoveryPolicy.SCOPE_GLOBAL,
                    wireQuery = "-",
                    assignedQuery = item.discoveryQuery,
                    userFacingQuery = item.discoveryQuery,
                    targetSubreddit = null,
                    menuTargeted = false,
                    slotKind = RedditDiscoveryPolicy.SLOT_RANDOM,
                )
                val sub = RedditDiscoveryPolicy.resultSubredditOf(item)
                val reused = !base.menuTargeted && sub.isNotEmpty() && (countsBySub[sub] ?: 0) > 1
                finalMeta[item.pageUrl] = if (reused) base.copy(subReuseFallback = true) else base
            }
            val executedQueries = slots
                .filter { executedSlotQueries.containsKey(it.index) }
                .map { executedSlotQueries[it.index]!! }
                .distinct()
            telemetry.queriesSent(executedQueries)
            val shredditCount = finalMeta.values.count { it.backend == "shreddit-webview" }
            val embedCount = finalMeta.values.count { it.backend == "reddit-embed" }
            val searchCount = finalMeta.values.count { it.backend == "search-engine" }
            Log.i(
                TAG,
                RedditDiscoveryPolicy.discoveredSummaryLine(
                    finalCount = finalItems.size,
                    asked = limit,
                    slots = slots.size,
                    shreddit = shredditCount,
                    embed = embedCount,
                    embedOutcome = if (embedCount > 0) "SUCCESS" else "EMPTY",
                    searchEngine = searchCount,
                    preDedupe = preDedupeCount,
                    urlDupDropped = preDedupeCount - rawCount,
                    raw = rawCount,
                    timeKept = windowed.kept.size,
                    nsfwDropped = nsfwDropped,
                    uniqueSubDropped = selection.duplicateSubredditDropped,
                    excludedSubDropped = selection.excludedSubredditDropped,
                    limitTrimmed = selection.limitTrimmed,
                    subReuseFallback = selection.subReuseFallback,
                    hideNsfw = hideRedditNsfw,
                    extraFields = "menuPaired=${menuResult.slotProduced.count { (idx, ok) -> ok && menuSlots.firstOrNull { it.index == idx }?.slotKind == RedditDiscoveryPolicy.SLOT_MENU_PAIRED }} " +
                        "pairedMiss=${menuResult.pairedMiss} " +
                        "menuWebHits=${menuResult.webHits} menuApiHits=${menuResult.apiHits} " +
                        "menuFilteredHits=${menuResult.filteredHits} seenDropped=$seenDropped",
                    queries = executedQueries,
                ),
            )
            return RedditFetchResult(
                items = finalItems,
                metaByUrl = finalMeta,
                queries = executedQueries,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (error.isHttpThrottle()) telemetry.throttled(error.message.orEmpty())
            else telemetry.error(error.message ?: "Reddit discovery failed")
            Log.w(TAG, "Reddit discovery failed", error)
            return RedditFetchResult()
        } finally {
            store?.recordFetch(
                drawn = deck.drawnNames,
                remainingSfw = deck.remainingSfwNames,
                remainingNsfw = deck.remainingNsfwNames,
            )
        }
    }

    // ------------------------------------------------------------------
    // Slot planning
    // ------------------------------------------------------------------

    private suspend fun planSlots(
        effective: List<QueryMixPolicy.Query>,
        quota: Int,
        hideRedditNsfw: Boolean,
        deck: SubredditDeckPolicy.Deck,
        entries: List<SubredditEntry>,
        random: Random,
        attemptedQueries: Set<String>,
        excludedSubreddits: Set<String>,
        onSelectTiming: (Long) -> Unit = {},
    ): List<RedditSlot> {
        currentCoroutineContext().ensureActive()
        val maxSlots = if (quota >= 10) {
            minOf(quota + 6, MAX_RANDOM_REDDIT_SLOTS)
        } else {
            maxOf(quota.coerceAtLeast(1), minOf(10, effective.size.coerceAtLeast(1)))
        }
        val menuQueries = effective.filter {
            RedditDiscoveryPolicy.slotKindOf(it) in setOf(
                RedditDiscoveryPolicy.SLOT_MENU_PAIRED,
                RedditDiscoveryPolicy.SLOT_MENU_SUBREDDIT,
                RedditDiscoveryPolicy.SLOT_MENU_TOPIC,
            )
        }.distinctBy {
            "${RedditDiscoveryPolicy.slotKindOf(it)}|" +
                "${RedditDiscoveryPolicy.normalizeSubreddit(it.targetSubreddit)}|" +
                RedditDiscoveryPolicy.queryKey(it.text)
        }
        val freeSeeds = effective.filter {
            RedditDiscoveryPolicy.slotKindOf(it) == RedditDiscoveryPolicy.SLOT_RANDOM
        }.distinctBy { RedditDiscoveryPolicy.queryKey(it.text) }

        val slots = ArrayList<RedditSlot>(maxSlots)
        val usedTargets = HashSet<String>()
        for (query in menuQueries) {
            if (slots.size >= maxSlots) break
            val kind = RedditDiscoveryPolicy.slotKindOf(query)
            val fixedTarget = when (kind) {
                RedditDiscoveryPolicy.SLOT_MENU_PAIRED,
                RedditDiscoveryPolicy.SLOT_MENU_SUBREDDIT,
                -> RedditDiscoveryPolicy.normalizeSubreddit(query.targetSubreddit).takeIf { it.isNotEmpty() }
                else -> null
            }
            val wantNsfw = !hideRedditNsfw &&
                ((fixedTarget != null && (
                    RedditNsfwPolicy.isKnownNsfwSubreddit(fixedTarget) ||
                        entries.firstOrNull { it.name.equals(fixedTarget, ignoreCase = true) }?.over18 == true
                    )))
            val assigned = when (kind) {
                RedditDiscoveryPolicy.SLOT_MENU_PAIRED,
                RedditDiscoveryPolicy.SLOT_MENU_TOPIC,
                -> query.text
                else -> "-"
            }
            slots += RedditSlot(
                index = slots.size,
                query = query,
                slotKind = kind,
                menuTargeted = true,
                wantNsfw = wantNsfw,
                targetSubreddit = fixedTarget,
                assignedQuery = assigned,
                userFacingQuery = when (kind) {
                    RedditDiscoveryPolicy.SLOT_MENU_PAIRED,
                    RedditDiscoveryPolicy.SLOT_MENU_TOPIC,
                    -> query.text
                    else -> ""
                },
            )
        }

        val menuCount = slots.size
        // Comfort=100% is a pure menu mix: do not inject random free slots
        // when the routed plan carries no RANDOM/free seeds. Random discovery
        // still expands to fill the quota when at least one free seed exists
        // (or when there are no menu slots at all, e.g. an empty Menu).
        val fillRandom = freeSeeds.isNotEmpty() || menuQueries.isEmpty()
        val randomNeeded = if (fillRandom) (maxSlots - menuCount).coerceAtLeast(0) else 0
        if (randomNeeded > 0) {
            currentCoroutineContext().ensureActive()
            val recentBlocked = menuQueries.map { it.text }
            val selectStartedMs = System.currentTimeMillis()
            val randomQueries = RedditDiscoveryPolicy.selectRandomQueries(
                seedQueries = freeSeeds,
                count = randomNeeded,
                formatMix = 0.5,
                random = random,
                recent = recentBlocked,
                attempted = attemptedQueries,
            )
            onSelectTiming((System.currentTimeMillis() - selectStartedMs).coerceAtLeast(0L))
            currentCoroutineContext().ensureActive()
            val excludedLower = excludedSubreddits
                .mapTo(HashSet()) { RedditDiscoveryPolicy.normalizeSubreddit(it) }
            val nsfwSlotIndex = if (!hideRedditNsfw && deck.hasNsfwPool) {
                (randomQueries.size / 2).coerceIn(0, (randomQueries.size - 1).coerceAtLeast(0))
            } else {
                -1
            }
            for ((index, query) in randomQueries.withIndex()) {
                if ((index and 0x07) == 0) currentCoroutineContext().ensureActive()
                if (slots.size >= maxSlots) break
                val wantNsfw = index == nsfwSlotIndex
                val matched = matchedSubreddits(
                    entries = entries,
                    query = query,
                    hideRedditNsfw = hideRedditNsfw,
                )
                val availablePreferred = matched.filter {
                    val clean = RedditDiscoveryPolicy.normalizeSubreddit(it)
                    clean !in excludedLower && clean !in usedTargets
                }
                val target = if (availablePreferred.isNotEmpty()) {
                    deck.drawUnique(
                        preferred = availablePreferred,
                        wantNsfw = wantNsfw,
                        exclude = excludedLower + usedTargets,
                    )
                } else {
                    deck.drawUnique(
                        preferred = emptyList(),
                        wantNsfw = wantNsfw,
                        exclude = excludedLower + usedTargets,
                    )
                } ?: continue
                val cleanTarget = RedditDiscoveryPolicy.normalizeSubreddit(target)
                if (cleanTarget.isEmpty() || !usedTargets.add(cleanTarget)) continue
                val matchedTarget = availablePreferred.any {
                    RedditDiscoveryPolicy.normalizeSubreddit(it) == cleanTarget
                }
                slots += RedditSlot(
                    index = slots.size,
                    query = query,
                    slotKind = RedditDiscoveryPolicy.SLOT_RANDOM,
                    menuTargeted = false,
                    wantNsfw = wantNsfw || RedditNsfwPolicy.isKnownNsfwSubreddit(cleanTarget),
                    targetSubreddit = cleanTarget,
                    // Only prefer/associate the random query when the target
                    // subreddit genuinely matched it; otherwise this is an
                    // honest pure subreddit browse slot with assignedQuery "-".
                    assignedQuery = if (matchedTarget) query.text else "-",
                    userFacingQuery = "",
                )
            }
        }
        return slots
    }

    private suspend fun matchedSubreddits(
        entries: List<SubredditEntry>,
        query: QueryMixPolicy.Query,
        hideRedditNsfw: Boolean,
    ): List<String> {
        if (entries.isEmpty()) return emptyList()
        return try {
            SubredditMatcher.match(
                entries = entries,
                target = SubredditMenuTarget(
                    itemText = query.text,
                    subcategory = query.menuSubcategory,
                ),
                limit = 6,
                allowNsfw = !hideRedditNsfw,
            )
                .asSequence()
                .map { it.entry }
                .filter { entry ->
                    if (!hideRedditNsfw) true
                    else !entry.over18 && !RedditNsfwPolicy.isKnownNsfwSubreddit(entry.name)
                }
                .map { it.name }
                .distinctBy { it.lowercase() }
                .toList()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ------------------------------------------------------------------
    // Logging helpers
    // ------------------------------------------------------------------

    private fun endpointHost(url: String): String =
        runCatching { java.net.URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: url

    private fun logRequestFailure(
        round: Int,
        slot: Int,
        backend: String,
        scope: String,
        wireQuery: String,
        targetSubreddit: String?,
        url: String,
        error: Throwable,
        elapsedMs: Long,
    ) {
        val status = (error as? HttpStatusException)?.status?.toString() ?: "-"
        val body = (error as? HttpStatusException)?.bodySnippet.orEmpty()
            .replace(Regex("\\s+"), " ")
            .replace("\"", "'")
            .take(160)
        val message = error.message.orEmpty().replace("\"", "'").take(160)
        val outcome = EndpointBudgetPolicy.outcomeLabel(error)
        Log.w(
            TAG,
            "round=$round dispatch slot=$slot platform=REDDIT backend=$backend " +
                "searchScope=$scope targetSubreddit=${targetSubreddit?.let { "r/${RedditDiscoveryPolicy.normalizeSubreddit(it)}" } ?: "-"} " +
                "query=\"$wireQuery\" failure endpoint=${endpointHost(url)} httpStatus=$status " +
                "outcome=$outcome exception=${error.javaClass.simpleName} message=\"$message\" " +
                "body=\"$body\" timeout=${error.isHttpTimeout()} " +
                "cancelled=${error is CancellationException || error is kotlinx.coroutines.TimeoutCancellationException} " +
                "elapsedMs=$elapsedMs",
        )
    }

    private fun logRequestDispatch(
        round: Int,
        slot: Int,
        backend: String,
        scope: String,
        wireQuery: String,
        targetSubreddit: String?,
        assignedQuery: String,
        wantNsfw: Boolean,
        extra: String = "",
    ) {
        Log.i(
            TAG,
            "round=$round dispatch slot=$slot platform=REDDIT backend=$backend " +
                "searchScope=$scope targetSubreddit=${targetSubreddit?.let { "r/${RedditDiscoveryPolicy.normalizeSubreddit(it)}" } ?: "-"} " +
                "query=\"$wireQuery\" assignedQuery=\"$assignedQuery\" over18=$wantNsfw" +
                if (extra.isBlank()) "" else " $extra",
        )
    }

    private suspend fun fetchMenuSlots(
        slots: List<RedditSlot>,
        limit: Int,
        deadlineAtMs: Long?,
        searchDeadlineAtMs: Long?,
        cutoffEpochMs: Long,
        telemetry: DiscoveryTelemetrySink,
        hideRedditNsfw: Boolean,
        round: Int,
        entries: List<SubredditEntry>,
        deck: SubredditDeckPolicy.Deck?,
        store: SubredditDeckStore?,
        excludedSubreddits: Set<String>,
        executedSlotQueries: ConcurrentHashMap<Int, String>,
        excludedPostIds: Set<String>,
    ): MenuExecutionResult {
        val perSlot = ArrayList<Pair<RedditSlot, SlotMenuOutcome>?>(slots.size)
        repeat(slots.size) { perSlot.add(null) }
        val semaphore = Semaphore(8)
        coroutineScope {
            slots.map { slot ->
                async {
                    semaphore.withPermit {
                        val outcome = try {
                            executeMenuSlot(
                                slot = slot,
                                limit = limit,
                                deadlineAtMs = deadlineAtMs,
                                searchDeadlineAtMs = searchDeadlineAtMs,
                                cutoffEpochMs = cutoffEpochMs,
                                telemetry = telemetry,
                                hideRedditNsfw = hideRedditNsfw,
                                round = round,
                                entries = entries,
                                deck = deck,
                                store = store,
                                excludedSubreddits = excludedSubreddits,
                                executedSlotQueries = executedSlotQueries,
                                excludedPostIds = excludedPostIds,
                            )
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            Log.w(TAG, "Reddit menu slot=${slot.index} failed", error)
                            SlotMenuOutcome(emptyList(), emptyMap(), 0, 0, 0, 0, pairedMiss = false)
                        }
                        synchronized(perSlot) {
                            perSlot[slot.index] = slot to outcome
                        }
                    }
                }
            }.awaitAll()
        }
        val items = ArrayList<FeedItem>()
        val meta = LinkedHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
        val slotProduced = LinkedHashMap<Int, Boolean>()
        var produced = 0
        var pairedMiss = 0
        var webHits = 0
        var apiHits = 0
        var filteredHits = 0
        for (entry in perSlot) {
            val (slot, outcome) = entry ?: continue
            slotProduced[slot.index] = outcome.items.isNotEmpty()
            produced += outcome.produced
            if (outcome.pairedMiss) pairedMiss++
            webHits += outcome.webHits
            apiHits += outcome.apiHits
            filteredHits += outcome.filteredHits
            items += outcome.items
            meta.putAll(outcome.meta)
        }
        return MenuExecutionResult(
            items = items,
            meta = meta,
            produced = produced,
            slotProduced = slotProduced,
            pairedMiss = pairedMiss,
            webHits = webHits,
            apiHits = apiHits,
            filteredHits = filteredHits,
        )
    }

    private data class SlotMenuOutcome(
        val items: List<FeedItem>,
        val meta: Map<String, RedditDiscoveryPolicy.ItemProvenance>,
        val produced: Int,
        val webHits: Int,
        val apiHits: Int,
        val filteredHits: Int,
        val pairedMiss: Boolean = false,
    )

    private suspend fun executeMenuSlot(
        slot: RedditSlot,
        limit: Int,
        deadlineAtMs: Long?,
        searchDeadlineAtMs: Long?,
        cutoffEpochMs: Long,
        telemetry: DiscoveryTelemetrySink,
        hideRedditNsfw: Boolean,
        round: Int,
        entries: List<SubredditEntry>,
        deck: SubredditDeckPolicy.Deck?,
        store: SubredditDeckStore?,
        excludedSubreddits: Set<String>,
        executedSlotQueries: ConcurrentHashMap<Int, String>,
        excludedPostIds: Set<String>,
    ): SlotMenuOutcome = when (slot.slotKind) {
        RedditDiscoveryPolicy.SLOT_MENU_PAIRED -> executePairedSlot(
            slot = slot,
            cap = RedditDiscoveryPolicy.MAX_ITEMS_PER_MENU_SLOT.coerceAtMost(limit.coerceAtLeast(1)),
            searchDeadlineAtMs = searchDeadlineAtMs,
            cutoffEpochMs = cutoffEpochMs,
            telemetry = telemetry,
            hideRedditNsfw = hideRedditNsfw,
            round = round,
            executedSlotQueries = executedSlotQueries,
            excludedPostIds = excludedPostIds,
        )
        RedditDiscoveryPolicy.SLOT_MENU_SUBREDDIT -> executeMenuSubredditSlot(
            slot = slot,
            cap = RedditDiscoveryPolicy.MAX_ITEMS_PER_MENU_SLOT.coerceAtMost(limit.coerceAtLeast(1)),
            deadlineAtMs = deadlineAtMs,
            telemetry = telemetry,
            hideRedditNsfw = hideRedditNsfw,
            round = round,
            executedSlotQueries = executedSlotQueries,
        )
        RedditDiscoveryPolicy.SLOT_MENU_TOPIC -> executeMenuTopicSlot(
            slot = slot,
            cap = RedditDiscoveryPolicy.MAX_ITEMS_PER_MENU_SLOT.coerceAtMost(limit.coerceAtLeast(1)),
            searchDeadlineAtMs = searchDeadlineAtMs,
            cutoffEpochMs = cutoffEpochMs,
            telemetry = telemetry,
            hideRedditNsfw = hideRedditNsfw,
            round = round,
            entries = entries,
            executedSlotQueries = executedSlotQueries,
            excludedPostIds = excludedPostIds,
        )
        else -> SlotMenuOutcome(emptyList(), emptyMap(), 0, 0, 0, 0)
    }

    private fun timeWindowForCutoff(cutoffEpochMs: Long): String =
        if (cutoffEpochMs <= 0L) "all" else "year"

    private suspend fun executePairedSlot(
        slot: RedditSlot,
        cap: Int,
        searchDeadlineAtMs: Long?,
        cutoffEpochMs: Long,
        telemetry: DiscoveryTelemetrySink,
        hideRedditNsfw: Boolean,
        round: Int,
        executedSlotQueries: ConcurrentHashMap<Int, String>,
        excludedPostIds: Set<String>,
    ): SlotMenuOutcome {
        val sub = RedditDiscoveryPolicy.normalizeSubreddit(slot.targetSubreddit.orEmpty())
        val query = slot.query.text
        if (sub.isEmpty() || query.isBlank()) {
            return SlotMenuOutcome(emptyList(), emptyMap(), 0, 0, 0, 0)
        }
        slot.assignedQuery = query
        slot.userFacingQuery = query
        executedSlotQueries.putIfAbsent(slot.index, query)
        val chain = sourceChain(allowShreddit = true, cutoffEpochMs = cutoffEpochMs)
        val result = chain.search(
            subreddit = sub,
            query = query,
            sort = "relevance",
            timeWindow = timeWindowForCutoff(cutoffEpochMs),
            limit = cap,
            deadlineAtMs = searchDeadlineAtMs,
            cutoffEpochMs = cutoffEpochMs,
            excludedPostIds = excludedPostIds,
        )
        val items = LinkedHashMap<String, FeedItem>()
        val meta = LinkedHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
        if (result.items.isNotEmpty()) {
            val backend = backendLabel(result)
            for (raw in result.items) {
                if (items.size >= cap) break
                if (raw.pageUrl.isBlank() || items.containsKey(raw.pageUrl)) continue
                val match = RedditDiscoveryPolicy.matchQuery(
                    query,
                    listOf(raw.title, raw.description, raw.categories.joinToString(" "))
                        .joinToString(" "),
                )
                val item = raw.copy(discoveryQuery = query)
                items[item.pageUrl] = item
                meta[item.pageUrl] = RedditDiscoveryPolicy.ItemProvenance(
                    slot = slot.index,
                    backend = backend,
                    searchScope = RedditDiscoveryPolicy.SCOPE_SUBREDDIT_QUERY,
                    wireQuery = query,
                    assignedQuery = query,
                    userFacingQuery = query,
                    targetSubreddit = sub,
                    menuTargeted = true,
                    slotKind = RedditDiscoveryPolicy.SLOT_MENU_PAIRED,
                    matchedTokens = match.matchedTokensText,
                )
            }
        }
        if (items.isEmpty()) {
            Log.w(
                TAG,
                "round=$round paired_miss slot=${slot.index} slotKind=${RedditDiscoveryPolicy.SLOT_MENU_PAIRED} " +
                    "targetSubreddit=r/$sub query=\"$query\" assignedQuery=\"$query\" " +
                    "userFacingQuery=\"\" mode=${result.mode.name} outcome=${result.outcome.name} " +
                    "error=${result.errorCode ?: "-"} route=${result.route.ifBlank { "-" }} " +
                    "posts=${result.totalPostsSeen} attempts=${result.attempts.joinToString(";")}",
            )
            return SlotMenuOutcome(
                emptyList(),
                emptyMap(),
                0,
                if (result.mode == RedditSourceMode.SEARCH_ENGINE) result.items.size else 0,
                0,
                0,
                pairedMiss = true,
            )
        }
        val backend = backendLabel(result)
        Log.i(
            TAG,
            "round=$round paired_ok slot=${slot.index} slotKind=${RedditDiscoveryPolicy.SLOT_MENU_PAIRED} " +
                "targetSubreddit=r/$sub query=\"$query\" backend=$backend mode=${result.mode.name} " +
                "route=${result.route.ifBlank { "-" }} posts=${result.totalPostsSeen} " +
                "added=${items.size} latency=${result.latencyMs}ms",
        )
        return SlotMenuOutcome(
            items = items.values.toList(),
            meta = meta,
            produced = items.size,
            webHits = if (result.mode == RedditSourceMode.SEARCH_ENGINE) items.size else 0,
            apiHits = 0,
            filteredHits = if (result.mode == RedditSourceMode.EMBED) items.size else 0,
            pairedMiss = false,
        )
    }

    private suspend fun executeMenuSubredditSlot(
        slot: RedditSlot,
        cap: Int,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
        hideRedditNsfw: Boolean,
        round: Int,
        executedSlotQueries: ConcurrentHashMap<Int, String>,
    ): SlotMenuOutcome {
        val sub = RedditDiscoveryPolicy.normalizeSubreddit(slot.targetSubreddit.orEmpty())
        if (sub.isEmpty()) return SlotMenuOutcome(emptyList(), emptyMap(), 0, 0, 0, 0)
        executedSlotQueries.putIfAbsent(slot.index, slot.query.text)
        val chain = sourceChain(allowShreddit = true, cutoffEpochMs = 0L)
        val chainResult = chain.browse(
            subreddit = sub,
            sort = "hot",
            limit = cap,
            deadlineAtMs = deadlineAtMs,
            cutoffEpochMs = 0L,
        )
        val out = ArrayList<FeedItem>(cap)
        val meta = LinkedHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
        if (chainResult.items.isNotEmpty()) {
            val backend = backendLabel(chainResult)
            for (raw in chainResult.items) {
                if (out.size >= cap) break
                if (deadlineReached(deadlineAtMs)) break
                if (raw.pageUrl.isBlank() || out.any { it.pageUrl == raw.pageUrl }) continue
                val clean = raw.copy(discoveryQuery = "")
                out += clean
                meta[clean.pageUrl] = RedditDiscoveryPolicy.ItemProvenance(
                    slot = slot.index,
                    backend = backend,
                    searchScope = RedditDiscoveryPolicy.SCOPE_SUBREDDIT,
                    wireQuery = "-",
                    assignedQuery = "-",
                    userFacingQuery = "",
                    targetSubreddit = sub,
                    menuTargeted = true,
                    slotKind = RedditDiscoveryPolicy.SLOT_MENU_SUBREDDIT,
                )
            }
            Log.i(
                TAG,
                "round=$round menu_subreddit_done slot=${slot.index} targetSubreddit=r/$sub " +
                    "backend=$backend mode=${chainResult.mode.name} " +
                    "route=${chainResult.route.ifBlank { "-" }} videos=${out.size} " +
                    "posts=${chainResult.totalPostsSeen} latency=${chainResult.latencyMs}ms",
            )
            return SlotMenuOutcome(out, meta, out.size, 0, 0, 0)
        }
        // Zero-login external-link candidate verification fallback (e.g.
        // r/videos posts that link to an external video page). Skip when a
        // healthy Shreddit session already gave a definitive answer.
        if (deadlineReached(deadlineAtMs) ||
            (RedditSessionStore.isConnectedNow() && shredditSource?.isAvailable() == true)
        ) {
            return SlotMenuOutcome(emptyList(), emptyMap(), 0, 0, 0, 0)
        }
        val embed = fetchEmbedFeedWithRetry(
            round = round,
            slotIndex = slot.index,
            subreddit = sub,
            assignedQuery = "-",
            wantNsfw = slot.wantNsfw,
            deadlineAtMs = deadlineAtMs,
            hideRedditNsfw = hideRedditNsfw,
            includeCandidates = true,
        )
        val candidates = embed.items
        var verifiedChecked = 0
        for (candidate in candidates) {
            if (out.size >= cap) break
            if (deadlineReached(deadlineAtMs)) break
            if (verifiedChecked >= MAX_MENU_CANDIDATE_VERIFICATIONS) break
            verifiedChecked++
            val verified = verifyRedditPostFromEmbed(
                round = round,
                slotIndex = slot.index,
                subreddit = sub,
                postId = postIdOf(candidate.pageUrl),
                deadlineAtMs = deadlineAtMs,
                hideRedditNsfw = hideRedditNsfw,
                backend = "reddit-embed",
            ) ?: continue
            val merged = verifyMerge(candidate, verified)
            val clean = merged.copy(discoveryQuery = "")
            out += clean
            meta[clean.pageUrl] = RedditDiscoveryPolicy.ItemProvenance(
                slot = slot.index,
                backend = "reddit-embed",
                searchScope = RedditDiscoveryPolicy.SCOPE_SUBREDDIT,
                wireQuery = "-",
                assignedQuery = "-",
                userFacingQuery = "",
                targetSubreddit = sub,
                menuTargeted = true,
                slotKind = RedditDiscoveryPolicy.SLOT_MENU_SUBREDDIT,
            )
        }
        Log.i(
            TAG,
            "round=$round menu_subreddit_done slot=${slot.index} targetSubreddit=r/$sub " +
                "videos=${out.size} candidates=${candidates.size} checked=$verifiedChecked " +
                "raw=${embed.rawCount} outcome=${embed.outcomeLabel} " +
                "chainOutcome=${chainResult.outcome.name}",
        )
        return SlotMenuOutcome(out, meta, out.size, 0, 0, verifiedChecked)
    }

    private suspend fun executeMenuTopicSlot(
        slot: RedditSlot,
        cap: Int,
        searchDeadlineAtMs: Long?,
        cutoffEpochMs: Long,
        telemetry: DiscoveryTelemetrySink,
        hideRedditNsfw: Boolean,
        round: Int,
        entries: List<SubredditEntry>,
        executedSlotQueries: ConcurrentHashMap<Int, String>,
        excludedPostIds: Set<String>,
    ): SlotMenuOutcome {
        val deadlineAtMs: Long? = searchDeadlineAtMs
        val query = slot.query.text
        if (query.isBlank()) return SlotMenuOutcome(emptyList(), emptyMap(), 0, 0, 0, 0)
        executedSlotQueries.putIfAbsent(slot.index, query)
        val items = LinkedHashMap<String, FeedItem>()
        val meta = LinkedHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
        fun addAll(
            newItems: List<FeedItem>,
            newMeta: Map<String, RedditDiscoveryPolicy.ItemProvenance>,
        ): Int {
            var added = 0
            for (item in newItems) {
                if (items.size >= cap) break
                if (item.pageUrl.isBlank() || items.containsKey(item.pageUrl)) continue
                val m = newMeta[item.pageUrl] ?: continue
                items[item.pageUrl] = item.copy(discoveryQuery = m.userFacingQuery)
                meta[item.pageUrl] = m
                added++
            }
            return added
        }
        val chain = sourceChain(allowShreddit = true, cutoffEpochMs = cutoffEpochMs)
        val chainResult = chain.search(
            subreddit = "",
            query = query,
            sort = "relevance",
            timeWindow = timeWindowForCutoff(cutoffEpochMs),
            limit = cap,
            deadlineAtMs = deadlineAtMs,
            cutoffEpochMs = cutoffEpochMs,
            excludedPostIds = excludedPostIds,
        )
        var chainHits = 0
        var webHits = 0
        if (chainResult.items.isNotEmpty()) {
            val backend = backendLabel(chainResult)
            if (chainResult.mode == RedditSourceMode.SEARCH_ENGINE) webHits = chainResult.items.size
            val chainItems = ArrayList<FeedItem>()
            val chainMeta = LinkedHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
            for (raw in chainResult.items) {
                if (items.size + chainItems.size >= cap) break
                if (raw.pageUrl.isBlank() || items.containsKey(raw.pageUrl) ||
                    chainItems.any { it.pageUrl == raw.pageUrl }
                ) continue
                val match = RedditDiscoveryPolicy.matchQuery(
                    query,
                    listOf(raw.title, raw.description).joinToString(" "),
                )
                chainItems += raw.copy(discoveryQuery = query)
                chainMeta[raw.pageUrl] = RedditDiscoveryPolicy.ItemProvenance(
                    slot = slot.index,
                    backend = backend,
                    searchScope = RedditDiscoveryPolicy.SCOPE_QUERY,
                    wireQuery = query,
                    assignedQuery = query,
                    userFacingQuery = query,
                    targetSubreddit = null,
                    menuTargeted = true,
                    slotKind = RedditDiscoveryPolicy.SLOT_MENU_TOPIC,
                    matchedTokens = match.matchedTokensText,
                )
            }
            chainHits = addAll(chainItems, chainMeta)
        }

        // Zero-login embed client-filtered fallback across matched subreddits
        // (SubredditMatcher ranking from 6.2 stays intact). Skip when a healthy
        // Shreddit session already returned a definitive result.
        var filteredAdded = 0
        val shredditHealthy = RedditSessionStore.isConnectedNow() &&
            shredditSource?.isAvailable() == true
        if (items.size < cap && !deadlineReached(deadlineAtMs) && !shredditHealthy) {
            val preferredSubs = matchedSubreddits(
                entries = entries,
                query = slot.query,
                hideRedditNsfw = hideRedditNsfw,
            ).take(4)
            val playableBySub = LinkedHashMap<String, EmbedFeedOutcome>()
            for (preferred in preferredSubs) {
                if (items.size >= cap || deadlineReached(deadlineAtMs)) break
                val embed = fetchEmbedFeedWithRetry(
                    round = round,
                    slotIndex = slot.index,
                    subreddit = preferred,
                    assignedQuery = query,
                    wantNsfw = slot.wantNsfw,
                    deadlineAtMs = deadlineAtMs,
                    hideRedditNsfw = hideRedditNsfw,
                    includeCandidates = false,
                )
                playableBySub[preferred] = embed
                if (embed.items.isEmpty()) continue
                val matchedItems = ArrayList<FeedItem>()
                val matchedMeta = LinkedHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
                for (item in embed.items) {
                    if (items.size + matchedItems.size >= cap) break
                    val match = RedditDiscoveryPolicy.matchQuery(
                        query,
                        listOf(item.title, item.description, "r/$preferred").joinToString(" "),
                    )
                    if (!match.matched) continue
                    if (item.pageUrl in items || matchedItems.any { it.pageUrl == item.pageUrl }) continue
                    matchedItems += item.copy(discoveryQuery = query)
                    matchedMeta[item.pageUrl] = RedditDiscoveryPolicy.ItemProvenance(
                        slot = slot.index,
                        backend = "reddit-embed",
                        searchScope = RedditDiscoveryPolicy.SCOPE_SUBREDDIT_FILTERED,
                        wireQuery = "-",
                        assignedQuery = query,
                        userFacingQuery = query,
                        targetSubreddit = preferred,
                        menuTargeted = true,
                        slotKind = RedditDiscoveryPolicy.SLOT_MENU_TOPIC,
                        matchedTokens = match.matchedTokensText,
                    )
                }
                val added = addAll(matchedItems, matchedMeta)
                if (added > 0) filteredAdded += added
            }

            // Phase B: verify external-link/native candidates from matched
            // subreddits whose playable-player feed was empty.
            if (items.size < cap && !deadlineReached(deadlineAtMs)) {
                var candidateChecks = 0
                for (preferred in preferredSubs) {
                    if (items.size >= cap || deadlineReached(deadlineAtMs) ||
                        candidateChecks >= MAX_MENU_CANDIDATE_VERIFICATIONS
                    ) {
                        break
                    }
                    val playable = playableBySub[preferred]
                    if (playable != null && playable.items.isNotEmpty()) continue
                    val candidates = fetchEmbedFeedWithRetry(
                        round = round,
                        slotIndex = slot.index,
                        subreddit = preferred,
                        assignedQuery = query,
                        wantNsfw = slot.wantNsfw,
                        deadlineAtMs = deadlineAtMs,
                        hideRedditNsfw = hideRedditNsfw,
                        includeCandidates = true,
                    )
                    for (candidate in candidates.items) {
                        if (items.size >= cap || candidateChecks >= MAX_MENU_CANDIDATE_VERIFICATIONS ||
                            deadlineReached(deadlineAtMs)
                        ) {
                            break
                        }
                        val match = RedditDiscoveryPolicy.matchQuery(
                            query,
                            listOf(candidate.title, candidate.description, "r/$preferred").joinToString(" "),
                        )
                        if (!match.matched) continue
                        candidateChecks++
                        val verified = verifyRedditPostFromEmbed(
                            round = round,
                            slotIndex = slot.index,
                            subreddit = preferred,
                            postId = postIdOf(candidate.pageUrl),
                            deadlineAtMs = deadlineAtMs,
                            hideRedditNsfw = hideRedditNsfw,
                            backend = "reddit-embed",
                        ) ?: continue
                        val merged = verifyMerge(candidate, verified)
                        val item = merged.copy(discoveryQuery = query)
                        val metaEntry = RedditDiscoveryPolicy.ItemProvenance(
                            slot = slot.index,
                            backend = "reddit-embed",
                            searchScope = RedditDiscoveryPolicy.SCOPE_SUBREDDIT_FILTERED,
                            wireQuery = "-",
                            assignedQuery = query,
                            userFacingQuery = query,
                            targetSubreddit = preferred,
                            menuTargeted = true,
                            slotKind = RedditDiscoveryPolicy.SLOT_MENU_TOPIC,
                            matchedTokens = match.matchedTokensText,
                        )
                        if (items.putIfAbsent(item.pageUrl, item) == null) {
                            meta[item.pageUrl] = metaEntry
                            filteredAdded++
                        }
                    }
                }
            }
        }
        Log.i(
            TAG,
            "round=$round menu_topic_done slot=${slot.index} query=\"$query\" " +
                "backend=${backendLabel(chainResult)} mode=${chainResult.mode.name} " +
                "route=${chainResult.route.ifBlank { "-" }} chainHits=$chainHits " +
                "filtered=$filteredAdded added=${items.size}",
        )
        return SlotMenuOutcome(
            items = items.values.toList(),
            meta = meta,
            produced = items.size,
            webHits = webHits,
            apiHits = 0,
            filteredHits = filteredAdded,
        )
    }

    private suspend fun verifyRedditPostFromEmbed(
        round: Int,
        slotIndex: Int,
        subreddit: String,
        postId: String,
        deadlineAtMs: Long?,
        hideRedditNsfw: Boolean,
        backend: String,
    ): FeedItem? {
        if (deadlineReached(deadlineAtMs)) return null
        val cleanSub = RedditDiscoveryPolicy.normalizeSubreddit(subreddit)
        if (cleanSub.isEmpty()) return null
        val timeouts = FetchBudgetPolicy.requestTimeouts(
            connectTimeoutMs = 2_500,
            readTimeoutMs = 5_000,
            deadlineAtMs = deadlineAtMs ?: Long.MAX_VALUE,
            nowMs = System.currentTimeMillis(),
        )
        if (timeouts.second < 700) return null
        val url = "https://embed.reddit.com/r/$cleanSub/comments/$postId/?embed=true"
        logRequestDispatch(
            round = round,
            slot = slotIndex,
            backend = "reddit-embed-post",
            scope = RedditDiscoveryPolicy.SCOPE_SUBREDDIT_QUERY,
            wireQuery = "-",
            targetSubreddit = cleanSub,
            assignedQuery = "-",
            wantNsfw = !hideRedditNsfw,
            extra = "verify=$backend",
        )
        val started = System.currentTimeMillis()
        val html = try {
            httpGetString(
                url = url,
                accept = "text/html",
                connectTimeoutMs = timeouts.first,
                readTimeoutMs = timeouts.second,
                userAgent = DESKTOP_SEARCH_UA,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logRequestFailure(
                round, slotIndex, "reddit-embed-post",
                RedditDiscoveryPolicy.SCOPE_SUBREDDIT_QUERY, "-",
                cleanSub, url, error,
                (System.currentTimeMillis() - started).coerceAtLeast(0),
            )
            return null
        }
        val post = try {
            parseRedditEmbedPost(html)
        } catch (_: Exception) {
            null
        } ?: return null
        if (post.subreddit.isNotBlank() && !post.subreddit.equals(cleanSub, ignoreCase = true)) {
            return null
        }
        val nsfw = post.nsfw ||
            RedditNsfwPolicy.isKnownNsfwSubreddit(cleanSub) ||
            RedditNsfwPolicy.isKnownNsfwSubreddit(post.subreddit)
        if (nsfw && hideRedditNsfw) return null
        val page = "https://www.reddit.com/r/$cleanSub/comments/$postId/"
        return feedItem(
            pageUrl = page,
            source = "REDDIT",
            title = post.title,
            creator = "u/${post.author}",
            durationSec = post.durationSec,
            thumbnailUrl = post.thumbnailUrl,
            description = if (nsfw) "nsfw" else "",
            isNsfw = nsfw,
        )
    }

    private fun deadlineReached(deadlineAtMs: Long?): Boolean =
        deadlineAtMs != null && System.currentTimeMillis() >= deadlineAtMs

    // ------------------------------------------------------------------
    // Embed feed fetch (bounded concurrency, retry/backoff, honest logs)
    // ------------------------------------------------------------------

    private suspend fun fetchEmbedFeedWithRetry(
        round: Int,
        slotIndex: Int,
        subreddit: String,
        assignedQuery: String,
        wantNsfw: Boolean,
        deadlineAtMs: Long?,
        hideRedditNsfw: Boolean,
        includeCandidates: Boolean = false,
    ): EmbedFeedOutcome {
        val sub = RedditDiscoveryPolicy.normalizeSubreddit(subreddit)
        if (sub.isEmpty()) return EmbedFeedOutcome(outcomeLabel = "EMPTY")
        var lastLabel = "EMPTY"
        var lastOutcome = EndpointBudgetPolicy.Outcome.EMPTY
        var lastRaw = 0
        var lastItems: List<FeedItem> = emptyList()
        val maxAttempts = 2
        for (attempt in 1..maxAttempts) {
            if (deadlineReached(deadlineAtMs)) {
                lastLabel = "DEADLINE"
                break
            }
            val timeouts = FetchBudgetPolicy.requestTimeouts(
                connectTimeoutMs = 3_000,
                readTimeoutMs = 6_000,
                deadlineAtMs = deadlineAtMs ?: Long.MAX_VALUE,
                nowMs = System.currentTimeMillis(),
            )
            if (timeouts.second < 800) {
                lastLabel = "DEADLINE"
                break
            }
            val url = "https://embed.reddit.com/r/$sub/?embed=true"
            logRequestDispatch(
                round = round,
                slot = slotIndex,
                backend = "reddit-embed",
                scope = RedditDiscoveryPolicy.SCOPE_SUBREDDIT,
                wireQuery = "-",
                targetSubreddit = sub,
                assignedQuery = assignedQuery,
                wantNsfw = wantNsfw,
                extra = "attempt=$attempt" + if (includeCandidates) " candidates=1" else "",
            )
            val started = System.currentTimeMillis()
            try {
                val html = httpGetString(
                    url = url,
                    accept = "text/html",
                    connectTimeoutMs = timeouts.first,
                    readTimeoutMs = timeouts.second,
                    userAgent = DESKTOP_SEARCH_UA,
                )
                val parsed = if (includeCandidates) {
                    parseRedditEmbedFeedCandidates(html, sub)
                } else {
                    parseRedditEmbedFeed(html, sub)
                }
                val filtered = if (hideRedditNsfw) {
                    parsed.filterNot { RedditNsfwPolicy.isNsfw(it) }
                } else {
                    parsed
                }
                val candidatePosts = Regex("data-postdata=").findAll(html).count()
                val latency = (System.currentTimeMillis() - started).coerceAtLeast(0)
                lastRaw = if (includeCandidates) candidatePosts else filtered.size
                lastItems = filtered
                lastOutcome = if (filtered.isEmpty()) EndpointBudgetPolicy.Outcome.EMPTY else EndpointBudgetPolicy.Outcome.SUCCESS
                lastLabel = if (filtered.isEmpty()) "EMPTY" else "SUCCESS"
                Log.i(
                    TAG,
                    "round=$round dispatch slot=$slotIndex platform=REDDIT backend=reddit-embed " +
                        "searchScope=subreddit targetSubreddit=r/$sub query=\"-\" " +
                        "assignedQuery=\"$assignedQuery\" raw=${filtered.size} " +
                        "candidatePosts=$candidatePosts videos=${filtered.size} " +
                        "candidates=${if (includeCandidates) 1 else 0} " +
                        "latency=${latency}ms attempt=$attempt",
                )
                if (filtered.isNotEmpty()) {
                    return EmbedFeedOutcome(
                        filtered,
                        if (includeCandidates) candidatePosts else filtered.size,
                        lastOutcome,
                        lastLabel,
                    )
                }
                // Genuine empty feed with real post blocks: no retry value.
                if (candidatePosts > 0) {
                    return EmbedFeedOutcome(emptyList(), 0, lastOutcome, "EMPTY_NO_VIDEO_POSTS")
                }
                // Otherwise fall through to one bounded retry with backoff.
                if (attempt < maxAttempts) delay((250L * attempt).coerceAtMost(600L))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(0)
                lastLabel = EndpointBudgetPolicy.outcomeLabel(error)
                lastOutcome = EndpointBudgetPolicy.classifyError(error)
                logRequestFailure(
                    round, slotIndex, "reddit-embed",
                    RedditDiscoveryPolicy.SCOPE_SUBREDDIT, "-",
                    sub, url, error, elapsed,
                )
                if (attempt < maxAttempts && !error.isHttpThrottle()) {
                    delay((300L * attempt).coerceAtMost(700L))
                } else {
                    break
                }
            }
        }
        return EmbedFeedOutcome(lastItems, lastRaw, lastOutcome, lastLabel)
    }

    // ------------------------------------------------------------------
    // Random-slot provider-chain browse
    // ------------------------------------------------------------------

    private suspend fun fetchRedditViaBrowseChain(
        slots: List<RedditSlot>,
        limit: Int,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
        cutoffEpochMs: Long,
        deck: SubredditDeckPolicy.Deck?,
        store: SubredditDeckStore?,
        hideRedditNsfw: Boolean,
        round: Int,
        excludedSubreddits: Set<String>,
        executedSlotQueries: ConcurrentHashMap<Int, String>,
        excludedUrls: Set<String>,
    ): BackendResult {
        if (slots.isEmpty() || limit <= 0) {
            return BackendResult(outcome = EndpointBudgetPolicy.Outcome.EMPTY, outcomeLabel = "EMPTY")
        }
        val shredditAvailable = shredditSource?.isAvailable() == true &&
            RedditSessionStore.isConnectedNow()
        val shredditSlots = if (shredditAvailable) {
            slots.take(minOf(slots.size, MAX_SHREDDIT_RANDOM_SLOTS))
        } else {
            emptyList()
        }
        val embedOnlySlots = if (shredditAvailable) {
            slots.drop(shredditSlots.size)
        } else {
            slots
        }
        val shredditBlocked = AtomicBoolean(false)
        val embedSemaphore = Semaphore(
            if (shredditSlots.isEmpty()) 3 else EMBED_TOPUP_CONCURRENCY,
        )
        val shredditSemaphore = Semaphore(2)
        val hadError = AtomicBoolean(false)
        val throttled = AtomicBoolean(false)
        val failureLabel = AtomicReference("")
        val producedTotal = AtomicInteger(0)
        val slotProduced = ConcurrentHashMap<Int, Boolean>()
        val items = ArrayList<FeedItem>()
        val meta = ConcurrentHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()

        suspend fun runSlot(slot: RedditSlot, useShreddit: Boolean) {
            var sub = slot.targetSubreddit
            var attempt = 0
            var slotItems = LinkedHashMap<String, FeedItem>()
            val group = if (useShreddit) "shreddit" else "embedTopup"
            while (sub != null && attempt < 3 && slotItems.isEmpty()) {
                attempt++
                if (deadlineReached(deadlineAtMs)) break
                val activeSub = RedditDiscoveryPolicy.normalizeSubreddit(sub)
                val allowNow = useShreddit && !shredditBlocked.get()
                val chain = sourceChain(
                    allowShreddit = allowNow,
                    cutoffEpochMs = cutoffEpochMs,
                )
                executedSlotQueries.putIfAbsent(slot.index, slot.query.text)
                val result = chain.browse(
                    subreddit = activeSub,
                    sort = "hot",
                    limit = 5,
                    deadlineAtMs = deadlineAtMs,
                    cutoffEpochMs = cutoffEpochMs,
                )
                if (result.outcome == RedditFetchOutcome.THROTTLED) {
                    throttled.set(true)
                    telemetry.throttled("Reddit ${result.mode.name} HTTP 429")
                }
                val visible = if (hideRedditNsfw) {
                    result.items.filterNot { RedditNsfwPolicy.isNsfw(it) }
                } else {
                    result.items
                }
                val unseen = if (excludedUrls.isEmpty()) {
                    visible
                } else {
                    visible.filterNot { it.pageUrl.isNotBlank() && it.pageUrl in excludedUrls }
                }
                if (unseen.isNotEmpty()) {
                    val backend = backendLabel(result)
                    val picked = unseen.shuffled(Random).take(1)
                    var added = 0
                    for (rawItem in picked) {
                        if (rawItem.pageUrl.isBlank()) continue
                        val assigned = slot.assignedQuery
                        val match = if (assigned != "-") {
                            RedditDiscoveryPolicy.matchQuery(
                                assigned,
                                listOf(rawItem.title, rawItem.description).joinToString(" "),
                            )
                        } else {
                            RedditDiscoveryPolicy.QueryMatch(false, emptyList(), emptyList())
                        }
                        val userFacing = if (assigned != "-" && match.matched) assigned else ""
                        val scope = if (userFacing.isNotEmpty()) {
                            RedditDiscoveryPolicy.SCOPE_SUBREDDIT_FILTERED
                        } else {
                            RedditDiscoveryPolicy.SCOPE_SUBREDDIT
                        }
                        val item = rawItem.copy(discoveryQuery = userFacing)
                        if (slotItems.putIfAbsent(item.pageUrl, item) == null) {
                            added++
                            meta[item.pageUrl] = RedditDiscoveryPolicy.ItemProvenance(
                                slot = slot.index,
                                backend = backend,
                                searchScope = scope,
                                wireQuery = "-",
                                assignedQuery = assigned,
                                userFacingQuery = userFacing,
                                targetSubreddit = activeSub,
                                menuTargeted = false,
                                slotKind = RedditDiscoveryPolicy.SLOT_RANDOM,
                                matchedTokens = match.matchedTokensText,
                            )
                        }
                    }
                    Log.i(
                        TAG,
                        "round=$round dispatch slot=${slot.index} platform=REDDIT group=$group " +
                            "backend=$backend mode=${result.mode.name} " +
                            "searchScope=subreddit targetSubreddit=r/$activeSub query=\"-\" " +
                            "assignedQuery=\"${slot.assignedQuery}\" " +
                            "route=${result.route.ifBlank { "-" }} " +
                            "posts=${result.totalPostsSeen} videos=${visible.size} seenSkipped=${visible.size - unseen.size} " +
                            "added=$added latency=${result.latencyMs}ms",
                    )
                    break
                }
                if (result.outcome != RedditFetchOutcome.EMPTY) {
                    hadError.set(true)
                    failureLabel.compareAndSet(
                        "",
                        result.errorCode ?: result.outcome.name,
                    )
                }
                Log.i(
                    TAG,
                    "round=$round dispatch slot=${slot.index} platform=REDDIT group=$group " +
                        "searchScope=subreddit targetSubreddit=r/$activeSub query=\"-\" " +
                        "assignedQuery=\"${slot.assignedQuery}\" outcome=${result.outcome.name} " +
                        "seenSkipped=${visible.size - unseen.size} " +
                        "error=${result.errorCode ?: "-"} route=${result.route.ifBlank { "-" }} " +
                        "attempts=${result.attempts.joinToString(";")} latency=${result.latencyMs}ms",
                )
                if (result.mode == RedditSourceMode.AUTHENTICATED_SHREDDIT &&
                    result.errorCode != "APP_SHELL_EMPTY" &&
                    (result.outcome == RedditFetchOutcome.EXPIRED ||
                        result.outcome == RedditFetchOutcome.CHALLENGED ||
                        result.outcome == RedditFetchOutcome.THROTTLED)
                ) {
                    // Session wall/backoff: keep remaining slots on the
                    // zero-login chain instead of hammering Shreddit.
                    shredditBlocked.set(true)
                }
                store?.recordFailed(activeSub)
                slot.failedTargets += activeSub.lowercase()
                if (deadlineReached(deadlineAtMs)) break
                val replacement = deck?.drawUnique(
                    preferred = emptyList(),
                    wantNsfw = slot.wantNsfw,
                    exclude = excludedSubreddits.map { RedditDiscoveryPolicy.normalizeSubreddit(it) } +
                        slot.failedTargets,
                )
                if (replacement != null) {
                    val cleanReplacement = RedditDiscoveryPolicy.normalizeSubreddit(replacement)
                    val oldAssigned = slot.assignedQuery
                    slot.assignedQuery = "-"
                    slot.userFacingQuery = ""
                    Log.i(
                        TAG,
                        "round=$round dispatch slot=${slot.index} platform=REDDIT " +
                            "failover searchScope=subreddit " +
                            "oldTarget=r/$activeSub replacementTarget=r/$cleanReplacement " +
                            "query=\"-\" assignedQuery=\"$oldAssigned\" " +
                            "replacementAssignedQuery=\"-\"",
                    )
                    slot.targetSubreddit = cleanReplacement
                    sub = cleanReplacement
                } else {
                    sub = null
                }
            }
            if (slotItems.isNotEmpty()) {
                synchronized(items) {
                    for ((_, item) in slotItems) {
                        items += item
                        producedTotal.incrementAndGet()
                        slotProduced[slot.index] = true
                    }
                }
            } else if (slotProduced[slot.index] != true) {
                slotProduced[slot.index] = false
            }
        }

        coroutineScope {
            val jobs = ArrayList<kotlinx.coroutines.Job>()
            for (slot in shredditSlots) {
                jobs += launch {
                    shredditSemaphore.withPermit { runSlot(slot, useShreddit = true) }
                }
            }
            for (slot in embedOnlySlots) {
                jobs += launch {
                    embedSemaphore.withPermit { runSlot(slot, useShreddit = false) }
                }
            }
            jobs.joinAll()
        }
        val label = when {
            producedTotal.get() > 0 -> "SUCCESS"
            failureLabel.get().isNotBlank() -> failureLabel.get()
            throttled.get() -> "HTTP_429"
            else -> "EMPTY"
        }
        val outcome = when {
            producedTotal.get() > 0 -> EndpointBudgetPolicy.Outcome.SUCCESS
            throttled.get() -> EndpointBudgetPolicy.Outcome.THROTTLE
            label.startsWith("HTTP_") -> EndpointBudgetPolicy.Outcome.HTTP_ERROR
            hadError.get() -> EndpointBudgetPolicy.Outcome.NETWORK_ERROR
            else -> EndpointBudgetPolicy.Outcome.EMPTY
        }
        return BackendResult(
            items = items,
            meta = meta,
            produced = producedTotal.get(),
            outcome = outcome,
            outcomeLabel = label,
            slotProduced = slotProduced,
        )
    }

}
