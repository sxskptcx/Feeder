package com.example.feeder.graph

import java.text.Normalizer
import java.util.Locale

/** Pure text normalization and FTS5 query construction for the entity graph. */
object EntityTextPolicy {

    const val MAX_NAME_CHARS: Int = 160
    const val MAX_QUERY_TOKENS: Int = 8

    private val MARKS = Regex("\\p{M}+")
    private val NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")
    private val WHITESPACE = Regex("\\s+")

    /** Bounded process-wide cache: repeated entity names are normalized once. */
    private val normalizeCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private const val MAX_NORMALIZE_CACHE = 60_000

    private fun isRegexSpace(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000B' || c == '\u000C'

    /** Pure-JVM equivalent of `raw.replace(Regex("\\s+"), " ")` without ICU regex allocation. */
    fun collapseWhitespace(raw: String): String {
        if (raw.isEmpty()) return raw
        var needs = false
        var prevSpace = false
        for (c in raw) {
            val space = isRegexSpace(c)
            if (space && (c != ' ' || prevSpace)) {
                needs = true
                break
            }
            prevSpace = space
        }
        if (!needs) return raw
        val out = StringBuilder(raw.length)
        var previousWasSpace = false
        for (c in raw) {
            val space = isRegexSpace(c)
            if (space) {
                if (!previousWasSpace) {
                    out.append(' ')
                    previousWasSpace = true
                }
            } else {
                out.append(c)
                previousWasSpace = false
            }
        }
        return out.toString()
    }

    /** Token list equivalent to splitting on `[^\p{L}\p{N}]+` (or apostrophe-allowed). */
    fun tokenList(raw: String, allowApostrophe: Boolean = false): List<String> {
        if (raw.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        val token = StringBuilder()
        for (c in raw) {
            if (c.isLetterOrDigit() || (allowApostrophe && c == '\'')) {
                token.append(c)
            } else if (token.isNotEmpty()) {
                out += token.toString()
                token.setLength(0)
            }
        }
        if (token.isNotEmpty()) out += token.toString()
        return out
    }

    fun tokenCount(raw: String, allowApostrophe: Boolean = false): Int {
        if (raw.isEmpty()) return 0
        var count = 0
        var inToken = false
        for (c in raw) {
            val part = c.isLetterOrDigit() || (allowApostrophe && c == '\'')
            if (part) {
                if (!inToken) {
                    count++
                    inToken = true
                }
            } else {
                inToken = false
            }
        }
        return count
    }

    /** Drops the bounded normalization cache on memory pressure (no persisted state). */
    fun clearCaches() {
        normalizeCache.clear()
    }

    /** Lowercase, diacritic-free, punctuation-free key used for entity identity. */
    fun normalizeName(raw: String): String {
        if (raw.isEmpty()) return ""
        normalizeCache[raw]?.let { return it }
        val trimmed = raw.trim().take(MAX_NAME_CHARS)
        if (trimmed.isEmpty()) return ""
        val ampersandSafe = trimmed.replace("&", " and ")
        val decomposed = Normalizer.normalize(ampersandSafe, Normalizer.Form.NFD)
            .replace(MARKS, "")
            .lowercase(Locale.ROOT)
        val result = decomposed.replace(NON_ALNUM, " ").trim().replace(WHITESPACE, " ")
        if (normalizeCache.size < MAX_NORMALIZE_CACHE) normalizeCache.putIfAbsent(raw, result)
        return result
    }

    /** Clean a stored list field; newlines are the on-disk separator. */
    fun cleanListValue(raw: String): String =
        raw.replace('\n', ' ')
            .replace('\u001f', ' ')
            .replace(WHITESPACE, " ")
            .trim()
            .take(MAX_NAME_CHARS)

    fun encodeList(values: Collection<String>): String =
        values.asSequence()
            .map(::cleanListValue)
            .filter { it.isNotEmpty() }
            .distinctBy { normalizeName(it) }
            .joinToString("\n")

    fun decodeList(raw: String): List<String> =
        if (raw.isBlank()) emptyList() else raw.split('\n').filter { it.isNotBlank() }

    /**
     * Safe FTS5 prefix query: only unicode letters/numbers survive, each token
     * gets a `*` suffix so "mine" matches "Minecraft", tokens are AND-ed.
     * Returns null when the input has no searchable token.
     */
    fun ftsQuery(raw: String, maxTokens: Int = MAX_QUERY_TOKENS): String? {
        val normalized = normalizeName(raw)
        if (normalized.isEmpty()) return null
        val tokens = normalized.split(' ')
            .filter { it.isNotEmpty() }
            .take(maxTokens.coerceAtLeast(1))
        if (tokens.isEmpty()) return null
        return tokens.joinToString(" ") { "$it*" }
    }
}
