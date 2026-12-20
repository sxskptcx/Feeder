package com.example.feeder.discovery

import com.example.feeder.language.LanguagePolicy
import kotlin.random.Random

/**
 * Pure-JVM per-source fetch plan: stratified query selection, platform
 * capability/dial parameter mapping, request caps, over-fetch and deadline.
 *
 * A source receives only a slice of the routed mix, but its slice must keep
 * the global menu/free composition (comfort share by count, split by menu item
 * Frequency weight). Dial values are mapped to request parameters where the
 * platform supports them, and to query modifiers only where no parameter
 * exists.
 */
object SourceFetchPlanPolicy {

    /** What a platform endpoint can express as request parameters. */
    data class EndpointCapabilities(
        val supportsDurationParam: Boolean = false,
        val supportsSortParam: Boolean = false,
        val supportsLanguageParam: Boolean = false,
        val requestCap: Int = 8,
        val overFetchFactor: Int = 3,
        val deadlineMs: Long = FetchBudgetPolicy.SOURCE_DEADLINE_MS,
    )

    data class FetchDials(
        val formatMix: Double = 0.5,
        val popularityMix: Double = 0.5,
        val allowedLanguages: List<String> = emptyList(),
    )

    data class SourceFetchPlan(
        val source: String,
        val quota: Int,
        /** How many candidates to attempt (quota * over-fetch factor). */
        val overFetchTarget: Int,
        val requestCap: Int,
        val deadlineMs: Long,
        val queries: List<QueryMixPolicy.Query>,
        /** Deterministic platform request params (duration, sort, hl, ...). */
        val params: Map<String, String>,
        /** True when dial modifiers were appended to query text. */
        val queryModifiersApplied: Boolean,
        /** Selected query count per reason before modifiers. */
        val reasonCounts: Map<String, Int>,
    )

    private const val MAX_OVERFETCH = 180

    fun capabilitiesFor(source: String): EndpointCapabilities = when (source.uppercase()) {
        "YOUTUBE" -> EndpointCapabilities(
            supportsDurationParam = true,
            supportsSortParam = true,
            supportsLanguageParam = true,
            requestCap = 10,
            overFetchFactor = 4,
            deadlineMs = FetchBudgetPolicy.sourceDeadlineMs("YOUTUBE"),
        )
        "REDDIT" -> EndpointCapabilities(
            requestCap = 12,
            overFetchFactor = 4,
            deadlineMs = FetchBudgetPolicy.sourceDeadlineMs("REDDIT"),
        )
        "X" -> EndpointCapabilities(
            requestCap = 12,
            overFetchFactor = 4,
            deadlineMs = FetchBudgetPolicy.sourceDeadlineMs("X"),
        )
        "INSTAGRAM" -> EndpointCapabilities(
            supportsLanguageParam = true,
            requestCap = 10,
            overFetchFactor = 5,
            deadlineMs = FetchBudgetPolicy.sourceDeadlineMs("INSTAGRAM"),
        )
        "TIKTOK" -> EndpointCapabilities(
            requestCap = 6,
            overFetchFactor = 4,
            deadlineMs = FetchBudgetPolicy.sourceDeadlineMs("TIKTOK"),
        )
        else -> EndpointCapabilities(
            requestCap = 6,
            overFetchFactor = 3,
            deadlineMs = FetchBudgetPolicy.sourceDeadlineMs(source),
        )
    }

    /** Deterministic YouTube/Invidious duration filter from the format dial. */
    fun durationFor(formatMix: Double): String = when {
        !formatMix.isFinite() -> "medium"
        formatMix <= 0.35 -> "short"
        formatMix >= 0.65 -> "long"
        else -> "medium"
    }

    /** Deterministic sort/ordering from the popularity dial. */
    fun sortFor(popularityMix: Double): String = when {
        !popularityMix.isFinite() -> "relevance"
        popularityMix >= 0.65 -> "view_count"
        popularityMix <= 0.35 -> "upload_date"
        else -> "relevance"
    }

    /**
     * Language hint from the first allowed language. Empty when all languages
     * are allowed (no restriction).
     */
    fun languageHintFor(allowedLanguages: Collection<String>): String? =
        allowedLanguages.asSequence()
            .map { it.trim().lowercase() }
            .firstOrNull { it.isNotEmpty() }

