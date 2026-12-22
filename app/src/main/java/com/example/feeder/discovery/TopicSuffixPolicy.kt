package com.example.feeder.discovery

/**
 * Category-aware suffix guard for all discovery queries.
 *
 * Every fallback topic belongs to a concrete domain category whose suffix list
 * is curated for that domain, so cross-domain nonsense (for example
 * "cuttlefish tutorial", "neural network gameplay", "esp32 highlights") can
 * never be generated. Open/user topics that do not resolve to a known domain
 * fall back to safe universal suffixes (never gameplay/tutorial).
 *
 * Weird/unexpected modifiers are a separate, explicitly-tracked layer used by
 * the fallback discovery pool for surprising-but-searchable combinations
 * ("cursed soldering iron build", "obscure medieval history documentary") while
 * preserving the same category suffix coherence underneath.
 *
 * Pure JVM and deterministic.
 */
object TopicSuffixPolicy {

    /** Universal, domain-safe suffixes for open/unknown topics. */
    val UNIVERSAL_SUFFIXES: List<String> = listOf(
        "explained",
        "documentary",
        "behind the scenes",
        "deep dive",
        "pov",
        "story",
        "clips",
        "edit",
        "breakdown",
        "history",
    )

    /** Curated weird/unexpected universal modifiers. */
    val WEIRD_MODIFIERS: List<String> = listOf(
        "weird",
        "cursed",
        "obscure",
        "bizarre",
        "forgotten",
        "rare",
        "underground",
        "unexplained",
        "iceberg",
        "rabbit hole",
        "liminal",
        "oddly satisfying",
        "fail",
        "gone wrong",
        "secret",
        "lost footage",
        "fever dream",
        "chaotic",
        "untold",
        "absurd",
        "retro",
        "vintage",
        "miniature",
        "giant",
        "glitch",
    )

    /** Domain-appropriate suffix lists, one per topic category. */
    val CATEGORY_SUFFIXES: Map<String, List<String>> = mapOf(
        "Craft & DIY" to listOf(
            "timelapse", "making", "process", "restoration", "build", "diy",
            "workshop", "satisfying", "technique", "guide",
        ),
        "Food & Cooking" to listOf(
            "recipe", "street food", "technique", "taste test", "kitchen",
            "cooking", "plating", "food tour", "process", "asmr",
        ),
        "Science" to listOf(
            "experiment", "explained", "teardown", "build", "demo", "benchmark",
            "documentary", "demonstration", "slow motion", "analysis",
        ),
        "Nature & Wildlife" to listOf(
            "wildlife", "footage", "encounter", "behavior", "documentary",
            "sounds", "close up", "slow motion", "migration", "habitat",
        ),
        "Space" to listOf(
            "launch", "mission", "documentary", "explained", "timelapse",
            "footage", "simulation", "breakdown", "close up", "discovery",
        ),
        "Engineering" to listOf(
            "build", "teardown", "explained", "experiment", "process",
            "restoration", "test", "demonstration", "workshop", "documentary",
        ),
        "Music" to listOf(
            "live", "performance", "session", "breakdown", "cover", "rehearsal",
            "tutorial", "acoustic", "remix", "concert",
        ),
        "Art & Design" to listOf(
            "timelapse", "process", "making", "tutorial", "technique",
            "speedpaint", "showcase", "breakdown", "portfolio", "close up",
        ),
        "Sports & Movement" to listOf(
            "highlights", "match", "breakdown", "training", "run", "challenge",
            "technique", "slow motion", "drills", "competition",
        ),
        "Gaming" to listOf(
            "gameplay", "walkthrough", "speedrun", "clutch", "mod", "boss fight",
            "clips", "shorts", "tips", "build", "challenge", "reaction", "lore",
        ),
        "Tech" to listOf(
            "teardown", "build", "review", "benchmark", "setup", "explained",
            "tutorial", "restoration", "experiment", "comparison", "demo", "guide",
        ),
        "History" to listOf(
            "documentary", "story", "archive", "map", "explained", "deep dive",
            "timeline", "analysis", "excavation",
        ),
        "Travel & Places" to listOf(
            "walking tour", "travel vlog", "guide", "night walk", "food tour",
            "documentary", "timelapse", "aerial", "street tour", "story",
        ),
        "Fitness & Health" to listOf(
            "workout", "routine", "training", "form breakdown", "tips",
            "challenge", "explained", "mobility", "coach", "progression",
        ),
        "Transport" to listOf(
            "review", "teardown", "restoration", "rebuild", "test drive",
            "documentary", "walkaround", "tour", "explained", "build", "comparison",
        ),
        "Animals & Pets" to listOf(
            "training", "behavior", "care", "close up", "documentary", "footage",
            "rescue", "feeding", "grooming",
        ),
        "Comedy" to listOf(
            "sketch", "stand up", "bits", "prank", "compilation", "clips",
            "shorts", "parody", "improv", "reaction",
        ),
        "Film & TV" to listOf(
            "scene breakdown", "behind the scenes", "analysis", "documentary",
            "clips", "trailer", "review", "commentary", "edit", "explained",
        ),
        "Books & Words" to listOf(
            "reading", "review", "analysis", "explanation", "recitation",
            "discussion", "history", "adaptation", "behind the scenes", "deep dive",
        ),
        "Mind & Puzzles" to listOf(
            "solve", "solution", "explained", "tutorial", "walkthrough",
            "challenge", "trick", "breakdown", "world record", "strategy",
        ),
        "Home & Garden" to listOf(
            "makeover", "transformation", "tour", "build", "process", "timelapse",
            "before and after", "gardening", "renovation", "restoration", "guide",
        ),
        "Water & Ocean" to listOf(
            "footage", "dive", "documentary", "underwater", "expedition",
            "encounter", "technique", "guide", "exploration", "close up",
        ),
        "Extreme & Stunts" to listOf(
            "attempt", "record", "pov", "footage", "documentary", "highlights",
            "breakdown", "challenge", "close call", "slow motion",
        ),
        "Culture & Traditions" to listOf(
            "documentary", "explained", "history", "process", "ceremony",
            "tour", "story", "craft", "technique", "behind the scenes",
        ),
        "Machines & Workshop" to listOf(
            "restoration", "teardown", "rebuild", "repair", "build", "process",
            "workshop", "tour", "explained", "machining",
        ),
        "Photography" to listOf(
            "tutorial", "behind the scenes", "breakdown", "comparison", "review",
            "guide", "timelapse", "process", "tips", "showcase",
        ),
        "Textiles & Fiber" to listOf(
            "tutorial", "pattern", "process", "timelapse", "making", "technique",
            "diy", "guide", "showcase", "restoration",
        ),
        "Food Science" to listOf(
            "experiment", "explained", "taste test", "process", "science",
            "test", "breakdown", "documentary", "recipe", "comparison",
        ),
        "Everyday Physics" to listOf(
            "experiment", "explained", "demonstration", "slow motion", "build",
            "challenge", "test", "science", "breakdown", "documentary",
        ),
        "Astronomy" to listOf(
            "explained", "documentary", "timelapse", "footage", "discovery",
            "guide", "simulation", "observation", "tour", "breakdown",
        ),
    )

