package com.example.feeder.discovery

import kotlin.random.Random

/**
 * Clean, concrete keyword bank for exploration / empty-menu discovery.
 *
 * Every entry is a real, searchable 1-3 word keyword phrase (bare topics plus
 * tight keyword pairs) — never filler sentences, era spam, or vague prompts.
 * Pure JVM and deterministic for a given [Random].
 */
object FallbackQueryPolicy {

    private val TOPICS = listOf(
        "cooking",
        "woodworking",
        "astronomy",
        "wildlife",
        "engineering",
        "skateboarding",
        "pottery",
        "chess",
        "sailing",
        "aviation",
        "street food",
        "coffee",
        "baking",
        "robotics",
        "electronics",
        "fishing",
        "hiking",
        "origami",
        "surfing",
        "climbing",
        "blacksmithing",
        "ceramics",
        "bonsai",
        "calligraphy",
        "parkour",
        "lego",
        "aquarium",
        "camping",
        "bouldering",
        "guitar",
        "piano",
        "photography",
        "animation",
        "3d printing",
        "restoration",
        "gardening",
        "foraging",
        "kayaking",
        "metalworking",
        "pixel art",
        "magic tricks",
        "drone footage",
        "time lapse",
        "slow motion",
        "microscope",
        "physics",
        "chemistry",
        "architecture",
        "dog training",
        "cat",
        "bird watching",
        "board games",
        "stand up comedy",
        "live music",
        "speedrun",
        "retro gaming",
        "indie games",
        "car drift",
        "motorcycle",
        "mountain biking",
    )

    private val SHORT_SUFFIXES = listOf("shorts", "clips", "highlights", "edit")
    private val LONG_SUFFIXES = listOf("documentary", "tutorial", "gameplay", "guide")

    /**
     * Returns a shuffled, deduped pool of concrete 1-3 word keywords tuned to
     * the Quick/Long format dial. Bare topics come first alongside clean
     * 2-word topic+format pairs.
     */
    fun pool(
        formatMix: Double,
        random: Random,
        popularityMix: Double = 0.5,
    ): List<String> {
        val format = if (formatMix.isFinite()) formatMix.coerceIn(0.0, 1.0) else 0.5
        val suffixes = if (format >= 0.55) LONG_SUFFIXES else SHORT_SUFFIXES
        val bare = TOPICS.shuffled(random)
        val pairs = TOPICS.shuffled(random).flatMap { topic ->
            val wordCount = topic.split(' ').size
            if (wordCount >= 2) {
                listOf(topic)
            } else {
                suffixes.shuffled(random).take(2).map { suffix -> "$topic $suffix" }
            }
        }
        return (bare + pairs)
            .map { text ->
                text.replace(Regex("\\s+"), " ")
                    .trim()
                    .take(QueryMixPolicy.MAX_QUERY_CHARS)
                    .trim()
            }
            .filter { QueryMixPolicy.isRealQuery(it) }
            .distinctBy { it.lowercase() }
    }
}
