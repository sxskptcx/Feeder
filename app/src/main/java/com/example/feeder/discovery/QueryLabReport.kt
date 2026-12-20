package com.example.feeder.discovery

import com.example.feeder.language.LanguagePolicy
import kotlin.math.roundToInt

/**
 * Phase 3.5c - the text the Query Lab shows.
 *
 * Pure formatting so the inspection screen is trivial and testable: the
 * weighted query list with its reason, the language filter drop count, and
 * the routing truth (per-platform slices with weights, strict mode and caps).
 * If it does not show up here, it did not happen.
 */
object QueryLabReport {

    data class Report(
        val total: Int,
        val menuShare: Double,
        val aiShare: Double,
        val byReason: Map<String, Int>,
        val languageDropped: Int = 0,
        val lines: List<String>,
        val text: String,
    )

    fun of(
        mix: QueryMixPolicy.Mix,
        limit: Int = 40,
        routing: SourceQueryRouter.Plan? = null,
        allowedLanguages: Collection<String> = emptyList(),
    ): Report {
        val bounded = limit.coerceAtLeast(0)
        val byReason = mix.queries.groupingBy { it.reason }.eachCount()
        val rows = mix.queries
            .sortedWith(compareByDescending<QueryMixPolicy.Query> { it.weight }.thenBy { it.text })
            .take(bounded)
        val languageDropped = if (allowedLanguages.isEmpty()) {
            0
        } else {
            mix.queries.count { !LanguagePolicy.allowsText(it.text, allowedLanguages) }
        }
        val lines = ArrayList<String>()
        lines += "menu ${percent(mix.menuShare)} · ai ${percent(mix.aiShare)} · " +
            "total ${mix.queries.size} · " +
            byReason.entries.sortedBy { it.key }.joinToString(" ") { "${it.key} ${it.value}" }
        if (routing != null || allowedLanguages.isNotEmpty()) {
            val languageLabel = if (allowedLanguages.isEmpty()) {
                "all"
            } else {
                allowedLanguages.joinToString(",")
            }
            lines += "languages $languageLabel · dropped $languageDropped by language"
        }
        for (q in rows) {
            lines += "${q.reason.padEnd(8)} ${percent(q.weight).padStart(4)}  ${q.text}"
        }
        if (mix.queries.size > rows.size) {
            lines += "... ${mix.queries.size - rows.size} more"
        }
        if (routing != null) {
            lines += "routing placed ${routing.total} · dropped ${routing.dropped} over cap · " +
                "strict ${routing.strictSource ?: "none"}"
            for (source in SourceWeightPolicy.SOURCES) {
                val routed = routing.routes[source].orEmpty()
                lines += "${source.padEnd(10)} ${routed.size.toString().padStart(3)}  " +
                    routed.take(2).joinToString(" | ") { q ->
                        "${q.text} (${percent(q.weight)} ${q.reason})"
                    }.ifEmpty { "-" }
            }
        }
        return Report(
            total = mix.queries.size,
            menuShare = mix.menuShare,
            aiShare = mix.aiShare,
            byReason = byReason,
            languageDropped = languageDropped,
            lines = lines,
            text = lines.joinToString("\n"),
        )
    }

    private fun percent(value: Double): String =
        "${(if (value.isFinite()) value.coerceIn(0.0, 1.0) else 0.0).times(100).roundToInt()}%"
}