    private val CATEGORY_ALIASES: Map<String, String> = buildMap {
        CATEGORY_SUFFIXES.keys.forEach { category ->
            put(category.lowercase(), category)
            put(category.lowercase().replace("&", "and").replace(Regex("\\s+"), " "), category)
        }
        mapOf(
            "diy" to "Craft & DIY",
            "craft" to "Craft & DIY",
            "crafts" to "Craft & DIY",
            "crafting" to "Craft & DIY",
            "food" to "Food & Cooking",
            "cooking" to "Food & Cooking",
            "cook" to "Food & Cooking",
            "recipe" to "Food & Cooking",
            "recipes" to "Food & Cooking",
            "baking" to "Food & Cooking",
            "stem" to "Science",
            "physics" to "Science",
            "chemistry" to "Science",
            "biology" to "Science",
            "science & tech" to "Science",
            "nature" to "Nature & Wildlife",
            "wildlife" to "Nature & Wildlife",
            "animals & nature" to "Nature & Wildlife",
            "space" to "Space",
            "aerospace" to "Space",
            "engineering" to "Engineering",
            "electronics" to "Tech",
            "programming" to "Tech",
            "computers" to "Tech",
            "technology" to "Tech",
            "tech & gadgets" to "Tech",
            "gadgets" to "Tech",
            "music" to "Music",
            "art" to "Art & Design",
            "design" to "Art & Design",
            "drawing" to "Art & Design",
            "painting" to "Art & Design",
            "sports" to "Sports & Movement",
            "sport" to "Sports & Movement",
            "movement" to "Sports & Movement",
            "outdoors" to "Sports & Movement",
            "outdoor" to "Sports & Movement",
            "gaming" to "Gaming",
            "games" to "Gaming",
            "game" to "Gaming",
            "video games" to "Gaming",
            "esports" to "Gaming",
            "history" to "History",
            "geography" to "History",
            "archaeology" to "History",
            "travel" to "Travel & Places",
            "places" to "Travel & Places",
            "fitness" to "Fitness & Health",
            "health" to "Fitness & Health",
            "wellness" to "Fitness & Health",
            "transport" to "Transport",
            "transportation" to "Transport",
            "vehicles" to "Transport",
            "aviation" to "Transport",
            "automotive" to "Transport",
            "animals" to "Animals & Pets",
            "pets" to "Animals & Pets",
            "comedy" to "Comedy",
            "humor" to "Comedy",
            "film" to "Film & TV",
            "tv" to "Film & TV",
            "movies" to "Film & TV",
            "movies & tv" to "Film & TV",
            "tv & film" to "Film & TV",
            "cinema" to "Film & TV",
            "books" to "Books & Words",
            "writing" to "Books & Words",
            "literature" to "Books & Words",
            "mind" to "Mind & Puzzles",
            "puzzles" to "Mind & Puzzles",
            "puzzle" to "Mind & Puzzles",
            "home" to "Home & Garden",
            "garden" to "Home & Garden",
            "gardening" to "Home & Garden",
            "water" to "Water & Ocean",
            "ocean" to "Water & Ocean",
            "marine" to "Water & Ocean",
            "extreme" to "Extreme & Stunts",
            "stunts" to "Extreme & Stunts",
            "culture" to "Culture & Traditions",
            "traditions" to "Culture & Traditions",
            "machines" to "Machines & Workshop",
            "workshop" to "Machines & Workshop",
            "tools" to "Machines & Workshop",
            "woodworking" to "Craft & DIY",
            "photography" to "Photography",
            "photo" to "Photography",
            "textiles" to "Textiles & Fiber",
            "fiber" to "Textiles & Fiber",
            "sewing" to "Textiles & Fiber",
            "knitting" to "Textiles & Fiber",
            "food science" to "Food Science",
            "culinary science" to "Food Science",
            "everyday physics" to "Everyday Physics",
            "astronomy" to "Astronomy",
        ).forEach { (raw, canonical) -> put(raw.lowercase(), canonical) }
    }

