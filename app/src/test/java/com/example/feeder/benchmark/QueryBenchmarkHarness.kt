package com.example.feeder.benchmark

import com.example.feeder.discovery.FallbackQueryPolicy
import com.example.feeder.discovery.QueryMixPolicy
import com.example.feeder.discovery.SourceQueryRouter
import com.example.feeder.discovery.SourceWeightPolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.random.Random

/**
 * Deterministic before/after benchmark harness for discovery query generation.
 *
 * Runs QueryMixPolicy + SourceQueryRouter across five fixed seed profiles
 * (100 queries each) and produces JSON plus comparable quality metrics:
 * distinctness, plausible/junk rate, 2-4 word validity, category spread and
 * entity specificity. Used by Phase 0 (before), Phase 1 (post-removal) and
 * Phase 3 (graph-connected after).
 *
 * Pure JVM: no Android runtime, no network, deterministic for fixed seeds.
 */
object QueryBenchmarkHarness {

    const val SCHEMA: String = "feeder-query-benchmark-v1"
    const val QUERIES_PER_PROFILE: Int = 100

    data class Profile(
        val name: String,
        val description: String,
        val menu: List<QueryMixPolicy.MenuSeed>,
        val comfort: Double,
        val formatMix: Double,
        val popularityMix: Double,
        val seed: Int,
        val blacklist: List<String> = emptyList(),
        val sourceWeights: Map<String, Double> = SourceWeightPolicy.BALANCED,
    )

    /** Fixed baseline entity lexicon used for the entity-specificity metric. */
    private val ENTITY_LEXICON: Set<String> = setOf(
        // Games (mainstream + indie)
        "minecraft", "elden ring", "hades", "stardew valley", "balatro", "fortnite",
        "signalis", "outer wilds", "disco elysium", "tunic", "hollow knight", "celeste",
        "zelda", "mario", "pokemon", "dark souls", "bloodborne", "factorio",
        "gta", "gta 6", "cyberpunk 2077", "skyrim", "terraria", "hades ii",
        // Music
        "aphex twin", "radiohead", "king gizzard", "massive attack", "taylor swift",
        "the beatles", "midori takada", "nala sinephro", "brian eno", "bjork",
        "kendrick lamar", "frank ocean", "arctic monkeys", "daft punk", "low roar",
        // Film / TV / Anime
        "marvel", "the simpsons", "studio ghibli", "breaking bad", "the wire",
        "cowboy bebop", "evangelion", "one piece", "attack on titan", "frieren",
        "twin peaks", "blade runner", "dune", "the matrix", "seinfeld",
        // Sports
        "premier league", "nba", "f1", "formula 1", "world cup", "olympics",
        "nfl", "mlb", "nhl", "wimbledon", "tour de france", "ufc",
        // Science / Tech / History / Places
        "nasa", "spacex", "kotlin", "linux", "rust", "python", "world war ii",
        "ancient rome", "medieval history", "byzantine empire", "cold war",
        "deep sea", "space exploration", "cern", "jwst", "voyager",
    )

    private val GENERIC_WORDS: Set<String> = setOf(
        "shorts", "clips", "highlights", "edit", "documentary", "tutorial",
        "gameplay", "guide", "explained", "analysis", "review", "reaction",
        "vlog", "archive", "footage", "compilation", "speedrun", "build",
        "builds", "tips", "tricks", "behind", "scenes", "making", "story",
        "history", "facts", "theory", "deep", "dive", "exploration",
    )

