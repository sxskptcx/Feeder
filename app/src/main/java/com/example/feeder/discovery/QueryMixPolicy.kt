package com.example.feeder.discovery

import com.example.feeder.graph.EntityTextPolicy
import com.example.feeder.graph.GraphQueryCandidate

/**
 * Shared discovery query wire types, reason constants and validators.
 *
 * The legacy full query mixer (`mix`) lives in the debug source set for Query
 * Lab/benchmark tooling; live discovery uses the dynamic engine. This file is
 * deliberately small so live platform fetchers only depend on the wire type
 * and validator rules rather than the legacy mixer implementation.
 */
object QueryMixPolicy {

    const val MAX_QUERIES: Int = 100
    const val MAX_QUERY_CHARS: Int = 80

    const val REASON_MENU: String = "menu"
    const val REASON_ADJACENT: String = "adjacent"
    const val REASON_FALLBACK: String = "fallback"
    const val REASON_GRAPH: String = "graph"

    /** A query must contain at least this many letters to be searched. */
    const val MIN_QUERY_LETTERS: Int = 2

    /** Keyword-search phrases are short, never sentences or questions. */
    const val MIN_KEYWORD_WORDS: Int = 2
    const val MAX_KEYWORD_WORDS: Int = 4

    /** Persistent cooldown for dispatched menu combos (rich history window). */
    const val MENU_COOLDOWN_MS: Long = 20L * 60L * 1000L

    /** Cooldown for free fallback/graph filtering against the full 600-entry history. */
    const val FALLBACK_COOLDOWN_MS: Long = 24L * 60L * 60L * 1000L

    /**
     * Per-run menu variant budget for a single-item menu. Large enough that a
     * small menu (e.g. ["Fortnite"]) gives every platform several distinct
     * topic-scoped queries instead of a one-query cliff.
     */
    internal const val MENU_SINGLE_ITEM_CAP: Int = 12

    /** Minimum per-run menu variant budget for multi-item menus. */
    internal const val MENU_MULTI_ITEM_MIN_BUDGET: Int = 12

    /** Bare menu keywords get a strong boost so they are searched frequently. */
    internal const val BARE_TOPIC_BOOST: Double = 4.0

    /** Menu combinations stay within this many words for crisp keywords. */
    internal const val MAX_MENU_QUERY_WORDS: Int = 3

    /**
     * Pure provenance carried by every mixed query through selection and
     * [SourceQueryRouter] routing. Graph candidates populate all fields from
     * [GraphQueryCandidate]; menu/fallback queries only set [source].
     */
    data class QueryProvenance(
        val source: String = "",
        val hopDepth: Int = 0,
        val samplingPath: String = "",
        val domain: String = "",
        val kind: String = "",
        val popularityTier: String = "",
        val noveltyTier: String = "",
        val seedEntityId: Long = 0L,
        val targetEntityId: Long = 0L,
        val hubEntityId: Long = 0L,
        val viaPredicate: String = "",
    ) {
        companion object {
            const val GRAPH: String = "graph"
            const val FALLBACK: String = "fallback"
            const val MENU: String = "menu"

            fun fromCandidate(candidate: GraphQueryCandidate): QueryProvenance =
                QueryProvenance(
                    source = GRAPH,
                    hopDepth = candidate.hopDepth,
                    samplingPath = candidate.samplingPath,
                    domain = candidate.domain,
                    kind = candidate.kind,
                    popularityTier = candidate.popularityTier,
                    noveltyTier = candidate.noveltyTier,
                    seedEntityId = candidate.seedEntityId,
                    targetEntityId = candidate.targetEntityId,
                    hubEntityId = candidate.hubEntityId,
                    viaPredicate = candidate.viaPredicate,
                )
        }
    }

    data class MenuSeed(
        val topic: String,
        val weight: Double = 1.0,
        val category: String = "",
        val subcategory: String = "",
    )

    data class Query(
        val text: String,
        /** Share of the mix, 0..1; all queries sum to 1. */
        val weight: Double,
        val reason: String,
        /** The menu item/topic this query came from ("" for free queries). */
        val menuItem: String = "",
        /** The originating menu item's Frequency weight (1.0 for free queries). */
        val itemWeight: Double = weight,
        /** The originating menu item's entity/subcategory (for SubredditMatcher). */
        val menuSubcategory: String = "",
        /**
         * Explicit Reddit slot provenance: MENU_PAIRED / MENU_SUBREDDIT /
         * MENU_TOPIC / RANDOM. Blank means "infer from reason".
         */
        val slotKind: String = "",
        /** For paired/menu-subreddit slots: the fixed user subreddit (r/name). */
        val targetSubreddit: String = "",
        /** Graph/fallback/menu provenance retained through routing. */
        val provenance: QueryProvenance = QueryProvenance(),
    )

