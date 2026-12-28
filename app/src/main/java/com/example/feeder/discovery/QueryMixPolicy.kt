package com.example.feeder.discovery

import com.example.feeder.graph.GraphQueryCandidate
import com.example.feeder.language.LanguagePolicy
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Pure keyword query mix for platform discovery.
 *
 * Every generated query is either:
 *  - a bare menu keyword straight from the user's Menu (e.g. `"minecraft"`),
 *    which receives the highest weight so every platform frequently searches
 *    the exact term;
 *  - a clean 2-3 word keyword combo (e.g. `"minecraft speedrun"`,
 *    `"minecraft shorts"`, `"minecraft build"`); or
 *  - a concrete 1-3 word exploration keyword from [FallbackQueryPolicy].
 *
 * Never produces sentences, questions, vague prefixes ("similar to", "best",
 * "obscure", "millions of views"), or era/decade filler ("vintage 1970s").
 *
 * The comfort dial sets the menu share (0.0 = all free, 1.0 = all menu,
 * 0.5 = 50/50 split). Pure JVM and deterministic for a given [Random].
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

    /** Bare menu keywords get a strong boost so they are searched frequently. */
    private const val BARE_TOPIC_BOOST: Double = 4.0

    /** Menu combinations stay within this many words for crisp keywords. */
    private const val MAX_MENU_QUERY_WORDS: Int = 3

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
    ) {
        fun byReason(reason: String): List<Query> = queries.filter { it.reason == reason }
    }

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
     *  1. The bare topic itself (e.g. "minecraft") with [BARE_TOPIC_BOOST].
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
    ): List<MenuEntry> {
        val forms = LinkedHashMap<String, MenuEntry>()
        fun add(text: String, bare: Boolean = false) {
            val clean = cleanQuery(text)
            if (!isRealQuery(clean)) return
            val key = clean.lowercase()
            if (key in forms) return
            forms[key] = MenuEntry(
                text = clean,
                weight = if (bare) weight * BARE_TOPIC_BOOST else weight,
                menuItem = topic,
                bare = bare,
                menuSubcategory = subcategory,
            )
        }
        // Always include the exact bare menu term first.
        add(topic, bare = true)

        val topicWords = topic.split(Regex("\\s+")).filter { it.isNotBlank() }.size
        // Keep combos concise (2-3 words total). Suffixes are guarded by the
        // topic's domain category; unknown/open topics use only safe universal
        // suffixes and never get gameplay/tutorial blindly.
        if (topicWords <= MAX_MENU_QUERY_WORDS) {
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
                if (topicWords + kwWords > MAX_MENU_QUERY_WORDS) continue
                add("$topic $kw")
            }
            val cleanCategory = cleanQuery(category).lowercase()
            if (cleanCategory.isNotBlank() &&
                isRealQuery(cleanCategory) &&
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

    private val PLACEHOLDER_PATTERN = Regex(
        "^(query|queries|topic|topics|item|items|example|examples|sample|samples|" +
            "keyword|keywords|term|phrase|prompt|search|result|response|output|q)" +
            "\\s*[#_-]?\\s*\\d+$",
    )

    private val REPEATED_CHARS = Regex("(.)\\1{3,}")
    private val ASCII_VOWEL = Regex("[aeiouy]")

    fun isPlausibleQuery(text: String): Boolean {
        val query = cleanQuery(text)
        if (query.length !in MIN_QUERY_LETTERS..MAX_QUERY_CHARS) return false
        if (!isRealQuery(query)) return false
        if (query.any { it in "{}[]<>\\|\"" } || query.contains("://")) return false
        val lower = query.lowercase()
        if (lower in PLACEHOLDER_PHRASES) return false
        if (PLACEHOLDER_PATTERN.matches(lower)) return false
        if (REPEATED_CHARS.containsMatchIn(lower)) return false
        val words = lower.split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.isNotBlank() }
        if (words.isEmpty() || words.size > 16) return false
        val contentWords = words.filter { word ->
            word !in PLACEHOLDER_WORDS &&
                !PLACEHOLDER_PATTERN.matches(word) &&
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
        val query = cleanQuery(text)
        if (query.length !in MIN_QUERY_LETTERS..MAX_QUERY_CHARS) return false
        if (query.any { it in KEYWORD_PUNCTUATION }) return false
        if (!isPlausibleQuery(query)) return false
        val lower = query.lowercase()
        val words = lower.split(Regex("[^\\p{L}\\p{N}']+"))
            .filter { it.isNotBlank() }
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
        if (!ASCII_VOWEL.containsMatchIn(word)) return true
        if (word.toSet().size <= 2) return true
        return false
    }

    private fun cleanQuery(text: String): String =
        text.replace(Regex("\\s+"), " ").trim().take(MAX_QUERY_CHARS).trim()

    fun mix(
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
         * Optional pure graph candidate pool from [GraphQueryProvider]. Null
         * keeps the deterministic fallback-only mix and benchmark callers
         * byte-for-byte unchanged; SQLite never enters this policy.
         */
        graphPool: GraphQueryPool? = null,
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
                blocked.none { lower.contains(it) }
        }

        fun allowedLanguage(text: String): Boolean =
            languages.isEmpty() || LanguagePolicy.allowsText(text, languages)

        // --- Menu keyword pool (bare terms + clean 2-3 word combos) ---
        val bareMenuPool = ArrayList<MenuEntry>()
        val comboMenuPool = ArrayList<MenuEntry>()
        for (seed in menu) {
            val topic = seed.topic.replace(Regex("\\s+"), " ").trim()
            if (topic.isEmpty() || !isRealQuery(topic)) continue
            val weight = seedWeight(seed)
            for (entry in menuForms(topic, weight, seed.category, format, random, seed.subcategory)) {
                if (!allowed(entry.text) || !allowedLanguage(entry.text)) continue
                if (entry.bare) bareMenuPool += entry else comboMenuPool += entry
            }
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
            val key = text.lowercase()
            if (!seen.add(key)) return false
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

        // 1. Always place every allowed bare menu keyword first (sorted by item weight).
        var menuDrawn = 0
        if (targetMenuCount > 0) {
            for (entry in bareMenuPool.sortedByDescending { it.weight }) {
                if (menuDrawn >= targetMenuCount) break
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
                    menuDrawn++
                }
            }
            // 2. Fill remaining menu slots with weighted clean 2-3 word combos.
            val unvisited = comboMenuPool.toMutableList()
            while (menuDrawn < targetMenuCount && unvisited.isNotEmpty() && picked.size < total) {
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
                    menuDrawn++
                }
            }
        }

        // 3. Free share: ONLY up to targetFreeCount when menu supplied queries
        //    (so comfort=1.0 stays 100% pure menu keywords without padding
        //    with unrelated topics!). When menu is empty, fill up to total.
        val freeAllowance = if (menuDrawn > 0) targetFreeCount else total
        var freeDrawn = 0
        val recent = recentQueries
            .map { cleanQuery(it).lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
        val graphCandidates = graphPool?.candidates.orEmpty()
        val hasGraphPool = graphCandidates.isNotEmpty()

        // 3a. Graph-connected candidates first; deterministic fallback pads any
        //     shortfall below so discovery never stalls on a small/empty graph.
        if (hasGraphPool && freeDrawn < freeAllowance && picked.size < total) {
            val usedKeys = picked.mapTo(HashSet()) { it.text.lowercase() }
            for (candidate in graphCandidates) {
                if (freeDrawn >= freeAllowance || picked.size >= total) break
                val text = cleanQuery(candidate.query)
                val key = text.lowercase()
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
            val fallbackAll = FallbackQueryPolicy.pool(format, random, popularityMix)
                .filter { allowed(it) }
            val filtered = fallbackAll.filter { allowedLanguage(it) }
            val base = filtered.ifEmpty { fallbackAll }.distinctBy { it.lowercase() }
            val freshBase = if (recent.isEmpty()) {
                base
            } else {
                base.filter { it.lowercase() !in recent }.ifEmpty { base }
            }
            val fresh = if (hasGraphPool) {
                val used = picked.mapTo(HashSet()) { it.text.lowercase() }
                freshBase.filter { it.lowercase() !in used }.ifEmpty { freshBase }
            } else {
                freshBase
            }
            val remainingSlots = minOf(freeAllowance - freeDrawn, total - picked.size)
                .coerceAtLeast(0)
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
        )
    }

    private fun seedWeight(seed: MenuSeed): Double =
        if (seed.weight.isFinite()) seed.weight.coerceIn(0.05, 1.0) else 0.5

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
}