    fun plan(
        source: String,
        quota: Int,
        queries: List<QueryMixPolicy.Query>,
        dials: FetchDials = FetchDials(),
        capabilities: EndpointCapabilities = capabilitiesFor(source),
        random: Random = Random(0),
    ): SourceFetchPlan {
        val safeQuota = quota.coerceAtLeast(0)
        val format = if (dials.formatMix.isFinite()) dials.formatMix.coerceIn(0.0, 1.0) else 0.5
        val popularity = if (dials.popularityMix.isFinite()) {
            dials.popularityMix.coerceIn(0.0, 1.0)
        } else {
            0.5
        }
        val allowed = dials.allowedLanguages
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }

        // Insert-time language filter mirrored at query selection: confidently
        // off-language queries are never sent; unknown/proper nouns pass.
        val eligible = queries.filter { query ->
            query.text.isNotBlank() &&
                (allowed.isEmpty() || LanguagePolicy.allowsText(query.text, allowed))
        }
        val queryCount = minOf(
            capabilities.requestCap.coerceAtLeast(0),
            maxOf(1, safeQuota),
        )
        val selected = if (safeQuota <= 0 || queryCount <= 0 || eligible.isEmpty()) {
            emptyList()
        } else {
            QuerySamplingPolicy.sampleStratified(eligible, queryCount, random)
        }
        val params = LinkedHashMap<String, String>()
        if (capabilities.supportsDurationParam) {
            params["duration"] = durationFor(format)
        }
        if (capabilities.supportsSortParam) {
            params["sort"] = sortFor(popularity)
        }
        if (capabilities.supportsLanguageParam) {
            languageHintFor(allowed)?.let { params["hl"] = it }
        }
        val needsFormatModifier = !capabilities.supportsDurationParam &&
            (format <= 0.35 || format >= 0.65)
        val needsPopularityModifier = !capabilities.supportsSortParam &&
            (popularity <= 0.35 || popularity >= 0.65)
        val formatModifier = if (format <= 0.35) "shorts" else "documentary"
        val popularityModifier = if (popularity >= 0.65) "popular" else "niche"
        val plannedQueries = if (selected.isEmpty()) {
            emptyList()
        } else if (!needsFormatModifier && !needsPopularityModifier) {
            selected
        } else {
            val seen = HashSet<String>()
            selected.mapNotNull { query ->
                val lower = query.text.lowercase()
                val addFormat = needsFormatModifier && !lower.contains(formatModifier)
                val addPopularity = needsPopularityModifier && !lower.contains(popularityModifier)
                val text = buildString {
                    append(query.text)
                    if (addFormat) append(' ').append(formatModifier)
                    if (addPopularity) append(' ').append(popularityModifier)
                }.take(QueryMixPolicy.MAX_QUERY_CHARS).trim()
                if (seen.add(text.lowercase())) query.copy(text = text) else null
            }.let { modified ->
                if (modified.size < selected.size) {
                    // Keep the original query texts for any collisions so the
                    // stratified count and variety are not reduced.
                    val present = modified.mapTo(HashSet()) { it.text.lowercase() }
                    modified + selected.filter { it.text.lowercase() !in present }
                } else {
                    modified
                }
            }.distinctBy { it.text.lowercase() }.take(selected.size)
        }
        val overFetch = (safeQuota.toLong() * capabilities.overFetchFactor.coerceAtLeast(1))
            .coerceAtMost(MAX_OVERFETCH.toLong())
            .toInt()
        return SourceFetchPlan(
            source = source.uppercase(),
            quota = safeQuota,
            overFetchTarget = overFetch,
            requestCap = capabilities.requestCap,
            deadlineMs = capabilities.deadlineMs.coerceIn(1_000L, FetchBudgetPolicy.HARD_DEADLINE_MS),
            queries = plannedQueries,
            params = params,
            queryModifiersApplied = plannedQueries != selected &&
                (needsFormatModifier || needsPopularityModifier),
            reasonCounts = QuerySamplingPolicy.reasonCounts(selected),
        )
    }
}
