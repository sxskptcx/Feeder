package com.example.feeder.discovery.engine

import android.content.Context
import android.util.Log
import com.example.feeder.discovery.DESKTOP_SEARCH_UA
import com.example.feeder.discovery.RedditNsfwPolicy
import com.example.feeder.discovery.SubredditDeckPolicy
import com.example.feeder.discovery.SubredditDeckStore
import com.example.feeder.discovery.SubredditEntry
import com.example.feeder.discovery.SubredditIndex
import com.example.feeder.discovery.httpGetString
import com.example.feeder.discovery.parseRedditEmbedFeed
import com.example.feeder.discovery.parseRedditEmbedFeedCandidates
import com.example.feeder.discovery.parseRedditEmbedPost
import com.example.feeder.discovery.reddit.RedditFetchOutcome
import com.example.feeder.discovery.reddit.RedditFetchResult
import com.example.feeder.discovery.reddit.RedditSessionStore
import com.example.feeder.discovery.reddit.ShredditProtocol
import com.example.feeder.discovery.reddit.ShredditWebViewPool
import com.example.feeder.discovery.reddit.ShredditWebViewSource
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import java.net.URLEncoder
import kotlin.random.Random

data class RedditEngineResult(
    val items: List<FeedItem>,
    val queries: List<String>,
    val subreddits: List<String>,
    val discoveredByTopic: Map<String, List<String>>,
    val outcomes: Map<String, Boolean>,
    val throttled: Boolean,
    val error: String?,
)

/**
 * Reddit fetch engine with NO post-search:
 *  - generic topics discover matching, video-rich subreddits (bundled index +
 *    live search-engine mentions + persisted video-yield scoring) and browse
 *    those subreddits,
 *  - explicit user subreddits are mined across hot/new/top week/month/year,
 *  - authenticated Shreddit WebView is used when connected (with careful,
 *    non-poisoning auth failure handling), public embed post verification is
 *    the zero-login fallback,
 *  - both native v.redd.it media and playable external video links are
 *    accepted with canonical URL dedupe.
 */