    fun profiles(): List<Profile> = listOf(
        Profile(
            name = "empty_menu",
            description = "Empty menu: pure fallback exploration pool",
            menu = emptyList(),
            comfort = 0.5,
            formatMix = 0.5,
            popularityMix = 0.5,
            seed = 101,
        ),
        Profile(
            name = "gaming_music_menu",
            description = "Gaming + music menu at balanced dials",
            menu = listOf(
                QueryMixPolicy.MenuSeed("Minecraft", 0.9, "Gaming"),
                QueryMixPolicy.MenuSeed("Elden Ring", 0.8, "Gaming"),
                QueryMixPolicy.MenuSeed("Hades", 0.7, "Gaming"),
                QueryMixPolicy.MenuSeed("Stardew Valley", 0.6, "Gaming"),
                QueryMixPolicy.MenuSeed("Aphex Twin", 0.8, "Music"),
                QueryMixPolicy.MenuSeed("Radiohead", 0.7, "Music"),
                QueryMixPolicy.MenuSeed("King Gizzard", 0.6, "Music"),
                QueryMixPolicy.MenuSeed("Massive Attack", 0.5, "Music"),
            ),
            comfort = 0.5,
            formatMix = 0.5,
            popularityMix = 0.5,
            seed = 202,
        ),
        Profile(
            name = "niche_low_popularity",
            description = "Niche profile: popularityMix=0.1, indie games + underground artists",
            menu = listOf(
                QueryMixPolicy.MenuSeed("Signalis", 0.8, "Gaming"),
                QueryMixPolicy.MenuSeed("Outer Wilds", 0.7, "Gaming"),
                QueryMixPolicy.MenuSeed("Disco Elysium", 0.7, "Gaming"),
                QueryMixPolicy.MenuSeed("Tunic", 0.5, "Gaming"),
                QueryMixPolicy.MenuSeed("Midori Takada", 0.6, "Music"),
                QueryMixPolicy.MenuSeed("Nala Sinephro", 0.6, "Music"),
            ),
            comfort = 0.5,
            formatMix = 0.4,
            popularityMix = 0.1,
            seed = 303,
        ),
        Profile(
            name = "long_form_format",
            description = "Long-form profile: formatMix=0.9",
            menu = listOf(
                QueryMixPolicy.MenuSeed("World War II", 0.8, "History"),
                QueryMixPolicy.MenuSeed("Ancient Rome", 0.7, "History"),
                QueryMixPolicy.MenuSeed("Medieval History", 0.5, "History"),
                QueryMixPolicy.MenuSeed("Deep Sea", 0.6, "Science"),
                QueryMixPolicy.MenuSeed("Space Exploration", 0.7, "Science"),
                QueryMixPolicy.MenuSeed("Documentary Filmmaking", 0.6, "Film & TV"),
            ),
            comfort = 0.5,
            formatMix = 0.9,
            popularityMix = 0.4,
            seed = 404,
        ),
        Profile(
            name = "mainstream",
            description = "Mainstream profile: popularityMix=0.9",
            menu = listOf(
                QueryMixPolicy.MenuSeed("Minecraft", 0.9, "Gaming"),
                QueryMixPolicy.MenuSeed("Fortnite", 0.6, "Gaming"),
                QueryMixPolicy.MenuSeed("Marvel", 0.8, "Film & TV"),
                QueryMixPolicy.MenuSeed("Taylor Swift", 0.8, "Music"),
                QueryMixPolicy.MenuSeed("The Beatles", 0.7, "Music"),
                QueryMixPolicy.MenuSeed("Premier League", 0.7, "Sports & Movement"),
            ),
            comfort = 0.5,
            formatMix = 0.5,
            popularityMix = 0.9,
            seed = 505,
        ),
    )

    data class GeneratedQuery(
        val text: String,
        val reason: String,
        val weight: Double,
        val menuItem: String,
        val routedSources: List<String>,
    )

    data class ProfileResult(
        val profile: Profile,
        val queries: List<GeneratedQuery>,
        val menuShare: Double,
        val fallbackShare: Double,
        val aiShare: Double,
        val routingTotal: Int,
        val routingDropped: Int,
        val routingPerSource: Map<String, Int>,
        val metrics: Map<String, Any?>,
    )

    private val WORD_REGEX = Regex("[\\p{L}\\p{N}']+")

    private fun words(text: String): List<String> =
        WORD_REGEX.findAll(text.lowercase())
            .map { it.value }
            .filter { it.isNotBlank() }
            .toList()

    fun runProfile(profile: Profile): ProfileResult {
        val mix = QueryMixPolicy.mix(
            menu = profile.menu,
            comfort = profile.comfort,
            formatMix = profile.formatMix,
            blacklist = profile.blacklist,
            aiSeeds = emptyList(),
            count = QUERIES_PER_PROFILE,
            random = Random(profile.seed),
            allowedLanguages = emptyList(),
            popularityMix = profile.popularityMix,
            recentQueries = emptyList(),
        )
        val routing = SourceQueryRouter.route(
            queries = mix.queries,
            weights = profile.sourceWeights,
            available = SourceWeightPolicy.SOURCES.toSet(),
            maxPerSource = SourceQueryRouter.MAX_PER_SOURCE,
            allowedLanguages = emptyList(),
            random = Random(profile.seed + 17),
        )
        val sourceByText = HashMap<String, MutableList<String>>()
        for (source in SourceWeightPolicy.SOURCES) {
            for (query in routing.routes[source].orEmpty()) {
                sourceByText.getOrPut(query.text.lowercase()) { ArrayList() } += source
            }
        }
        val queries = mix.queries.map { q ->
            GeneratedQuery(
                text = q.text,
                reason = q.reason,
                weight = q.weight,
                menuItem = q.menuItem,
                routedSources = sourceByText[q.text.lowercase()].orEmpty().distinct(),
            )
        }
        val categoryByMenuTopic = profile.menu.associate { seed ->
            seed.topic.lowercase() to seed.category
        }
        val metrics = computeMetrics(queries, categoryByMenuTopic)
        return ProfileResult(
            profile = profile,
            queries = queries,
            menuShare = mix.menuShare,
            fallbackShare = mix.fallbackShare,
            aiShare = mix.aiShare,
            routingTotal = routing.total,
            routingDropped = routing.dropped,
            routingPerSource = SourceWeightPolicy.SOURCES.associateWith { source ->
                routing.routes[source].orEmpty().size
            },
            metrics = metrics,
        )
    }

