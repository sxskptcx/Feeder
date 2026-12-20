package com.example.feeder.discovery

import kotlin.math.min

/**
 * Pure-JVM endpoint registry, capability routing, dynamic-list refresh rules
 * and circuit-breaker health. Every endpoint descriptor declares what it is
 * allowed to do (SEARCH/RESOLVE/METADATA/DISPLAY_EMBED), so display-only or
 * keyed surfaces can never be selected for discovery by accident.
 */
object EndpointRegistryPolicy {

    enum class Capability { SEARCH, RESOLVE, METADATA, DISPLAY_EMBED }

    enum class SourceOfList { BUNDLED, DYNAMIC }

    enum class CircuitState { CLOSED, HALF_OPEN, OPEN }

    enum class EndpointKind {
        INVIDIOUS_SEARCH,
        PIPED_SEARCH,
        PIPED_NEXTPAGE,
        ARCTIC_SHIFT_POSTS,
        ARCTIC_SHIFT_SUBREDDITS,
        FX_TWITTER_V1,
        FX_TWITTER_V2,
        VX_TWITTER,
        X_SYNDICATION,
        X_OEMBED,
        GOOGLE_NEWS_RSS,
        GOOGLE_NEWS_ARTICLE,
        GOOGLE_NEWS_RESPONSE,
        BING_HTML,
        DDG_HTML,
        BRAVE_HTML,
        INSTAGRAM_HTML,
        TIKTOK_EMBED,
        TIKTOK_EMBED_V2,
        TIKTOK_OEMBED,
        META_INSTAGRAM_OEMBED,
        INVIDIOUS_INSTANCES,
        PIPED_INSTANCES,
        YTDLP,
    }

    data class EndpointDescriptor(
        val id: String,
        val platform: String,
        val baseUrl: String,
        val capabilities: Set<Capability>,
        val requestShape: String,
        val connectTimeoutMs: Int = FetchBudgetPolicy.CONNECT_TIMEOUT_MS,
        val readTimeoutMs: Int = FetchBudgetPolicy.READ_TIMEOUT_MS,
        val sourceOfList: SourceOfList = SourceOfList.BUNDLED,
        val seed: Boolean = true,
        val priority: Int = 50,
        val featureFlag: String? = null,
        val kind: EndpointKind? = null,
    )

    data class DynamicListState(
        val lastRefreshAt: Long = 0L,
        val endpoints: List<EndpointDescriptor> = emptyList(),
    )

    data class HealthRecord(
        val endpointId: String,
        val successes: Int = 0,
        val failures: Int = 0,
        val empties: Int = 0,
        val consecutiveFailures: Int = 0,
        val cooldownUntil: Long = 0L,
        val lastErrorType: String? = null,
        val ewmaLatencyMs: Double = 0.0,
        val lastVerifiedAt: Long = 0L,
        val lastUsedAt: Long = 0L,
        val circuitOpenUntil: Long = 0L,
        val circuitOpenCount: Int = 0,
    ) {
        val successRate: Double
            get() {
                val total = successes + failures
                return if (total <= 0) 1.0 else successes.toDouble() / total
            }
    }

    const val DYNAMIC_TTL_MS: Long = 24L * 60L * 60L * 1000L
    const val CIRCUIT_FAILURE_THRESHOLD: Int = 3
    const val CIRCUIT_OPEN_MS: Long = 60_000L
    const val CIRCUIT_MAX_OPEN_MS: Long = 60L * 60L * 1000L
    const val MAX_DYNAMIC_ENDPOINTS: Int = 12
    const val DEFAULT_HEDGE_DELAY_MS: Long = 1_500L
    const val USER_AGENT_SUFFIX: String = "Feeder/0.1.0"

