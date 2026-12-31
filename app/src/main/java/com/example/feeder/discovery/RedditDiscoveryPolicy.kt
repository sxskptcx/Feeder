package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.random.Random

/**
 * Random/free Reddit discovery architecture.
 *
 * Random discovery is driven by full, coherent pool queries (never by
 * rewriting a subreddit name into a query) and every retained random video
 * comes from a unique result subreddit. Menu-item / topic-targeted fetches are
 * the explicit exception: they may keep several videos from the same matched
 * subreddit.
 *
 * Query-capable backends receive the actual full query text. Subreddit-scoped
 * browse backends (Shreddit browse / embed.reddit.com/r/<sub>) receive no
 * query parameter; the assigned random query is still recorded as provenance
 * and used to pick/match a unique subreddit for the slot. Wire truth is logged
 * separately from the assigned query label.
 *
 * Pure JVM and deterministic for a supplied [Random].
 */
object RedditDiscoveryPolicy {
    /** Honest UI/history label for empty-menu subreddit browsing (never a fake search). */
    fun subredditBrowseLabel(pageUrl: String): String {
        val sub = resultSubredditOf(com.example.feeder.storage.FeedItem(
            id = 0L, pageUrl = pageUrl, source = "REDDIT", title = "", creator = "", durationSec = 0,
        ))
        return if (sub.isBlank()) "subreddit_browse" else "r/$sub · subreddit_browse"
    }


    const val SCOPE_QUERY = "query"
    const val SCOPE_SUBREDDIT = "subreddit"
    const val SCOPE_SUBREDDIT_QUERY = "subreddit_query"
    const val SCOPE_SUBREDDIT_FILTERED = "subreddit_filtered"
    const val SCOPE_GLOBAL = "global"

    const val SLOT_MENU_PAIRED = "MENU_PAIRED"
    const val SLOT_MENU_SUBREDDIT = "MENU_SUBREDDIT"
    const val SLOT_MENU_TOPIC = "MENU_TOPIC"
    const val SLOT_RANDOM = "RANDOM"

    /** Maximum retained items from one result subreddit in fallback mode. */
    const val MAX_ITEMS_PER_SUBREDDIT_FALLBACK = 1

    /** Bounded adaptive fallback ceiling while filling a quota shortfall. */
    const val MAX_ITEMS_PER_SUBREDDIT_FALLBACK_SHORTFALL = 4

    /** Bounded menu-paired / menu-subreddit per-slot item count (never flood). */
    const val MAX_ITEMS_PER_MENU_SLOT = 3

    /** Bounded adaptive ceiling for a menu slot when few queries exist. */
    const val MAX_ITEMS_PER_MENU_SLOT_SHORTFALL = 10

    /**
     * Adaptive result-subreddit reuse cap: stays at one for diverse candidate
     * pools, grows up to the bounded ceiling only when the remaining quota
     * cannot be filled by unique subreddits.
     */
    fun adaptiveSubredditFallbackCap(remainingSlots: Int, uniqueSubreddits: Int): Int {
        if (remainingSlots <= 0) return 0
        val unique = uniqueSubreddits.coerceAtLeast(1)
        val need = kotlin.math.ceil(remainingSlots.toDouble() / unique.toDouble()).toInt()
        return need.coerceIn(
            MAX_ITEMS_PER_SUBREDDIT_FALLBACK,
            MAX_ITEMS_PER_SUBREDDIT_FALLBACK_SHORTFALL,
        )
    }

    const val SUB_REUSE_REASON = "unique_result_subreddits_exhausted"

    private val WHITESPACE = Regex("\\s+")

    fun normalizeQuery(text: String): String =
        text.replace(WHITESPACE, " ").trim()

    fun queryKey(text: String): String = normalizeQuery(text).lowercase()

    fun resultSubredditOf(item: FeedItem): String =
        RedditNsfwPolicy.subredditOf(item.pageUrl).lowercase()

