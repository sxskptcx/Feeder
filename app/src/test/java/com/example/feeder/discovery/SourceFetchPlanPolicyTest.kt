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
                assertEquals(slot - menu, free)
                assertEquals(
                    plan.queries.size,
                    plan.queries.distinctBy { it.text.lowercase() }.size,
                )
                assertEquals(QuerySamplingPolicy.reasonCounts(plan.queries), plan.reasonCounts)
            }
        }
    }

    @Test
    fun redditPlanIncludesBareQueryForEveryActiveMenuItem() {
        val topics = listOf("Minecraft", "Formula 1", "Chess", "Cooking", "Space")
        val queries = QueryMixPolicy.mix(
            menu = topics.map { QueryMixPolicy.MenuSeed(it, 0.5, "Gaming") },
            comfort = 0.6,
            formatMix = 0.5,
            count = 100,
            random = Random(3),
        ).queries
        val plan = SourceFetchPlanPolicy.plan(
            source = "REDDIT",
            quota = 25,
            queries = queries,
            random = Random(7),
        )
        val plannedItems = plan.queries
            .filter { it.reason == QueryMixPolicy.REASON_MENU }
            .map { it.menuItem }
            .toSet()
        for (topic in topics) {
            assertTrue("missing Reddit menu target $topic in $plannedItems", topic in plannedItems)
        }
    }

    @Test
    fun bareMenuKeywordIsPrioritizedFirst() {
        val plan = SourceFetchPlanPolicy.plan(
            source = "YOUTUBE",
            quota = 20,
            queries = mix(comfort = 1.0),
            random = Random(11),
        )
        assertTrue(plan.queries.isNotEmpty())
        val first = plan.queries.first()
        assertEquals(QueryMixPolicy.REASON_MENU, first.reason)
        assertTrue(
            "expected bare menu keyword first, got ${first.text}",
            first.text.equals(first.menuItem, ignoreCase = true),
        )
    }

    @Test
    fun menuItemSamplingSplitsTheMenuShareEqually() {
        val queries = mix(comfort = 1.0)
        val sampled = QuerySamplingPolicy.sampleStratified(queries, 10, Random(11))
        val minecraft = sampled.count { it.menuItem == "Minecraft" }
        val kotlin = sampled.count { it.menuItem == "Kotlin" }
        assertEquals(10, minecraft + kotlin)
        assertTrue("minecraft=$minecraft kotlin=$kotlin", Math.abs(minecraft - kotlin) <= 1)
        assertTrue(minecraft > 0 && kotlin > 0)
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
    }

    @Test
    fun nonYoutubeSourcesKeepCleanKeywordsWithoutAppendingFillerWords() {
        val dials = SourceFetchPlanPolicy.FetchDials(
            formatMix = 0.1,
            popularityMix = 0.9,
            allowedLanguages = listOf("en"),
        )
        val reddit = SourceFetchPlanPolicy.plan(
            source = "REDDIT",
            quota = 20,
            queries = mix(comfort = 1.0),
            dials = dials,
            random = Random(2),
        )
        assertNull(reddit.params["duration"])
        assertNull(reddit.params["sort"])
        assertEquals("en", reddit.params["hl"])
        assertEquals("lang_en", reddit.params["vl"])
        assertFalse(reddit.queryModifiersApplied)
        assertTrue(reddit.queries.none { it.text.contains("popular", ignoreCase = true) })
        assertTrue(reddit.queries.none { it.text.contains("niche", ignoreCase = true) })
        assertTrue(reddit.queries.any { it.text.equals("Minecraft", ignoreCase = true) })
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
    fun `multi-round sparse-source planning draws fresh queries before reusing`() {
        val queries = QueryMixPolicy.mix(
            menu = emptyList(),
            comfort = 0.0,
            formatMix = 0.5,
            count = 100,
            random = Random(5),
        ).queries
        val attempted = HashSet<String>()
        val seen = ArrayList<String>()
        for (round in 1..3) {
            val plan = SourceFetchPlanPolicy.plan(
                source = "X",
                quota = 13,
                queries = queries,
                random = Random(20 + round),
                attemptedQueries = attempted.toList(),
            )
            assertTrue("round=$round expected fresh queries", plan.queries.isNotEmpty())
            for (query in plan.queries) {
                val key = query.text.trim().lowercase()
                assertFalse("round=$round repeated query $key", key in attempted)
                attempted += key
                seen += key
            }
        }
        assertEquals(seen.size, seen.distinct().size)
        assertTrue("expected 90+ fresh queries across 3 rounds, got ${seen.size}", seen.size >= 24)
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
        assertEquals(80, plan.overFetchTarget)
        assertTrue(plan.requestCap >= 4)
        assertTrue(plan.deadlineMs in 1_000..FetchBudgetPolicy.HARD_DEADLINE_MS)
        assertTrue(plan.queries.isNotEmpty())

        val none = SourceFetchPlanPolicy.plan("YOUTUBE", 0, mix())
        assertTrue(none.queries.isEmpty())
        assertEquals(0, none.overFetchTarget)
    }

    @Test
    fun `multi-slot plans never dispatch duplicate queries`() {
        val sources = listOf("YOUTUBE", "REDDIT", "X", "INSTAGRAM", "TIKTOK")
        val base = mix(comfort = 0.45)
        for (source in sources) {
            for (seed in 0 until 30) {
                val plan = SourceFetchPlanPolicy.plan(
                    source = source,
                    quota = 30,
                    queries = base,
                    random = Random(seed),
                )
                val keys = plan.queries.map { it.text.trim().lowercase() }
                assertEquals(
                    "source=$source seed=$seed duplicate query in $keys",
                    keys.distinct().size,
                    keys.size,
                )
            }
        }
    }

    @Test
    fun `youtube filter params combine upload date with duration and fix long token`() {
        assertEquals("EgYIBRABGAE=", SourceFetchPlanPolicy.youtubeSearchFilterParams("EgIIBQ==", "short"))
        assertEquals("EgYIBRABGAM=", SourceFetchPlanPolicy.youtubeSearchFilterParams("EgIIBQ==", "medium"))
        assertEquals("EgYIBRABGAI=", SourceFetchPlanPolicy.youtubeSearchFilterParams("EgIIBQ==", "long"))
        assertEquals("EgIIBQ==", SourceFetchPlanPolicy.youtubeSearchFilterParams("EgIIBQ==", "any"))
        assertEquals("EgQQARgB", SourceFetchPlanPolicy.youtubeSearchFilterParams(null, "short"))
        assertEquals("EgQQARgD", SourceFetchPlanPolicy.youtubeSearchFilterParams(null, "medium"))
        assertEquals("EgQQARgC", SourceFetchPlanPolicy.youtubeSearchFilterParams(null, "long"))
        assertNull(SourceFetchPlanPolicy.youtubeSearchFilterParams(null, "any"))
    }
}