    /** Bundled seeds are always available as a fallback to dynamic lists. */
    val BUNDLED_ENDPOINTS: List<EndpointDescriptor> = buildList {
        DiscoverySources.INVIDIOUS_BASES.forEachIndexed { index, base ->
            add(
                EndpointDescriptor(
                    id = "invidious-${index + 1}",
                    platform = "YOUTUBE",
                    baseUrl = base,
                    capabilities = setOf(Capability.SEARCH),
                    requestShape = "GET /api/v1/search?q=&type=video&sort=&duration=&page=",
                    kind = EndpointKind.INVIDIOUS_SEARCH,
                    priority = 10,
                ),
            )
        }
        DiscoverySources.PIPED_BASES.forEachIndexed { index, base ->
            add(
                EndpointDescriptor(
                    id = "piped-${index + 1}",
                    platform = "YOUTUBE",
                    baseUrl = base,
                    capabilities = setOf(Capability.SEARCH),
                    requestShape = "GET /search?q=&filter=videos + /nextpage/search",
                    kind = EndpointKind.PIPED_SEARCH,
                    priority = 20,
                ),
            )
        }
        add(
            EndpointDescriptor(
                id = "arctic-shift",
                platform = "REDDIT",
                baseUrl = "https://arctic-shift.photon-reddit.com",
                capabilities = setOf(Capability.SEARCH, Capability.METADATA),
                requestShape = "GET /api/posts/search + /api/subreddits/search",
                kind = EndpointKind.ARCTIC_SHIFT_POSTS,
            ),
        )
        add(
            EndpointDescriptor(
                id = "pullpush",
                platform = "REDDIT",
                baseUrl = "https://api.pullpush.io",
                capabilities = setOf(Capability.SEARCH),
                requestShape = "GET /reddit/search/submission",
                priority = 99,
                featureFlag = "endpoint_pullpush",
                kind = EndpointKind.ARCTIC_SHIFT_POSTS,
            ),
        )
        listOf(
            EndpointBudgetPolicy.X_BING_NEWS to ("https://www.bing.com/news/search" to EndpointKind.BING_HTML),
            EndpointBudgetPolicy.X_GOOGLE_NEWS to ("https://news.google.com" to EndpointKind.GOOGLE_NEWS_RSS),
            EndpointBudgetPolicy.X_BRAVE_SEARCH to ("https://search.brave.com/search" to EndpointKind.BRAVE_HTML),
            EndpointBudgetPolicy.X_DDG_SEARCH to ("https://html.duckduckgo.com/html/" to EndpointKind.DDG_HTML),
            "mojeek" to ("https://www.mojeek.com/search" to EndpointKind.BING_HTML),
            "searxng" to ("https://searx.be/search" to EndpointKind.BING_HTML),
        ).forEachIndexed { index, (id, pair) ->
            add(
                EndpointDescriptor(
                    id = id,
                    platform = "X",
                    baseUrl = pair.first,
                    capabilities = setOf(Capability.SEARCH),
                    requestShape = "GET search HTML/RSS",
                    priority = if (index < 4) 10 + index else 80,
                    featureFlag = if (index >= 4) "endpoint_${id}" else null,
                    kind = pair.second,
                ),
            )
        }
        listOf(
            Triple(EndpointBudgetPolicy.X_RESOLVER, "https://api.fxtwitter.com", EndpointKind.FX_TWITTER_V2),
            Triple("vxtwitter", "https://api.vxtwitter.com", EndpointKind.VX_TWITTER),
            Triple("x-syndication", "https://cdn.syndication.twimg.com/tweet-result", EndpointKind.X_SYNDICATION),
            Triple("x-oembed", "https://publish.x.com/oembed", EndpointKind.X_OEMBED),
        ).forEach { (id, base, kind) ->
            add(
                EndpointDescriptor(
                    id = id,
                    platform = "X",
                    baseUrl = base,
                    capabilities = if (id == "x-oembed") {
                        setOf(Capability.METADATA, Capability.DISPLAY_EMBED)
                    } else {
                        setOf(Capability.RESOLVE, Capability.METADATA)
                    },
                    requestShape = "GET tweet status",
                    kind = kind,
                ),
            )
        }
        listOf(
            Triple("bing", "https://www.bing.com", EndpointKind.INSTAGRAM_HTML),
            Triple("ddg", "https://html.duckduckgo.com/html/", EndpointKind.DDG_HTML),
            Triple("brave", "https://search.brave.com/search", EndpointKind.BRAVE_HTML),
        ).forEach { (id, base, kind) ->
            add(
                EndpointDescriptor(
                    id = id,
                    platform = "INSTAGRAM",
                    baseUrl = base,
                    capabilities = setOf(Capability.SEARCH),
                    requestShape = "GET search HTML for /reel/ and /tv/",
                    kind = kind,
                ),
            )
        }
        add(
            EndpointDescriptor(
                id = "meta-instagram-oembed",
                platform = "INSTAGRAM",
                baseUrl = "https://graph.facebook.com/v25.0/instagram_oembed",
                capabilities = setOf(Capability.METADATA, Capability.DISPLAY_EMBED),
                requestShape = "GET ?url=",
                featureFlag = "endpoint_meta_oembed",
                kind = EndpointKind.META_INSTAGRAM_OEMBED,
            ),
        )
        listOf(
            "vxinstagram" to "https://vxinstagram.com",
            "instagramfix" to "https://instagramfix.com",
            "instagram7" to "https://instagram7.com",
            "xnstagram" to "https://xnstagram.com",
        ).forEach { (id, base) ->
            add(
                EndpointDescriptor(
                    id = id,
                    platform = "INSTAGRAM",
                    baseUrl = base,
                    capabilities = setOf(Capability.DISPLAY_EMBED),
                    requestShape = "GET embed/display",
                    featureFlag = "endpoint_$id",
                    kind = EndpointKind.META_INSTAGRAM_OEMBED,
                ),
            )
        }
        add(
            EndpointDescriptor(
                id = "tiktok-embed-1",
                platform = "TIKTOK",
                baseUrl = "https://www.tiktok.com/embed",
                capabilities = setOf(Capability.SEARCH, Capability.METADATA),
                requestShape = "GET /embed/@handle",
                kind = EndpointKind.TIKTOK_EMBED,
            ),
        )
        add(
            EndpointDescriptor(
                id = "tiktok-embed-2",
                platform = "TIKTOK",
                baseUrl = "https://www.tiktok.com/embed/v2",
                capabilities = setOf(Capability.SEARCH, Capability.METADATA),
                requestShape = "GET /embed/v2/:id",
                kind = EndpointKind.TIKTOK_EMBED_V2,
            ),
        )
        add(
            EndpointDescriptor(
                id = "tiktok-oembed",
                platform = "TIKTOK",
                baseUrl = "https://www.tiktok.com/oembed",
                capabilities = setOf(Capability.METADATA, Capability.DISPLAY_EMBED),
                requestShape = "GET ?url=",
                kind = EndpointKind.TIKTOK_OEMBED,
            ),
        )
        listOf("tiktok-websearch", "tiktok-tag", EndpointBudgetPolicy.TIKTOK_BING_VIDEOS).forEach {
            add(
                EndpointDescriptor(
                    id = it,
                    platform = "TIKTOK",
                    baseUrl = when (it) {
                        "bing-videos" -> "https://www.bing.com/videos/search"
                        "tiktok-websearch" -> "https://search.brave.com/search"
                        else -> "https://www.tiktok.com"
                    },
                    capabilities = setOf(Capability.SEARCH),
                    requestShape = "GET query search",
                    kind = EndpointKind.INSTAGRAM_HTML,
                ),
            )
        }
        add(
            EndpointDescriptor(
                id = "tiktok-wayback",
                platform = "TIKTOK",
                baseUrl = "https://web.archive.org/cdx/search/cdx",
                capabilities = setOf(Capability.SEARCH),
                requestShape = "GET CDX prefix",
                priority = 90,
                kind = EndpointKind.TIKTOK_EMBED,
            ),
        )
    }

