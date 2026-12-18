package com.example.feeder.discovery

import kotlin.math.roundToInt

/**
 * Phase 3.5c - the text the Query Lab shows.
 *
 * Pure formatting so the inspection screen is trivial and testable: the
 * weighted query list with its reason, plus the mix shares and reason counts.
 * If it does not show up here, it did not happen.
 */
object QueryLabReport {

    data class Report(
        val total: Int,
        val menuShare: Double,
        val chaosShare: Double,
        val byReason: Map<String, Int>,
        val lines: List<String>,
        val text: String,
    )

    fun of(
        mix: QueryMixPolicy.Mix,
        limit: Int = 40,
    ): Report {
        val bounded = limit.coerceAtLeast(0)
        val byReason = mix.queries.groupingBy { it.reason }.eachCount()
        val rows = mix.queries
            .sortedWith(compareByDescending<QueryMixPolicy.Query> { it.weight }.thenBy { it.text })
            .take(bounded)
        val lines = ArrayList<String>()
        lines += "menu ${percent(mix.menuShare)} · chaos ${percent(mix.chaosShare)} · " +
            "total ${mix.queries.size} · " +
            byReason.entries.sortedBy { it.key }.joinToString(" ") { "${it.key} ${it.value}" }
        for (q in rows) {
            lines += "${q.reason.padEnd(8)} ${percent(q.weight).padStart(4)}  ${q.text}"
        }
        if (mix.queries.size > rows.size) {
            lines += "... ${mix.queries.size - rows.size} more"
        }
        return Report(
            total = mix.queries.size,
            menuShare = mix.menuShare,
            chaosShare = mix.chaosShare,
            byReason = byReason,
            lines = lines,
            text = lines.joinToString("\n"),
        )
    }

    private fun percent(value: Double): String =
        "${(if (value.isFinite()) value.coerceIn(0.0, 1.0) else 0.0).times(100).roundToInt()}%"
}
