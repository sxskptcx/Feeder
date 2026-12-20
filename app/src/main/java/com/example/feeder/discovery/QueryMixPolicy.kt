package com.example.feeder.discovery

import com.example.feeder.language.LanguagePolicy
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * The weighted query mix that feeds platform discovery (revamped Dec 2026).
 *
 * AI seeds (AiTask.RandomQueries) take priority for the non-menu share, so the
 * mix can surface any niche topic. When no AI seeds and/or no menu exist yet
 * (fresh install, no text model), [FallbackQueryPolicy] supplies clean curated
 * phrases and topic/format combinations instead of deadlocking discovery.
 * Either way a query must be a real search phrase, never symbol/character junk.
 *
 * The comfort dial IS the menu share, by COUNT (the contract):
 *   comfort 0.5 with one menu item "Minecraft" means ~50 of 100 queries are
 *   Minecraft-derived; 1.0 means all of them; 0.0 means none.
 * The remaining share is AI seeds, then adjacent menu twists, then fallback.
 *
 * One mix is built per Refeed / discovery run. Pure JVM and deterministic for
 * a given seed; nothing here touches the network or the model.
 */
object QueryMixPolicy {

    const val MAX_QUERIES: Int = 100
    const val MAX_QUERY_CHARS: Int = 80

    const val REASON_MENU: String = "menu"
    const val REASON_ADJACENT: String = "adjacent"
    const val REASON_AI: String = "ai"
    const val REASON_FALLBACK: String = "fallback"

    /** A query must contain at least this many letters to be searched. */
    const val MIN_QUERY_LETTERS: Int = 2

    /** Model/AI seeds must be short keyword search phrases, never sentences. */
    const val MIN_KEYWORD_WORDS: Int = 2
    const val MAX_KEYWORD_WORDS: Int = 4

    data class MenuSeed(
        val topic: String,
        val weight: Double = 1.0,
        val category: String = "",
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
    )

    data class Mix(
        val queries: List<Query>,
        val menuShare: Double,
        val aiShare: Double,
        val fallbackShare: Double = 0.0,
    ) {
        fun byReason(reason: String): List<Query> = queries.filter { it.reason == reason }
    }

    private val LONG_WORDS = listOf("full episode", "documentary", "deep dive", "long form", "marathon")
    private val SHORT_WORDS = listOf("shorts", "clips", "quick", "highlights", "moments")
    /** Platform-native menu angles (never drift prefixes like "similar to"/"rare"). */
    private val MENU_ANGLES = listOf(
        "tutorial", "gameplay", "explained", "speedrun", "guide", "documentary",
        "history", "story", "analysis", "review", "build", "tips", "tricks",
        "facts", "making of", "deep dive", "highlights", "shorts", "clips",
        "full episode", "video essay", "walkthrough", "reaction", "compilation",
        "montage", "breakdown",
    )
    private val MENU_PREFIXES = listOf(
        "best", "top", "how to", "classic", "beginner", "advanced", "quick",
        "easy", "complete", "ultimate",
    )
    /** Drift/exploration prefixes are allowed ONLY in the free share. */
    private val ADJACENT_PREFIXES = listOf(
        "similar to", "more like", "deep dive", "hidden gems", "why", "rare",
        "behind the scenes", "amateur",
    )

    private val ERA_STYLES = listOf(
        "classic", "vintage", "old", "obscure", "hidden gem",
        "full episode", "throwback", "archival",
    )

    private val QUALIFIER_ANGLES = MENU_ANGLES

    private const val EARLIEST_YEAR: Int = 2000
    private const val EARLIEST_DECADE: Int = 1960

    private const val YEARS_PER_SEED: Int = 3
    private const val ERAS_PER_SEED: Int = 3
    private const val QUALIFIERS_PER_SEED: Int = 4
    private const val AI_VARIANTS_PER_SEED: Int = 4
    private const val MAX_MENU_FORMS_PER_SEED: Int = 160

    private data class MenuEntry(
        val text: String,
        val weight: Double,
        val menuItem: String = "",
    )

    private data class Draft(
        val text: String,
        val reason: String,
        val itemWeight: Double = 1.0,
        val menuItem: String = "",
    )