    /**
     * Bundled descriptors filtered by capability and runtime constraints.
     * DISPLAY_EMBED-only endpoints are never returned for SEARCH.
     */
    fun candidates(
        platform: String,
        capability: Capability,
        graphAvailable: Boolean = true,
        includeExperimental: Boolean = false,
        dynamic: List<EndpointDescriptor> = emptyList(),
        enabledFlags: Set<String> = emptySet(),
    ): List<EndpointDescriptor> {
        val all = (dynamic + BUNDLED_ENDPOINTS)
            .distinctBy { it.id }
            .filter { it.platform == platform.uppercase() && capability in it.capabilities }
            .filter { includeExperimental || it.featureFlag == null || it.featureFlag in enabledFlags }
            .filter { descriptor ->
                if (platform.uppercase() == "TIKTOK" &&
                    descriptor.id.startsWith("tiktok-embed") &&
                    !graphAvailable
                ) {
                    false
                } else {
                    true
                }
            }
        return all.sortedWith(
            compareBy<EndpointDescriptor> { it.priority }.thenBy { it.id },
        )
    }

    /**
     * Merges a refreshed dynamic list while never wiping bundled seeds. At
     * most once per [ttlMs] unless [force]; an empty dynamic answer keeps the
     * previous endpoints and still records the attempt time.
     */
    fun mergeDynamicList(
        previous: DynamicListState,
        platform: String,
        capability: Capability,
        dynamicUrls: List<String>,
        nowMs: Long,
        ttlMs: Long = DYNAMIC_TTL_MS,
        force: Boolean = false,
    ): DynamicListState {
        if (!force && previous.lastRefreshAt > 0 && nowMs - previous.lastRefreshAt < ttlMs) {
            return previous
        }
        val clean = dynamicUrls.asSequence()
            .map { it.trim().trimEnd('/') }
            .filter { it.startsWith("https://") }
            .distinct()
            .take(MAX_DYNAMIC_ENDPOINTS)
            .toList()
        if (clean.isEmpty()) {
            return previous.copy(lastRefreshAt = nowMs)
        }
        val descriptors = clean.mapIndexed { index, url ->
            EndpointDescriptor(
                id = "${platform.lowercase()}-dynamic-${index + 1}",
                platform = platform.uppercase(),
                baseUrl = url,
                capabilities = setOf(capability),
                requestShape = "dynamic discovered endpoint",
                sourceOfList = SourceOfList.DYNAMIC,
                seed = false,
                priority = 5,
            )
        }
        return DynamicListState(lastRefreshAt = nowMs, endpoints = descriptors)
    }

