package com.example.feeder.discovery

import com.example.feeder.graph.EntitySamplingPath
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Pure formatting/runner for Query Lab's Before/After graph-pool comparison.
 *
 * Deterministic for a fixed seed: runs the same menu/dials once with
 * `graphPool = null` (Before) and once with the supplied pool (After), routes
 * both through [SourceQueryRouter], and renders compact metrics + provenance.
 */
object QueryLabComparison {

    data class Result(
        val before: QueryMixPolicy.Mix,
        val after: QueryMixPolicy.Mix,
        val beforeRouting: SourceQueryRouter.Plan,
        val afterRouting: SourceQueryRouter.Plan,
        val text: String,
    )

    fun compare(
        menu: List<QueryMixPolicy.MenuSeed>,
        comfort: Double,
        formatMix: Double,
        blacklist: Collection<String>,
        popularityMix: Double,
        seed: Int,
        graphPool: GraphQueryPool?,
        sourceWeights: Map<String, Double> = SourceWeightPolicy.BALANCED,
    ): Result {
        val before = QueryMixPolicy.mix(
            menu = menu,
            comfort = comfort,
            formatMix = formatMix,
            blacklist = blacklist,
            count = QueryMixPolicy.MAX_QUERIES,
            random = Random(seed),
            popularityMix = popularityMix,
            graphPool = null,
        )
        val after = QueryMixPolicy.mix(
            menu = menu,
            comfort = comfort,
            formatMix = formatMix,
            blacklist = blacklist,
            count = QueryMixPolicy.MAX_QUERIES,
            random = Random(seed),
            popularityMix = popularityMix,
            graphPool = graphPool,
        )
        val beforeRouting = SourceQueryRouter.route(
            queries = before.queries,
            weights = sourceWeights,
            available = SourceWeightPolicy.SOURCES.toSet(),
            maxPerSource = SourceQueryRouter.MAX_PER_SOURCE,
            random = Random(seed + 17),
        )
        val afterRouting = SourceQueryRouter.route(
            queries = after.queries,
            weights = sourceWeights,
            available = SourceWeightPolicy.SOURCES.toSet(),
            maxPerSource = SourceQueryRouter.MAX_PER_SOURCE,
            random = Random(seed + 17),
        )
        val lines = ArrayList<String>()
        lines += "Before: ${summaryLine(before)}"
        lines += "After:  ${summaryLine(after)}"
        val summary = GraphQuerySummary.from(
            mix = after,
            pool = graphPool,
            elapsedMs = graphPool?.elapsedMs ?: 0L,
        )
        val paths = listOf(
            EntitySamplingPath.SEED,
            EntitySamplingPath.HOP1,
            EntitySamplingPath.HOP2,
            EntitySamplingPath.BUCKET_FALLBACK,
        ).joinToString(",") { path -> "$path=${summary.samplingPathCounts[path] ?: 0}" }
        val hops = (0..2).joinToString(",") { depth ->
            "$depth=${summary.hopDepthCounts[depth] ?: 0}"
        }
        val relaxation = summary.relaxationStepsUsed.joinToString(",").ifEmpty { "-" }
        val fallbackReason = graphPool?.fallbackReason.orEmpty()
        lines += "Graph: graph=${summary.graphCount} fallback=${summary.fallbackCount}" +
            " menu=${summary.menuCount} seedCount=${summary.seedCount}" +
            " paths=$paths hops=$hops domains=${summary.distinctDomains}" +
            " relaxation=$relaxation elapsedMs=${graphPool?.elapsedMs ?: 0L}" +
            (if (fallbackReason.isNotBlank()) " fallbackReason=$fallbackReason" else "")
        lines += "Routing before=${beforeRouting.total} after=${afterRouting.total}" +
            " dropped=${afterRouting.dropped}" +
            " platforms=" + SourceWeightPolicy.SOURCES.joinToString(" ") { source ->
                "$source=${afterRouting.routes[source].orEmpty().size}"
            }
        val samples = (after.queries.filter { it.reason == QueryMixPolicy.REASON_GRAPH } +
            after.queries.filter { it.reason != QueryMixPolicy.REASON_GRAPH }).take(8)
        if (samples.isNotEmpty()) {
            lines += "After samples:"
            for (query in samples) {
                val provenance = query.provenance
                val suffix = if (provenance.source == QueryMixPolicy.QueryProvenance.GRAPH) {
                    " [${provenance.samplingPath}/hop${provenance.hopDepth}/${provenance.domain}]"
                } else {
                    ""
                }
                lines += "  ${query.reason.padEnd(8)} ${percent(query.weight).padStart(4)}  " +
                    "${query.text}$suffix"
            }
        }
        return Result(
            before = before,
            after = after,
            beforeRouting = beforeRouting,
            afterRouting = afterRouting,
            text = lines.joinToString("\n"),
        )
    }

    private fun summaryLine(mix: QueryMixPolicy.Mix): String {
        val total = mix.queries.size
        val distinct = mix.queries.map { it.text.lowercase() }.distinct().size
        val plausible = mix.queries.count { QueryMixPolicy.isPlausibleQuery(it.text) }
        val keyword24 = mix.queries.count {
            QueryMixPolicy.isKeywordQuery(it.text) &&
                it.text.split(' ').count { word -> word.isNotBlank() } in 2..4
        }
        val graph = mix.queries.count { it.reason == QueryMixPolicy.REASON_GRAPH }
        val fallback = mix.queries.count { it.reason == QueryMixPolicy.REASON_FALLBACK }
        val menu = mix.queries.count { it.reason == QueryMixPolicy.REASON_MENU }
        return "$total queries · distinct ${percent(distinct.toDouble() / total.coerceAtLeast(1))}" +
            " · plausible ${percent(plausible.toDouble() / total.coerceAtLeast(1))}" +
            " · 2-4 valid ${percent(keyword24.toDouble() / total.coerceAtLeast(1))}" +
            " · graph $graph fallback $fallback menu $menu"
    }

    private fun percent(value: Double): String =
        "${(if (value.isFinite()) value.coerceIn(0.0, 1.0) else 0.0).times(100).roundToInt()}%"
}
