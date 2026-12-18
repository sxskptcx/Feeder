package com.example.feeder.discovery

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
        assertTrue(report.lines.first().contains("chaos "))
        assertTrue(report.lines.first().contains("chaos "))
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
        assertEquals("menu 0% · chaos 0% · total 0 · ", report.lines.first())
    }
}
