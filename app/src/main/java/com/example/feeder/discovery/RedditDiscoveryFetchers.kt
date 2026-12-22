package com.example.feeder.discovery

import android.content.Context
import android.util.Log
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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
 * Multi-backend Reddit discovery:
 *  - Explicit Menu items:
 *      MENU_PAIRED     user subreddit + user topic -> real scoped query search
 *                      (web `site:reddit.com/r/<sub> <query>` -> PullPush/Arctic
 *                      query endpoints -> embed feed strictly filtered by query
 *                      tokens). Never fakes/stamps an unrelated post; logs
 *                      `paired_miss` honestly when zero verified matches exist.
 *      MENU_SUBREDDIT  user subreddit browse only (no query, blank userFacing).
 *      MENU_TOPIC      user topic query searched across Reddit.
 *  - RANDOM free discovery: unique-subreddit random slot planning with query
 *    verified where possible; plain subreddit browse items carry a blank
 *    user-facing query (never an unrelated `assignedQuery`).
 *  - Arctic Shift subreddit feed primary (circuit-broken when upstream is
 *    globally down, e.g. HTTP 500 "Technical difficulties").
 *  - Keyless official embed.reddit.com subreddit feed fallback with bounded
 *    concurrency, retry/backoff and honest provenance.
 *  - Global query search backup (PullPush + Yahoo Video -> embed post verify)
 *    only when unique random slots are still missing.
 *
 * All merged candidates run through one random-mode resultSubreddit
 * uniqueness gate before returning/staging.
 */
internal object RedditDiscoveryFetchers {
    private const val TAG = "PlatformFetchers"
    private const val REDDIT_UA = "Feeder/0.1.0 (+https://github.com/feeder)"
    private const val ARCTIC_ENDPOINT = "arctic-shift.photon-reddit.com"
    private const val MAX_RANDOM_REDDIT_SLOTS = 36
    private const val MAX_MENU_CANDIDATE_VERIFICATIONS = 6

    private fun postIdOf(url: String): String =
        Regex("""/comments/([a-z0-9]{5,8})""", RegexOption.IGNORE_CASE)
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

    /** In-process short cooldown for the Arctic Shift upstream. */
    internal val arcticCircuit = EndpointCircuitBreaker(
        failureThreshold = 2,
        cooldownMs = 5L * 60L * 1_000L,
    )