    fun circuitState(health: HealthRecord, nowMs: Long): CircuitState = when {
        health.circuitOpenUntil <= 0L -> CircuitState.CLOSED
        nowMs < health.circuitOpenUntil -> CircuitState.OPEN
        else -> CircuitState.HALF_OPEN
    }

    /**
     * Health transition with short-open circuit breaker + half-open recovery.
     * Empty yield only marks pacing; throttles/network/parse failures open a
     * short circuit after repeated failures; success closes it. Never
     * permanently disables.
     */
    fun recordOutcome(
        health: HealthRecord,
        outcome: EndpointBudgetPolicy.Outcome,
        latencyMs: Long,
        nowMs: Long,
        baseCooldownMs: Long = EndpointBudgetPolicy.COOLDOWN_SEARCH,
        failureThreshold: Int = CIRCUIT_FAILURE_THRESHOLD,
        openMs: Long = CIRCUIT_OPEN_MS,
    ): HealthRecord {
        val safeLatency = latencyMs.coerceAtLeast(0L).toDouble()
        val updatedEwma = if (health.ewmaLatencyMs <= 0.0) {
            safeLatency
        } else {
            health.ewmaLatencyMs * 0.7 + safeLatency * 0.3
        }
        return when (outcome) {
            EndpointBudgetPolicy.Outcome.SUCCESS -> health.copy(
                successes = health.successes + 1,
                consecutiveFailures = 0,
                cooldownUntil = 0L,
                lastUsedAt = nowMs,
                lastVerifiedAt = nowMs,
                ewmaLatencyMs = updatedEwma,
                circuitOpenUntil = 0L,
                circuitOpenCount = 0,
                lastErrorType = null,
            )
            EndpointBudgetPolicy.Outcome.EMPTY -> health.copy(
                empties = health.empties + 1,
                lastUsedAt = nowMs,
                lastVerifiedAt = nowMs,
                ewmaLatencyMs = updatedEwma,
            )
            EndpointBudgetPolicy.Outcome.THROTTLE,
            EndpointBudgetPolicy.Outcome.NETWORK_ERROR,
            EndpointBudgetPolicy.Outcome.PARSE_ERROR,
            -> {
                val consecutive = health.consecutiveFailures + 1
                val base = baseCooldownMs.coerceIn(1_000L, EndpointBudgetPolicy.MAX_BACKOFF_MS)
                val multiplier = 1L shl (consecutive - 1).coerceIn(0, 10)
                val backoff = min(
                    base * multiplier,
                    if (outcome == EndpointBudgetPolicy.Outcome.THROTTLE) {
                        EndpointBudgetPolicy.TRANSIENT_MAX_BACKOFF_MS
                    } else {
                        EndpointBudgetPolicy.MAX_BACKOFF_MS
                    },
                )
                val opensCircuit = consecutive >= failureThreshold
                val nextOpen = if (opensCircuit) {
                    val grown = health.circuitOpenUntil.coerceAtLeast(nowMs) + openMs
                    min(
                        maxOf(nowMs + openMs, grown),
                        nowMs + CIRCUIT_MAX_OPEN_MS,
                    )
                } else {
                    health.circuitOpenUntil
                }
                health.copy(
                    failures = health.failures + 1,
                    consecutiveFailures = consecutive,
                    cooldownUntil = nowMs + backoff,
                    lastErrorType = outcome.name,
                    lastUsedAt = nowMs,
                    ewmaLatencyMs = if (health.ewmaLatencyMs <= 0.0) safeLatency else updatedEwma,
                    circuitOpenUntil = nextOpen,
                    circuitOpenCount = if (opensCircuit) {
                        health.circuitOpenCount + 1
                    } else {
                        health.circuitOpenCount
                    },
                )
            }
        }
    }