class RedditEngine(
    context: Context?,
    private val yieldStore: SubredditYieldStore,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val entriesProvider: (() -> List<SubredditEntry>)? = null,
    private val deckStore: SubredditDeckStore? = null,
) {
    private val appContext = context?.applicationContext
    private val shreddit: ShredditWebViewSource? = appContext?.let { ctx ->
        RedditSessionStore.init(ctx)
        ShredditWebViewSource(
            executor = ShredditWebViewPool.executor(ctx),
            sessionConnected = { RedditSessionStore.isConnectedNow() },
            allowNsfw = { true },
            jitterMs = 200L..450L,
            logger = {},
        )
    }

    private data class FeedVariant(val sort: String, val timeWindow: String) {
        val label: String get() = if (sort == "top") "top_$timeWindow" else sort
    }

    private data class FetchTask(
        val target: String,
        val isUser: Boolean,
        val variant: FeedVariant,
        val ownerLabel: String,
        val ownerId: String,
        val topic: String?,
        val explicit: Boolean,
        val useShreddit: Boolean = false,
        val themes: List<String> = emptyList(),
    )

    private data class GenericTopicPlan(
        val item: DiscoveryMenuItem,
        val topic: String,
        val finalNames: List<String>,
    )

    private data class RawFeed(
        val items: List<FeedItem>,
        val postsSeen: Int,
        val sortLabel: String,
        val backend: String,
        val success: Boolean,
        val outcome: String,
    )

    private val variants = listOf(
        FeedVariant("hot", "day"),
        FeedVariant("new", "day"),
        FeedVariant("top", "week"),
        FeedVariant("top", "month"),
        FeedVariant("top", "year"),
    )

    suspend fun fetch(
        plan: PlatformPlan,
        round: Int,
        limit: Int,
        hideNsfw: Boolean,
        excludedUrls: Set<String>,
        deadlineAtMs: Long?,
        funnel: FunnelBuilder,
        random: Random = Random.Default,
        excludedSubreddits: Set<String> = emptySet(),
    ): RedditEngineResult {
        if (limit <= 0) return RedditEngineResult(emptyList(), emptyList(), emptyList(), emptyMap(), emptyMap(), false, null)
        Log.i(TAG, "start round=$round limit=$limit generic=${plan.genericItems.map { it.topic }} explicit=${plan.explicitItems.map { it.label }}")
        val genericItems = plan.genericItems
        val explicitSubs = plan.explicitItems.filter {
            it.scopeKind == ScopeKind.SUBREDDIT && it.appliesTo("REDDIT")
        }
        val explicitUsers = plan.explicitItems.filter {
            it.scopeKind == ScopeKind.REDDIT_USER && it.appliesTo("REDDIT")
        }
        val attempts = ArrayList<String>(plan.genericItems.size + explicitSubs.size + explicitUsers.size)
        val errors = ArrayList<String>()
        var throttled = false
        val taskList = ArrayList<FetchTask>()
        val discoveredByTopic = LinkedHashMap<String, MutableList<String>>()
        val queriesOut = LinkedHashSet<String>()
        val subredditsOut = LinkedHashSet<String>()
        var openDeck: SubredditDeckPolicy.Deck? = null
        var openDeckStore: SubredditDeckStore? = null
        var openDrawn: List<String> = emptyList()

        // 0. Empty-menu open discovery: draw diverse video-rich SFW
        // subreddits directly from the full bundled bank using the persisted
        // shuffled deck (no per-topic scan / sequential live discovery).
        if (plan.openDiscovery && genericItems.isNotEmpty()) {
            val ctx = appContext
            val entries = entriesProvider?.invoke() ?: run {
                if (ctx != null) {
                    runCatching { SubredditIndex.init(ctx) }.onFailure {
                        Log.w(TAG, "Subreddit index init failed: ${it.javaClass.simpleName}")
                    }
                }
                SubredditIndex.entries()
            }
            val pool = openPoolFor(entries)
            val store = deckStore ?: ctx?.let { SubredditDeckStore(it) }
            val persisted = runCatching { store?.load(clockMs()) }
                .getOrNull() ?: SubredditDeckStore.State()
            val deck = SubredditDeckPolicy.Deck(
                sfwPool = pool,
                nsfwPool = emptyList(),
                cooldown = persisted.cooldown,
                random = random,
                remainingSfw = persisted.remainingSfw,
                remainingNsfw = persisted.remainingNsfw,
                failedSubreddits = persisted.failedSubreddits,
            )
            val wanted = maxOf(limit + 11, 22).coerceAtMost(28)
            val blocked = excludedSubreddits + persisted.cooldown + persisted.failedSubreddits
            val drawn = SubredditDeckPolicy.drawDirectBrowse(
                deck = deck,
                count = wanted,
                exclude = blocked,
            )
            openDeck = deck
            openDeckStore = store
            openDrawn = drawn
            discoveredByTopic["open"] = drawn.toMutableList()
            for ((idx, sub) in drawn.withIndex()) {
                queriesOut += "r/$sub"
                funnel.addSubreddit("r/$sub")
                val variant = variants[(round + idx) % variants.size]
                taskList += FetchTask(
                    target = sub,
                    isUser = false,
                    variant = variant,
                    ownerLabel = "r/$sub",
                    ownerId = OPEN_OWNER_ID,
                    topic = null,
                    explicit = false,
                    useShreddit = idx < 4,
                )
            }
            Log.i(
                TAG,
                "open discovery pool=${pool.size} drawn=${drawn.size} subs=$drawn " +
                    "cooldown=${persisted.cooldown.size} failed=${persisted.failedSubreddits.size}",
            )
        }

        // 1. Generic topics -> discovered video-rich subreddits (fair randomized).
        if (!plan.openDiscovery && genericItems.isNotEmpty()) {
            val allowNsfw = !hideNsfw
            val ctx = appContext
            val allEntries = if (ctx != null) {
                runCatching { SubredditIndex.init(ctx) }.onFailure {
                    Log.w(TAG, "Subreddit index init failed: ${it.javaClass.simpleName}")
                }
                SubredditIndex.entries()
            } else emptyList()
            val genericAllocations = DiscoveryPlanner.balancedCounts(
                plan.genericQuota, genericItems.size, random,
            )
            val allocationByItem = genericItems.indices.associate { genericItems[it].id to genericAllocations[it] }
            // Live search-engine mentions run concurrently with a single shared
            // timeout window instead of sequentially blocking every topic.
            val liveByItemId: Map<String, List<String>> = if (
                deadlineAtMs == null || deadlineAtMs - clockMs() > 1_500L
            ) {
                try {
                    coroutineScope {
                        genericItems.map { item ->
                            async {
                                val topic = item.topic.trim()
                                if (topic.isEmpty() ||
                                    (deadlineAtMs != null && deadlineAtMs - clockMs() < 1_000L)
                                ) {
                                    return@async emptyList<String>()
                                }
                                try {
                                    withTimeoutOrNull(900L) {
                                        SubredditDiscovery.discoverLive(topic, allowNsfw)
                                    }.orEmpty()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    emptyList()
                                }
                            }
                        }.awaitAll()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    List(genericItems.size) { emptyList<String>() }
                }.let { rows ->
                    genericItems.mapIndexed { index, item -> item.id to rows.getOrElse(index) { emptyList() } }.toMap()
                }
            } else {
                emptyMap()
            }
            val byName = allEntries.associateBy { it.name.lowercase() }
            val topicPlans = coroutineScope {
                genericItems.map { item ->
                    async(Dispatchers.Default) {
                        val topic = item.topic.trim()
                        if (topic.isEmpty()) return@async null
                        val known = yieldStore.knownSubredditsForTopic(topic)
                        val entries = if (allEntries.isNotEmpty()) {
                            SubredditDiscovery.prefilterScan(allEntries, topic)
                        } else allEntries
                        val ranked = SubredditDiscovery.rank(
                            entries = entries,
                            topic = topic,
                            allowNsfw = allowNsfw,
                            stats = yieldStore,
                            knownFromTopic = known,
                            limit = 36,
                        )
                        val live = liveByItemId[item.id].orEmpty()
                        val filteredLive = live.filter { name ->
                            val indexed = byName[name.lowercase()]
                            if (indexed != null) SubredditDiscovery.entryMatchesTopic(indexed, topic)
                            else SubredditDiscovery.tokens(topic).any { name.contains(it, ignoreCase = true) }
                        }
                        val ordered = LinkedHashMap<String, String>()
                        for (name in known) ordered.putIfAbsent(name.lowercase(), name)
                        for (c in ranked) ordered.putIfAbsent(c.name.lowercase(), c.name)
                        for (name in filteredLive) ordered.putIfAbsent(name.lowercase(), name)
                        val liveLower = filteredLive.map { it.lowercase() }.toSet()
                        val finalNames = ordered.values.sortedByDescending { name ->
                            val base = ranked.firstOrNull { it.name.equals(name, ignoreCase = true) }?.score ?: 0.0
                            val liveBoost = if (name.lowercase() in liveLower) 0.55 else 0.0
                            val knownBoost = if (known.any { it.equals(name, ignoreCase = true) }) 0.25 else 0.0
                            base + liveBoost + knownBoost
                        }
                        GenericTopicPlan(item, topic, finalNames)
                    }
                }.awaitAll().filterNotNull()
            }
            for (planned in topicPlans) {
                val item = planned.item
                val topic = planned.topic
                val finalNames = planned.finalNames
                queriesOut += topic
                funnel.addQuery(topic)
                discoveredByTopic[item.id] = finalNames.toMutableList()
                funnel.addSubreddit(finalNames.take(12).joinToString(",") { "r/$it" })
                val quotaForItem = allocationByItem[item.id] ?: 0
                val wantedSubs = maxOf(2, quotaForItem).coerceAtMost(8)
                val chosen = finalNames.take(wantedSubs)
                for ((idx, sub) in chosen.withIndex()) {
                    // Rotate the feed variant per sub/round for broad coverage;
                    // the top two subreddits use the authenticated Shreddit
                    // browse across rotating sort/time windows to reach beyond
                    // the single embed page; the rest use fast public embed.
                    val variant = variants[(round + idx) % variants.size]
                    taskList += FetchTask(
                        target = sub,
                        isUser = false,
                        variant = variant,
                        ownerLabel = item.label,
                        ownerId = item.id,
                        topic = topic,
                        explicit = false,
                        useShreddit = idx < 2,
                    )
                }
            }
        }

        // 2. Explicit subreddits: mine deeply across hot/new/top week/month/year.
        for (item in explicitSubs) {
            val sub = item.targetHandle.removePrefix("r/").trim().ifBlank { item.topic.removePrefix("r/") }
            if (sub.isEmpty()) continue
            queriesOut += item.label
            funnel.addQuery(item.label)
            subredditsOut += sub
            funnel.addSubreddit("r/$sub")
            val start = (round - 1).mod(variants.size)
            val rotated = (0 until variants.size).map { variants[(start + it) % variants.size] }
            val themes = (item.scopedThemes.map { it.query } + item.subredditQueries)
                .map { it.trim() }.filter { it.isNotEmpty() }
            for (variant in rotated) {
                taskList += FetchTask(
                    target = sub,
                    isUser = false,
                    variant = variant,
                    ownerLabel = item.label,
                    ownerId = item.id,
                    topic = null,
                    explicit = true,
                    useShreddit = true,
                    themes = themes,
                )
            }
        }

        // 3. Explicit Reddit users (u/name) via authenticated Shreddit browse only.
        for (item in explicitUsers) {
            val user = item.targetHandle.removePrefix("u/").trim().ifBlank { item.label.removePrefix("u/") }
            if (user.isEmpty()) continue
            queriesOut += item.label
            funnel.addQuery(item.label)
            val variant = variants[(round - 1) % variants.size]
            taskList += FetchTask(
                target = user,
                isUser = true,
                variant = variant,
                ownerLabel = item.label,
                ownerId = item.id,
                topic = null,
                explicit = true,
            )
        }

        if (taskList.isEmpty()) {
            return RedditEngineResult(
                items = emptyList(),
                queries = queriesOut.toList(),
                subreddits = subredditsOut.toList(),
                discoveredByTopic = discoveredByTopic,
                outcomes = emptyMap(),
                throttled = false,
                error = if (plan.hasAnyItems) "no eligible Reddit targets" else null,
            )
        }

        Log.i(TAG, "planned tasks=${taskList.size} subs=${discoveredByTopic.mapValues { it.value.take(6) }} deadlineInMs=${deadlineAtMs?.minus(clockMs())}")
        // Execute tasks concurrently with a bounded semaphore. Prioritize
        // explicit targets and live/known subreddits (task order already has
        // generic first, so reorder: explicit first then generic by rank).
        val orderedTasks = taskList.filter { it.explicit } + taskList.filterNot { it.explicit }
        val semaphore = Semaphore(6)
        val results = ArrayList<Pair<FetchTask, RawFeed>>()
        coroutineScope {
            val channel = kotlinx.coroutines.channels.Channel<Pair<FetchTask, RawFeed>>(
                kotlinx.coroutines.channels.Channel.UNLIMITED,
            )
            val jobs = orderedTasks.map { task ->
                launch {
                    val raw = semaphore.withPermit {
                        if (deadlineAtMs != null && clockMs() >= deadlineAtMs) {
                            RawFeed(emptyList(), 0, task.variant.label, "deadline", false, "DEADLINE")
                        } else {
                            fetchTask(task, hideNsfw, deadlineAtMs, funnel)
                        }
                    }
                    channel.send(task to raw)
                }
            }
            val stopAt = deadlineAtMs ?: Long.MAX_VALUE
            var received = 0
            while (received < jobs.size) {
                val remaining = stopAt - clockMs()
                if (remaining <= 100L) break
                val next = kotlinx.coroutines.withTimeoutOrNull(remaining) { channel.receive() } ?: break
                results += next
                received++
            }
            channel.close()
            jobs.forEach { it.cancel() }
        }
        Log.i(TAG, "collected results=${results.size} items=${results.sumOf { it.second.items.size }} remainingMs=${deadlineAtMs?.minus(clockMs())}")
        val activeOpenDeck = openDeck
        if (activeOpenDeck != null && openDrawn.isNotEmpty()) {
            val store = openDeckStore
            if (store != null) {
                runCatching {
                    store.recordFetch(
                        drawn = openDrawn,
                        remainingSfw = activeOpenDeck.remainingSfwNames,
                        remainingNsfw = activeOpenDeck.remainingNsfwNames,
                        nowMs = clockMs(),
                    )
                }
                for ((task, raw) in results) {
                    if (raw.items.isEmpty() && raw.outcome != "DEADLINE") {
                        runCatching { store.recordFailed(task.target, clockMs()) }
                    }
                }
            }
        }
        val outcomes = LinkedHashMap<String, Boolean>()
        for ((task, raw) in results) {
            attempts += "${task.ownerLabel}:r/${task.target}:${task.variant.label}:${raw.backend}:${raw.outcome}:${raw.items.size}"
            outcomes[raw.backend] = (outcomes[raw.backend] ?: false) || raw.success
            if (raw.outcome == "THROTTLED") throttled = true
            if (!raw.success && raw.backend != "deadline") errors += "${raw.backend}:${raw.outcome}"
            if (raw.backend == "reddit-embed") funnel.extra("embed_requests", ((funnel.build().extra["embed_requests"]?.toIntOrNull() ?: 0) + 1).toString())
            if (raw.backend == "shreddit-webview") funnel.extra("shreddit_requests", ((funnel.build().extra["shreddit_requests"]?.toIntOrNull() ?: 0) + 1).toString())
            if (task.explicit && !task.isUser) {
                subredditsOut += task.target
            }
            // Record real video yield per subreddit/topic for future ranking.
            if (!task.isUser && raw.backend != "deadline") {
                val videos = raw.items.size
                yieldStore.recordFetch(
                    subreddit = task.target,
                    topic = task.topic,
                    sortsAttempted = 1,
                    postsSeen = raw.postsSeen,
                    produced = videos,
                    lastSort = task.variant.label,
                )
            }
        }

        // Merge in task priority order: explicit first, then high-rank generic.
        // Interleave generic owners so multiple generic topics share fairly.
        val merged = ArrayList<FeedItem>()
        val dedupKeys = HashSet<String>()
        val perOwnerCount = HashMap<String, Int>()
        val ownerCap = HashMap<String, Int>()
        val ownerCapsBalanced = DiscoveryPlanner.balancedCounts(
            plan.genericQuota, genericItems.size, random,
        )
        for ((idx, item) in genericItems.withIndex()) {
            ownerCap[item.id] = ownerCapsBalanced.getOrElse(idx) { 0 }
        }
        for (item in explicitSubs + explicitUsers) {
            ownerCap[item.id] = plan.explicitQuota.coerceAtLeast(1)
        }
        if (plan.openDiscovery) {
            ownerCap[OPEN_OWNER_ID] = maxOf(plan.targetQuota, limit)
        }
        // Merge results round-robin across subreddit tasks *and* menu owners:
        // completion order must never let one fast subreddit monopolize quota.
        val taskOrder = orderedTasks.withIndex().associate { it.value to it.index }
        val sortedResults = results.sortedBy { taskOrder[it.first] ?: Int.MAX_VALUE }
        val perOwnerTaskQueues = LinkedHashMap<String, MutableList<ArrayDeque<Pair<TaskMeta, FeedItem>>>>()
        for ((task, raw) in sortedResults) {
            if (raw.items.isEmpty()) continue
            val themes = if (task.explicit) {
                val item = explicitSubs.firstOrNull { it.id == task.ownerId }
                (item?.scopedThemes?.map { it.query }.orEmpty() + item?.subredditQueries.orEmpty())
                    .map { it.trim() }.filter { it.isNotEmpty() }
            } else emptyList()
            val dq = ArrayDeque<Pair<TaskMeta, FeedItem>>()
            for (rawItem in raw.items) {
                if (themes.isNotEmpty() && !taskAllowsThemes(rawItem, themes)) continue
                val item = rawItem.copy(discoveryQuery = task.ownerLabel)
                dq.addLast(TaskMeta(task.ownerLabel, task.target, task.explicit) to item)
            }
            if (dq.isNotEmpty()) {
                perOwnerTaskQueues.getOrPut(task.ownerId) { ArrayList() } += dq
            }
        }
        val ownerQueues = LinkedHashMap<String, ArrayDeque<Pair<TaskMeta, FeedItem>>>()
        for ((ownerId, deques) in perOwnerTaskQueues) {
            val mergedQueue = ArrayDeque<Pair<TaskMeta, FeedItem>>()
            var progressed = true
            while (progressed) {
                progressed = false
                for (dq in deques) {
                    if (dq.isNotEmpty()) {
                        mergedQueue.addLast(dq.removeFirst())
                        progressed = true
                    }
                }
            }
            ownerQueues[ownerId] = mergedQueue
        }
        val ownerOrder = ownerQueues.keys.sortedWith(
            compareByDescending<String> { key ->
                explicitSubs.any { it.id == key } || explicitUsers.any { it.id == key }
            }.thenBy { it },
        )
        var progress = true
        while (progress && merged.size < limit) {
            progress = false
            for (owner in ownerOrder) {
                if (merged.size >= limit) break
                val cap = ownerCap[owner] ?: plan.targetQuota
                val have = perOwnerCount[owner] ?: 0
                if (have >= cap) continue
                val q = ownerQueues.getValue(owner)
                while (q.isNotEmpty()) {
                    val (meta, item) = q.removeFirst()
                    val key = canonicalDedupeKey(item)
                    if (!dedupKeys.add(key)) {
                        funnel.deduped(1)
                        continue
                    }
                    if (item.pageUrl in excludedUrls) {
                        funnel.filtered("excluded_url")
                        continue
                    }
                    merged += item
                    perOwnerCount[owner] = (perOwnerCount[owner] ?: 0) + 1
                    progress = true
                    break
                }
            }
        }
        return RedditEngineResult(
            items = merged,
            queries = queriesOut.toList(),
            subreddits = subredditsOut.toList(),
            discoveredByTopic = discoveredByTopic,
            outcomes = outcomes,
            throttled = throttled,
            error = if (merged.isEmpty() && errors.isNotEmpty()) errors.first() else null,
        )
    }

    private data class TaskMeta(val ownerLabel: String, val subreddit: String, val explicit: Boolean)

    private fun explicitThemesFor(label: String, explicitSubs: List<DiscoveryMenuItem>): List<String> {
        val item = explicitSubs.firstOrNull { it.label == label } ?: return emptyList()
        return (item.scopedThemes.map { it.query } + item.subredditQueries)
            .map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun taskAllowsThemes(item: FeedItem, themes: List<String>): Boolean {
        if (themes.isEmpty()) return true
        val haystack = listOf(item.title, item.description, item.creator).joinToString(" ").lowercase()
        return themes.any { theme ->
            val tokens = SubredditDiscovery.tokens(theme)
            tokens.isEmpty() || tokens.any { haystack.contains(it) }
        }
    }

    private suspend fun fetchTask(
        task: FetchTask,
        hideNsfw: Boolean,
        deadlineAtMs: Long?,
        funnel: FunnelBuilder,
    ): RawFeed {
        if (task.isUser) {
            val userResult = browseUser(task.target, task.variant, deadlineAtMs)
            if (userResult != null) return userResult
            return RawFeed(emptyList(), 0, task.variant.label, "shreddit-webview", false, "UNAVAILABLE")
        }
        // Explicit targets and all connected sessions prefer authenticated
        // Shreddit browse (supports sort/time-window); every failure falls back
        // to the zero-login official embed feed.
        val sessionReady = runCatching { RedditSessionStore.isConnectedNow() }.getOrDefault(false)
        if (task.useShreddit && sessionReady && shreddit != null) {
            val shredditResult = browseShreddit(task.target, task.variant, deadlineAtMs)
            if (shredditResult != null && shredditResult.items.isNotEmpty()) {
                return shredditResult.copy(
                    items = filterNsfw(shredditResult.items, hideNsfw, task.explicit),
                )
            }
        }
        val embedResult = browseEmbed(task, hideNsfw, deadlineAtMs)
        if (embedResult.items.isNotEmpty() || !sessionReady || shreddit == null || task.explicit.not()) {
            return embedResult
        }
        // Generic subreddit + connected session + empty embed: try Shreddit as top-up.
        val shredditTopUp = browseShreddit(task.target, task.variant, deadlineAtMs)
        if (shredditTopUp != null && shredditTopUp.items.isNotEmpty()) {
            return shredditTopUp.copy(items = filterNsfw(shredditTopUp.items, hideNsfw, task.explicit))
        }
        return embedResult
    }

    private fun filterNsfw(items: List<FeedItem>, hideNsfw: Boolean, explicit: Boolean): List<FeedItem> {
        if (!hideNsfw || explicit) return items
        return items.filterNot { RedditNsfwPolicy.isNsfw(it) }
    }

    private suspend fun browseShreddit(
        subreddit: String,
        variant: FeedVariant,
        deadlineAtMs: Long?,
    ): RawFeed? {
        val source = shreddit ?: return null
        if (!source.isAvailable()) return null
        val remaining = deadlineAtMs?.let { (it - clockMs()).coerceAtLeast(300L) }
        val timeout = minOf(remaining ?: 8000L, 8000L)
        val result: RedditFetchResult? = withTimeoutOrNull(timeout) {
            runCatching { source.browseWindow(subreddit, variant.sort, variant.timeWindow, 30) }.getOrNull()
        }
        if (result == null) {
            Log.i(TAG, "shreddit browse sub=$subreddit sort=${variant.label} result=null (unavailable/timeout)")
            return null
        }
        // Session health: only explicit auth failures from the source update
        // global session, and even then the store requires consecutive failures.
        runCatching {
            when (result.outcome) {
                RedditFetchOutcome.SUCCESS, RedditFetchOutcome.EMPTY ->
                    if (shreddit != null) { /* source chain healthy; store refresh optional */ }
                RedditFetchOutcome.EXPIRED, RedditFetchOutcome.CHALLENGED -> {
                    if (result.authFailure && appContext != null) {
                        // Defensive: markFailure's own gate needs 3 signals; single
                        // empty shell never reaches here because authFailure=false.
                        RedditSessionStore.markFailure(appContext, result.outcome, result.errorCode)
                    }
                }
                else -> Unit
            }
        }
        val outcomeLabel = when (result.outcome) {
            RedditFetchOutcome.SUCCESS -> "SUCCESS"
            RedditFetchOutcome.EMPTY -> "EMPTY"
            RedditFetchOutcome.THROTTLED -> "THROTTLED"
            else -> result.outcome.name
        }
        val items = result.items.filter { it.pageUrl.isNotBlank() }
        Log.i(TAG, "shreddit browse sub=$subreddit sort=${variant.label} outcome=${result.outcome} status=${result.statusCode} err=${result.errorCode} posts=${result.totalPostsSeen} items=${items.size} route=${result.route.ifBlank { "-" }}")
        return RawFeed(
            items = items,
            postsSeen = result.totalPostsSeen,
            sortLabel = variant.label,
            backend = "shreddit-webview",
            success = result.outcome == RedditFetchOutcome.SUCCESS || result.outcome == RedditFetchOutcome.EMPTY,
            outcome = outcomeLabel,
        )
    }

    private suspend fun browseUser(
        user: String,
        variant: FeedVariant,
        deadlineAtMs: Long?,
    ): RawFeed? {
        val ctx = appContext ?: return null
        if (!RedditSessionStore.isConnectedNow()) return null
        val remaining = deadlineAtMs?.let { (it - clockMs()).coerceAtLeast(500L) } ?: 8000L
        val url = "https://www.reddit.com/user/$user/submitted/?sort=${variant.sort}" +
            (if (variant.sort == "top") "&t=${variant.timeWindow}" else "")
        val executor = ShredditWebViewPool.executor(ctx)
        val resp = withTimeoutOrNull(minOf(remaining, 8000L)) {
            runCatching { executor.fetch(url, ShredditProtocol.FETCH_ACCEPT, minOf(remaining, 8000L)) }.getOrNull()
        } ?: run {
            Log.i(TAG, "browseUser user=$user sort=${variant.label} result=null/timeout")
            return null
        }
        if (resp.status !in 200..299 || resp.body.isBlank()) {
            Log.i(TAG, "browseUser user=$user sort=${variant.label} status=${resp.status} items=0")
            return RawFeed(emptyList(), 0, variant.label, "shreddit-webview", false, "HTTP_${resp.status}")
        }
        val parsed = ShredditProtocol.parsePosts(
            html = resp.body,
            subredditHint = "",
            allowNsfw = true,
            limit = 30,
        )
        Log.i(TAG, "browseUser user=$user sort=${variant.label} status=${resp.status} posts=${parsed.totalPostTags} items=${parsed.items.size}")
        return RawFeed(
            items = parsed.items,
            postsSeen = parsed.totalPostTags,
            sortLabel = variant.label,
            backend = "shreddit-webview",
            success = true,
            outcome = if (parsed.items.isEmpty()) "EMPTY" else "SUCCESS",
        )
    }

    private suspend fun browseEmbed(
        task: FetchTask,
        hideNsfw: Boolean,
        deadlineAtMs: Long?,
    ): RawFeed {
        val sub = task.target
        val remaining = deadlineAtMs?.let { (it - clockMs()).coerceAtLeast(300L) } ?: 4500L
        val timeout = minOf(remaining, 4500L)
        val url = "https://embed.reddit.com/r/$sub/?embed=true"
        val html = try {
            withTimeoutOrNull(timeout) {
                httpGetString(
                    url = url,
                    accept = "text/html",
                    connectTimeoutMs = minOf(3000L, timeout).toInt().coerceAtLeast(500),
                    readTimeoutMs = minOf(5500L, timeout).toInt().coerceAtLeast(500),
                    userAgent = DESKTOP_SEARCH_UA,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            val throttled = e.message?.contains("429") == true
            return RawFeed(emptyList(), 0, task.variant.label, "reddit-embed", false, if (throttled) "THROTTLED" else "ERROR")
        } ?: return RawFeed(emptyList(), 0, task.variant.label, "reddit-embed", false, "DEADLINE")
        if (html.isBlank()) {
            return RawFeed(emptyList(), 0, task.variant.label, "reddit-embed", false, "EMPTY")
        }
        val allowNsfw = task.explicit || !hideNsfw
        val postsSeen = Regex("data-postdata=").findAll(html).count()
        val native = parseRedditEmbedFeed(html, sub)
        val candidates = parseRedditEmbedFeedCandidates(html, sub)
        val out = ArrayList<FeedItem>()
        val seenPage = HashSet<String>()
        for (item in native) {
            if (item.pageUrl.isBlank() || !seenPage.add(item.pageUrl)) continue
            if (!allowNsfw && RedditNsfwPolicy.isNsfw(item)) continue
            out += item
        }
        // External/link post verification: embed feed markup exposes title +
        // candidate pageUrl even when the playable YouTube/v.redd.it URL lives
        // on the post page. Verify a bounded number concurrently.
        val remainingNow = if (deadlineAtMs != null) deadlineAtMs - clockMs() else 5000L
        val verifyLimit = when {
            task.explicit -> 4
            remainingNow > 2500L -> 1
            else -> 0
        }
        val needVerify = candidates
            .filter { it.pageUrl !in seenPage }
            .take(verifyLimit)
        if (needVerify.isNotEmpty()) {
            val sem = Semaphore(4)
            val verified = coroutineScope {
                needVerify.map { cand ->
                    async {
                        sem.withPermit {
                            if (deadlineAtMs != null && clockMs() + 400L >= deadlineAtMs) return@withPermit null
                            verifyCandidate(cand, sub, allowNsfw, deadlineAtMs)
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            for (item in verified) {
                if (item.pageUrl.isBlank() || !seenPage.add(item.pageUrl)) continue
                out += item
            }
        }
        return RawFeed(
            items = out,
            postsSeen = if (postsSeen > 0) postsSeen else out.size,
            sortLabel = task.variant.label,
            backend = "reddit-embed",
            success = true,
            outcome = if (out.isEmpty()) "EMPTY" else "SUCCESS",
        )
    }

    private suspend fun verifyCandidate(
        candidate: FeedItem,
        subreddit: String,
        allowNsfw: Boolean,
        deadlineAtMs: Long?,
    ): FeedItem? {
        val postId = Regex("""/comments/([a-z0-9]{4,12})""", RegexOption.IGNORE_CASE)
            .find(candidate.pageUrl)?.groupValues?.getOrNull(1)?.lowercase()
            ?: return null
        val url = "https://embed.reddit.com/r/$subreddit/comments/$postId/?embed=true"
        val remaining = deadlineAtMs?.let { (it - clockMs()).coerceAtLeast(300L) } ?: 4500L
        val timeout = minOf(remaining, 4500L)
        val html = try {
            withTimeoutOrNull(timeout) {
                httpGetString(
                    url = url,
                    accept = "text/html",
                    connectTimeoutMs = minOf(2200L, timeout).toInt().coerceAtLeast(400),
                    readTimeoutMs = minOf(4000L, timeout).toInt().coerceAtLeast(400),
                    userAgent = DESKTOP_SEARCH_UA,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return null
        val post = runCatching { parseRedditEmbedPost(html) }.getOrNull() ?: return null
        val media = post.streamUrl.ifBlank { post.externalUrl }
        if (media.isBlank()) return null
        if (!allowNsfw && (post.nsfw || RedditNsfwPolicy.isKnownNsfwSubreddit(subreddit))) return null
        return candidate.copy(
            title = candidate.title.takeIf { it.isNotBlank() && it != "(Reddit video)" } ?: post.title,
            creator = candidate.creator.takeIf { it.isNotBlank() && it != "u/unknown" } ?: "u/${post.author}",
            durationSec = post.durationSec.takeIf { it > 0 } ?: candidate.durationSec,
            description = candidate.description.ifBlank { post.selftext },
            isNsfw = post.nsfw || candidate.isNsfw,
            mediaUrl = media,
            thumbnailUrl = candidate.thumbnailUrl.ifBlank { post.thumbnailUrl },
        )
    }

    companion object {
        private const val TAG = "RedditEngine"
        private const val OPEN_OWNER_ID = "open_discovery"

        @Volatile
        private var cachedOpenPoolEntries: List<SubredditEntry>? = null
        @Volatile
        private var cachedOpenPool: List<SubredditEntry>? = null

        private fun openPoolFor(entries: List<SubredditEntry>): List<SubredditEntry> {
            val existing = cachedOpenPool
            if (existing != null && cachedOpenPoolEntries === entries) return existing
            return synchronized(this) {
                val again = cachedOpenPool
                if (again != null && cachedOpenPoolEntries === entries) {
                    again
                } else {
                    val built = SubredditDeckPolicy.openPool(entries)
                    cachedOpenPoolEntries = entries
                    cachedOpenPool = built
                    built
                }
            }
        }

        /** Deterministic multi-sort/timeframe schedule for explicit subreddits. */
        fun feedVariantsForRound(round: Int): List<String> {
            val labels = listOf("hot", "new", "top_week", "top_month", "top_year")
            val start = ((round - 1).coerceAtLeast(0)).mod(labels.size)
            return (0 until labels.size).map { labels[(start + it) % labels.size] }
        }

        /** Canonical dedupe key: external video identity when present else permalink. */
        fun canonicalDedupeKey(item: FeedItem): String {
            val media = item.mediaUrl.trim()
            if (media.isNotEmpty()) {
                canonicalExternalVideoUrl(media)?.let { return it }
                if (media.contains("v.redd.it")) {
                    val id = Regex("""v\.redd\.it/([A-Za-z0-9]+)""").find(media)?.groupValues?.get(1)
                    if (!id.isNullOrBlank()) return "reddit-video:$id"
                }
            }
            val page = item.pageUrl.trim().substringBefore('?').substringBefore('#').trimEnd('/')
            return page.lowercase()
        }

        /** Normalizes YouTube / youtu.be / Vimeo external video URLs. */
        fun canonicalExternalVideoUrl(raw: String): String? {
            val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return null
            val host = uri.host?.lowercase()?.removePrefix("www.")?.removePrefix("m.") ?: return null
            val path = uri.path.orEmpty()
            return when {
                host == "youtu.be" -> {
                    val id = path.trim('/').substringBefore('/')
                    if (Regex("^[A-Za-z0-9_-]{6,}$").matches(id)) "https://www.youtube.com/watch?v=$id" else null
                }
                host == "youtube.com" -> {
                    val v = Regex("""[?&]v=([A-Za-z0-9_-]{6,})""").find(raw)?.groupValues?.get(1)
                    val shorts = Regex("""^/shorts/([A-Za-z0-9_-]{6,})""").find(path)?.groupValues?.get(1)
                    val live = Regex("""^/live/([A-Za-z0-9_-]{6,})""").find(path)?.groupValues?.get(1)
                    val id = v ?: shorts ?: live
                    if (id != null) "https://www.youtube.com/watch?v=$id" else null
                }
                host == "vimeo.com" -> {
                    val id = Regex("""/(\d+)""").find(path)?.groupValues?.get(1)
                    if (id != null) "https://vimeo.com/$id" else null
                }
                else -> null
            }
        }
    }
}
