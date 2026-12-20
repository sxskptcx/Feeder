package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SourceFetchPlanPolicyTest {

    private fun mix(comfort: Double = 0.5, count: Int = 100) = QueryMixPolicy.mix(
        menu = listOf(
            QueryMixPolicy.MenuSeed("Minecraft", 0.8, "Gaming"),
            QueryMixPolicy.MenuSeed("Kotlin", 0.2, "Tech"),
        ),
        comfort = comfort,
        formatMix = 0.5,
        aiSeeds = listOf("deep sea gigantism", "medieval bread baking"),
        count = count,
        random = Random(3),
    ).queries

    @Test
    fun stratifiedSamplePreservesComfortShareByCount() {
        val slots = listOf(6, 10, 12)
        for (comfort in listOf(0.0, 0.25, 0.5, 0.75, 1.0)) {
            for (slot in slots) {
                val plan = SourceFetchPlanPolicy.plan(
                    source = "REDDIT",
                    quota = 20,
                    queries = mix(comfort),
                    capabilities = SourceFetchPlanPolicy.EndpointCapabilities(
                        requestCap = slot,
                    ),
                    random = Random(7),
                )
                assertEquals(slot, plan.queries.size)
                val menu = plan.queries.count { it.reason == QueryMixPolicy.REASON_MENU }
                val free = plan.queries.count { it.reason != QueryMixPolicy.REASON_MENU }
                val expectedExact = comfort * slot
                assertTrue(
                    "comfort=$comfort slot=$slot menu=$menu",
                    kotlin.math.abs(menu - expectedExact) <= 1.0,
                )
                if (expectedExact == expectedExact.toInt().toDouble()) {
                    assertEquals("comfort=$comfort slot=$slot", expectedExact.toInt(), menu)
                }
                assertEquals(slot - menu, free)
                // No duplicate query text within a run.
                assertEquals(
                    plan.queries.size,
                    plan.queries.distinctBy { it.text.lowercase() }.size,
                )
                assertEquals(QuerySamplingPolicy.reasonCounts(plan.queries), plan.reasonCounts)
            }
        }
    }

    @Test
    fun menuItemFrequencyWeightsSplitTheMenuShare() {
        val queries = mix(comfort = 1.0)
        val sampled = QuerySamplingPolicy.sampleStratified(queries, 40, Random(11))
        val minecraft = sampled.count { it.menuItem == "Minecraft" }
        val kotlin = sampled.count { it.menuItem == "Kotlin" }
        assertEquals(40, minecraft + kotlin)
        assertTrue("minecraft=$minecraft kotlin=$kotlin", minecraft > kotlin)
        // 0.8 / 0.2 split => ~32 / 8 with rounding.
        assertEquals(32, minecraft)
        assertEquals(8, kotlin)
    }

    @Test
    fun dialsMapToYoutubeParamsDeterministically() {
        val dials = SourceFetchPlanPolicy.FetchDials(
            formatMix = 0.1,
            popularityMix = 0.9,
            allowedLanguages = listOf("en"),
        )
        val plan = SourceFetchPlanPolicy.plan(
            source = "YOUTUBE",
            quota = 20,
            queries = mix(),
            dials = dials,
            random = Random(2),
        )
        assertEquals("short", plan.params["duration"])
        assertEquals("view_count", plan.params["sort"])
        assertEquals("en", plan.params["hl"])
        assertFalse(plan.queryModifiersApplied)

        val longNiche = SourceFetchPlanPolicy.plan(
            source = "YOUTUBE",
            quota = 20,
            queries = mix(),
            dials = dials.copy(formatMix = 0.9, popularityMix = 0.1, allowedLanguages = emptyList()),
            random = Random(2),
        )
        assertEquals("long", longNiche.params["duration"])
        assertEquals("upload_date", longNiche.params["sort"])
        assertNull(longNiche.params["hl"])
        assertEquals(0, longNiche.params.size - 2)
    }

    @Test
    fun dialsUseQueryModifiersOnlyWhereNoParameterExists() {
        val dials = SourceFetchPlanPolicy.FetchDials(
            formatMix = 0.1,
            popularityMix = 0.9,
            allowedLanguages = listOf("en"),
        )
        val reddit = SourceFetchPlanPolicy.plan(
            source = "REDDIT",
            quota = 20,
            queries = mix(),
            dials = dials,
            random = Random(2),
        )
        assertTrue(reddit.params.isEmpty())
        assertTrue(reddit.queryModifiersApplied)
        assertTrue(reddit.queries.all { it.text.contains("shorts") })
        assertTrue(reddit.queries.all { it.text.contains("popular") })
        assertTrue(reddit.queries.all { it.text.length <= QueryMixPolicy.MAX_QUERY_CHARS })

        val neutral = SourceFetchPlanPolicy.plan(
            source = "REDDIT",
            quota = 20,
            queries = mix(),
            dials = SourceFetchPlanPolicy.FetchDials(0.5, 0.5, emptyList()),
            random = Random(2),
        )
        assertFalse(neutral.queryModifiersApplied)
    }

    @Test
    fun languageFilterDropsConfidentOffLanguageAndKeepsProperNouns() {
        val queries = listOf(
            QueryMixPolicy.Query("Nejlepší hrad v Minecraftu", 0.4, QueryMixPolicy.REASON_MENU, "Minecraft", 1.0),
            QueryMixPolicy.Query("The best castle tutorial you will ever see", 0.3, QueryMixPolicy.REASON_MENU, "Minecraft", 1.0),
            QueryMixPolicy.Query("Minecraft", 0.3, QueryMixPolicy.REASON_MENU, "Minecraft", 1.0),
        )
        val plan = SourceFetchPlanPolicy.plan(
            source = "YOUTUBE",
            quota = 10,
            queries = queries,
            dials = SourceFetchPlanPolicy.FetchDials(allowedLanguages = listOf("cs")),
            capabilities = SourceFetchPlanPolicy.capabilitiesFor("YOUTUBE").copy(requestCap = 10),
            random = Random(1),
        )
        val texts = plan.queries.map { it.text }
        assertTrue(texts.contains("Nejlepší hrad v Minecraftu"))
        assertTrue(texts.contains("Minecraft"))
        assertTrue(texts.none { it.contains("The best", ignoreCase = true) })
        assertEquals("cs", plan.params["hl"])
    }

    @Test
    fun plansIncludeCapsOverfetchAndWallClockDeadline() {
        val plan = SourceFetchPlanPolicy.plan(
            source = "INSTAGRAM",
            quota = 20,
            queries = mix(),
            random = Random(1),
        )
        assertEquals(20, plan.quota)
        assertEquals(100, plan.overFetchTarget)
        assertTrue(plan.requestCap >= 8)
        assertTrue(plan.deadlineMs in 1_000..FetchBudgetPolicy.HARD_DEADLINE_MS)
        assertTrue(plan.queries.isNotEmpty())

        // Zero quota means no work and no queries.
        val none = SourceFetchPlanPolicy.plan("YOUTUBE", 0, mix())
        assertTrue(none.queries.isEmpty())
        assertEquals(0, none.overFetchTarget)
    }
}