    fun isSelectable(health: HealthRecord, nowMs: Long): Boolean {
        val circuit = circuitState(health, nowMs)
        return when (circuit) {
            CircuitState.OPEN -> false
            // Half-open allows one recovery probe regardless of the longer
            // failure cooldown; success closes the breaker.
            CircuitState.HALF_OPEN -> true
            CircuitState.CLOSED -> nowMs >= health.cooldownUntil
        }
    }

    /**
     * Chooses up to [maxEndpoints] healthy endpoints: a half-open probe first
     * (to test recovery), then higher success/lower latency, spread by
     * least-recently-used / round-robin cursor across equal-health entries.
     */
    fun chooseEndpoints(
        descriptors: List<EndpointDescriptor>,
        healthById: Map<String, HealthRecord>,
        nowMs: Long,
        maxEndpoints: Int = 2,
        cursor: Int = 0,
    ): List<EndpointDescriptor> {
        if (descriptors.isEmpty() || maxEndpoints <= 0) return emptyList()
        val selectable = descriptors.map { descriptor ->
            descriptor to (healthById[descriptor.id] ?: HealthRecord(descriptor.id))
        }.filter { (_, health) -> isSelectable(health, nowMs) }
        if (selectable.isEmpty()) return emptyList()
        val rotated = if (cursor <= 0) {
            selectable
        } else {
            val shift = cursor % selectable.size
            selectable.drop(shift) + selectable.take(shift)
        }
        return rotated.sortedWith(
            compareBy<Pair<EndpointDescriptor, HealthRecord>> { (_, health) ->
                if (circuitState(health, nowMs) == CircuitState.HALF_OPEN) 0 else 1
            }.thenByDescending { (_, health) -> health.successRate }
                .thenBy { (_, health) -> health.ewmaLatencyMs }
                .thenBy { (_, health) -> health.lastUsedAt }
                .thenBy { (descriptor, _) -> descriptor.priority }
                .thenBy { (descriptor, _) -> descriptor.id },
        ).take(maxEndpoints).map { it.first }
    }

