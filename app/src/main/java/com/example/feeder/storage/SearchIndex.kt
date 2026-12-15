package com.example.feeder.storage

/**
 * Phase 2.8 - a small, dependency-free full-text index over the documents the
 * AI will query first: eat events and menu topics.
 *
 * It is an in-memory index rebuilt from the source-of-truth documents (the
 * merged eat log and the user menu) whenever they change. There is no second
 * persisted copy that could go stale, and the same tokenizer can be reused by
 * the Phase 3 model to normalize its prompts.
 *
 * Semantics:
 *  - case- and punctuation-insensitive (unicode letters/digits are kept);
 *  - every query token is a prefix (`document` matches `documentary`);
 *  - all tokens must match (AND), results are ranked by term frequency with
 *    an exact-token boost and then by id for deterministic output.
 *
 * Pure JVM so the tokenizer/ranking/removal rules are unit-tested
 * (SearchIndexTest).
 */
class SearchIndex {

    data class SearchHit(
        val id: String,
        val kind: String,
        val score: Double,
    )

    private class Document(val kind: String, val terms: Set<String>)

    private val documents = LinkedHashMap<String, Document>()

    /** term -> document id -> term frequency */
    private val postings = HashMap<String, MutableMap<String, Int>>()

    val size: Int get() = documents.size

    /** Adds or replaces document [id]. */
    fun add(id: String, kind: String, text: String) {
        remove(id)
        val tokens = tokenize(text)
        if (tokens.isEmpty()) {
            documents[id] = Document(kind, emptySet())
            return
        }
        val frequencies = HashMap<String, Int>()
        for (token in tokens) frequencies[token] = (frequencies[token] ?: 0) + 1
        for ((term, frequency) in frequencies) {
            postings.getOrPut(term) { HashMap() }[id] = frequency
        }
        documents[id] = Document(kind, frequencies.keys)
    }

    /** Removes [id] and every posting that pointed at it. */
    fun remove(id: String) {
        val document = documents.remove(id) ?: return
        for (term in document.terms) {
            val posting = postings[term] ?: continue
            posting.remove(id)
            if (posting.isEmpty()) postings.remove(term)
        }
    }

    fun clear() {
        documents.clear()
        postings.clear()
    }

    /** Prefix-AND search, best match first, at most [limit] hits. */
    fun search(query: String, limit: Int = 50): List<SearchHit> {
        if (limit <= 0) return emptyList()
        val tokens = tokenize(query)
        if (tokens.isEmpty()) return emptyList()
        var matchingIds: Set<String>? = null
        val scores = HashMap<String, Double>()
        for (token in tokens) {
            val tokenScores = HashMap<String, Double>()
            for ((term, posting) in postings) {
                if (!term.startsWith(token)) continue
                val boost = if (term == token) EXACT_BOOST else 1.0
                for ((id, frequency) in posting) {
                    tokenScores[id] = (tokenScores[id] ?: 0.0) + frequency * boost
                }
            }
            if (tokenScores.isEmpty()) return emptyList()
            matchingIds = matchingIds?.intersect(tokenScores.keys) ?: tokenScores.keys
            for ((id, value) in tokenScores) scores[id] = (scores[id] ?: 0.0) + value
        }
        return (matchingIds ?: emptySet())
            .asSequence()
            .map { SearchHit(it, documents[it]?.kind ?: "", scores[it] ?: 0.0) }
            .sortedWith(compareByDescending<SearchHit> { it.score }.thenBy { it.id })
            .take(limit)
            .toList()
    }

    companion object {
        private const val EXACT_BOOST = 1.5

        /**
         * Very small English stop list. Kept short on purpose: over-filtering
         * would hide creator names like "Week" or "Now".
         */
        val STOP_WORDS: Set<String> = setOf(
            "a", "an", "and", "are", "as", "at", "be", "but", "by", "for",
            "from", "in", "is", "it", "of", "on", "or", "that", "the", "this",
            "to", "was", "with",
        )

        /** Lowercased unicode word tokens without stop words. */
        fun tokenize(text: String): List<String> {
            if (text.isBlank()) return emptyList()
            val tokens = ArrayList<String>()
            val current = StringBuilder()
            fun flush() {
                if (current.isEmpty()) return
                val token = current.toString()
                current.setLength(0)
                if (token !in STOP_WORDS) tokens += token
            }
            for (char in text) {
                if (char.isLetterOrDigit()) {
                    current.append(char.lowercaseChar())
                } else {
                    flush()
                }
            }
            flush()
            return tokens
        }
    }
}