    data class Mix(
        val queries: List<Query>,
        val menuShare: Double,
        val fallbackShare: Double = 0.0,
        val graphShare: Double = 0.0,
        /** Cooldown/rotation diagnostics for the menu slice selected this run. */
        val menuStats: MenuSelectionStats = MenuSelectionStats(),
    ) {
        fun byReason(reason: String): List<Query> = queries.filter { it.reason == reason }
    }

    data class MenuSelectionStats(
        val cooledSkipped: Int = 0,
        val fallbackRepeats: Int = 0,
        val fallbackReason: String = "",
        val selectedBare: Int = 0,
        val selectedCombos: Int = 0,
        val historyEntries: Int = 0,
        /** Menu variant slots left unfilled because the fresh pool was exhausted. */
        val menuExhausted: Int = 0,
    )

    fun isRealQuery(text: String): Boolean {
        val letters = text.count { it.isLetter() }
        return letters >= MIN_QUERY_LETTERS
    }

    private val PLACEHOLDER_WORDS = setOf(
        "query", "queries", "topic", "topics", "item", "items", "example", "examples",
        "sample", "samples", "keyword", "keywords", "phrase", "phrases", "prompt",
        "prompts", "placeholder", "string", "strings", "json", "schema", "todo", "tbd",
        "lorem", "ipsum", "asdf", "asdfgh", "qwerty", "zxcvbn", "gibberish",
        "undefined", "foo", "bar", "baz", "qux", "null", "nan", "none", "dummy",
        "basegeneration", "subcategory", "portion", "random_queries", "menu_rebuild",
        "task",
    )

    private val KEYBOARD_RUNS = listOf(
        "asdfg", "sdfgh", "dfghj", "fghjk", "ghjkl", "qwert", "werty", "ertyu",
        "zxcvb", "xcvbn", "bnm,", "hjkl",
    )

    private val PLACEHOLDER_PHRASES = setOf(
        "search query", "example query", "sample query", "test query", "random query",
        "your query here", "query here", "insert query", "keyword here", "topic here",
        "search term", "lorem ipsum", "ipsum lorem", "n/a", "placeholder query",
        "example topic", "sample topic", "test", "testing", "nothing", "something",
        "anything", "random",
    )

    private val PLACEHOLDER_PREFIXES: List<String> = listOf(
        "queries", "examples", "samples", "keywords", "example", "keyword", "prompt",
        "response", "search", "result", "output", "query", "topics", "items",
        "phrase", "topic", "item", "sample", "term", "q",
    ).sortedByDescending { it.length }

    private fun isPlaceholderPattern(text: String): Boolean {
        val lower = text.lowercase()
        for (prefix in PLACEHOLDER_PREFIXES) {
            if (!lower.startsWith(prefix)) continue
            var i = prefix.length
            while (i < lower.length && lower[i].isWhitespace()) i++
            if (i < lower.length && (lower[i] == '#' || lower[i] == '_' || lower[i] == '-')) i++
            while (i < lower.length && lower[i].isWhitespace()) i++
            if (i >= lower.length) continue
            var allDigits = true
            var j = i
            while (j < lower.length) {
                if (!lower[j].isDigit()) {
                    allDigits = false
                    break
                }
                j++
            }
            if (allDigits) return true
        }
        return false
    }

    private fun hasRepeatedChars(text: String): Boolean {
        var run = 1
        for (i in 1 until text.length) {
            if (text[i] == text[i - 1]) {
                run++
                if (run >= 4) return true
            } else {
                run = 1
            }
        }
        return false
    }