    data class ItemProvenance(
        val slot: Int = 0,
        val backend: String = "",
        val searchScope: String = SCOPE_GLOBAL,
        /** The query parameter actually sent on the wire, or "-". */
        val wireQuery: String = "-",
        /** The query assigned to the slot by the planner (provenance only). */
        val assignedQuery: String = "",
        /**
         * The query genuinely searched or verified against this item. This is
         * the ONLY value allowed to be stored on FeedCandidate.discoveryQuery
         * and rendered in the UI as "🔍 <query>". Blank for plain subreddit
         * browse items.
         */
        val userFacingQuery: String = "",
        /** Selected target only for subreddit-scoped requests; null otherwise. */
        val targetSubreddit: String? = null,
        val menuTargeted: Boolean = false,
        val subReuseFallback: Boolean = false,
        val slotKind: String = "",
        val matchedTokens: String = "",
    )

    data class UniqueSelection(
        val items: List<FeedItem> = emptyList(),
        val duplicateSubredditDropped: Int = 0,
        val excludedSubredditDropped: Int = 0,
        val limitTrimmed: Int = 0,
        val subReuseFallback: Boolean = false,
        val fallbackCount: Int = 0,
        val reason: String = "",
    )

    /**
     * Unified random-mode result-subreddit uniqueness gate applied across all
     * merged Reddit backends (shreddit/embed/search-engine).
     *
     * - Random items: at most one per result subreddit; subreddits already in
     *   [excludedSubreddits] (current pool/recent window) are dropped.
     * - Menu-targeted items: exempt so explicit menu topics may return several
     *   videos from the same matched subreddit.
     * - Only after unique candidates are exhausted may a second video from an
     *   already selected subreddit be kept; the fallback flag/reason is
     *   returned for explicit logging (max 2 per subreddit, never flooding).
     */
    fun enforceUniqueResultSubreddits(
        items: List<FeedItem>,
        limit: Int,
        excludedSubreddits: Set<String> = emptySet(),
        randomMode: Boolean = true,
        menuQueries: Set<String> = emptySet(),
        menuItemUrls: Set<String> = emptySet(),
        allowSubReuseFallback: Boolean = true,
        fallbackCap: Int = MAX_ITEMS_PER_SUBREDDIT_FALLBACK,
    ): UniqueSelection {
        if (items.isEmpty() || limit <= 0) return UniqueSelection()
        val excluded = excludedSubreddits
            .map { normalizeSubreddit(it) }
            .filter { it.isNotEmpty() }
            .toSet()
        val menuKeys = menuQueries.map { queryKey(it) }.filter { it.isNotEmpty() }.toSet()
        val kept = ArrayList<FeedItem>(minOf(limit, items.size))
        val deferred = ArrayList<FeedItem>()
        val usedSubs = HashSet<String>()
        var duplicateDropped = 0
        var excludedDropped = 0
        var limitTrimmed = 0

        fun isMenu(item: FeedItem): Boolean =
            item.pageUrl in menuItemUrls || queryKey(item.discoveryQuery) in menuKeys

        for ((index, item) in items.withIndex()) {
            if (kept.size >= limit) {
                limitTrimmed = items.size - index
                break
            }
            if (item.pageUrl.isBlank()) continue
            if (!randomMode || isMenu(item)) {
                kept += item
                continue
            }
            val sub = resultSubredditOf(item)
            if (sub.isEmpty()) {
                kept += item
                continue
            }
            if (sub in excluded) {
                excludedDropped++
                continue
            }
            if (!usedSubs.add(sub)) {
                duplicateDropped++
                deferred += item
                continue
            }
            kept += item
        }

        var fallbackCount = 0
        val reuseCap = fallbackCap.coerceAtLeast(1)
        if (randomMode && allowSubReuseFallback && kept.size < limit && deferred.isNotEmpty()) {
            val counts = HashMap<String, Int>()
            for (item in kept) {
                val sub = resultSubredditOf(item)
                if (sub.isNotEmpty()) counts[sub] = (counts[sub] ?: 0) + 1
            }
            for (item in deferred) {
                if (kept.size >= limit) break
                val sub = resultSubredditOf(item)
                if (sub.isEmpty() || sub in excluded) continue
                val existing = counts[sub] ?: 0
                if (existing >= reuseCap) continue
                kept += item
                counts[sub] = existing + 1
                fallbackCount++
            }
        }
        val fallback = fallbackCount > 0
        return UniqueSelection(
            items = kept,
            duplicateSubredditDropped = duplicateDropped,
            excludedSubredditDropped = excludedDropped,
            limitTrimmed = limitTrimmed,
            subReuseFallback = fallback,
            fallbackCount = fallbackCount,
            reason = if (fallback) {
                "$SUB_REUSE_REASON (unique=${usedSubs.size}, requested=$limit, reused=$fallbackCount)"
            } else {
                ""
            },
        )
    }