    /** Years are sampled fresh instead of a fixed stand-in bank. */
    private fun sampleYears(random: Random): List<Int> {
        val currentYear = java.time.Year.now().value.coerceAtLeast(EARLIEST_YEAR + 20)
        val span = currentYear - EARLIEST_YEAR
        val count = YEARS_PER_SEED.coerceAtMost(span + 1)
        val years = LinkedHashSet<Int>()
        var guard = 0
        while (years.size < count && guard < count * 12) {
            years += EARLIEST_YEAR + random.nextInt(span + 1)
            guard++
        }
        return years.toList()
    }

    /** Eras are sampled as decades/early/late styles, never a fixed list. */
    private fun sampleEras(random: Random): List<String> {
        val currentYear = java.time.Year.now().value.coerceAtLeast(EARLIEST_DECADE + 30)
        val latestDecade = (currentYear / 10) * 10
        val decades = (EARLIEST_DECADE..latestDecade step 10).toList()
        val eras = LinkedHashSet<String>()
        var guard = 0
        while (eras.size < ERAS_PER_SEED && guard < ERAS_PER_SEED * 20) {
            guard++
            val decade = decades[random.nextInt(decades.size)]
            val style = ERA_STYLES[random.nextInt(ERA_STYLES.size)]
            val phrase = when (random.nextInt(4)) {
                0 -> "${decade}s"
                1 -> "$style ${decade}s"
                2 -> "early ${decade}s"
                else -> "late ${decade}s"
            }
            eras += phrase
        }
        return eras.toList()
    }

    /** Qualifier phrases mix sampled prefixes, angles, years and eras. */
    private fun sampleQualifiers(topic: String, random: Random, years: List<Int>): List<String> {
        val prefixes = MENU_PREFIXES.shuffled(random)
        val angles = QUALIFIER_ANGLES.shuffled(random)
        val eras = sampleEras(random)
        val out = LinkedHashSet<String>()
        for (index in 0 until QUALIFIERS_PER_SEED) {
            val phrase = when (index % 4) {
                0 -> "$topic ${angles[index % angles.size]}"
                1 -> "${prefixes[index % prefixes.size]} $topic ${angles[(index + 1) % angles.size]}"
                2 -> "${prefixes[(index + 1) % prefixes.size]} $topic ${years[index % years.size]}"
                else -> "$topic ${angles[(index + 2) % angles.size]} ${eras[index % eras.size]}"
            }
            out += phrase
        }
        return out.toList()
    }

    /**
     * Expands a menu topic into plenty of unique platform-native search
     * variants so a single item at 100% comfort can own 100 distinct queries
     * without repeating text with replacement.
     */
    private fun menuForms(
        topic: String,
        weight: Double,
        category: String,
        formatWords: List<String>,
        popWords: List<String>,
        random: Random,
    ): List<MenuEntry> {
        val forms = LinkedHashSet<String>()
        fun add(text: String): Boolean {
            if (forms.size >= MAX_MENU_FORMS_PER_SEED) return false
            val clean = cleanQuery(text)
            if (!isRealQuery(clean)) return false
            forms += clean
            return true
        }
        add(topic)
        for (angle in MENU_ANGLES.shuffled(random)) add("$topic $angle")
        for (fw in formatWords.shuffled(random)) add("$topic $fw")
        if (category.isNotBlank() && isRealQuery(category)) {
            val cleanCategory = cleanQuery(category).lowercase()
            add("$topic $cleanCategory")
            add("$topic $cleanCategory tutorial")
        }
        val years = sampleYears(random)
        for (year in years) add("$topic $year")
        val eras = sampleEras(random)
        for (era in eras) add("$topic $era")
        for (qualifier in sampleQualifiers(topic, random, years)) add(qualifier)
        for (word in popWords.shuffled(random).take(3)) add("$topic $word")
        // Combinatorial platform-native templates guarantee unique variants.
        val angles = MENU_ANGLES.shuffled(random)
        val prefixes = MENU_PREFIXES.shuffled(random)
        for (prefix in prefixes) {
            for (angle in angles) {
                if (forms.size >= MAX_MENU_FORMS_PER_SEED) break
                add("$topic $prefix $angle")
            }
            if (forms.size >= MAX_MENU_FORMS_PER_SEED) break
        }
        for (year in sampleYears(random)) {
            for (angle in angles.take(8)) {
                if (forms.size >= MAX_MENU_FORMS_PER_SEED) break
                add("$topic $angle $year")
            }
            if (forms.size >= MAX_MENU_FORMS_PER_SEED) break
        }
        return forms.map { MenuEntry(it, weight, topic) }
    }