    private val ALL_SUFFIXES: List<String> = (
        UNIVERSAL_SUFFIXES + CATEGORY_SUFFIXES.values.flatten()
        ).distinct().sortedByDescending { it.length }

    /** Resolves an explicit category/alias; null when truly unknown. */
    fun normalizeCategory(category: String): String? {
        val clean = category.trim().lowercase().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return null
        return CATEGORY_ALIASES[clean]
    }

    /** Resolves category from the explicit label or the known fallback topic bank. */
    fun resolveCategory(category: String, topic: String = ""): String? {
        normalizeCategory(category)?.let { return it }
        val cleanTopic = topic.trim().lowercase().replace(Regex("\\s+"), " ")
        if (cleanTopic.isEmpty()) return null
        return FallbackQueryPolicy.categoryOfTopic(cleanTopic)
    }

    /** Category-guarded suffixes; unknown/open topics get safe universal suffixes. */
    fun suffixesFor(category: String, topic: String = ""): List<String> =
        resolveCategory(category, topic)?.let { CATEGORY_SUFFIXES[it] }
            ?: UNIVERSAL_SUFFIXES

    fun suffixesForCategory(category: String): List<String> =
        CATEGORY_SUFFIXES[category] ?: UNIVERSAL_SUFFIXES

    /** True when [suffix] belongs to the topic's own domain (or universal). */
    fun isSuffixAllowed(category: String, topic: String, suffix: String): Boolean {
        val clean = suffix.trim().lowercase()
        return clean in suffixesFor(category, topic)
    }

    /** Longest weird modifier prefix, or null. */
    fun weirdModifierOf(text: String): String? {
        val lower = text.trim().lowercase()
        return WEIRD_MODIFIERS
            .sortedByDescending { it.length }
            .firstOrNull { lower.startsWith("$it ") }
    }

    /**
     * True when [text] is a weird-modifier prefixed fallback phrase (weird
     * modifier + a known topic or topic + domain suffix). Clean topics that
     * merely start with a modifier word (e.g. "retro gaming") are not weird.
     */
    fun isWeirdQuery(text: String): Boolean {
        val modifier = weirdModifierOf(text) ?: return false
        val lower = text.trim().lowercase()
        val rest = lower.removePrefix(modifier).trim()
        if (rest.isEmpty()) return false
        return FallbackQueryPolicy.isKnownTopicOrSuffix(rest)
    }

    data class QueryAudit(
        val query: String,
        val topic: String = "",
        val category: String = "",
        val suffix: String = "",
        val weird: Boolean = false,
        val coherent: Boolean = true,
    )

    /**
     * Explains a query for live `FeederDiscovery` logging: matched fallback
     * topic, its category, the suffix and whether the suffix is allowed for
     * that category. Non-fallback/menu queries are reported honestly as open
     * with their known suffix (never falsely flagged as incoherent).
     */
    fun audit(query: String): QueryAudit {
        val clean = query.trim().lowercase().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return QueryAudit(query = query)
        val modifier = weirdModifierOf(clean)
        val base = if (modifier != null) clean.removePrefix(modifier).trim() else clean
        val matchedTopic = FallbackQueryPolicy.longestTopicPrefix(base)
        if (matchedTopic != null) {
            val topic = matchedTopic.first
            val category = matchedTopic.second
            val suffix = base.removePrefix(topic).trim()
            val coherent = suffix.isEmpty() || isSuffixAllowed(category, topic, suffix)
            return QueryAudit(
                query = query,
                topic = topic,
                category = category,
                suffix = suffix,
                weird = modifier != null,
                coherent = coherent,
            )
        }
        val suffix = ALL_SUFFIXES.firstOrNull { clean == it || clean.endsWith(" $it") }.orEmpty()
        return QueryAudit(
            query = query,
            topic = "",
            category = "",
            suffix = suffix,
            weird = modifier != null && isWeirdQuery(clean),
            coherent = suffix.isEmpty() || suffix in ALL_SUFFIXES,
        )
    }
}
