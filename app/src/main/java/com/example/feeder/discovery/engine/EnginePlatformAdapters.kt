package com.example.feeder.discovery.engine

import com.example.feeder.discovery.DiscoveryTelemetrySink
import com.example.feeder.discovery.EndpointBudgetPolicy
import com.example.feeder.discovery.FetchBudgetPolicy
import com.example.feeder.discovery.PlatformFetchers
import com.example.feeder.discovery.QueryMixPolicy
import com.example.feeder.discovery.SourceFetchPlanPolicy
import com.example.feeder.storage.FeedItem

/**
 * Thin, explicit adapters that feed engine queries into the hardened
 * platform fetchers (YouTube InnerTube, Instagram authenticated WebView, X).
 * Each adapter returns items tagged with the wire query; the worker performs
 * the unified filter/dedupe/stage funnel in one place.
 */
object EnginePlatformAdapters {

    fun toSyntheticQueries(queries: List<EngineQuery>): List<QueryMixPolicy.Query> =
        queries.map { q ->
            QueryMixPolicy.Query(
                text = q.text,
                weight = 1.0,
                reason = QueryMixPolicy.REASON_MENU,
                menuItem = q.menuItemLabel,
                itemWeight = 1.0,
            )
        }

    fun syntheticPlan(
        source: String,
        limit: Int,
        engineQueries: List<EngineQuery>,
        dials: SourceFetchPlanPolicy.FetchDials,
        round: Int,
    ): SourceFetchPlanPolicy.SourceFetchPlan {
        val sourceUpper = source.uppercase()
        val popularity = dials.popularityMix
        val sort = when (sourceUpper) {
            "YOUTUBE" -> when ((round - 1) % 3) {
                1 -> SourceFetchPlanPolicy.sortFor(popularity)
                2 -> "view_count"
                else -> "upload_date"
            }
            else -> SourceFetchPlanPolicy.sortFor(popularity)
        }
        val hl = dials.allowedLanguages.firstOrNull()?.substringBefore('-')?.lowercase() ?: "en"
        val uploadDate = SourceFetchPlanPolicy.youtubeUploadDateToken(dials.timeRange)
        val params = LinkedHashMap<String, String>()
        params["hl"] = hl
        params["gl"] = if (hl == "en") "US" else hl.uppercase()
        params["mkt"] = "$hl-${if (hl == "en") "US" else hl.uppercase()}"
        params["sort"] = sort
        uploadDate?.let { params["uploadDate"] = it }
        params["duration"] = SourceFetchPlanPolicy.durationFor(dials.formatMix)
        val overFetch = (limit * 3).coerceIn(limit, 120)
        return SourceFetchPlanPolicy.SourceFetchPlan(
            source = sourceUpper,
            quota = limit.coerceAtLeast(1),
            overFetchTarget = overFetch,
            requestCap = SourceFetchPlanPolicy.capabilitiesFor(sourceUpper).requestCap,
            deadlineMs = FetchBudgetPolicy.sourceDeadlineMs(sourceUpper),
            queries = toSyntheticQueries(engineQueries),
            params = params,
            queryModifiersApplied = false,
            reasonCounts = mapOf(QueryMixPolicy.REASON_MENU to engineQueries.size),
            cutoffEpochMs = dials.timeRangeCutoffMs,
            targetQuota = limit.coerceAtLeast(1),
            shortfallExpanded = false,
        )
    }

    suspend fun fetchYouTube(
        queries: List<EngineQuery>,
        limit: Int,
        dials: SourceFetchPlanPolicy.FetchDials,
        round: Int,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
        funnel: FunnelBuilder,
    ): List<FeedItem> {
        if (queries.isEmpty() || limit <= 0) return emptyList()
        val plan = syntheticPlan("YOUTUBE", limit, queries, dials, round)
        val items = PlatformFetchers.fetchYouTube(
            limit = plan.overFetchTarget,
            queries = plan.queries,
            telemetry = telemetry,
            popularityMix = dials.popularityMix,
            plan = plan,
            endpointIds = listOf(EndpointBudgetPolicy.YT_INNERTUBE),
            deadlineAtMs = deadlineAtMs,
        )
        funnel.extra("yt_sort", plan.params["sort"].orEmpty())
        funnel.extra("yt_upload", plan.params["uploadDate"].orEmpty())
        funnel.extra("yt_duration", plan.params["duration"].orEmpty())
        return items
    }

    suspend fun fetchInstagram(
        queries: List<EngineQuery>,
        limit: Int,
        dials: SourceFetchPlanPolicy.FetchDials,
        round: Int,
        deadlineAtMs: Long?,
        telemetry: DiscoveryTelemetrySink,
        funnel: FunnelBuilder,
    ): List<FeedItem> {
        if (queries.isEmpty() || limit <= 0) return emptyList()
        val plan = syntheticPlan("INSTAGRAM", limit, queries, dials, round)
        return PlatformFetchers.fetchInstagram(
            limit = plan.overFetchTarget,
            queries = plan.queries,
            telemetry = telemetry,
            plan = plan,
            endpointIds = emptyList(),
            deadlineAtMs = deadlineAtMs,
        )
    }
}