    fun init(context: Context) {
        val app = context.applicationContext
        SubredditIndex.init(app)
        if (deckStore == null) deckStore = SubredditDeckStore(app)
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

    private data class GlobalBackupResult(
        val items: List<FeedItem> = emptyList(),
        val meta: Map<String, RedditDiscoveryPolicy.ItemProvenance> = emptyMap(),
        val pullpushOutcome: EndpointBudgetPolicy.Outcome? = null,
        val pullpushLabel: String? = null,
        val yahooOutcome: EndpointBudgetPolicy.Outcome? = null,
        val yahooLabel: String? = null,
    )

    private data class EmbedFeedOutcome(
        val items: List<FeedItem> = emptyList(),
        val rawCount: Int = 0,
        val outcome: EndpointBudgetPolicy.Outcome = EndpointBudgetPolicy.Outcome.EMPTY,
        val outcomeLabel: String = "EMPTY",
    )

    private data class WebSearchOutcome(
        val items: List<FeedItem> = emptyList(),
        val meta: Map<String, RedditDiscoveryPolicy.ItemProvenance> = emptyMap(),
        val rawHits: Int = 0,
        val reasons: List<String> = emptyList(),
    )

    private data class ApiSearchOutcome(
        val items: List<Pair<FeedItem, String>> = emptyList(),
        val rawCount: Int = 0,
        val reasons: List<String> = emptyList(),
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
    ): RedditFetchResult {
        if (limit <= 0) return RedditFetchResult()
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
        try {
            val slots = planSlots(
                effective = effective,
                quota = plan?.quota ?: limit,
                hideRedditNsfw = hideRedditNsfw,
                deck = deck,
                entries = entries,
                random = Random.Default,
                attemptedQueries = attemptedQueries,
                excludedSubreddits = excludedSubreddits,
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
                    "random=${randomSlots.size}",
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

            val menuResult = if (menuSlots.isNotEmpty()) {
                fetchMenuSlots(
                    slots = menuSlots,
                    limit = limit,
                    deadlineAtMs = deadlineAtMs,
                    cutoffEpochMs = cutoffEpochMs,
                    telemetry = telemetry,
                    hideRedditNsfw = hideRedditNsfw,
                    round = round,
                    entries = entries,
                    deck = deck,
                    store = store,
                    excludedSubreddits = excludedSubreddits,
                    executedSlotQueries = executedSlotQueries,
                )
            } else {
                MenuExecutionResult(emptyList(), emptyMap(), 0, emptyMap(), 0, 0, 0, 0)
            }

            val primary = if (randomSlots.isNotEmpty()) {
                fetchRedditViaArcticShift(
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
                )
            } else {
                BackendResult()
            }
            if (randomSlots.isNotEmpty()) {
                telemetry.endpointOutcome(EndpointBudgetPolicy.REDDIT_ARCTIC_SHIFT, primary.outcome)
                Log.i(
                    TAG,
                    "Reddit ArcticShift primary: slots=${randomSlots.size} " +
                        "subs=${randomSlots.count { it.targetSubreddit != null }} " +
                        "candidates=${primary.produced} outcome=${primary.outcomeLabel.ifBlank { primary.outcome.name }} circuit=" +
                        "${if (arcticCircuit.isOpen()) "OPEN(remainingMs=${arcticCircuit.remainingMs()}," +
                            "reason=\"${arcticCircuit.lastFailureReason()}\")" else "CLOSED"}",
                )
            }

            val embed = if (randomSlots.any { primary.slotProduced[it.index] != true }) {
                val result = fetchRedditViaEmbedFeeds(
                    slots = randomSlots.filter { primary.slotProduced[it.index] != true },
                    limit = limit,
                    deadlineAtMs = deadlineAtMs,
                    telemetry = telemetry,
                    deck = deck,
                    store = store,
                    hideRedditNsfw = hideRedditNsfw,
                    round = round,
                    excludedSubreddits = excludedSubreddits,
                    executedSlotQueries = executedSlotQueries,
                )
                if (randomSlots.isNotEmpty()) {
                    telemetry.endpointOutcome(EndpointBudgetPolicy.REDDIT_EMBED, result.outcome)
                }
                result
            } else {
                BackendResult(outcome = EndpointBudgetPolicy.Outcome.EMPTY)
            }

            val randomMode = randomSlots.isNotEmpty()
            val beforeBackupItems = primary.items + embed.items
            val beforeBackupMeta = LinkedHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
            beforeBackupMeta.putAll(primary.meta)
            for ((url, meta) in embed.meta) beforeBackupMeta.putIfAbsent(url, meta)
            val uniqueBeforeBackup = if (randomMode) {
                beforeBackupItems.asSequence()
                    .map { RedditDiscoveryPolicy.resultSubredditOf(it) }
                    .filter { it.isNotEmpty() && it !in recentWindowExcluded.map { e -> RedditDiscoveryPolicy.normalizeSubreddit(e) } }
                    .toSet()
                    .size
            } else {
                beforeBackupItems.size
            }
            val requestedQuota = (plan?.quota ?: limit).coerceAtLeast(1)
            val randomTarget = minOf(randomSlots.size, requestedQuota)
            val needBackup = if (randomMode) {
                uniqueBeforeBackup < randomTarget
            } else {
                false
            }
            val backup = if (needBackup) {
                val missingSlots = randomSlots.filter {
                    primary.slotProduced[it.index] != true && embed.slotProduced[it.index] != true
                }
                val backupSlots = (missingSlots.ifEmpty { randomSlots })
                    .filter { !it.menuTargeted && it.query.text.isNotBlank() }
                    .take(5)
                if (backupSlots.isEmpty()) {
                    GlobalBackupResult()
                } else {
                    val result = fetchRedditViaGlobalBackup(
                        slots = backupSlots,
                        limit = limit,
                        vl = plan?.params?.get("vl").orEmpty(),
                        deadlineAtMs = deadlineAtMs,
                        telemetry = telemetry,
                        round = round,
                        hideRedditNsfw = hideRedditNsfw,
                        executedSlotQueries = executedSlotQueries,
                    )
                    result.pullpushOutcome?.let {
                        telemetry.endpointOutcome(EndpointBudgetPolicy.REDDIT_PULLPUSH, it)
                    }
                    result.yahooOutcome?.let {
                        telemetry.endpointOutcome(EndpointBudgetPolicy.REDDIT_YAHOO_VIDEO, it)
                    }
                    result
                }
            } else {
                GlobalBackupResult()
            }

            val rawItems = ArrayList<FeedItem>(
                menuResult.items.size + primary.items.size + embed.items.size + backup.items.size,
            )
            rawItems += menuResult.items
            rawItems += primary.items
            rawItems += embed.items
            rawItems += backup.items
            val preDedupeCount = rawItems.size
            val uniqueRaw = rawItems.distinctBy { it.pageUrl }
            val rawCount = uniqueRaw.size
            val provenance = LinkedHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
            provenance.putAll(menuResult.meta)
            provenance.putAll(primary.meta)
            for ((url, meta) in embed.meta) provenance.putIfAbsent(url, meta)
            for ((url, meta) in backup.meta) provenance.putIfAbsent(url, meta)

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
            val pullpushLabel = backup.pullpushLabel ?: backup.pullpushOutcome?.name ?: "-"
            val yahooLabel = backup.yahooLabel ?: backup.yahooOutcome?.name ?: "-"
            Log.i(
                TAG,
                RedditDiscoveryPolicy.discoveredSummaryLine(
                    finalCount = finalItems.size,
                    asked = limit,
                    slots = slots.size,
                    arctic = primary.produced,
                    embed = embed.produced,
                    embedOutcome = embed.outcome.name,
                    backup = backup.items.size,
                    pullpush = pullpushLabel,
                    yahoo = yahooLabel,
                    preDedupe = preDedupeCount,
                    urlDupDropped = preDedupeCount - rawCount,
                    raw = rawCount,
                    timeKept = windowed.kept.size,
                    nsfwDropped = nsfwDropped,
                    uniqueSubDropped = selection.duplicateSubredditDropped,
                    excludedSubDropped = selection.excludedSubredditDropped,
                    limitTrimmed = selection.limitTrimmed,
                    subReuseFallback = selection.subReuseFallback,
                    arcticCircuit = if (arcticCircuit.isOpen()) "OPEN" else "CLOSED",
                    hideNsfw = hideRedditNsfw,
                    extraFields = "menuPaired=${menuResult.slotProduced.count { (idx, ok) -> ok && menuSlots.firstOrNull { it.index == idx }?.slotKind == RedditDiscoveryPolicy.SLOT_MENU_PAIRED }} " +
                        "pairedMiss=${menuResult.pairedMiss} " +
                        "menuWebHits=${menuResult.webHits} menuApiHits=${menuResult.apiHits} " +
                        "menuFilteredHits=${menuResult.filteredHits}",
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
    ): List<RedditSlot> {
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
            val recentBlocked = menuQueries.map { it.text }
            val randomQueries = RedditDiscoveryPolicy.selectRandomQueries(
                seedQueries = freeSeeds,
                count = randomNeeded,
                formatMix = 0.5,
                random = random,
                recent = recentBlocked,
                attempted = attemptedQueries,
            )
            val excludedLower = excludedSubreddits
                .mapTo(HashSet()) { RedditDiscoveryPolicy.normalizeSubreddit(it) }
            val nsfwSlotIndex = if (!hideRedditNsfw && deck.hasNsfwPool) {
                (randomQueries.size / 2).coerceIn(0, (randomQueries.size - 1).coerceAtLeast(0))
            } else {
                -1
            }
            for ((index, query) in randomQueries.withIndex()) {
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
                embedder = null,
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

    private fun circuitOutcomeLabel(reason: String): String {
        val http = Regex("^http_(\\d+)$").find(reason)
        if (http != null) return "HTTP_${http.groupValues[1]}"
        return when (reason) {
            "", "timeout" -> "NETWORK_ERROR"
            else -> "NETWORK_ERROR"
        }
    }

    private suspend fun fetchArcticBody(
        url: String,
        deadlineAtMs: Long?,
    ): String {
        val timeouts = FetchBudgetPolicy.requestTimeouts(
            connectTimeoutMs = 3_000,
            readTimeoutMs = 6_000,
            deadlineAtMs = deadlineAtMs ?: Long.MAX_VALUE,
            nowMs = System.currentTimeMillis(),
        )
        if (timeouts.second < 600) throw SocketTimeoutException("deadline exhausted")
        return httpGetString(
            url = url,
            accept = "application/json",
            connectTimeoutMs = timeouts.first,
            readTimeoutMs = timeouts.second,
            userAgent = REDDIT_UA,
        )
    }

    private fun recordArcticFailure(
        round: Int,
        slotIndex: Int,
        errorLabel: String,
    ) {
        val opened = arcticCircuit.recordFailure(errorLabel)
        if (opened) {
            Log.w(
                TAG,
                "Reddit ArcticShift circuit=OPEN reason=\"$errorLabel\" " +
                    "cooldownMs=${arcticCircuit.remainingMs()}",
            )
        }
    }

    // ------------------------------------------------------------------
    // Menu slots (paired / standalone subreddit / standalone topic)
    // ------------------------------------------------------------------

    private suspend fun fetchMenuSlots(
        slots: List<RedditSlot>,
        limit: Int,
        deadlineAtMs: Long?,
        cutoffEpochMs: Long,
        telemetry: DiscoveryTelemetrySink,
        hideRedditNsfw: Boolean,
        round: Int,
        entries: List<SubredditEntry>,
        deck: SubredditDeckPolicy.Deck?,
        store: SubredditDeckStore?,
        excludedSubreddits: Set<String>,
        executedSlotQueries: ConcurrentHashMap<Int, String>,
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
                                cutoffEpochMs = cutoffEpochMs,
                                telemetry = telemetry,
                                hideRedditNsfw = hideRedditNsfw,
                                round = round,
                                entries = entries,
                                deck = deck,
                                store = store,
                                excludedSubreddits = excludedSubreddits,
                                executedSlotQueries = executedSlotQueries,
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
        cutoffEpochMs: Long,
        telemetry: DiscoveryTelemetrySink,
        hideRedditNsfw: Boolean,
        round: Int,
        entries: List<SubredditEntry>,
        deck: SubredditDeckPolicy.Deck?,
        store: SubredditDeckStore?,
        excludedSubreddits: Set<String>,
        executedSlotQueries: ConcurrentHashMap<Int, String>,
    ): SlotMenuOutcome = when (slot.slotKind) {
        RedditDiscoveryPolicy.SLOT_MENU_PAIRED -> executePairedSlot(
            slot = slot,
            cap = RedditDiscoveryPolicy.MAX_ITEMS_PER_MENU_SLOT.coerceAtMost(limit.coerceAtLeast(1)),
            deadlineAtMs = deadlineAtMs,
            cutoffEpochMs = cutoffEpochMs,
            telemetry = telemetry,
            hideRedditNsfw = hideRedditNsfw,
            round = round,
            executedSlotQueries = executedSlotQueries,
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
            deadlineAtMs = deadlineAtMs,
            cutoffEpochMs = cutoffEpochMs,
            telemetry = telemetry,
            hideRedditNsfw = hideRedditNsfw,
            round = round,
            entries = entries,
            executedSlotQueries = executedSlotQueries,
        )
        else -> SlotMenuOutcome(emptyList(), emptyMap(), 0, 0, 0, 0)
    }

    private suspend fun executePairedSlot(
        slot: RedditSlot,
        cap: Int,
        deadlineAtMs: Long?,
        cutoffEpochMs: Long,
        telemetry: DiscoveryTelemetrySink,
        hideRedditNsfw: Boolean,
        round: Int,
        executedSlotQueries: ConcurrentHashMap<Int, String>,
    ): SlotMenuOutcome {
        val sub = RedditDiscoveryPolicy.normalizeSubreddit(slot.targetSubreddit.orEmpty())
        val query = slot.query.text
        if (sub.isEmpty() || query.isBlank()) {
            return SlotMenuOutcome(emptyList(), emptyMap(), 0, 0, 0, 0)
        }
        slot.assignedQuery = query
        slot.userFacingQuery = query
        val items = LinkedHashMap<String, FeedItem>()
        val meta = LinkedHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
        val reasons = ArrayList<String>()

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

        // 1. Query-capable web search strictly scoped to the subreddit.
        val web = searchWebReddit(
            round = round,
            slotIndex = slot.index,
            slotKind = slot.slotKind,
            query = query,
            subreddit = sub,
            deadlineAtMs = deadlineAtMs,
            hideRedditNsfw = hideRedditNsfw,
            wantNsfw = slot.wantNsfw,
            maxHits = cap,
            executedSlotQueries = executedSlotQueries,
        )
        val webAdded = addAll(web.items, web.meta)
        reasons += web.reasons
        if (webAdded == 0 && items.isEmpty()) {
            // continue to query-capable archive endpoints
        }

        // 2. Query-capable Reddit archive/API endpoints (PullPush + Arctic Shift).
        var apiItemCount = 0
        if (items.size < cap && !deadlineReached(deadlineAtMs)) {
            val api = searchSubredditQueryApis(
                round = round,
                slot = slot,
                subreddit = sub,
                query = query,
                deadlineAtMs = deadlineAtMs,
                cutoffEpochMs = cutoffEpochMs,
                hideRedditNsfw = hideRedditNsfw,
                telemetry = telemetry,
                executedSlotQueries = executedSlotQueries,
            )
            val apiItems = ArrayList<FeedItem>()
            val apiMeta = LinkedHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
            for ((item, backend) in api.items) {
                if (items.size + apiItems.size >= cap) break
                val match = RedditDiscoveryPolicy.matchQuery(
                    query,
                    listOf(item.title, item.description).joinToString(" "),
                )
                if (!match.matched) continue
                val itemWithQuery = item.copy(discoveryQuery = query)
                apiItems += itemWithQuery
                apiMeta[item.pageUrl] = RedditDiscoveryPolicy.ItemProvenance(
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
            val apiAdded = addAll(apiItems, apiMeta)
            apiItemCount = api.items.size
            reasons += api.reasons
            if (apiAdded == 0 && api.items.isEmpty() && api.reasons.isEmpty()) {
                reasons += "subreddit_query=EMPTY"
            }
        }

        // 3. Client-side filtered subreddit feed fallback (embed).
        var embedCandidates = 0
        var filteredAdded = 0
        if (items.size < cap && !deadlineReached(deadlineAtMs)) {
            val embed = fetchEmbedFeedWithRetry(
                round = round,
                slotIndex = slot.index,
                subreddit = sub,
                assignedQuery = query,
                wantNsfw = slot.wantNsfw,
                deadlineAtMs = deadlineAtMs,
                hideRedditNsfw = hideRedditNsfw,
                includeCandidates = true,
            )
            embedCandidates = embed.rawCount
            val matchedCandidates = ArrayList<Pair<FeedItem, RedditDiscoveryPolicy.QueryMatch>>()
            for (item in embed.items) {
                val match = RedditDiscoveryPolicy.matchQuery(
                    query,
                    listOf(item.title, item.description).joinToString(" "),
                )
                if (!match.matched) continue
                matchedCandidates += item to match
            }
            val matchedItems = ArrayList<FeedItem>()
            val matchedMeta = LinkedHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
            for ((candidate, match) in matchedCandidates) {
                if (items.size + matchedItems.size >= cap) break
                if (deadlineReached(deadlineAtMs)) break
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
                if (merged.pageUrl.isBlank()) continue
                matchedItems += merged.copy(discoveryQuery = query)
                matchedMeta[merged.pageUrl] = RedditDiscoveryPolicy.ItemProvenance(
                    slot = slot.index,
                    backend = "reddit-embed",
                    searchScope = RedditDiscoveryPolicy.SCOPE_SUBREDDIT_FILTERED,
                    wireQuery = "-",
                    assignedQuery = query,
                    userFacingQuery = query,
                    targetSubreddit = sub,
                    menuTargeted = true,
                    slotKind = RedditDiscoveryPolicy.SLOT_MENU_PAIRED,
                    matchedTokens = match.matchedTokensText,
                )
            }
            filteredAdded = addAll(matchedItems, matchedMeta)
            reasons += "embed=${embed.outcomeLabel}"
        }

        if (items.isEmpty()) {
            Log.w(
                TAG,
                "round=$round paired_miss slot=${slot.index} slotKind=${RedditDiscoveryPolicy.SLOT_MENU_PAIRED} " +
                    "targetSubreddit=r/$sub query=\"$query\" assignedQuery=\"$query\" " +
                    "userFacingQuery=\"\" webHits=${web.rawHits} webVerified=${web.items.size} " +
                    "subreddit_query=${apiCountLabel(reasons)} embedCandidates=$embedCandidates " +
                    "embedMatched=0 reasons=\"${reasons.joinToString(",")}\"",
            )
            return SlotMenuOutcome(emptyList(), emptyMap(), 0, web.items.size, apiItemCount, 0, pairedMiss = true)
        }
        Log.i(
            TAG,
            "round=$round paired_ok slot=${slot.index} slotKind=${RedditDiscoveryPolicy.SLOT_MENU_PAIRED} " +
                "targetSubreddit=r/$sub query=\"$query\" webVerified=${web.items.size} " +
                "subreddit_query=$apiItemCount subreddit_filtered=$filteredAdded " +
                "embedCandidates=$embedCandidates added=${items.size}",
        )
        return SlotMenuOutcome(
            items = items.values.toList(),
            meta = meta,
            produced = items.size,
            webHits = web.items.size,
            apiHits = apiItemCount,
            filteredHits = filteredAdded,
            pairedMiss = false,
        )
    }

    private fun apiCountLabel(reasons: List<String>): String =
        reasons.filter { it.startsWith("arctic=") || it.startsWith("pullpush=") }
            .joinToString("|")
            .ifBlank { "-" }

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
        val out = ArrayList<FeedItem>(cap)
        val meta = LinkedHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
        // New embedv2 markup may show external-link posts (e.g. r/videos) as
        // thumbnail blocks without <shreddit-player>; verify each candidate
        // through its embed post page (native player or external video link).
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
                "raw=${embed.rawCount} outcome=${embed.outcomeLabel}",
        )
        return SlotMenuOutcome(out, meta, out.size, 0, 0, verifiedChecked)
    }

    private suspend fun executeMenuTopicSlot(
        slot: RedditSlot,
        cap: Int,
        deadlineAtMs: Long?,
        cutoffEpochMs: Long,
        telemetry: DiscoveryTelemetrySink,
        hideRedditNsfw: Boolean,
        round: Int,
        entries: List<SubredditEntry>,
        executedSlotQueries: ConcurrentHashMap<Int, String>,
    ): SlotMenuOutcome {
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

        // 1. Global web query search (site:reddit.com <query>).
        val web = searchWebReddit(
            round = round,
            slotIndex = slot.index,
            slotKind = slot.slotKind,
            query = query,
            subreddit = null,
            deadlineAtMs = deadlineAtMs,
            hideRedditNsfw = hideRedditNsfw,
            wantNsfw = slot.wantNsfw,
            maxHits = cap,
            executedSlotQueries = executedSlotQueries,
        )
        addAll(web.items, web.meta)

        // 2. Query-capable Reddit archive/API endpoints (global query).
        if (items.size < cap && !deadlineReached(deadlineAtMs)) {
            val api = searchGlobalQueryApis(
                round = round,
                slot = slot,
                query = query,
                deadlineAtMs = deadlineAtMs,
                hideRedditNsfw = hideRedditNsfw,
                telemetry = telemetry,
                executedSlotQueries = executedSlotQueries,
            )
            val apiItems = ArrayList<FeedItem>()
            val apiMeta = LinkedHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
            for ((item, backend) in api.items) {
                if (items.size + apiItems.size >= cap) break
                val match = RedditDiscoveryPolicy.matchQuery(
                    query,
                    listOf(item.title, item.description).joinToString(" "),
                )
                if (!match.matched) continue
                apiItems += item.copy(discoveryQuery = query)
                apiMeta[item.pageUrl] = RedditDiscoveryPolicy.ItemProvenance(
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
            addAll(apiItems, apiMeta)
        }

        // 3. Embed feed client-filtered fallback across matched subreddits.
        // SubredditMatcher can return several relevant communities; trying
        // only the first (e.g. r/nature, mostly article links) would hide
        // video-rich matches like r/NatureIsFuckingLit. Relevance includes
        // title/description plus the matched subreddit name for this topic slot.
        // Phase A checks the playable-player feeds of all matched subreddits
        // first; Phase B only verifies external-link post candidates if still
        // below cap (bounded so article subreddits cannot burn the deadline).
        var filteredAdded = 0
        if (items.size < cap && !deadlineReached(deadlineAtMs)) {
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
                "web=${web.items.size} filtered=$filteredAdded added=${items.size}",
        )
        return SlotMenuOutcome(
            items = items.values.toList(),
            meta = meta,
            produced = items.size,
            webHits = web.items.size,
            apiHits = 0,
            filteredHits = filteredAdded,
        )
    }

    // ------------------------------------------------------------------
    // Web search (Yahoo / Bing / DuckDuckGo HTML) -> strict Reddit hits
    // ------------------------------------------------------------------

    private data class SearchEngine(
        val backend: String,
        val buildUrl: (encodedQuery: String) -> String,
    )

    private suspend fun searchWebReddit(
        round: Int,
        slotIndex: Int,
        slotKind: String,
        query: String,
        subreddit: String?,
        deadlineAtMs: Long?,
        hideRedditNsfw: Boolean,
        wantNsfw: Boolean,
        maxHits: Int,
        executedSlotQueries: ConcurrentHashMap<Int, String>,
    ): WebSearchOutcome {
        val cleanSub = subreddit?.let { RedditDiscoveryPolicy.normalizeSubreddit(it) }?.takeIf { it.isNotEmpty() }
        val siteQuery = if (cleanSub != null) {
            "site:reddit.com/r/$cleanSub $query"
        } else {
            "site:reddit.com $query"
        }
        val encoded = siteQuery.encodeQuery()
        val engines = listOf(
            SearchEngine("web-search-yahoo") { q ->
                "https://video.search.yahoo.com/search/video?p=$q&b=1"
            },
            SearchEngine("web-search-bing") { q ->
                "https://www.bing.com/search?q=$q&count=30&setlang=en-US&cc=us"
            },
            SearchEngine("web-search-ddg") { q ->
                "https://html.duckduckgo.com/html/?q=$q"
            },
        )
        val items = ArrayList<FeedItem>()
        val meta = LinkedHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
        val reasons = ArrayList<String>()
        var rawHits = 0
        val seenPostIds = HashSet<String>()
        val scope = if (cleanSub != null) RedditDiscoveryPolicy.SCOPE_SUBREDDIT_QUERY
        else RedditDiscoveryPolicy.SCOPE_QUERY
        for (engine in engines) {
            if (deadlineReached(deadlineAtMs)) {
                reasons += "${engine.backend}=deadline"
                break
            }
            if (items.size >= maxHits) break
            val url = engine.buildUrl(encoded)
            val timeouts = FetchBudgetPolicy.requestTimeouts(
                connectTimeoutMs = 2_500,
                readTimeoutMs = 5_000,
                deadlineAtMs = deadlineAtMs ?: Long.MAX_VALUE,
                nowMs = System.currentTimeMillis(),
            )
            if (timeouts.second < 700) {
                reasons += "${engine.backend}=deadline"
                break
            }
            logRequestDispatch(
                round = round,
                slot = slotIndex,
                backend = engine.backend,
                scope = scope,
                wireQuery = query,
                targetSubreddit = cleanSub,
                assignedQuery = query,
                wantNsfw = wantNsfw,
                extra = "slotKind=$slotKind engineQuery=\"$siteQuery\"",
            )
            executedSlotQueries.putIfAbsent(slotIndex, query)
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
                val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(0)
                reasons += "${engine.backend}=${EndpointBudgetPolicy.outcomeLabel(error)}"
                logRequestFailure(
                    round, slotIndex, engine.backend, scope, query,
                    cleanSub, url, error, elapsed,
                )
                continue
            }
            val hits = parseRedditSearchHits(html, cleanSub, limit = 20)
                .filter { hit ->
                    val wanted = if (cleanSub != null) cleanSub.equals(hit.subreddit, ignoreCase = true)
                    else hit.subreddit.isNotBlank()
                    wanted
                }
                .mapNotNull { hit ->
                    val match = RedditDiscoveryPolicy.matchQuery(
                        query,
                        listOf(hit.title, hit.snippet).joinToString(" "),
                    )
                    if (!match.matched) null else hit to match
                }
            rawHits += hits.size
            if (hits.isEmpty()) {
                reasons += "${engine.backend}=EMPTY"
                Log.i(
                    TAG,
                    "round=$round dispatch slot=$slotIndex platform=REDDIT backend=${engine.backend} " +
                        "searchScope=$scope targetSubreddit=${cleanSub?.let { "r/$it" } ?: "-"} " +
                        "query=\"$query\" hits=0 latency=${System.currentTimeMillis() - started}ms",
                )
                continue
            }
            var verified = 0
            for ((hit, match) in hits) {
                if (items.size >= maxHits) break
                if (!seenPostIds.add(hit.postId.lowercase())) continue
                val verifiedItem = verifyRedditPostFromEmbed(
                    round = round,
                    slotIndex = slotIndex,
                    subreddit = hit.subreddit,
                    postId = hit.postId,
                    deadlineAtMs = deadlineAtMs,
                    hideRedditNsfw = hideRedditNsfw,
                    backend = engine.backend,
                ) ?: continue
                if (hideRedditNsfw && RedditNsfwPolicy.isNsfw(verifiedItem)) continue
                val item = verifiedItem.copy(discoveryQuery = query)
                items += item
                verified++
                meta[item.pageUrl] = RedditDiscoveryPolicy.ItemProvenance(
                    slot = slotIndex,
                    backend = engine.backend,
                    searchScope = scope,
                    wireQuery = query,
                    assignedQuery = query,
                    userFacingQuery = query,
                    targetSubreddit = cleanSub,
                    menuTargeted = true,
                    slotKind = slotKind,
                    matchedTokens = match.matchedTokensText,
                )
            }
            Log.i(
                TAG,
                "round=$round dispatch slot=$slotIndex platform=REDDIT backend=${engine.backend} " +
                    "searchScope=$scope targetSubreddit=${cleanSub?.let { "r/$it" } ?: "-"} " +
                    "query=\"$query\" hits=${hits.size} verified=$verified " +
                    "latency=${System.currentTimeMillis() - started}ms",
            )
            reasons += "${engine.backend}=${if (verified > 0) "SUCCESS($verified)" else "NO_VERIFY"}"
        }
        return WebSearchOutcome(items, meta, rawHits, reasons)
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

    // ------------------------------------------------------------------
    // Query-capable Reddit archive endpoints (Arctic Shift / PullPush)
    // ------------------------------------------------------------------

    private suspend fun searchSubredditQueryApis(
        round: Int,
        slot: RedditSlot,
        subreddit: String,
        query: String,
        deadlineAtMs: Long?,
        cutoffEpochMs: Long,
        hideRedditNsfw: Boolean,
        telemetry: DiscoveryTelemetrySink,
        executedSlotQueries: ConcurrentHashMap<Int, String>,
    ): ApiSearchOutcome {
        val out = ArrayList<Pair<FeedItem, String>>()
        val reasons = ArrayList<String>()
        var rawCount = 0

        // Arctic Shift scoped query endpoint (only while circuit closed).
        if (deadlineReached(deadlineAtMs)) {
            reasons += "arctic=deadline"
        } else if (arcticCircuit.isOpen()) {
            Log.i(
                TAG,
                "round=$round dispatch slot=${slot.index} platform=REDDIT backend=arctic-shift " +
                    "searchScope=subreddit_query targetSubreddit=r/$subreddit query=\"$query\" " +
                    "assignedQuery=\"$query\" skip=circuit_open",
            )
            reasons += "arctic=circuit_open"
        } else {
            val url = buildString {
                append("https://$ARCTIC_ENDPOINT/api/posts/search?subreddit=")
                append(subreddit.encodeQuery())
                append("&query=")
                append(query.encodeQuery())
                append("&limit=25&sort=desc")
                if (cutoffEpochMs > 0L) append("&after=").append(cutoffEpochMs / 1000L)
            }
            logRequestDispatch(
                round = round,
                slot = slot.index,
                backend = "arctic-shift",
                scope = RedditDiscoveryPolicy.SCOPE_SUBREDDIT_QUERY,
                wireQuery = query,
                targetSubreddit = subreddit,
                assignedQuery = query,
                wantNsfw = slot.wantNsfw,
                extra = "slotKind=${slot.slotKind}",
            )
            executedSlotQueries.putIfAbsent(slot.index, query)
            val started = System.currentTimeMillis()
            try {
                val body = fetchArcticBody(url, deadlineAtMs)
                if (body.isBlank()) throw IOException("empty body")
                val parsed = parseArcticShiftPosts(body)
                arcticCircuit.recordSuccess()
                val filtered = if (hideRedditNsfw) parsed.filterNot { RedditNsfwPolicy.isNsfw(it) } else parsed
                rawCount += filtered.size
                for (item in filtered) out += item to "arctic-shift"
                reasons += "arctic=${if (filtered.isEmpty()) "EMPTY" else "SUCCESS"}"
                Log.i(
                    TAG,
                    "round=$round dispatch slot=${slot.index} platform=REDDIT backend=arctic-shift " +
                        "searchScope=subreddit_query targetSubreddit=r/$subreddit query=\"$query\" " +
                        "assignedQuery=\"$query\" parsed=${parsed.size} videos=${filtered.size} " +
                        "latency=${(System.currentTimeMillis() - started).coerceAtLeast(0)}ms",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(0)
                val label = EndpointBudgetPolicy.outcomeLabel(error)
                logRequestFailure(
                    round, slot.index, "arctic-shift",
                    RedditDiscoveryPolicy.SCOPE_SUBREDDIT_QUERY, query,
                    subreddit, url, error, elapsed,
                )
                val httpError = error as? HttpStatusException
                val reason = when {
                    httpError != null -> "http_${httpError.status}"
                    error.isHttpTimeout() -> "timeout"
                    else -> error.javaClass.simpleName
                }
                recordArcticFailure(round, slot.index, reason)
                if (error.isHttpThrottle()) telemetry.throttled("Arctic Shift HTTP 429")
                reasons += "arctic=$label"
            }
        }

        // PullPush scoped query endpoint.
        if (!deadlineReached(deadlineAtMs)) {
            val url = "https://api.pullpush.io/reddit/search/submission/?subreddit=" +
                subreddit.encodeQuery() + "&q=" + query.encodeQuery() + "&size=15"
            logRequestDispatch(
                round = round,
                slot = slot.index,
                backend = "pullpush",
                scope = RedditDiscoveryPolicy.SCOPE_SUBREDDIT_QUERY,
                wireQuery = query,
                targetSubreddit = subreddit,
                assignedQuery = query,
                wantNsfw = slot.wantNsfw,
                extra = "slotKind=${slot.slotKind}",
            )
            executedSlotQueries.putIfAbsent(slot.index, query)
            val started = System.currentTimeMillis()
            try {
                val body = fetchJsonWithBoundedDeadline(url, deadlineAtMs) {
                    httpGetString(
                        url = url,
                        accept = "application/json",
                        connectTimeoutMs = 2_000,
                        readTimeoutMs = 2_500,
                        userAgent = REDDIT_UA,
                    )
                }
                val parsed = parseArcticShiftPosts(body)
                val filtered = if (hideRedditNsfw) parsed.filterNot { RedditNsfwPolicy.isNsfw(it) } else parsed
                rawCount += filtered.size
                for (item in filtered) out += item to "pullpush"
                reasons += "pullpush=${if (filtered.isEmpty()) "EMPTY" else "SUCCESS"}"
                Log.i(
                    TAG,
                    "round=$round dispatch slot=${slot.index} platform=REDDIT backend=pullpush " +
                        "searchScope=subreddit_query targetSubreddit=r/$subreddit query=\"$query\" " +
                        "assignedQuery=\"$query\" parsed=${parsed.size} videos=${filtered.size} " +
                        "latency=${(System.currentTimeMillis() - started).coerceAtLeast(0)}ms",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(0)
                logRequestFailure(
                    round, slot.index, "pullpush",
                    RedditDiscoveryPolicy.SCOPE_SUBREDDIT_QUERY, query,
                    subreddit, url, error, elapsed,
                )
                if (error.isHttpThrottle()) telemetry.throttled(error.message.orEmpty())
                reasons += "pullpush=${EndpointBudgetPolicy.outcomeLabel(error)}"
            }
        } else {
            reasons += "pullpush=deadline"
        }
        return ApiSearchOutcome(out, rawCount, reasons)
    }

    private suspend fun searchGlobalQueryApis(
        round: Int,
        slot: RedditSlot,
        query: String,
        deadlineAtMs: Long?,
        hideRedditNsfw: Boolean,
        telemetry: DiscoveryTelemetrySink,
        executedSlotQueries: ConcurrentHashMap<Int, String>,
    ): ApiSearchOutcome {
        val out = ArrayList<Pair<FeedItem, String>>()
        val reasons = ArrayList<String>()
        var rawCount = 0

        if (!deadlineReached(deadlineAtMs) && !arcticCircuit.isOpen()) {
            val url = "https://$ARCTIC_ENDPOINT/api/posts/search?query=" +
                query.encodeQuery() + "&limit=25&sort=desc"
            logRequestDispatch(
                round = round,
                slot = slot.index,
                backend = "arctic-shift",
                scope = RedditDiscoveryPolicy.SCOPE_QUERY,
                wireQuery = query,
                targetSubreddit = null,
                assignedQuery = query,
                wantNsfw = slot.wantNsfw,
                extra = "slotKind=${slot.slotKind}",
            )
            executedSlotQueries.putIfAbsent(slot.index, query)
            val started = System.currentTimeMillis()
            try {
                val body = fetchArcticBody(url, deadlineAtMs)
                if (body.isBlank()) throw IOException("empty body")
                val parsed = parseArcticShiftPosts(body)
                arcticCircuit.recordSuccess()
                val filtered = if (hideRedditNsfw) parsed.filterNot { RedditNsfwPolicy.isNsfw(it) } else parsed
                rawCount += filtered.size
                for (item in filtered) out += item to "arctic-shift"
                reasons += "arctic=${if (filtered.isEmpty()) "EMPTY" else "SUCCESS"}"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(0)
                val label = EndpointBudgetPolicy.outcomeLabel(error)
                logRequestFailure(
                    round, slot.index, "arctic-shift",
                    RedditDiscoveryPolicy.SCOPE_QUERY, query,
                    null, url, error, elapsed,
                )
                val httpError = error as? HttpStatusException
                val reason = when {
                    httpError != null -> "http_${httpError.status}"
                    error.isHttpTimeout() -> "timeout"
                    else -> error.javaClass.simpleName
                }
                recordArcticFailure(round, slot.index, reason)
                reasons += "arctic=$label"
            }
        } else if (arcticCircuit.isOpen()) {
            reasons += "arctic=circuit_open"
        }

        if (!deadlineReached(deadlineAtMs)) {
            val url = "https://api.pullpush.io/reddit/search/submission/?q=" +
                query.encodeQuery() + "&size=15"
            logRequestDispatch(
                round = round,
                slot = slot.index,
                backend = "pullpush",
                scope = RedditDiscoveryPolicy.SCOPE_QUERY,
                wireQuery = query,
                targetSubreddit = null,
                assignedQuery = query,
                wantNsfw = slot.wantNsfw,
                extra = "slotKind=${slot.slotKind}",
            )
            executedSlotQueries.putIfAbsent(slot.index, query)
            val started = System.currentTimeMillis()
            try {
                val body = fetchJsonWithBoundedDeadline(url, deadlineAtMs) {
                    httpGetString(
                        url = url,
                        accept = "application/json",
                        connectTimeoutMs = 2_000,
                        readTimeoutMs = 2_500,
                        userAgent = REDDIT_UA,
                    )
                }
                val parsed = parseArcticShiftPosts(body)
                val filtered = if (hideRedditNsfw) parsed.filterNot { RedditNsfwPolicy.isNsfw(it) } else parsed
                rawCount += filtered.size
                for (item in filtered) out += item to "pullpush"
                reasons += "pullpush=${if (filtered.isEmpty()) "EMPTY" else "SUCCESS"}"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(0)
                logRequestFailure(
                    round, slot.index, "pullpush",
                    RedditDiscoveryPolicy.SCOPE_QUERY, query,
                    null, url, error, elapsed,
                )
                if (error.isHttpThrottle()) telemetry.throttled(error.message.orEmpty())
                reasons += "pullpush=${EndpointBudgetPolicy.outcomeLabel(error)}"
            }
        }
        return ApiSearchOutcome(out, rawCount, reasons)
    }

    private suspend fun fetchJsonWithBoundedDeadline(
        url: String,
        deadlineAtMs: Long?,
        block: suspend () -> String,
    ): String {
        val remaining = if (deadlineAtMs != null) {
            deadlineAtMs - System.currentTimeMillis()
        } else {
            Long.MAX_VALUE
        }
        if (remaining <= 0L) throw SocketTimeoutException("deadline exhausted")
        val cap = minOf(remaining, 4_000L).coerceAtLeast(500L)
        return withTimeoutOrNull(cap) { block() }
            ?: throw SocketTimeoutException("request timed out after ${cap}ms for $url")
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
    // Random-slot Arctic Shift primary
    // ------------------------------------------------------------------

    private suspend fun fetchRedditViaArcticShift(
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
    ): BackendResult {
        if (slots.isEmpty() || limit <= 0) {
            return BackendResult(outcome = EndpointBudgetPolicy.Outcome.EMPTY, outcomeLabel = "EMPTY")
        }
        if (arcticCircuit.isOpen()) {
            val reason = arcticCircuit.lastFailureReason()
            val label = circuitOutcomeLabel(reason)
            Log.i(
                TAG,
                "Reddit ArcticShift circuit=OPEN skip slots=${slots.size} " +
                    "remainingMs=${arcticCircuit.remainingMs()} " +
                    "lastFailure=\"$reason\"",
            )
            return BackendResult(
                outcome = if (label.startsWith("HTTP_")) {
                    EndpointBudgetPolicy.Outcome.HTTP_ERROR
                } else {
                    EndpointBudgetPolicy.Outcome.NETWORK_ERROR
                },
                outcomeLabel = label,
                slotProduced = slots.associate { it.index to false },
            )
        }
        val semaphore = Semaphore(3)
        val hadError = AtomicBoolean(false)
        val throttled = AtomicBoolean(false)
        val failureLabel = AtomicReference("")
        val producedTotal = AtomicInteger(0)
        val slotProduced = ConcurrentHashMap<Int, Boolean>()
        val items = ArrayList<FeedItem>()
        val meta = ConcurrentHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
        coroutineScope {
            slots.map { slot ->
                async {
                    semaphore.withPermit {
                        if (arcticCircuit.isOpen()) {
                            slotProduced[slot.index] = false
                            return@withPermit
                        }
                        var sub = slot.targetSubreddit
                        var attempt = 0
                        var slotItems = LinkedHashMap<String, FeedItem>()
                        while (sub != null && attempt < 4 && slotItems.isEmpty()) {
                            attempt++
                            val activeSub = RedditDiscoveryPolicy.normalizeSubreddit(sub)
                            var before: Long? = null
                            var backendFailure = false
                            var lastFailureReason = "empty_subreddit_videos"
                            var page = 1
                            while (page <= 3 && slotItems.size < 1) {
                                if (arcticCircuit.isOpen()) {
                                    backendFailure = true
                                    lastFailureReason = "circuit_open"
                                    break
                                }
                                if (deadlineReached(deadlineAtMs)) {
                                    backendFailure = true
                                    lastFailureReason = "deadline"
                                    break
                                }
                                val url = buildString {
                                    append("https://$ARCTIC_ENDPOINT/api/posts/search?subreddit=")
                                    append(activeSub.encodeQuery())
                                    append("&limit=25&sort=desc")
                                    if (cutoffEpochMs > 0L) append("&after=").append(cutoffEpochMs / 1000L)
                                    if (before != null) append("&before=$before")
                                }
                                logRequestDispatch(
                                    round = round,
                                    slot = slot.index,
                                    backend = "arctic-shift",
                                    scope = RedditDiscoveryPolicy.SCOPE_SUBREDDIT,
                                    wireQuery = "-",
                                    targetSubreddit = activeSub,
                                    assignedQuery = slot.assignedQuery,
                                    wantNsfw = slot.wantNsfw,
                                    extra = "slotKind=${slot.slotKind} page=$page",
                                )
                                executedSlotQueries.putIfAbsent(slot.index, slot.query.text)
                                val started = System.currentTimeMillis()
                                var failure: Exception? = null
                                var body: String? = null
                                try {
                                    val first = fetchArcticBody(url, deadlineAtMs)
                                    if (first.isBlank()) throw IOException("empty body")
                                    body = first
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    if (error is HttpStatusException && error.status == 429) {
                                        throttled.set(true)
                                        telemetry.throttled("Arctic Shift HTTP 429")
                                        val waitMs = if (error.retryAfterSec > 0) {
                                            (error.retryAfterSec * 1000L).coerceAtMost(2_000L)
                                        } else {
                                            1_000L
                                        }
                                        Log.w(
                                            TAG,
                                            "Reddit ArcticShift 429 slot=${slot.index} " +
                                                "retryAfter=${error.retryAfterSec}s wait=${waitMs}ms",
                                        )
                                        delay(waitMs)
                                        try {
                                            val retry = fetchArcticBody(url, deadlineAtMs)
                                            if (retry.isBlank()) throw IOException("empty body")
                                            body = retry
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (retryError: Exception) {
                                            failure = retryError
                                        }
                                    } else {
                                        failure = error
                                    }
                                }
                                if (body == null) {
                                    val error = failure ?: IOException("empty body")
                                    val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(0)
                                    hadError.set(true)
                                    val label = EndpointBudgetPolicy.outcomeLabel(error)
                                    failureLabel.compareAndSet("", label)
                                    if (EndpointBudgetPolicy.classifyError(error) == EndpointBudgetPolicy.Outcome.THROTTLE) {
                                        throttled.set(true)
                                    }
                                    val status = (error as? HttpStatusException)?.status
                                    lastFailureReason = when {
                                        status != null -> "http_$status"
                                        error.isHttpTimeout() -> "timeout"
                                        else -> error.javaClass.simpleName
                                    }
                                    backendFailure = true
                                    logRequestFailure(
                                        round, slot.index, "arctic-shift",
                                        RedditDiscoveryPolicy.SCOPE_SUBREDDIT, "-",
                                        activeSub, url, error, elapsed,
                                    )
                                    recordArcticFailure(round, slot.index, lastFailureReason)
                                    break
                                }
                                val bodyText = body
                                val latency = (System.currentTimeMillis() - started).coerceAtLeast(0)
                                val rawCount = runCatching {
                                    org.json.JSONObject(bodyText).optJSONArray("data")?.length() ?: 0
                                }.getOrDefault(0)
                                val parsed = try {
                                    parseArcticShiftPosts(bodyText)
                                } catch (parseError: Exception) {
                                    if (parseError is CancellationException) throw parseError
                                    hadError.set(true)
                                    failureLabel.compareAndSet("", "PARSE_ERROR")
                                    lastFailureReason = "parse_error"
                                    backendFailure = true
                                    break
                                }
                                val filtered = if (hideRedditNsfw) {
                                    parsed.filterNot { RedditNsfwPolicy.isNsfw(it) }
                                } else {
                                    parsed
                                }
                                if (filtered.isEmpty()) {
                                    Log.i(
                                        TAG,
                                        "round=$round dispatch slot=${slot.index} platform=REDDIT " +
                                            "backend=arctic-shift searchScope=subreddit " +
                                            "targetSubreddit=r/$activeSub query=\"-\" " +
                                            "assignedQuery=\"${slot.assignedQuery}\" page=$page " +
                                            "raw=$rawCount videos=0 latency=${latency}ms",
                                    )
                                    val oldest = oldestArcticShiftCreatedUtc(bodyText)
                                    if (oldest == null || oldest == before) break
                                    before = oldest
                                    page++
                                    continue
                                }
                                arcticCircuit.recordSuccess()
                                val picked = filtered.shuffled(Random).take(1)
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
                                            backend = "arctic-shift",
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
                                    "round=$round dispatch slot=${slot.index} platform=REDDIT " +
                                        "backend=arctic-shift searchScope=subreddit " +
                                        "targetSubreddit=r/$activeSub query=\"-\" " +
                                        "assignedQuery=\"${slot.assignedQuery}\" page=$page " +
                                        "raw=$rawCount videos=${filtered.size} added=$added " +
                                        "latency=${latency}ms before=${before ?: "-"}",
                                )
                                break
                            }
                            if (slotItems.isNotEmpty()) {
                                synchronized(items) {
                                    for ((_, item) in slotItems) {
                                        items += item
                                        producedTotal.incrementAndGet()
                                        slotProduced[slot.index] = true
                                    }
                                }
                                break
                            }
                            store?.recordFailed(activeSub)
                            slot.failedTargets += activeSub.lowercase()
                            if (backendFailure) break
                            val replacement = deck?.drawUnique(
                                preferred = emptyList(),
                                wantNsfw = slot.wantNsfw,
                                exclude = excludedSubreddits.map { RedditDiscoveryPolicy.normalizeSubreddit(it) } +
                                    slot.failedTargets,
                            )
                            if (replacement != null) {
                                val cleanReplacement = RedditDiscoveryPolicy.normalizeSubreddit(replacement)
                                val oldAssigned = slot.assignedQuery
                                // Never carry an unrelated assigned query across a
                                // failover replacement: clear it (pure browse).
                                slot.assignedQuery = "-"
                                slot.userFacingQuery = ""
                                Log.i(
                                    TAG,
                                    "round=$round dispatch slot=${slot.index} platform=REDDIT " +
                                        "failover backend=arctic-shift searchScope=subreddit " +
                                        "oldTarget=r/$activeSub replacementTarget=r/$cleanReplacement " +
                                        "query=\"-\" assignedQuery=\"$oldAssigned\" " +
                                        "replacementAssignedQuery=\"-\" " +
                                        "failureReason=\"$lastFailureReason\"",
                                )
                                slot.targetSubreddit = cleanReplacement
                                sub = cleanReplacement
                            } else {
                                sub = null
                            }
                        }
                        if (slotProduced[slot.index] != true) slotProduced[slot.index] = false
                    }
                }
            }.awaitAll()
        }
        val label = when {
            producedTotal.get() > 0 -> "SUCCESS"
            failureLabel.get().isNotBlank() -> failureLabel.get()
            arcticCircuit.isOpen() -> circuitOutcomeLabel(arcticCircuit.lastFailureReason())
            else -> "EMPTY"
        }
        val outcome = when {
            producedTotal.get() > 0 -> EndpointBudgetPolicy.Outcome.SUCCESS
            throttled.get() -> EndpointBudgetPolicy.Outcome.THROTTLE
            label.startsWith("HTTP_") -> EndpointBudgetPolicy.Outcome.HTTP_ERROR
            hadError.get() || arcticCircuit.isOpen() -> EndpointBudgetPolicy.Outcome.NETWORK_ERROR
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

    // ------------------------------------------------------------------
    // Random-slot embed fallback
    // ------------------------------------------------------------------

    private suspend fun fetchRedditViaEmbedFeeds(
        slots: List<RedditSlot>,
        limit: Int,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
        deck: SubredditDeckPolicy.Deck?,
        store: SubredditDeckStore?,
        hideRedditNsfw: Boolean,
        round: Int,
        excludedSubreddits: Set<String>,
        executedSlotQueries: ConcurrentHashMap<Int, String>,
    ): BackendResult {
        if (slots.isEmpty() || limit <= 0) {
            return BackendResult(outcome = EndpointBudgetPolicy.Outcome.EMPTY, outcomeLabel = "EMPTY")
        }
        val produced = AtomicInteger(0)
        val hadError = AtomicBoolean(false)
        val throttled = AtomicBoolean(false)
        val failureLabel = AtomicReference("")
        // Up to 8 concurrent embed feeds keeps a quota-30 refeed inside the
        // source deadline; failed/empty feeds are retried/failed-over below.
        val semaphore = Semaphore(8)
        val slotProduced = ConcurrentHashMap<Int, Boolean>()
        val items = ArrayList<FeedItem>()
        val meta = ConcurrentHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
        coroutineScope {
            slots.map { slot ->
                async {
                    semaphore.withPermit {
                        var sub = slot.targetSubreddit
                        var attempt = 0
                        var addedToSlot = false
                        while (sub != null && attempt < 3 && !addedToSlot) {
                            attempt++
                            if (deadlineReached(deadlineAtMs)) break
                            val activeSub = RedditDiscoveryPolicy.normalizeSubreddit(sub)
                            executedSlotQueries.putIfAbsent(slot.index, slot.query.text)
                            val embed = fetchEmbedFeedWithRetry(
                                round = round,
                                slotIndex = slot.index,
                                subreddit = activeSub,
                                assignedQuery = slot.assignedQuery,
                                wantNsfw = slot.wantNsfw,
                                deadlineAtMs = deadlineAtMs,
                                hideRedditNsfw = hideRedditNsfw,
                            )
                            if (embed.outcome == EndpointBudgetPolicy.Outcome.THROTTLE) {
                                throttled.set(true)
                            } else if (embed.outcome != EndpointBudgetPolicy.Outcome.EMPTY &&
                                embed.outcome != EndpointBudgetPolicy.Outcome.SUCCESS
                            ) {
                                hadError.set(true)
                                failureLabel.compareAndSet("", embed.outcomeLabel)
                            }
                            val filtered = embed.items
                            if (filtered.isNotEmpty()) {
                                val picked = filtered.shuffled(Random).take(1)
                                var added = 0
                                for (rawItem in picked) {
                                    if (rawItem.pageUrl.isBlank()) continue
                                    if (meta.containsKey(rawItem.pageUrl)) continue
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
                                    meta[item.pageUrl] = RedditDiscoveryPolicy.ItemProvenance(
                                        slot = slot.index,
                                        backend = "reddit-embed",
                                        searchScope = scope,
                                        wireQuery = "-",
                                        assignedQuery = assigned,
                                        userFacingQuery = userFacing,
                                        targetSubreddit = activeSub,
                                        menuTargeted = false,
                                        slotKind = RedditDiscoveryPolicy.SLOT_RANDOM,
                                        matchedTokens = match.matchedTokensText,
                                    )
                                    synchronized(items) {
                                        items += item
                                        produced.incrementAndGet()
                                    }
                                    added++
                                }
                                addedToSlot = added > 0
                            }
                            if (addedToSlot) {
                                slotProduced[slot.index] = true
                                break
                            }
                            store?.recordFailed(activeSub)
                            slot.failedTargets += activeSub.lowercase()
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
                                        "failover backend=reddit-embed searchScope=subreddit " +
                                        "oldTarget=r/$activeSub replacementTarget=r/$cleanReplacement " +
                                        "query=\"-\" assignedQuery=\"$oldAssigned\" " +
                                        "replacementAssignedQuery=\"-\" " +
                                        "failureReason=\"${embed.outcomeLabel}\"",
                                )
                                slot.targetSubreddit = cleanReplacement
                                sub = cleanReplacement
                            } else {
                                sub = null
                            }
                        }
                        if (slotProduced[slot.index] != true) slotProduced[slot.index] = false
                    }
                }
            }.awaitAll()
        }
        val label = when {
            produced.get() > 0 -> "SUCCESS"
            failureLabel.get().isNotBlank() -> failureLabel.get()
            throttled.get() -> "THROTTLE"
            else -> "EMPTY"
        }
        val outcome = when {
            produced.get() > 0 -> EndpointBudgetPolicy.Outcome.SUCCESS
            throttled.get() -> EndpointBudgetPolicy.Outcome.THROTTLE
            label.startsWith("HTTP_") -> EndpointBudgetPolicy.Outcome.HTTP_ERROR
            hadError.get() -> EndpointBudgetPolicy.Outcome.NETWORK_ERROR
            else -> EndpointBudgetPolicy.Outcome.EMPTY
        }
        return BackendResult(
            items = items,
            meta = meta,
            produced = produced.get(),
            outcome = outcome,
            outcomeLabel = label,
            slotProduced = slotProduced,
        )
    }

    // ------------------------------------------------------------------
    // Global query backup (PullPush + Yahoo Video -> embed post verify)
    // ------------------------------------------------------------------

    private suspend fun fetchRedditViaGlobalBackup(
        slots: List<RedditSlot>,
        limit: Int,
        vl: String,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
        round: Int,
        hideRedditNsfw: Boolean,
        executedSlotQueries: ConcurrentHashMap<Int, String>,
    ): GlobalBackupResult {
        if (limit <= 0 || slots.isEmpty()) return GlobalBackupResult()
        val pullpushLabel = AtomicReference<String?>(null)
        val pullpushOutcome = AtomicReference<EndpointBudgetPolicy.Outcome?>(null)
        val items = ArrayList<FeedItem>()
        val meta = ConcurrentHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
        val ppItems = ArrayList<FeedItem>()
        val ppMeta = ConcurrentHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
        val yahooItems = ArrayList<FeedItem>()
        val yahooMeta = ConcurrentHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
        var yahooOutcome: EndpointBudgetPolicy.Outcome? = null
        var yahooLabel: String? = null

        coroutineScope {
            val ppDeferred = async {
                for ((index, slot) in slots.take(2).withIndex()) {
                    if (deadlineReached(deadlineAtMs)) break
                    val query = slot.query.text
                    val timeouts = FetchBudgetPolicy.requestTimeouts(
                        connectTimeoutMs = 3_000,
                        readTimeoutMs = 8_000,
                        deadlineAtMs = deadlineAtMs ?: Long.MAX_VALUE,
                        nowMs = System.currentTimeMillis(),
                    )
                    if (timeouts.second < 1_000) break
                    val url = "https://api.pullpush.io/reddit/search/submission/?q=" +
                        query.encodeQuery() + "&size=15"
                    logRequestDispatch(
                        round = round,
                        slot = slot.index,
                        backend = "pullpush",
                        scope = RedditDiscoveryPolicy.SCOPE_QUERY,
                        wireQuery = query,
                        targetSubreddit = null,
                        assignedQuery = query,
                        wantNsfw = slot.wantNsfw,
                        extra = "backup=global_query",
                    )
                    executedSlotQueries.putIfAbsent(slot.index, query)
                    val started = System.currentTimeMillis()
                    try {
                        val body = httpGetString(
                            url = url,
                            accept = "application/json",
                            connectTimeoutMs = timeouts.first,
                            readTimeoutMs = timeouts.second,
                            userAgent = REDDIT_UA,
                        )
                        val parsed = if (hideRedditNsfw) {
                            parseArcticShiftPosts(body).filterNot { RedditNsfwPolicy.isNsfw(it) }
                        } else {
                            parseArcticShiftPosts(body)
                        }
                        val tagged = tagDiscoveryQuery(parsed, query)
                        if (tagged.isNotEmpty()) {
                            pullpushOutcome.set(EndpointBudgetPolicy.Outcome.SUCCESS)
                            pullpushLabel.compareAndSet(null, "SUCCESS")
                            for (item in tagged) {
                                ppMeta.putIfAbsent(
                                    item.pageUrl,
                                    RedditDiscoveryPolicy.ItemProvenance(
                                        slot = slot.index,
                                        backend = "pullpush",
                                        searchScope = RedditDiscoveryPolicy.SCOPE_QUERY,
                                        wireQuery = query,
                                        assignedQuery = query,
                                        userFacingQuery = query,
                                        targetSubreddit = null,
                                        menuTargeted = false,
                                        slotKind = RedditDiscoveryPolicy.SLOT_RANDOM,
                                    ),
                                )
                            }
                            ppItems += tagged
                            Log.i(
                                TAG,
                                "round=$round dispatch slot=${slot.index} platform=REDDIT " +
                                    "backend=pullpush searchScope=query targetSubreddit=- " +
                                    "query=\"$query\" assignedQuery=\"$query\" items=${tagged.size} " +
                                    "latency=${(System.currentTimeMillis() - started).coerceAtLeast(0)}ms",
                            )
                        } else if (pullpushLabel.get() == null) {
                            pullpushOutcome.set(EndpointBudgetPolicy.Outcome.EMPTY)
                            pullpushLabel.set("EMPTY")
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(0)
                        val label = EndpointBudgetPolicy.outcomeLabel(error)
                        if (pullpushOutcome.get() != EndpointBudgetPolicy.Outcome.SUCCESS) {
                            pullpushOutcome.set(EndpointBudgetPolicy.classifyError(error))
                            pullpushLabel.set(label)
                        }
                        logRequestFailure(
                            round, slot.index, "pullpush",
                            RedditDiscoveryPolicy.SCOPE_QUERY, query,
                            null, url, error, elapsed,
                        )
                        if (error.isHttpThrottle()) {
                            telemetry.throttled(error.message.orEmpty())
                        }
                        if (error.isHttpTimeout()) break
                    }
                    if (index == 0) delay(100L)
                }
            }
            val yahooDeferred = async {
                fetchYahooRedditSearch(
                    slots = slots,
                    limit = limit,
                    vl = vl,
                    deadlineAtMs = deadlineAtMs,
                    telemetry = telemetry,
                    round = round,
                    hideRedditNsfw = hideRedditNsfw,
                    executedSlotQueries = executedSlotQueries,
                )
            }
            val ppResult = withTimeoutOrNull(5_000L) { ppDeferred.await() }
            if (ppResult == null) {
                ppDeferred.cancel()
                if (pullpushOutcome.get() != EndpointBudgetPolicy.Outcome.SUCCESS) {
                    pullpushOutcome.set(EndpointBudgetPolicy.Outcome.NETWORK_ERROR)
                    pullpushLabel.set("NETWORK_ERROR")
                    Log.w(
                        TAG,
                        "round=$round dispatch slot=${slots.first().index} platform=REDDIT " +
                            "backend=pullpush searchScope=query targetSubreddit=- " +
                            "query=\"${slots.first().query.text}\" failure endpoint=api.pullpush.io " +
                            "httpStatus=- outcome=NETWORK_ERROR " +
                            "exception=TimeoutCancellationException " +
                            "message=\"backup pullpush exceeded 5000ms budget\" body=\"\" " +
                            "timeout=true cancelled=true elapsedMs=5000",
                    )
                }
            }
            val yahoo = yahooDeferred.await()
            yahooOutcome = yahoo.outcome
            yahooLabel = yahoo.outcomeLabel
            yahooItems += yahoo.items
            yahooMeta.putAll(yahoo.meta)
        }
        items += ppItems
        items += yahooItems
        meta.putAll(ppMeta)
        for ((url, m) in yahooMeta) meta.putIfAbsent(url, m)
        return GlobalBackupResult(
            items = items,
            meta = meta,
            pullpushOutcome = pullpushOutcome.get(),
            pullpushLabel = pullpushLabel.get(),
            yahooOutcome = yahooOutcome,
            yahooLabel = yahooLabel,
        )
    }

    private data class YahooResult(
        val items: List<FeedItem>,
        val outcome: EndpointBudgetPolicy.Outcome,
        val outcomeLabel: String,
        val meta: Map<String, RedditDiscoveryPolicy.ItemProvenance>,
    )

    private suspend fun fetchYahooRedditSearch(
        slots: List<RedditSlot>,
        limit: Int,
        vl: String,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
        round: Int,
        hideRedditNsfw: Boolean,
        executedSlotQueries: ConcurrentHashMap<Int, String>,
    ): YahooResult {
        val slotByQuery = slots.associateBy { RedditDiscoveryPolicy.queryKey(it.query.text) }
        val vlParam = if (vl.isNotBlank()) "&vl=$vl" else ""
        val hadError = AtomicBoolean(false)
        val throttled = AtomicBoolean(false)
        val failureLabel = AtomicReference("")
        val idToQuery = ConcurrentHashMap<String, String>()
        val idToSlot = ConcurrentHashMap<String, Int>()
        val idToSub = ConcurrentHashMap<String, String>()
        val refsLock = Any()
        val requests = buildList {
            for (slot in slots) {
                val query = slot.query.text
                add(Triple(slot, query, "https://video.search.yahoo.com/search/video?p=${"reddit video $query".encodeQuery()}&b=1$vlParam"))
                add(Triple(slot, query, "https://video.search.yahoo.com/search/video?p=${"reddit $query clip".encodeQuery()}&b=1$vlParam"))
                add(Triple(slot, query, "https://video.search.yahoo.com/search/video?p=${"reddit video $query".encodeQuery()}&b=31$vlParam"))
            }
        }
        coroutineScope {
            requests.chunked(3).forEach { chunk ->
                if (deadlineReached(deadlineAtMs)) return@forEach
                chunk.map { (slot, query, url) ->
                    async {
                        val timeouts = FetchBudgetPolicy.requestTimeouts(
                            connectTimeoutMs = 3_000,
                            readTimeoutMs = 6_000,
                            deadlineAtMs = deadlineAtMs ?: Long.MAX_VALUE,
                            nowMs = System.currentTimeMillis(),
                        )
                        if (timeouts.second < 700) return@async
                        logRequestDispatch(
                            round = round,
                            slot = slot.index,
                            backend = "yahoo-reddit",
                            scope = RedditDiscoveryPolicy.SCOPE_QUERY,
                            wireQuery = query,
                            targetSubreddit = null,
                            assignedQuery = query,
                            wantNsfw = slot.wantNsfw,
                            extra = "backup=global_query",
                        )
                        executedSlotQueries.putIfAbsent(slot.index, query)
                        val started = System.currentTimeMillis()
                        try {
                            val html = httpGetString(
                                url = url,
                                accept = "text/html",
                                connectTimeoutMs = timeouts.first,
                                readTimeoutMs = timeouts.second,
                                userAgent = DESKTOP_SEARCH_UA,
                            )
                            val refs = extractRedditPostRefs(html, limit = 15)
                            synchronized(refsLock) {
                                for ((sub, id) in refs) {
                                    if (idToQuery.size >= 60) break
                                    idToQuery.putIfAbsent(id, query)
                                    idToSlot.putIfAbsent(id, slot.index)
                                    idToSub.putIfAbsent(id, sub)
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(0)
                            hadError.set(true)
                            val label = EndpointBudgetPolicy.outcomeLabel(error)
                            failureLabel.compareAndSet("", label)
                            if (error.isHttpThrottle()) {
                                throttled.set(true)
                                telemetry.throttled(error.message.orEmpty())
                            }
                            logRequestFailure(
                                round, slot.index, "yahoo-reddit",
                                RedditDiscoveryPolicy.SCOPE_QUERY, query,
                                null, url, error, elapsed,
                            )
                        }
                    }
                }.awaitAll()
            }
        }
        val items = ArrayList<FeedItem>()
        val meta = ConcurrentHashMap<String, RedditDiscoveryPolicy.ItemProvenance>()
        val ids = idToQuery.keys.toList().take(12)
        if (ids.isNotEmpty() && !deadlineReached(deadlineAtMs)) {
            val semaphore = Semaphore(6)
            val verified = coroutineScope {
                ids.map { postId ->
                    async {
                        semaphore.withPermit {
                            if (deadlineReached(deadlineAtMs)) return@withPermit null
                            val timeouts = FetchBudgetPolicy.requestTimeouts(
                                connectTimeoutMs = 3_000,
                                readTimeoutMs = 5_000,
                                deadlineAtMs = deadlineAtMs ?: Long.MAX_VALUE,
                                nowMs = System.currentTimeMillis(),
                            )
                            if (timeouts.second < 600) return@withPermit null
                            val sub = idToSub[postId].orEmpty()
                            val query = idToQuery[postId] ?: return@withPermit null
                            val slotIndex = idToSlot[postId] ?: 0
                            val slot = slotByQuery[RedditDiscoveryPolicy.queryKey(query)]
                            val url = if (sub.isNotBlank()) {
                                "https://embed.reddit.com/r/$sub/comments/$postId/?embed=true"
                            } else {
                                "https://embed.reddit.com/comments/$postId/?embed=true"
                            }
                            logRequestDispatch(
                                round = round,
                                slot = slotIndex,
                                backend = "reddit-embed-post",
                                scope = RedditDiscoveryPolicy.SCOPE_QUERY,
                                wireQuery = "-",
                                targetSubreddit = null,
                                assignedQuery = query,
                                wantNsfw = slot?.wantNsfw ?: false,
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
                                val post = parseRedditEmbedPost(html) ?: return@withPermit null
                                if (hideRedditNsfw) {
                                    val nsfw = post.nsfw ||
                                        RedditNsfwPolicy.isKnownNsfwSubreddit(post.subreddit) ||
                                        RedditNsfwPolicy.isKnownNsfwSubreddit(sub)
                                    if (nsfw) return@withPermit null
                                }
                                val page = if (sub.isNotBlank() && sub.equals(post.subreddit, ignoreCase = true)) {
                                    "https://www.reddit.com/r/$sub/comments/$postId/"
                                } else {
                                    "https://www.reddit.com/r/${post.subreddit.ifBlank { sub }}/comments/$postId/"
                                }
                                feedItem(
                                    pageUrl = page,
                                    source = "REDDIT",
                                    title = post.title,
                                    creator = "u/${post.author}",
                                    durationSec = post.durationSec,
                                    thumbnailUrl = post.thumbnailUrl,
                                    description = if (post.nsfw) "nsfw" else "",
                                    isNsfw = post.nsfw ||
                                        RedditNsfwPolicy.isKnownNsfwSubreddit(post.subreddit) ||
                                        RedditNsfwPolicy.isKnownNsfwSubreddit(sub),
                                )
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(0)
                                hadError.set(true)
                                failureLabel.compareAndSet("", EndpointBudgetPolicy.outcomeLabel(error))
                                logRequestFailure(
                                    round, slotIndex, "reddit-embed-post",
                                    RedditDiscoveryPolicy.SCOPE_QUERY, "-",
                                    null, url, error, elapsed,
                                )
                                null
                            }
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            for (item in verified) {
                val postId = Regex("""/comments/([a-z0-9]{5,8})""", RegexOption.IGNORE_CASE)
                    .find(item.pageUrl)?.groupValues?.getOrNull(1)?.lowercase() ?: ""
                val query = idToQuery[postId] ?: slots.first().query.text
                val slotIndex = idToSlot[postId] ?: 0
                val slot = slotByQuery[RedditDiscoveryPolicy.queryKey(query)]
                val tagged = tagDiscoveryQuery(listOf(item), query)
                for (t in tagged) {
                    items += t
                    meta.putIfAbsent(
                        t.pageUrl,
                        RedditDiscoveryPolicy.ItemProvenance(
                            slot = slotIndex,
                            backend = "yahoo-reddit",
                            searchScope = RedditDiscoveryPolicy.SCOPE_QUERY,
                            wireQuery = query,
                            assignedQuery = query,
                            userFacingQuery = query,
                            targetSubreddit = null,
                            menuTargeted = false,
                            slotKind = RedditDiscoveryPolicy.SLOT_RANDOM,
                        ),
                    )
                }
            }
        }
        val label = when {
            items.isNotEmpty() -> "SUCCESS"
            failureLabel.get().isNotBlank() -> failureLabel.get()
            throttled.get() -> "THROTTLE"
            else -> "EMPTY"
        }
        val outcome = when {
            items.isNotEmpty() -> EndpointBudgetPolicy.Outcome.SUCCESS
            throttled.get() -> EndpointBudgetPolicy.Outcome.THROTTLE
            label.startsWith("HTTP_") -> EndpointBudgetPolicy.Outcome.HTTP_ERROR
            hadError.get() -> EndpointBudgetPolicy.Outcome.NETWORK_ERROR
            else -> EndpointBudgetPolicy.Outcome.EMPTY
        }
        return YahooResult(items, outcome, label, meta)
    }
}
