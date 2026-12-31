package com.example.feeder.discovery

/**
 * Legacy weighted-query router wire types.
 *
 * Only [MAX_PER_SOURCE] is used by live platform fetchers; the legacy route()
 * planner lives in the debug source set for Query Lab / benchmark tests.
 */
object SourceQueryRouter {

    const val MAX_PER_SOURCE: Int = 31

    data class Plan(
        val routes: Map<String, List<QueryMixPolicy.Query>>,
        val strictSource: String?,
        /** Queries that did not fit under the per-source cap. */
        val dropped: Int,
    ) {
        val total: Int get() = routes.values.sumOf { it.size }
    }
}