    fun normalizeSubreddit(raw: String): String =
        raw.trim().removePrefix("r/").removePrefix("/r/").trim().lowercase()

    /** Explicit planner slot provenance (inferred for legacy queries). */
    fun slotKindOf(query: QueryMixPolicy.Query): String {
        val explicit = query.slotKind.trim().uppercase()
        if (explicit.isNotEmpty()) return explicit
        return if (query.reason == QueryMixPolicy.REASON_MENU) SLOT_MENU_TOPIC else SLOT_RANDOM
    }

    // ------------------------------------------------------------------
    // Menu-item pairing (user subreddit + user topic -> paired slots)
    // ------------------------------------------------------------------

    data class MenuSubreddit(
        val targetSubreddit: String,
        val label: String = "",
        val weight: Double = 1.0,
        /** Explicit scoped search queries attached directly under this subreddit. */
        val subredditQueries: List<String> = emptyList(),
    )

    data class MenuTopic(
        val query: String,
        val menuItem: String = "",
        val category: String = "",
        val subcategory: String = "",
        val weight: Double = 1.0,
        /**
         * When true this topic is also searched inside the user's added
         * subreddits. Defaults to true for legacy direct planner callers;
         * persisted StoredMenuItem defaults to false and is passed explicitly.
         */
        val searchInSubreddits: Boolean = true,
    )

    // ------------------------------------------------------------------
    // Query relevance verification (strict token/stem matching)
    // ------------------------------------------------------------------

    private val TOKEN_SPLIT = Regex("[^\\p{L}\\p{N}]+")
    private val QUERY_STOP_WORDS = setOf(
        "a", "an", "and", "or", "the", "of", "in", "on", "for", "to", "at",
        "by", "with", "from", "as", "is", "are", "it", "its",
    )
    private val STEM_SUFFIXES = listOf(
        "ically", "ations", "ation", "ities", "ity", "ing", "edly", "ness",
        "ment", "able", "ible", "ally", "ical", "ers", "est", "er", "ed",
        "es", "s", "al", "ly", "e",
    )

    /** Lightweight stem: strips up to two common suffixes for token matching. */
    fun stemToken(raw: String): String {
        var token = raw.lowercase()
        repeat(2) {
            for (suffix in STEM_SUFFIXES) {
                if (token.length - suffix.length >= 3 && token.endsWith(suffix)) {
                    token = token.dropLast(suffix.length)
                    break
                }
            }
        }
        return token
    }

    fun queryTokens(query: String): List<String> {
        val all = normalizeQuery(query).lowercase()
            .split(TOKEN_SPLIT)
            .map { it.trim() }
            .filter { it.length >= 2 && it.any { ch -> ch.isLetter() } }
        val content = all.filter { it !in QUERY_STOP_WORDS }
        return (content.ifEmpty { all }).distinct()
    }

    fun tokenMatches(queryToken: String, textToken: String): Boolean {
        if (queryToken == textToken) return true
        val qStem = stemToken(queryToken)
        val tStem = stemToken(textToken)
        if (qStem == tStem) return true
        if (qStem.length >= 4 && tStem.length >= 4 &&
            (qStem.startsWith(tStem) || tStem.startsWith(qStem))
        ) {
            return true
        }
        return false
    }

    data class QueryMatch(
        val matched: Boolean,
        val matchedTokens: List<String>,
        val missingTokens: List<String>,
    ) {
        val matchedTokensText: String get() = matchedTokens.joinToString(",")
    }

