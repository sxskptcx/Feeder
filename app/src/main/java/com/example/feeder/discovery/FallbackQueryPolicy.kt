package com.example.feeder.discovery

import kotlin.random.Random

/**
 * Clean, non-junk fallback queries for the no-model / no-AI-seed path.
 *
 * AI seeds are still preferred whenever they exist. This pool only fills the
 * gap left by an empty menu and/or missing seed batch so a fresh install (or
 * a device with no text model) never deadlocks discovery. Queries are real
 * search phrases or sampled topic+format combinations, never single-character
 * or symbol-only junk. Pure JVM and deterministic for a given [Random].
 */
object FallbackQueryPolicy {

    private val CURATED_PHRASES = listOf(
        "documentary",
        "science explained",
        "how it's made",
        "cooking tutorial",
        "woodworking project",
        "space exploration",
        "history documentary",
        "wildlife documentary",
        "travel vlog",
        "street food tour",
        "film analysis",
        "video essay",
        "engineering explained",
        "restoration project",
        "pottery making",
        "astronomy explained",
        "urban exploration",
        "chess strategies",
        "sailing vlog",
        "aviation documentary",
        "deep sea creatures",
        "mountain hiking",
        "guitar lesson",
        "piano tutorial",
        "home cooking",
        "baking recipe",
        "3d printing",
        "electronics project",
        "robotics engineering",
        "gardening tips",
        "photography tips",
        "animation short",
        "stand up comedy",
        "true crime documentary",
        "nature relaxation",
        "satisfying restoration",
        "machine repair",
        "lego build",
        "board game review",
        "language learning",
        "math explained",
        "physics experiments",
        "chemistry demonstration",
        "microscope footage",
        "slow motion footage",
        "time lapse",
        "drone footage",
        "city walk",
        "road trip",
        "van life",
        "camping cooking",
        "fishing trip",
        "aquarium tour",
        "dog training",
        "cat behavior",
        "bird watching",
        "dance performance",
        "live music",
        "orchestra performance",
        "theatre behind the scenes",
        "magic tricks",
        "puzzle solving",
        "original recipe",
        "coffee brewing",
        "street market",
        "factory process",
        "craftsmanship",
        "old archive footage",
    )

    private val TOPICS = listOf(
        "cooking", "woodworking", "space", "history", "wildlife", "engineering",
        "travel", "photography", "music", "gaming", "fitness", "gardening",
        "astronomy", "architecture", "pottery", "restoration", "chess", "sailing",
        "aviation", "street food", "film analysis", "urban exploration", "coffee",
        "baking", "robotics", "electronics", "fishing", "hiking", "dance", "theatre",
    )

    private val LONG_FORMATS = listOf(
        "documentary", "deep dive", "full episode", "explained", "history",
        "tutorial", "video essay",
    )

    private val SHORT_FORMATS = listOf(
        "shorts", "clips", "highlights", "quick tips", "moments", "vlog",
    )

    /**
     * Returns a shuffled, deduped pool of real fallback queries tuned to the
     * Quick/Long format dial. The caller applies the blacklist and caps the
     * count per mix.
     */
    fun pool(
        formatMix: Double,
        random: Random,
        popularityMix: Double = 0.5,
    ): List<String> {
        val format = if (formatMix.isFinite()) formatMix.coerceIn(0.0, 1.0) else 0.5
        val popularity = if (popularityMix.isFinite()) popularityMix.coerceIn(0.0, 1.0) else 0.5
        val formats = if (format >= 0.5) LONG_FORMATS else SHORT_FORMATS
        val popularityWords = when {
            popularity >= 0.65 -> listOf("popular", "viral", "trending", "millions of views")
            popularity <= 0.35 -> listOf("obscure", "hidden gem", "rare", "hidden gem archive")
            else -> emptyList()
        }
        val curated = CURATED_PHRASES.shuffled(random)
        val combos = TOPICS.shuffled(random).flatMap { topic ->
            formats.shuffled(random).take(3).map { form -> "$topic $form" }
        }
        val popularityCombos = if (popularityWords.isEmpty()) {
            emptyList()
        } else {
            TOPICS.shuffled(random).take(12).flatMap { topic ->
                popularityWords.shuffled(random).take(2).map { word -> "$topic $word" }
            }
        }
        return (curated + combos + popularityCombos)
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