    fun runAll(): List<ProfileResult> = profiles().map(::runProfile)

    private fun categoryOf(
        query: GeneratedQuery,
        menuCategories: Map<String, String>,
    ): String {
        val item = query.menuItem.lowercase()
        if (item.isNotBlank()) {
            menuCategories[item]?.let { return it }
        }
        FallbackQueryPolicy.longestTopicPrefix(query.text.lowercase())?.let { return it.second }
        val lower = query.text.lowercase()
        for ((topic, category) in menuCategories) {
            if (lower == topic || lower.startsWith("$topic ")) return category
        }
        return "Other"
    }

    private fun isEntitySpecific(
        query: GeneratedQuery,
        menuTopics: Set<String>,
    ): Boolean {
        val lower = query.text.lowercase()
        val item = query.menuItem.lowercase()
        if (item.isNotBlank() && item in menuTopics) return true
        if (ENTITY_LEXICON.any { entity ->
                lower == entity || lower.startsWith("$entity ") || lower.contains(" $entity")
            }
        ) {
            return true
        }
        val tokens = words(lower)
        val content = tokens.filterNot { it in GENERIC_WORDS }
        // Concrete multi-word fallback topics count as specific too.
        if (content.size >= 2 && FallbackQueryPolicy.longestTopicPrefix(lower) != null) {
            return !content.all { it in ENTITY_LEXICON }
        }
        return false
    }

    fun computeMetrics(
        queries: List<GeneratedQuery>,
        menuCategories: Map<String, String>,
    ): Map<String, Any?> {
        val total = queries.size
        if (total == 0) return mapOf("total" to 0)
        val unique = queries.map { it.text.lowercase() }.distinct().size
        val plausible = queries.count { QueryMixPolicy.isPlausibleQuery(it.text) }
        val keyword = queries.count { QueryMixPolicy.isKeywordQuery(it.text) }
        val wordCounts = queries.associate { it.text to words(it.text).size }
        val in2to4 = wordCounts.values.count { it in 2..4 }
        val distribution = wordCounts.values.groupingBy { it.coerceAtMost(6) }.eachCount()
            .toSortedMap()
            .mapKeys { (count, _) -> if (count >= 6) "6+" else count.toString() }
        val categories = queries.groupingBy { categoryOf(it, menuCategories) }.eachCount()
            .toSortedMap()
        val entitySpecific = queries.count { isEntitySpecific(it, menuCategories.keys) }
        val menuQueries = queries.count { it.menuItem.isNotBlank() }
        val grounded = queries.count {
            it.menuItem.isNotBlank() ||
                FallbackQueryPolicy.longestTopicPrefix(it.text.lowercase()) != null
        }
        val routed = queries.count { it.routedSources.isNotEmpty() }
        val avgWords = words(queries.joinToString(" ") { it.text }).size.toDouble() / total
        return linkedMapOf(
            "total_queries" to total,
            "distinct_queries" to unique,
            "distinctness_pct" to pct(unique, total),
            "plausible_pct" to pct(plausible, total),
            "gibberish_junk_pct" to pct(total - plausible, total),
            "keyword_2_to_4_valid_pct" to pct(keyword, total),
            "word_count_2_to_4_pct" to pct(in2to4, total),
            "word_count_distribution" to distribution,
            "avg_words" to round3(avgWords),
            "topic_category_spread_count" to categories.size,
            "topic_category_distribution" to categories,
            "entity_specificity_pct" to pct(entitySpecific, total),
            "known_topic_grounded_pct" to pct(grounded, total),
            "menu_query_share_pct" to pct(menuQueries, total),
            "routed_query_pct" to pct(routed, total),
        )
    }