    private fun hasAsciiVowel(word: String): Boolean {
        for (c in word) if (c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u' || c == 'y') return true
        return false
    }

    private val plausibleCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val keywordCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private const val MAX_VALIDATION_CACHE = 40_000

    /** Drops bounded validator caches on memory pressure. */
    fun clearCaches() {
        plausibleCache.clear()
        keywordCache.clear()
    }

    fun isPlausibleQuery(text: String): Boolean {
        if (text.length <= MAX_QUERY_CHARS) {
            plausibleCache[text]?.let { return it }
        }
        val result = isPlausibleQueryUncached(text)
        if (text.length <= MAX_QUERY_CHARS && plausibleCache.size < MAX_VALIDATION_CACHE) {
            plausibleCache.putIfAbsent(text, result)
        }
        return result
    }

    private fun isPlausibleQueryUncached(text: String): Boolean {
        val query = cleanQuery(text)
        if (query.length !in MIN_QUERY_LETTERS..MAX_QUERY_CHARS) return false
        if (!isRealQuery(query)) return false
        if (query.any { it in "{}[]<>\\|\"" } || query.contains("://")) return false
        val lower = query.lowercase()
        if (lower in PLACEHOLDER_PHRASES) return false
        if (isPlaceholderPattern(lower)) return false
        if (hasRepeatedChars(lower)) return false
        val words = EntityTextPolicy.tokenList(lower)
        if (words.isEmpty() || words.size > 16) return false
        val contentWords = words.filter { word ->
            word !in PLACEHOLDER_WORDS &&
                !isPlaceholderPattern(word) &&
                word.any { it.isLetter() }
        }
        if (contentWords.isEmpty()) return false
        val gibberish = contentWords.count { word -> looksLikeGibberish(word) }
        if (gibberish == contentWords.size) return false
        if (contentWords.size > 1 && gibberish * 2 >= contentWords.size) return false
        return true
    }

    private val KEYWORD_FIRST_WORD_REJECT = setOf(
        "can", "could", "should", "would", "will", "how", "why", "what",
        "when", "where", "who", "which", "do", "does", "did", "is", "are",
        "was", "were", "explain", "tell", "give", "share", "describe",
        "suggest", "recommend", "please", "help", "list", "find", "show",
    )

    private val CONVERSATIONAL_MARKERS = listOf(
        "can you", "could you", "how to", "how do", "how can", "what is",
        "what are", "why do", "why is", "tips for", "explain", "tell me",
        "give me", "share some", "suggest", "recommend", "best practices",
        "difference between", "ways to", "steps to", "guide to", "role of",
        "impact of", "challenges faced", "showcasing", "discussing",
        "a quick clip", "a short video", "a deep dive", "an interview",
        "an archive", "a long-form", "highlighting",
    )

    private val KEYWORD_PUNCTUATION = setOf(
        '?', '!', '.', ',', ';', ':', '"', '(', ')', '[', ']', '{', '}',
        '<', '>', '\\', '|', '/',
    )

    /**
     * Strict keyword-search rule used by the query benchmark and menus:
     * 2-4 word keyword phrases only — no questions, sentences, or punctuation.
     */
    fun isKeywordQuery(text: String): Boolean {
        if (text.length <= MAX_QUERY_CHARS) {
            keywordCache[text]?.let { return it }
        }
        val result = isKeywordQueryUncached(text)
        if (text.length <= MAX_QUERY_CHARS && keywordCache.size < MAX_VALIDATION_CACHE) {
            keywordCache.putIfAbsent(text, result)
        }
        return result
    }

    private fun isKeywordQueryUncached(text: String): Boolean {
        val query = cleanQuery(text)
        if (query.length !in MIN_QUERY_LETTERS..MAX_QUERY_CHARS) return false
        if (query.any { it in KEYWORD_PUNCTUATION }) return false
        if (!isPlausibleQuery(query)) return false
        val lower = query.lowercase()
        val words = EntityTextPolicy.tokenList(lower, allowApostrophe = true)
        if (words.size !in MIN_KEYWORD_WORDS..MAX_KEYWORD_WORDS) return false
        if (words.first() in KEYWORD_FIRST_WORD_REJECT) return false
        if (CONVERSATIONAL_MARKERS.any { marker ->
                lower == marker || lower.startsWith("$marker ") || lower.contains(" $marker ")
            }
        ) {
            return false
        }
        return true
    }

    private fun looksLikeGibberish(word: String): Boolean {
        if (word in PLACEHOLDER_WORDS) return true
        if (KEYBOARD_RUNS.any { word.contains(it) }) return true
        if (word.length < 5) return false
        val asciiLetters = word.all { it.code < 128 && it.isLetter() }
        if (!asciiLetters) return false
        if (!hasAsciiVowel(word)) return true
        var first = '\u0000'
        var second = '\u0000'
        for (c in word) {
            if (first == '\u0000') {
                first = c
            } else if (c != first && second == '\u0000') {
                second = c
            } else if (c != first && c != second) {
                return false
            }
        }
        return true
    }

    internal fun cleanQuery(text: String): String =
        EntityTextPolicy.collapseWhitespace(text).trim().take(MAX_QUERY_CHARS).trim()
}
