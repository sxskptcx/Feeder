package com.example.feeder.preference

/**
 * Extracts niche, multi-word phrases from a title + creator instead of just
 * single stop-word-filtered tokens.
 *
 * Examples:
 *   "Rain World speedrun part 12"    -> ["rain world speedrun", "rain world", "speedrun"]
 *   "Modded Binding of Isaac run"   -> ["modded binding of isaac", "binding of isaac", "modded"]
 *   "How to grow a baobab tree"     -> ["how to grow a baobab tree", "grow a baobab", "baobab tree"]
 *   "Underground cloud rap mixtape" -> ["underground cloud rap", "cloud rap", "underground"]
 *   "Documentary about Bangladesh"  -> ["documentary about bangladesh", "bangladesh"]
 *
 * Pure JVM and shared by [SimplePreferenceEngine] and the 2.9b heuristic
 * profile engine so both understand topics the same way.
 */
object NichePhraseExtractor {

    private val STOP_WORDS = setOf(
        "the", "a", "an", "and", "or", "but", "in", "on", "at", "to", "for",
        "of", "with", "by", "is", "are", "was", "were", "be", "been", "being",
        "have", "has", "had", "do", "does", "did", "will", "would", "could",
        "should", "may", "might", "must", "shall", "can", "this", "that",
        "these", "those", "i", "you", "he", "she", "it", "we", "they",
        "what", "which", "who", "when", "where", "why", "how", "all", "each",
        "few", "more", "most", "other", "some", "any", "such", "no", "nor",
        "not", "only", "own", "same", "so", "than", "too", "very", "just",
        "part", "episode", "video", "full", "hd", "official",
        // Languages and platforms are metadata, not topics. The model records
        // the language as a preference; the heuristic must never make
        // "german" or "instagram" a menu item.
        "german", "english", "spanish", "french", "italian", "portuguese",
        "russian", "japanese", "korean", "chinese", "hindi", "arabic",
        "turkish", "polish", "dutch", "swedish", "indonesian", "vietnamese",
        "thai", "filipino", "ukrainian", "romanian", "greek", "czech",
        "hungarian", "hebrew", "persian", "urdu", "bengali", "tamil", "telugu",
        "malay", "norwegian", "danish", "finnish", "bulgarian", "serbian",
        "croatian", "slovak", "lithuanian", "latvian", "estonian",
        "youtube", "instagram", "tiktok", "reddit", "twitter", "facebook",
        "shorts", "reels", "https", "http", "www", "subscribe",
    )

    fun extract(title: String, creator: String, limit: Int = 8): List<String> {
        if (limit <= 0) return emptyList()
        val text = "$title $creator".lowercase()
        val tokens = text.split(Regex("\\W+")).filter { it.isNotEmpty() }

        // N-grams (longest first) capture niche specificity.
        val phrases = mutableListOf<String>()
        for (n in 4 downTo 2) {
            for (i in 0 until tokens.size - n + 1) {
                val phraseTokens = tokens.subList(i, i + n)
                if (phraseTokens.all { it.length >= 2 && it !in STOP_WORDS }) {
                    phrases += phraseTokens.joinToString(" ")
                }
            }
        }
        // Then single meaningful tokens.
        val singleTokens = tokens.filter { it.length >= 3 && it !in STOP_WORDS }

        return (phrases + singleTokens).distinct().take(limit)
    }
}
