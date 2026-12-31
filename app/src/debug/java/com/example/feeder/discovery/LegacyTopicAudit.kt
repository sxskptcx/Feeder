package com.example.feeder.discovery

import com.example.feeder.graph.EntityQueryGuards
import com.example.feeder.graph.EntityTextPolicy

/**
 * Debug-only legacy audit/weird-query helpers. The release discovery path only
 * keeps [TopicSuffixPolicy.isSelectionWeirdQuery] (used by the expanded open
 * fallback pool); historical audit tooling lives in the debug source set.
 */
data class QueryAudit(
    val query: String,
    val topic: String = "",
    val category: String = "",
    val suffix: String = "",
    val weird: Boolean = false,
    val coherent: Boolean = true,
)

private val DEBUG_ALL_SUFFIXES: List<String> = (
    TopicSuffixPolicy.UNIVERSAL_SUFFIXES + TopicSuffixPolicy.CATEGORY_SUFFIXES.values.flatten()
    ).distinct().sortedByDescending { it.length }

private val debugWeirdCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
private val debugAuditCache = java.util.concurrent.ConcurrentHashMap<String, QueryAudit>()
private const val DEBUG_MAX_CACHE = 24_000
private val DEBUG_WHITESPACE = Regex("\\s+")
private val DEBUG_BROKEN_CONTRACTION = Regex("\\b[a-z]+ [tsd]\\b")

fun TopicSuffixPolicy.isWeirdQuery(text: String): Boolean {
    val clean = text.trim().lowercase().replace(DEBUG_WHITESPACE, " ")
    if (clean.isEmpty()) return false
    debugWeirdCache[clean]?.let { return it }
    val computed = isWeirdQueryUncachedImpl(clean)
    if (debugWeirdCache.size < DEBUG_MAX_CACHE) debugWeirdCache.putIfAbsent(clean, computed)
    return computed
}

private fun isWeirdQueryUncachedImpl(clean: String): Boolean {
    if (DEBUG_BROKEN_CONTRACTION.containsMatchIn(clean)) return true
    val guards = EntityQueryGuards
    if (guards.looksNonEnglish(clean)) return true
    if (guards.isMixedScript(clean)) return true
    if (guards.hasNonLatinScript(clean)) return true
    if (guards.isTestOrCodeJunk(clean)) return true
    if (guards.isNsfwQuery(clean)) return true
    if (guards.isAcademicQuery(clean)) return true
    if (guards.isGenericHomographName(clean)) return true
    val fullTopic = FallbackQueryPolicy.longestTopicPrefix(clean)
    val firstToken = EntityTextPolicy.normalizeName(clean).substringBefore(' ')
    if (fullTopic == null && firstToken in guards.GENERIC_HOMOGRAPH_WORDS) return true
    if (fullTopic != null) {
        val candidateSuffix = clean.removePrefix(fullTopic.first).trim()
        if (candidateSuffix.isNotEmpty() && !guards.isGenericHomographName(fullTopic.first) &&
            !TopicSuffixPolicy.isSuffixAllowed(fullTopic.second, fullTopic.first, candidateSuffix)
        ) {
            return true
        }
    }
    val modifier = TopicSuffixPolicy.weirdModifierOf(clean) ?: return false
    if (fullTopic != null && fullTopic.first.startsWith("$modifier ")) return false
    val rest = clean.removePrefix(modifier).trim()
    if (rest.isEmpty()) return false
    return FallbackQueryPolicy.isKnownTopicOrSuffix(rest)
}

fun TopicSuffixPolicy.audit(query: String): QueryAudit {
    val clean = query.trim().lowercase().replace(DEBUG_WHITESPACE, " ")
    if (clean.isEmpty()) return QueryAudit(query = query)
    debugAuditCache[clean]?.let { cached ->
        return if (cached.query == query) cached else cached.copy(query = query)
    }
    val computed = auditUncachedImpl(query, clean)
    if (debugAuditCache.size < DEBUG_MAX_CACHE) debugAuditCache.putIfAbsent(clean, computed)
    return computed
}

private fun auditUncachedImpl(query: String, clean: String): QueryAudit {
    val modifier = TopicSuffixPolicy.weirdModifierOf(clean)
    val fullTopic = FallbackQueryPolicy.longestTopicPrefix(clean)
    if (fullTopic != null && (modifier == null || fullTopic.first.startsWith("$modifier "))) {
        val topic = fullTopic.first
        val category = fullTopic.second
        val suffix = clean.removePrefix(topic).trim()
        return QueryAudit(
            query = query,
            topic = topic,
            category = category,
            suffix = suffix,
            weird = false,
            coherent = suffix.isEmpty() || TopicSuffixPolicy.isSuffixAllowed(category, topic, suffix),
        )
    }
    if (modifier != null) {
        val base = clean.removePrefix(modifier).trim()
        val matchedTopic = FallbackQueryPolicy.longestTopicPrefix(base)
        if (matchedTopic != null) {
            val topic = matchedTopic.first
            val category = matchedTopic.second
            val suffix = base.removePrefix(topic).trim()
            return QueryAudit(
                query = query,
                topic = topic,
                category = category,
                suffix = suffix,
                weird = TopicSuffixPolicy.isWeirdQuery(clean),
                coherent = suffix.isEmpty() || TopicSuffixPolicy.isSuffixAllowed(category, topic, suffix),
            )
        }
    }
    val suffix = DEBUG_ALL_SUFFIXES.firstOrNull { clean == it || clean.endsWith(" $it") }.orEmpty()
    return QueryAudit(
        query = query,
        topic = "",
        category = "",
        suffix = suffix,
        weird = TopicSuffixPolicy.isWeirdQuery(clean),
        coherent = suffix.isEmpty() || suffix in DEBUG_ALL_SUFFIXES,
    )
}
