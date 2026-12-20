package com.example.feeder.discovery

import com.example.feeder.language.LanguagePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class QueryLabReportTest {

    private fun mix(comfort: Double = 0.5) = QueryMixPolicy.mix(
        menu = listOf(
            QueryMixPolicy.MenuSeed("The Simpsons", 1.0, "TV & Film"),
            QueryMixPolicy.MenuSeed("Minecraft", 0.7, "Gaming"),
        ),
        comfort = comfort,
        formatMix = 0.6,
        aiSeeds = listOf("deep sea gigantism"),
        count = 30,
        random = Random(5),
    )

    @Test
    fun headerShowsSharesAndReasonCounts() {
        val report = QueryLabReport.of(mix())
        assertEquals(30, report.total)
        assertEquals(30, report.byReason.values.sum())
        assertTrue(report.lines.first().contains("menu "))
        assertTrue(report.lines.first().contains("ai "))
    }

    @Test
    fun rowsAreWeightOrderedAndLabelled() {
        val report = QueryLabReport.of(mix(), limit = 10)
        val rows = report.lines.drop(1).filter { !it.startsWith("...") }
        assertEquals(10, rows.size)
        val weights = rows.map { Regex("""(\d+)%""").find(it)!!.groupValues[1].toInt() }
        assertEquals(weights.sortedDescending(), weights)
        assertTrue(rows.all { it.length > 10 })
    }

    @Test
    fun limitZeroShowsTheHeaderAndTheTruncationNote() {
        val report = QueryLabReport.of(mix(), limit = 0)
        assertEquals(2, report.lines.size)
        assertTrue(report.lines.first().startsWith("menu "))
        assertTrue(report.lines.last().startsWith("... "))
    }

    @Test
    fun truncationIsExplicit() {
        val report = QueryLabReport.of(mix(), limit = 5)
        assertTrue(report.lines.last().startsWith("... "))
    }

    @Test
    fun emptyMixIsStillReadable() {
        val empty = QueryMixPolicy.Mix(emptyList(), 0.0, 0.0)
        val report = QueryLabReport.of(empty)
        assertEquals(0, report.total)
        assertEquals(1, report.lines.size)
        assertEquals("menu 0% · ai 0% · total 0 · ", report.lines.first())
    }

    @Test
    fun languageFilteringAndRoutingTruthAreShown() {
        val sourceMix = mix()
        val allowed = listOf("en")
        val weights = mapOf(
            "YOUTUBE" to 1.0,
            "REDDIT" to 0.0,
            "X" to 0.0,
            "INSTAGRAM" to 0.0,
            "TIKTOK" to 0.0,
        )
        val plan = SourceQueryRouter.route(
            sourceMix.queries,
            weights,
            allowedLanguages = allowed,
        )
        val expectedDropped = sourceMix.queries.count {
            !LanguagePolicy.allowsText(it.text, allowed)
        }
        val report = QueryLabReport.of(
            mix = sourceMix,
            routing = plan,
            allowedLanguages = allowed,
        )
        assertEquals(expectedDropped, report.languageDropped)
        assertTrue(report.lines.any {
            it == "languages en · dropped $expectedDropped by language"
        })
        assertTrue(report.lines.any {
            it.startsWith("routing placed ") && it.contains("strict YOUTUBE")
        })
        assertTrue(report.lines.any { it.startsWith("YOUTUBE") })
        assertTrue(report.lines.any { it.startsWith("TIKTOK") && it.contains(" 0  -") })
        assertTrue(report.lines.any { it.contains("menu") && it.contains("%") })
    }

    @Test
    fun routingLinesCarryEachQueriesWeightAndReason() {
        val sourceMix = QueryMixPolicy.Mix(
            queries = listOf(
                QueryMixPolicy.Query("minecraft speedrun", 0.6, "menu"),
                QueryMixPolicy.Query("quiet cooking clips", 0.4, "fallback"),
            ),
            menuShare = 0.6,
            aiShare = 0.0,
        )
        val plan = SourceQueryRouter.route(
            sourceMix.queries,
            mapOf("REDDIT" to 1.0),
        )
        val report = QueryLabReport.of(sourceMix, routing = plan)
        val reddit = report.lines.first { it.startsWith("REDDIT") }
        assertTrue(reddit.contains("%"))
        assertTrue(reddit.contains("menu") || reddit.contains("fallback"))
        assertTrue(report.lines.any { it.contains("routing placed 2") })
    }
}