    /**
     * True when a query is a real search phrase: it has at least two letters
     * (a word or a sentence). Single characters, numbers and symbols alone
     * are nonsense a search engine cannot use - the old chaos bank produced
     * exactly those and poisoned the pool with kids/foreign-language junk.
     */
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

    /**
     * Stronger filter for model-invented seeds: a plausible search phrase a
     * real person could type, not a placeholder, JSON field, keyboard mash or
     * letter soup. Small models otherwise smuggle "query1", "example query",
     * "lorem ipsum" or "xkcdqwrt" into the discovery store.
     */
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
     * Strict keyword-search rule for AI/model seeds and cached query seeds.
     *
     * Video search engines and TikTok/Instagram tag embeds choke on chatbot
     * questions ("How to improve your Minecraft skills over time?"). Only
     * 2-4 word keyword phrases survive: no questions, no conversational
     * starters/markers, no punctuation or full sentences. Menu topics and the
     * deterministic fallback pool are separate contracts and may be a single
     * proper noun (e.g. "Minecraft").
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

    private val MODEL_KEYWORD_STOP_WORDS = setOf(
        "a", "an", "the", "of", "on", "in", "for", "and", "or", "with",
        "without", "using", "about", "from", "that", "this", "your", "you",
        "my", "me", "we", "they", "is", "are", "was", "were", "be", "been",
        "being", "can", "could", "should", "would", "will", "do", "does",
        "did", "how", "why", "what", "when", "where", "who", "which", "to",
        "into", "by", "at", "as", "it", "its", "their", "our", "quick",
        "clip", "clips", "short", "shorts", "long", "long-form",
        "documentary", "documentaries", "exploration", "explore", "vlog",
        "vlogs", "post", "posts", "archive", "archival", "video", "videos",
        "online", "platform", "content", "showcasing", "discussing",
        "highlighting", "interview", "latest", "trends", "trending",
        "popular", "viral", "modern", "new", "some", "any", "all",
    )

