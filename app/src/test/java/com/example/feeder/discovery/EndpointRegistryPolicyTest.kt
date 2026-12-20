package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EndpointRegistryPolicyTest {

    @Test
    fun capabilityFilterNeverSelectsDisplayOnlyEndpointForSearch() {
        val igSearch = EndpointRegistryPolicy.candidates(
            "INSTAGRAM",
            EndpointRegistryPolicy.Capability.SEARCH,
            includeExperimental = true,
        )
        assertTrue(igSearch.isNotEmpty())
        assertTrue(igSearch.all { EndpointRegistryPolicy.Capability.SEARCH in it.capabilities })
        assertTrue(igSearch.none { it.id == "meta-instagram-oembed" })
        assertTrue(igSearch.none { it.id == "vxinstagram" })

        val igDisplay = EndpointRegistryPolicy.candidates(
            "INSTAGRAM",
            EndpointRegistryPolicy.Capability.DISPLAY_EMBED,
            includeExperimental = true,
        )
        assertTrue(igDisplay.any { it.id == "meta-instagram-oembed" })
        assertTrue(igDisplay.any { it.id == "vxinstagram" })
    }

    @Test
    fun tiktokEmbedIsOnlyAvailableWhenCreatorGraphHasHandles() {
        val emptyGraph = EndpointRegistryPolicy.candidates(
            "TIKTOK",
            EndpointRegistryPolicy.Capability.SEARCH,
            graphAvailable = false,
        )
        val populated = EndpointRegistryPolicy.candidates(
            "TIKTOK",
            EndpointRegistryPolicy.Capability.SEARCH,
            graphAvailable = true,
        )
        assertTrue(emptyGraph.none { it.id.startsWith("tiktok-embed") })
        assertTrue(populated.any { it.id == "tiktok-embed-1" })
        assertTrue(emptyGraph.any { it.id == EndpointBudgetPolicy.TIKTOK_BING_VIDEOS })
    }

    @Test
    fun pullPushIsOptionalAndNeverPrimary() {
        val normal = EndpointRegistryPolicy.candidates("REDDIT", EndpointRegistryPolicy.Capability.SEARCH)
        assertFalse(normal.any { it.id == "pullpush" })
        assertEquals("arctic-shift", normal.first().id)
        val experimental = EndpointRegistryPolicy.candidates(
            "REDDIT",
            EndpointRegistryPolicy.Capability.SEARCH,
            includeExperimental = true,
        )
        assertTrue(experimental.any { it.id == "pullpush" })
        assertEquals("pullpush", experimental.last().id)
    }

    @Test
    fun experimentalBackupFlagsGateEndpointsUntilEnabled() {
        val flags = EndpointRegistryPolicy.allFeatureFlags()
        assertTrue("pullpush" in flags.map { it.removePrefix("endpoint_") })
        val mojeekDisabled = EndpointRegistryPolicy.candidates(
            "X",
            EndpointRegistryPolicy.Capability.SEARCH,
            enabledFlags = emptySet(),
        )
        assertTrue(mojeekDisabled.none { it.id == "mojeek" })
        val mojeekEnabled = EndpointRegistryPolicy.candidates(
            "X",
            EndpointRegistryPolicy.Capability.SEARCH,
            enabledFlags = setOf("endpoint_mojeek"),
        )
        assertTrue(mojeekEnabled.any { it.id == "mojeek" })
        assertTrue(mojeekEnabled.none { it.id == "searxng" })
        // Flag helper agrees with candidate filtering and defaults.
        val descriptor = EndpointRegistryPolicy.BUNDLED_ENDPOINTS.first { it.id == "pullpush" }
        assertFalse(EndpointRegistryPolicy.isFlagAllowed(descriptor))
        assertTrue(EndpointRegistryPolicy.isFlagAllowed(descriptor, setOf("endpoint_pullpush")))
        assertTrue(EndpointRegistryPolicy.isFlagAllowed(descriptor, includeExperimental = true))
        // Verified default backups have no flag and are always selectable.
        val piped = EndpointRegistryPolicy.BUNDLED_ENDPOINTS.first { it.id == "piped-1" }
        assertTrue(EndpointRegistryPolicy.isFlagAllowed(piped))
    }

    @Test
    fun dynamicListRefreshRespectsTtlNeverWipesSeedsAndDeduplicates() {
        val start = 10_000L
        val first = EndpointRegistryPolicy.mergeDynamicList(
            previous = EndpointRegistryPolicy.DynamicListState(),
            platform = "YOUTUBE",
            capability = EndpointRegistryPolicy.Capability.SEARCH,
            dynamicUrls = listOf(
                "https://a.example.com/",
                "https://a.example.com",
                "http://insecure.example.com",
                "https://b.example.com",
            ),
            nowMs = start,
            force = true,
        )
        assertEquals(listOf("https://a.example.com", "https://b.example.com"), first.endpoints.map { it.baseUrl })
        assertTrue(first.endpoints.all { it.sourceOfList == EndpointRegistryPolicy.SourceOfList.DYNAMIC })

        // Within 24h -> ignored unless forced.
        val tooSoon = EndpointRegistryPolicy.mergeDynamicList(
            previous = first,
            platform = "YOUTUBE",
            capability = EndpointRegistryPolicy.Capability.SEARCH,
            dynamicUrls = listOf("https://c.example.com"),
            nowMs = start + 60_000,
        )
        assertEquals(first, tooSoon)
        val forced = EndpointRegistryPolicy.mergeDynamicList(
            previous = first,
            platform = "YOUTUBE",
            capability = EndpointRegistryPolicy.Capability.SEARCH,
            dynamicUrls = listOf("https://c.example.com"),
            nowMs = start + 60_000,
            force = true,
        )
        assertEquals(listOf("https://c.example.com"), forced.endpoints.map { it.baseUrl })

        // Empty dynamic answer keeps previous working endpoints and only records attempt.
        val empty = EndpointRegistryPolicy.mergeDynamicList(
            previous = forced,
            platform = "YOUTUBE",
            capability = EndpointRegistryPolicy.Capability.SEARCH,
            dynamicUrls = emptyList(),
            nowMs = start + 25L * 60 * 60 * 1000,
        )
        assertEquals(forced.endpoints, empty.endpoints)
        assertEquals(start + 25L * 60 * 60 * 1000, empty.lastRefreshAt)

        // Bundled seeds remain available regardless of dynamic list.
        val candidates = EndpointRegistryPolicy.candidates(
            "YOUTUBE",
            EndpointRegistryPolicy.Capability.SEARCH,
            dynamic = forced.endpoints,
        )
        assertTrue(candidates.any { it.id.startsWith("invidious-") })
        assertTrue(candidates.any { it.id.startsWith("piped-") })
        assertTrue(candidates.any { it.sourceOfList == EndpointRegistryPolicy.SourceOfList.DYNAMIC })
        // Dynamic endpoints are prioritized first, then bundled seeds.
        assertTrue(candidates.first().sourceOfList == EndpointRegistryPolicy.SourceOfList.DYNAMIC)
    }

    @Test
    fun circuitBreakerOpensOnRepeatedFailuresHalfOpensThenClosesOnSuccess() {
        var health = EndpointRegistryPolicy.HealthRecord("arctic-shift")
        val base = 30_000L
        val now = 1_000_000L
        // Empty yield never penalizes health or opens the circuit.
        health = EndpointRegistryPolicy.recordOutcome(
            health,
            EndpointBudgetPolicy.Outcome.EMPTY,
            latencyMs = 200,
            nowMs = now,
            baseCooldownMs = base,
        )
        assertEquals(0, health.consecutiveFailures)
        assertEquals(EndpointRegistryPolicy.CircuitState.CLOSED, EndpointRegistryPolicy.circuitState(health, now))

        repeat(2) { index ->
            health = EndpointRegistryPolicy.recordOutcome(
                health,
                EndpointBudgetPolicy.Outcome.THROTTLE,
                latencyMs = 100,
                nowMs = now + index * 100L,
                baseCooldownMs = base,
            )
        }
        assertEquals(EndpointRegistryPolicy.CircuitState.CLOSED, EndpointRegistryPolicy.circuitState(health, now))
        // Third failure opens the circuit.
        health = EndpointRegistryPolicy.recordOutcome(
            health,
            EndpointBudgetPolicy.Outcome.NETWORK_ERROR,
            latencyMs = 100,
            nowMs = now + 300,
            baseCooldownMs = base,
        )
        assertEquals(EndpointRegistryPolicy.CircuitState.OPEN, EndpointRegistryPolicy.circuitState(health, now + 300))
        assertTrue(health.circuitOpenUntil >= now + 300 + EndpointRegistryPolicy.CIRCUIT_OPEN_MS)
        // Open circuit is not selectable; after open window it is a half-open probe.
        val descriptor = EndpointRegistryPolicy.candidates(
            "REDDIT",
            EndpointRegistryPolicy.Capability.SEARCH,
        ).first { it.id == "arctic-shift" }
        assertTrue(
            EndpointRegistryPolicy.chooseEndpoints(
                listOf(descriptor),
                mapOf("arctic-shift" to health),
                nowMs = now + 400,
            ).isEmpty(),
        )
        val afterOpen = health.circuitOpenUntil + 1
        assertEquals(
            EndpointRegistryPolicy.CircuitState.HALF_OPEN,
            EndpointRegistryPolicy.circuitState(health, afterOpen),
        )
        assertEquals(
            "arctic-shift",
            EndpointRegistryPolicy.chooseEndpoints(
                listOf(descriptor),
                mapOf("arctic-shift" to health),
                nowMs = afterOpen,
            ).first().id,
        )
        // Half-open success closes the breaker and clears failures.
        val recovered = EndpointRegistryPolicy.recordOutcome(
            health,
            EndpointBudgetPolicy.Outcome.SUCCESS,
            latencyMs = 150,
            nowMs = afterOpen,
            baseCooldownMs = base,
        )
        assertEquals(0, recovered.consecutiveFailures)
        assertEquals(0L, recovered.circuitOpenUntil)
        assertEquals(
            EndpointRegistryPolicy.CircuitState.CLOSED,
            EndpointRegistryPolicy.circuitState(recovered, afterOpen),
        )
        assertTrue(recovered.ewmaLatencyMs > 0.0)
    }

    @Test
    fun fallbackChainPicksBackupWhenPrimaryIsThrottledOrEmpty() {
        val descriptors = EndpointRegistryPolicy.candidates(
            "YOUTUBE",
            EndpointRegistryPolicy.Capability.SEARCH,
        )
        val primary = descriptors.first()
        val backup = descriptors[1]
        val now = 500_000L
        var primaryHealth = EndpointRegistryPolicy.HealthRecord(primary.id)
        repeat(3) {
            primaryHealth = EndpointRegistryPolicy.recordOutcome(
                primaryHealth,
                EndpointBudgetPolicy.Outcome.THROTTLE,
                latencyMs = 100,
                nowMs = now + it,
            )
        }
        val chosen = EndpointRegistryPolicy.chooseEndpoints(
            descriptors = descriptors,
            healthById = mapOf(primary.id to primaryHealth),
            nowMs = now + 10,
            maxEndpoints = 3,
        )
        assertEquals(3, chosen.size)
        assertTrue(primary.id !in chosen.map { it.id })
        assertEquals(backup.id, chosen.first().id)
        assertEquals(listOf(0L, 1_500L, 3_000L), EndpointRegistryPolicy.hedgeDelays(chosen))
        // All down -> clean empty selection, no crash.
        val allDown = descriptors.associate { descriptor ->
            descriptor.id to EndpointRegistryPolicy.HealthRecord(
                descriptor.id,
                consecutiveFailures = 5,
                circuitOpenUntil = now + 60_000,
            )
        }
        assertTrue(
            EndpointRegistryPolicy.chooseEndpoints(
                descriptors,
                allDown,
                nowMs = now,
            ).isEmpty(),
        )
    }

    @Test
    fun dynamicInstanceListParsersHandlePublicShapes() {
        val invidious = """
            [
              ["chocolatemoo53.com", {"api": true, "type": "https", "uri": "https://yt.chocolatemoo53.com/"}],
              ["dead.example", {"api": true, "type": "http", "uri": "http://dead.example"}],
              ["noapi.example", {"api": false, "type": "https", "uri": "https://noapi.example"}]
            ]
        """.trimIndent()
        assertEquals(
            listOf("https://yt.chocolatemoo53.com"),
            EndpointRegistryPolicy.parseInvidiousInstances(invidious),
        )
        val pipedJson = """
            [{"name":"kavin","api_url":"https://pipedapi.kavin.rocks/"},{"name":"x","api_url":"http://insecure"}]
        """.trimIndent()
        assertEquals(
            listOf("https://pipedapi.kavin.rocks"),
            EndpointRegistryPolicy.parsePipedInstances(pipedJson),
        )
        val pipedText = "Instances:\n- https://api.piped.private.coffee/\n- https://pipedapi.adminforge.de\n"
        assertEquals(
            listOf("https://api.piped.private.coffee", "https://pipedapi.adminforge.de"),
            EndpointRegistryPolicy.parsePipedInstances(pipedText),
        )
    }

    @Test
    fun bundledRegistryCoversEveryExecutableParserKind() {
        val covered = EndpointRegistryPolicy.kindsCoveredByRegistry()
        val required = listOf(
            EndpointRegistryPolicy.EndpointKind.INVIDIOUS_SEARCH,
            EndpointRegistryPolicy.EndpointKind.PIPED_SEARCH,
            EndpointRegistryPolicy.EndpointKind.ARCTIC_SHIFT_POSTS,
            EndpointRegistryPolicy.EndpointKind.FX_TWITTER_V2,
            EndpointRegistryPolicy.EndpointKind.VX_TWITTER,
            EndpointRegistryPolicy.EndpointKind.X_OEMBED,
            EndpointRegistryPolicy.EndpointKind.GOOGLE_NEWS_RSS,
            EndpointRegistryPolicy.EndpointKind.BING_HTML,
            EndpointRegistryPolicy.EndpointKind.DDG_HTML,
            EndpointRegistryPolicy.EndpointKind.BRAVE_HTML,
            EndpointRegistryPolicy.EndpointKind.INSTAGRAM_HTML,
            EndpointRegistryPolicy.EndpointKind.TIKTOK_EMBED,
            EndpointRegistryPolicy.EndpointKind.TIKTOK_OEMBED,
            EndpointRegistryPolicy.EndpointKind.META_INSTAGRAM_OEMBED,
        )
        for (kind in required) {
            assertTrue("missing kind $kind", kind in covered)
        }
        // Concurrency caps are positive and modest.
        for (source in SourceWeightPolicy.SOURCES) {
            val cap = EndpointRegistryPolicy.concurrencyCap(source)
            assertTrue(cap in 1..6)
        }
    }
}