    /**
     * Strict relevance check of [text] (title/selftext/flair) against [query].
     * Every significant query token must match a text token (stem/prefix
     * aware), or the normalized phrase appears verbatim. Empty query never
     * verifies.
     */
    fun matchQuery(query: String, text: String): QueryMatch {
        val tokens = queryTokens(query)
        if (tokens.isEmpty()) return QueryMatch(false, emptyList(), emptyList())
        val normalizedQuery = normalizeQuery(query).lowercase()
        val normalizedText = normalizeQuery(text).lowercase()
        if (normalizedQuery.isNotEmpty() && normalizedText.contains(normalizedQuery)) {
            return QueryMatch(true, tokens, emptyList())
        }
        val textTokens = normalizedText
            .split(TOKEN_SPLIT)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val matched = ArrayList<String>(tokens.size)
        val missing = ArrayList<String>()
        for (q in tokens) {
            if (textTokens.any { tokenMatches(q, it) }) matched += q else missing += q
        }
        return QueryMatch(matched = missing.isEmpty(), matchedTokens = matched, missingTokens = missing)
    }

    fun matchesQuery(query: String, text: String): Boolean = matchQuery(query, text).matched

    /**
     * Canonical `Reddit discovered` summary line. `limitTrimmed=` is always
     * emitted (defaults to 0) so no run can silently omit it.
     */
    fun discoveredSummaryLine(
        finalCount: Int,
        asked: Int,
        slots: Int,
        shreddit: Int,
        embed: Int,
        embedOutcome: String,
        searchEngine: Int,
        preDedupe: Int,
        urlDupDropped: Int,
        raw: Int,
        timeKept: Int,
        nsfwDropped: Int,
        uniqueSubDropped: Int,
        excludedSubDropped: Int,
        limitTrimmed: Int = 0,
        subReuseFallback: Boolean,
        hideNsfw: Boolean,
        extraFields: String = "",
        queries: List<String>,
    ): String {
        val extras = if (extraFields.isBlank()) "" else "$extraFields, "
        return "Reddit discovered $finalCount candidates (asked=$asked, slots=$slots, " +
            "shreddit=$shreddit, embed=$embed ($embedOutcome), searchEngine=$searchEngine, " +
            "preDedupe=$preDedupe, urlDupDropped=$urlDupDropped, " +
            "raw=$raw, timeKept=$timeKept, nsfwDropped=$nsfwDropped, " +
            "uniqueSubDropped=$uniqueSubDropped, " +
            "excludedSubDropped=$excludedSubDropped, " +
            "limitTrimmed=$limitTrimmed, " +
            "subReuseFallback=$subReuseFallback, " +
            "hideNsfw=$hideNsfw, " +
            extras +
            "queries=${queries.joinToString(" | ")}"
    }

    /** Distinct random-mode result subreddits represented by [items]. */
    fun uniqueResultSubredditCount(items: List<FeedItem>): Int =
        items.asSequence()
            .filter { it.source.equals("REDDIT", ignoreCase = true) }
            .map { resultSubredditOf(it) }
            .filter { it.isNotEmpty() }
            .toSet()
            .size
}

/**
 * Small failure-count circuit breaker for an upstream endpoint that is failing
 * globally. It avoids waiting on guaranteed failures in later rounds and
 * closes again after a short cooldown.
 */
class EndpointCircuitBreaker(
    private val failureThreshold: Int = 2,
    private val cooldownMs: Long = 5L * 60L * 1_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private var failures = 0
    private var openUntilMs = 0L
    private var lastReason = ""

    private fun isOpenAt(nowMs: Long): Boolean = nowMs < openUntilMs

    @Synchronized
    fun isOpen(): Boolean = isOpenAt(clockMs())

    @Synchronized
    fun remainingMs(): Long = (openUntilMs - clockMs()).coerceAtLeast(0L)

    @Synchronized
    fun lastFailureReason(): String = lastReason

    @Synchronized
    fun recordSuccess() {
        failures = 0
        openUntilMs = 0L
        lastReason = ""
    }

    /**
     * Returns true ONLY on the closed -> open state transition (once per
     * transition, even when many concurrent requests fail together).
     */
    @Synchronized
    fun recordFailure(reason: String): Boolean {
        val now = clockMs()
        val wasOpen = isOpenAt(now)
        failures++
        lastReason = reason
        if (failures >= failureThreshold.coerceAtLeast(1)) {
            if (wasOpen) return false
            openUntilMs = now + cooldownMs.coerceAtLeast(0L)
            return true
        }
        return false
    }

    @Synchronized
    fun reset() {
        failures = 0
        openUntilMs = 0L
        lastReason = ""
    }
}