    /** Hedge starts: primary now, backups after small bounded delays. */
    fun hedgeDelays(endpoints: List<EndpointDescriptor>): List<Long> =
        endpoints.mapIndexed { index, _ -> index * DEFAULT_HEDGE_DELAY_MS }

    fun concurrencyCap(platform: String, endpointId: String = ""): Int {
        if (endpointId.endsWith("-embed-1") || endpointId.endsWith("-embed-2")) return 1
        return when (platform.uppercase()) {
            "YOUTUBE" -> 4
            "REDDIT" -> 3
            "X" -> 4
            "INSTAGRAM" -> 4
            "TIKTOK" -> 2
            else -> 2
        }
    }

    /** Every [EndpointKind] maps to at least one bundled descriptor. */
    fun kindsCoveredByRegistry(): Set<EndpointKind> =
        BUNDLED_ENDPOINTS.mapNotNull { it.kind }.toSet()

    /** All runtime feature flags declared by bundled backup descriptors. */
    fun allFeatureFlags(): List<String> =
        BUNDLED_ENDPOINTS.mapNotNull { it.featureFlag }.distinct().sorted()

    /** True when a descriptor is usable under the given dev feature flags. */
    fun isFlagAllowed(
        descriptor: EndpointDescriptor,
        enabledFlags: Set<String> = emptySet(),
        includeExperimental: Boolean = false,
    ): Boolean = includeExperimental ||
        descriptor.featureFlag == null ||
        descriptor.featureFlag in enabledFlags

    // ------------------------------------------------------------------
    // Pure parsers for public dynamic instance lists.
    // ------------------------------------------------------------------

    fun parseInvidiousInstances(body: String): List<String> {
        val root = runCatching {
            discoveryJson.parseToJsonElement(body) as? kotlinx.serialization.json.JsonArray
        }.getOrNull() ?: return emptyList()
        return root.mapNotNull { entry ->
            val pair = entry as? kotlinx.serialization.json.JsonArray ?: return@mapNotNull null
            val info = pair.getOrNull(1) as? kotlinx.serialization.json.JsonObject
                ?: return@mapNotNull null
            val api = (info["api"] as? kotlinx.serialization.json.JsonPrimitive)
                ?.content?.toBooleanStrictOrNull() == true
            val type = (info["type"] as? kotlinx.serialization.json.JsonPrimitive)
                ?.content.orEmpty()
            val uri = (info["uri"] as? kotlinx.serialization.json.JsonPrimitive)
                ?.content.orEmpty()
            if (api && type == "https" && uri.startsWith("https://")) uri.trimEnd('/') else null
        }.distinct()
    }

    fun parsePipedInstances(body: String): List<String> {
        val root = runCatching {
            discoveryJson.parseToJsonElement(body) as? kotlinx.serialization.json.JsonArray
        }.getOrNull()
        if (root != null) {
            return root.mapNotNull { entry ->
                val obj = entry as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                val url = (obj["api_url"] as? kotlinx.serialization.json.JsonPrimitive)
                    ?.content.orEmpty()
                if (url.startsWith("https://")) url.trimEnd('/') else null
            }.distinct()
        }
        // Plain-text / markdown table list: prefer the API URL column, never
        // pull in GitHub/docs/badge links from surrounding prose.
        val tableLines = body.lineSequence().filter { it.contains("| https://") }.toList()
        val sourceLines = tableLines.ifEmpty { body.lineSequence().toList() }
        return sourceLines
            .flatMap { line -> Regex("""https://[A-Za-z0-9.\-]+""").findAll(line).map { it.value } }
            .filter { url ->
                url.startsWith("https://") &&
                    !url.contains("github.com") &&
                    !url.contains("piped.video") &&
                    !url.contains("youtube.com") &&
                    !url.contains("youtu.be")
            }
            .map { it.trimEnd('/') }
            .distinct()
            .toList()
    }
}
