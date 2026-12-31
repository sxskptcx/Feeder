package com.example.feeder.graph

/** Normalized query text features shared by cooldown and in-batch dedupe checks. */
data class QueryTextKey(
    val normalized: String,
    val tokens: List<String>,
    val stems: List<String>,
    /** First significant token (articles skipped) used for per-batch head-flood caps. */
    val headToken: String,
) {
    companion object {
        private val ARTICLES = setOf("the", "a", "an", "of")

        fun of(raw: String): QueryTextKey {
            val normalized = EntityTextPolicy.normalizeName(raw)
            val tokens = if (normalized.isEmpty()) emptyList() else normalized.split(' ').filter { it.isNotEmpty() }
            return QueryTextKey(
                normalized = normalized,
                tokens = tokens,
                stems = tokens.map(::stem),
                headToken = tokens.firstOrNull { it !in ARTICLES } ?: tokens.firstOrNull().orEmpty(),
            )
        }

        fun stem(token: String): String {
            val clean = token.lowercase()
            return when {
                clean.length > 4 && clean.endsWith("ies") -> clean.dropLast(3) + "y"
                clean.length > 4 && clean.endsWith("es") && clean[clean.length - 3] in "sxzch" ->
                    clean.dropLast(2)
                clean.length > 3 && clean.endsWith("s") && !clean.endsWith("ss") -> clean.dropLast(1)
                else -> clean
            }
        }
    }
}
