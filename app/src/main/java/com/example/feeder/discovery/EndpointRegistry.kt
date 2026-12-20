package com.example.feeder.discovery

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Runtime persistence for dynamic public instance lists (dedicated
 * `endpoint_registry` SharedPreferences, never a StorageIntegrity document)
 * plus debug-overlay endpoint status lines.
 */
object EndpointRegistry {
    const val PREFS_NAME = "endpoint_registry"
    private const val KEY_LAST_ATTEMPT = "last_attempt"
    private const val KEY_ENABLED_FLAGS = "enabled_flags"
    private val json = Json { ignoreUnknownKeys = true }

    private const val INVIDIOUS_INSTANCES_URL =
        "https://api.invidious.io/instances.json?sort_by=type,api,health"
    private const val PIPED_INSTANCES_URL =
        "https://raw.githubusercontent.com/TeamPiped/documentation/main/content/docs/public-instances/index.md"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadDynamic(
        context: Context,
        platform: String,
        capability: EndpointRegistryPolicy.Capability,
    ): EndpointRegistryPolicy.DynamicListState {
        val store = prefs(context)
        val key = "${platform.lowercase()}_${capability.name.lowercase()}"
        val at = store.getLong("at_$key", 0L)
        val urls = store.getString("urls_$key", null)?.let { raw ->
            runCatching { json.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())
        }.orEmpty()
        if (urls.isEmpty()) return EndpointRegistryPolicy.DynamicListState(lastRefreshAt = at)
        return EndpointRegistryPolicy.mergeDynamicList(
            previous = EndpointRegistryPolicy.DynamicListState(),
            platform = platform,
            capability = capability,
            dynamicUrls = urls,
            nowMs = at,
            force = true,
        )
    }

    private fun saveDynamic(
        context: Context,
        platform: String,
        capability: EndpointRegistryPolicy.Capability,
        urls: List<String>,
        now: Long,
    ) {
        val key = "${platform.lowercase()}_${capability.name.lowercase()}"
        prefs(context).edit()
            .putLong("at_$key", now)
            .putString("urls_$key", json.encodeToString(urls))
            .apply()
    }

    /**
     * Refresh dynamic lists at most once per 24h (unless [force]) with short
     * bounded timeouts. Empty/failed answers never overwrite working seeds.
     */
    suspend fun refreshIfStale(
        context: Context,
        force: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        val store = prefs(context)
        val lastAttempt = store.getLong(KEY_LAST_ATTEMPT, 0L)
        if (!force && lastAttempt > 0 &&
            now - lastAttempt < EndpointRegistryPolicy.DYNAMIC_TTL_MS
        ) {
            return@withContext
        }
        val invidious = runCatching {
            EndpointRegistryPolicy.parseInvidiousInstances(
                httpGetString(
                    url = INVIDIOUS_INSTANCES_URL,
                    accept = "application/json",
                    connectTimeoutMs = 4_000,
                    readTimeoutMs = 6_000,
                ),
            )
        }.getOrDefault(emptyList())
        if (invidious.isNotEmpty()) {
            saveDynamic(
                context,
                "YOUTUBE",
                EndpointRegistryPolicy.Capability.SEARCH,
                invidious,
                now,
            )
        }
        val piped = runCatching {
            EndpointRegistryPolicy.parsePipedInstances(
                httpGetString(
                    url = PIPED_INSTANCES_URL,
                    accept = "application/json, text/plain",
                    connectTimeoutMs = 4_000,
                    readTimeoutMs = 6_000,
                ),
            )
        }.getOrDefault(emptyList())
        if (piped.isNotEmpty()) {
            // Merge under the YouTube SEARCH key only if Invidious refresh
            // failed; otherwise keep the invidious dynamic list primary.
            if (invidious.isEmpty()) {
                saveDynamic(
                    context,
                    "YOUTUBE",
                    EndpointRegistryPolicy.Capability.SEARCH,
                    piped,
                    now,
                )
            }
        }
        store.edit().putLong(KEY_LAST_ATTEMPT, now).apply()
    }

    /** Runtime backup feature flags (dev-only feature testing, default off). */
    fun enabledFeatureFlags(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_ENABLED_FLAGS, emptySet()).orEmpty().toSet()

    fun featureFlagState(context: Context): Map<String, Boolean> {
        val enabled = enabledFeatureFlags(context)
        return EndpointRegistryPolicy.allFeatureFlags().associateWith { it in enabled }
    }

    fun setFeatureFlag(context: Context, flag: String, enabled: Boolean) {
        if (flag !in EndpointRegistryPolicy.allFeatureFlags()) return
        val current = enabledFeatureFlags(context).toMutableSet()
        if (enabled) current += flag else current -= flag
        prefs(context).edit().putStringSet(KEY_ENABLED_FLAGS, current).apply()
    }

    /** Dev overlay helper: enable all experimental flags, or clear them all. */
    fun toggleExperimentalFlags(context: Context): Boolean {
        val current = enabledFeatureFlags(context)
        val next = if (current.isEmpty()) {
            EndpointRegistryPolicy.allFeatureFlags().toSet()
        } else {
            emptySet()
        }
        prefs(context).edit().putStringSet(KEY_ENABLED_FLAGS, next).apply()
        return next.isNotEmpty()
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().commit()
    }

    /** Debug-only endpoint state/last result/latency/fallback list. */
    fun overlayLines(context: Context, now: Long = System.currentTimeMillis()): List<String> {
        val lines = ArrayList<String>()
        val cooldowns = PlatformCooldowns(context)
        val lastAttempt = prefs(context).getLong(KEY_LAST_ATTEMPT, 0L)
        lines += "endpoint registry · refreshed=${if (lastAttempt > 0) "yes" else "seeds"}"
        for (source in SourceWeightPolicy.SOURCES) {
            val dynamic = if (source == "YOUTUBE") {
                loadDynamic(
                    context,
                    source,
                    EndpointRegistryPolicy.Capability.SEARCH,
                ).endpoints.size
            } else {
                0
            }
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
            lines += "  $source ready=$ready/${endpoints.size} dyn=$dynamic $summary"
            val resolver = if (source == "X") {
                cooldowns.standaloneEndpoint(
                    "X",
                    EndpointBudgetPolicy.X_RESOLVER,
                    EndpointBudgetPolicy.COOLDOWN_SEARCH,
                )
            } else {
                null
            }
            if (resolver != null) {
                val cool = (resolver.cooldownMs - (now - resolver.lastUsedAt)).coerceAtLeast(0)
                lines += "  X resolver fxtwitter=" +
                    (if (cool > 0) "${(cool + 999) / 1000}s" else "ready") +
                    "/f${resolver.consecutiveFailures}"
            }
        }
        val flags = featureFlagState(context)
        if (flags.isNotEmpty()) {
            lines += "  flags " + flags.entries.joinToString(" ") {
                "${it.key.removePrefix("endpoint_")}=${if (it.value) "on" else "off"}"
            }
        }
        return lines
    }
}
