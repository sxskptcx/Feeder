package com.example.feeder.discovery

import android.content.Context

/**
 * Debug-overlay view of live discovery endpoint health.
 *
 * Reads directly from [PlatformCooldowns] and [EndpointBudgetPolicy.DEFAULT_POOLS]
 * so there is a single source of truth for endpoints and their cooldown state.
 */
object EndpointRegistry {

    /** Reset all endpoint cooldowns/failure counters (used by debug overlay). */
    fun resetAll(context: Context) {
        val cooldowns = PlatformCooldowns(context)
        for (source in SourceWeightPolicy.SOURCES) {
            cooldowns.reset(source)
        }
    }

    /** Debug-only endpoint state lines matching the real fetcher pools. */
    fun overlayLines(context: Context, now: Long = System.currentTimeMillis()): List<String> {
        val lines = ArrayList<String>()
        val cooldowns = PlatformCooldowns(context)
        lines += "endpoints (live query-only pools)"
        for (source in SourceWeightPolicy.SOURCES) {
            val endpoints = cooldowns.endpoints(source)
            val ready = endpoints.count { !it.disabled && now - it.lastUsedAt >= it.cooldownMs }
            val summary = endpoints.joinToString(" ") { ep ->
                val cool = (ep.cooldownMs - (now - ep.lastUsedAt)).coerceAtLeast(0)
                val state = when {
                    ep.disabled -> "off"
                    cool > 0 -> "${(cool + 999) / 1000}s"
                    else -> "ready"
                }
                "${ep.id}=$state/f${ep.consecutiveFailures}"
            }
            lines += "  $source ready=$ready/${endpoints.size} $summary"
            if (source == "X") {
                val resolver = cooldowns.standaloneEndpoint(
                    "X",
                    EndpointBudgetPolicy.X_RESOLVER,
                    EndpointBudgetPolicy.COOLDOWN_SEARCH,
                )
                val cool = (resolver.cooldownMs - (now - resolver.lastUsedAt)).coerceAtLeast(0)
                lines += "  X resolver fxtwitter=" +
                    (if (cool > 0) "${(cool + 999) / 1000}s" else "ready") +
                    "/f${resolver.consecutiveFailures}"
            }
        }
        return lines
    }
}