    /**
     * Model output boundary: small models sometimes return a whole sentence
     * ("Quick clip of a documentary on climate change in the 2010s") even
     * when asked for keywords. Keep the model's topic words but reduce them
     * to a strict 2-4 word keyword phrase; return null when nothing valid
     * remains. Still goes through [isKeywordQuery].
     */
    fun normalizeModelKeyword(text: String): String? {
        val cleaned = cleanQuery(text)
        if (cleaned.isEmpty()) return null
        if (isKeywordQuery(cleaned)) return cleaned
        val lower = cleaned.lowercase()
        if (cleaned.any { it in "{}[]<>\\|\"" } || cleaned.contains("://")) return null
        if (lower.contains('?') || lower.contains('!')) return null
        val firstWord = lower.substringBefore(' ')
        if (firstWord in KEYWORD_FIRST_WORD_REJECT) return null
        if (CONVERSATIONAL_MARKERS.any { marker ->
                lower == marker || lower.startsWith("$marker ") || lower.contains(" $marker ")
            }
        ) {
            return null
        }
        val words = lower
            .split(Regex("[^\\p{L}\\p{N}'-]+"))
            .map { it.trim('\'', '-') }
            .filter { it.length >= 2 && it.any { ch -> ch.isLetter() } }
            .filter { it !in MODEL_KEYWORD_STOP_WORDS }
        if (words.size < MIN_KEYWORD_WORDS) return null
        val candidate = words.take(MAX_KEYWORD_WORDS).joinToString(" ")
        return candidate.takeIf { isKeywordQuery(it) }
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

    /** Query modifiers for the niche ↔ popular dial (empty near neutral). */
    private fun popularityWords(mix: Double): List<String> = when {
        mix >= 0.65 -> listOf("popular", "viral", "trending", "most viewed", "millions of views")
        mix <= 0.35 -> listOf("obscure", "hidden gem", "rare", "undiscovered", "few views", "small channel")
        else -> emptyList()
    }

    fun mix(
        menu: List<MenuSeed>,
        comfort: Double,
        formatMix: Double,
        blacklist: Collection<String> = emptyList(),
        aiSeeds: List<String> = emptyList(),
        count: Int = MAX_QUERIES,
        random: Random = Random(0),
        allowedLanguages: Collection<String> = emptyList(),
        popularityMix: Double = 0.5,
    ): Mix {
        val total = count.coerceIn(1, MAX_QUERIES)
        val c = if (comfort.isFinite()) comfort.coerceIn(0.0, 1.0) else 0.5
        val format = if (formatMix.isFinite()) formatMix.coerceIn(0.0, 1.0) else 0.5
        val popularity = if (popularityMix.isFinite()) popularityMix.coerceIn(0.0, 1.0) else 0.5
        val popWords = popularityWords(popularity)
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

        // --- pools -------------------------------------------------------
        val formatWords = if (format >= 0.5) LONG_WORDS else SHORT_WORDS
        val menuPool = ArrayList<MenuEntry>()
        for (seed in menu) {
            val topic = seed.topic.replace(Regex("\\s+"), " ").trim()
            if (topic.isEmpty() || !isRealQuery(topic)) continue
            val weight = seedWeight(seed)
            for (entry in menuForms(topic, weight, seed.category, formatWords, popWords, random)) {
                if (allowed(entry.text) && allowedLanguage(entry.text)) {
                    menuPool += entry
                }
            }
        }
        // Exploration/adjacent twists are part of the free share only.
        val adjacentPool = ArrayList<MenuEntry>()
        if (c > 0.0) {
            for (seed in menu.take(12)) {
                val topic = seed.topic.replace(Regex("\\s+"), " ").trim()
                if (topic.isEmpty() || !isRealQuery(topic)) continue
                val weight = seedWeight(seed)
                for (prefix in ADJACENT_PREFIXES.shuffled(random).take(2)) {
                    val text = "$prefix $topic"
                    if (allowed(text) && allowedLanguage(text)) {
                        adjacentPool += MenuEntry(text, weight, topic)
                    }
                }
            }
        }
        // AI seeds are the only randomness: plausible real phrases only (no
        // placeholders/junk), deduped, never confidently off-language, and
        // bounded to a few variants per seed so a tiny seed batch is merged
        // with the fallback pool instead of repeating one seed 50 times.
        val aiPool = aiSeeds
            .map { cleanQuery(it) }
            .flatMap { seed ->
                buildList {
                    add(seed)
                    for (word in popWords.shuffled(random).take(2)) add("$seed $word")
                    for (fw in formatWords.shuffled(random).take(1)) add("$seed $fw")
                    for (angle in MENU_ANGLES.shuffled(random).take(1)) add("$seed $angle")
                }.distinctBy { it.lowercase() }.take(AI_VARIANTS_PER_SEED)
            }
            .filter { allowed(it) && allowedLanguage(it) && isKeywordQuery(it) }
            .distinctBy { it.lowercase() }

        // --- allocation (COUNT-exact, the user contract) -----------------
        // menuCount = round(comfort * total): one item @ 50% => 50 of 100
        // queries are menu-derived. A menu query text is never repeated.
        val menuCount = (c * total).roundToInt().coerceIn(0, total)

        val picked = ArrayList<Draft>()
        val seen = HashSet<String>()
        fun addDraft(
            text: String,
            reason: String,
            itemWeight: Double = 1.0,
            menuItem: String = "",
        ): Boolean {
            if (picked.size >= total) return false
            val key = text.lowercase()
            if (!seen.add(key)) return false
            picked += Draft(text, reason, itemWeight, menuItem)
            return true
        }

        // Menu: weighted draw WITHOUT replacement. With plenty of unique
        // variants there is no replacement fallback to duplicate texts.
        val unvisited = menuPool.toMutableList()
        var menuDrawn = 0
        while (menuDrawn < menuCount && unvisited.isNotEmpty() && picked.size < total) {
            val index = weightedIndex(unvisited.map { it.weight }, random)
            val entry = unvisited.removeAt(index)
            if (addDraft(entry.text, REASON_MENU, entry.weight, entry.menuItem)) {
                menuDrawn++
            }
        }

        // Free share: AI seeds (unique variants) first, then exploration
        // twists, then the clean curated/random fallback pool. Never repeats.
        val aiShuffled = aiPool.shuffled(random)
        for (text in aiShuffled) {
            if (picked.size >= total) break
            addDraft(text, REASON_AI)
        }
        val adjMut = adjacentPool.toMutableList()
        while (picked.size < total && adjMut.isNotEmpty()) {
            val index = weightedIndex(adjMut.map { it.weight }, random)
            val entry = adjMut.removeAt(index)
            addDraft(entry.text, REASON_ADJACENT, entry.weight, entry.menuItem)
        }
        if (picked.size < total) {
            val fallbackAll = FallbackQueryPolicy.pool(format, random, popularity)
                .filter { allowed(it) }
            val filtered = fallbackAll.filter { allowedLanguage(it) }
            // Fallback is the last-resort liveness guarantee: if a strict
            // language filter matched none of it, keep the clean pool rather
            // than ever starving to zero (insert-time filtering still applies).
            val fallbackPool = (filtered.ifEmpty { fallbackAll })
                .distinctBy { it.lowercase() }
                .shuffled(random)
            for (text in fallbackPool) {
                if (picked.size >= total) break
                addDraft(text, REASON_FALLBACK)
            }
        }

        // Menu queries own the comfort share by count AND their weights split
        // that mass proportionally to the Menu item's Frequency weight. The
        // remaining queries share the free mass by item weight too (AI seeds
        // and fallback have 1.0, adjacent twists inherit their menu item).
        val menuDrafts = picked.filter { it.reason == REASON_MENU }
        val freeDrafts = picked.filter { it.reason != REASON_MENU }
        val menuShare = if (picked.isNotEmpty()) {
            menuDrafts.size.toDouble() / picked.size
        } else {
            0.0
        }
        val freeShare = (1.0 - menuShare).coerceAtLeast(0.0)
        // Each menu item's TOTAL mass is proportional to its Frequency weight
        // (not count * weight): split the item's mass equally across its
        // selected query variants. Free queries split their share evenly.
        val menuGroups = menuDrafts.groupBy { it.menuItem }
        val menuCounts = menuGroups.mapValues { it.value.size }
        val menuItemWeightTotal = menuGroups.values.sumOf { drafts ->
            drafts.first().itemWeight.coerceAtLeast(0.0)
        }
        val raw = picked.map { query ->
            val weight = if (query.reason == REASON_MENU) {
                val group = menuGroups[query.menuItem]
                val count = (menuCounts[query.menuItem] ?: 1).coerceAtLeast(1)
                val itemWeight = (group?.firstOrNull()?.itemWeight ?: query.itemWeight)
                    .coerceAtLeast(0.0)
                if (menuItemWeightTotal > 0.0) {
                    menuShare * (itemWeight / count) / menuItemWeightTotal
                } else if (menuDrafts.isNotEmpty()) {
                    menuShare / menuDrafts.size
                } else {
                    0.0
                }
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
            )
        }
        val sum = raw.sumOf { it.weight }
        val queries = if (sum > 0) {
            raw.map { it.copy(weight = it.weight / sum) }
        } else {
            raw.map { it.copy(weight = 1.0 / raw.size.coerceAtLeast(1)) }
        }
        return Mix(
            queries = queries,
            menuShare = queries.filter { it.reason == REASON_MENU }.sumOf { it.weight },
            aiShare = queries.filter { it.reason == REASON_AI }.sumOf { it.weight },
            fallbackShare = queries.filter { it.reason == REASON_FALLBACK }.sumOf { it.weight },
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