    fun aggregateMetrics(results: List<ProfileResult>): Map<String, Any?> {
        val allQueries = results.flatMap { it.queries }
        val allMenuCats = results.flatMap { r -> r.profile.menu }
            .associate { it.topic.lowercase() to it.category }
        return computeMetrics(allQueries, allMenuCats)
    }

    fun toJson(results: List<ProfileResult> = runAll()): String {
        val root = buildJsonObject {
            put("schema", SCHEMA)
            put("generator", "com.example.feeder.benchmark.QueryBenchmarkHarness")
            put("queries_per_profile", QUERIES_PER_PROFILE)
            putJsonObject("metric_definitions") {
                put("distinctness_pct", "unique lowercase query texts / total queries")
                put("plausible_pct", "queries passing QueryMixPolicy.isPlausibleQuery")
                put("gibberish_junk_pct", "100 - plausible_pct")
                put("keyword_2_to_4_valid_pct", "queries passing QueryMixPolicy.isKeywordQuery (2-4 keyword words, no sentence/question/punctuation)")
                put("word_count_2_to_4_pct", "queries whose whitespace/token word count is 2..4")
                put("topic_category_spread_count", "distinct topic categories detected via menu category or FallbackQueryPolicy topic prefix")
                put("entity_specificity_pct", "queries matching a menu entity or the fixed baseline ENTITY_LEXICON (concrete named entity)")
                put("known_topic_grounded_pct", "queries grounded in a menu item or FallbackQueryPolicy known topic prefix")
            }
            putJsonArray("profiles") {
                for (result in results) {
                    add(profileJson(result))
                }
            }
            putJsonObject("aggregate_metrics") {
                for ((key, value) in aggregateMetrics(results)) {
                    putJsonValue(key, value)
                }
            }
        }
        return Json { prettyPrint = true }.encodeToString(JsonElement.serializer(), root)
    }

    private fun profileJson(result: ProfileResult): JsonObject = buildJsonObject {
        put("name", result.profile.name)
        put("description", result.profile.description)
        put("seed", result.profile.seed)
        putJsonObject("parameters") {
            put("comfort", result.profile.comfort)
            put("formatMix", result.profile.formatMix)
            put("popularityMix", result.profile.popularityMix)
            put("blacklist", JsonArray(result.profile.blacklist.map(::JsonPrimitive)))
        }
        putJsonArray("menu") {
            for (seed in result.profile.menu) {
                add(buildJsonObject {
                    put("topic", seed.topic)
                    put("weight", seed.weight)
                    put("category", seed.category)
                    put("subcategory", seed.subcategory)
                })
            }
        }
        putJsonObject("mix") {
            put("menuShare", round6(result.menuShare))
            put("fallbackShare", round6(result.fallbackShare))
            put("aiShare", round6(result.aiShare))
        }
        putJsonObject("routing") {
            put("total", result.routingTotal)
            put("dropped", result.routingDropped)
            putJsonObject("perSource") {
                for ((source, count) in result.routingPerSource) put(source, count)
            }
        }
        putJsonObject("metrics") {
            for ((key, value) in result.metrics) putJsonValue(key, value)
        }
        putJsonArray("queries") {
            for (q in result.queries) {
                add(buildJsonObject {
                    put("text", q.text)
                    put("reason", q.reason)
                    put("weight", round6(q.weight))
                    put("menuItem", q.menuItem)
                    put("routedSources", JsonArray(q.routedSources.map(::JsonPrimitive)))
                })
            }
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putJsonValue(key: String, value: Any?) {
        when (value) {
            null -> put(key, kotlinx.serialization.json.JsonNull)
            is Int -> put(key, value)
            is Long -> put(key, value)
            is Double -> put(key, value)
            is Boolean -> put(key, value)
            is String -> put(key, value)
            is Map<*, *> -> putJsonObject(key) {
                for ((k, v) in value) putJsonValue(k.toString(), v)
            }
            is List<*> -> putJsonArray(key) {
                for (item in value) add(JsonPrimitive(item.toString()))
            }
            else -> put(key, value.toString())
        }
    }

    private fun pct(part: Int, total: Int): Double =
        if (total <= 0) 0.0 else round3(part * 100.0 / total)

    private fun round3(value: Double): Double = kotlin.math.round(value * 1000.0) / 1000.0

    private fun round6(value: Double): Double = kotlin.math.round(value * 1_000_000.0) / 1_000_000.0
}
