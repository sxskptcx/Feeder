package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryDiagnosticsTest {

    private fun item(id: Long, source: String, rejected: Boolean = false) = FeedItem(
        id = id,
        pageUrl = "https://example.com/$source/$id",
        source = source,
        title = "title $id",
        creator = "creator",
        durationSec = 30,
        rejected = rejected,
    )

    @Test
    fun bottomFetchSummaryAlwaysListsInstagramAndTikTok() {
        val state = DiscoveryDiagnosticsPolicy.runStarted(
            DiscoveryDiagnosticsPolicy.empty(),
            now = 1L,
            languageFilter = emptyList(),
        ).let {
            DiscoveryDiagnosticsPolicy.platformFinished(
                state = it,
                source = "YOUTUBE",
                fetched = 20,
                inserted = 20,
                filteredOut = 0,
                languageHistogram = emptyMap(),
                queries = emptyList(),
                error = null,
                throttled = false,
                now = 2L,
            )
        }
        val lines = DiscoveryDiagnosticsPolicy.bottomFetchSummary(
            state,
            mapOf("YOUTUBE" to 20, "REDDIT" to 19, "INSTAGRAM" to 0, "TIKTOK" to 12),
        )
        val text = lines.joinToString("\n")
        assertTrue(text.contains("Pool:"))
        assertTrue(text.contains("YT 20"))
        assertTrue(text.contains("Reddit 19"))
        assertTrue(text.contains("X 0"))
        assertTrue(text.contains("IG 0"))
        assertTrue(text.contains("TikTok 12"))
        assertTrue(text.contains("total 51"))
        assertTrue(text.contains("Last fetch:"))
        assertTrue(text.contains("YT 20"))
        assertTrue(text.contains("IG 0"))
        assertTrue(text.contains("TikTok 0"))
    }

    @Test
    fun emptyStateAlwaysHasAllFivePlatforms() {
        val state = DiscoveryDiagnosticsPolicy.empty()
        assertEquals(SourceWeightPolicy.SOURCES, state.platforms.keys.toList())
        assertTrue(state.platforms.values.all { it.state == PlatformState.IDLE })
        assertFalse(state.workerRunning)
    }

    @Test
    fun runLifecycleRecordsStatesCountsQueriesAndLanguageHistogram() {
        var state = DiscoveryDiagnosticsPolicy.markQueued(
            DiscoveryDiagnosticsPolicy.empty(),
            now = 100L,
        )
        assertTrue(state.platforms.values.all { it.state == PlatformState.QUEUED })

        state = DiscoveryDiagnosticsPolicy.runStarted(
            state,
            now = 200L,
            languageFilter = listOf("en"),
        )
        assertTrue(state.workerRunning)
        assertEquals(listOf("en"), state.languageFilter)
        assertTrue(state.platforms.values.all { it.state == PlatformState.QUEUED })

        state = DiscoveryDiagnosticsPolicy.platformRunning(state, "YOUTUBE", now = 210L)
        assertEquals(PlatformState.RUNNING, state.platforms.getValue("YOUTUBE").state)

        state = DiscoveryDiagnosticsPolicy.platformFinished(
            state = state,
            source = "YOUTUBE",
            fetched = 10,
            inserted = 7,
            filteredOut = 3,
            languageHistogram = mapOf("en" to 8, "cs" to 2),
            queries = listOf("minecraft speedrun", "minecraft speedrun", "space documentary"),
            error = null,
            throttled = false,
            now = 300L,
        )
        val yt = state.platforms.getValue("YOUTUBE")
        assertEquals(PlatformState.DONE, yt.state)
        assertEquals(10, yt.fetched)
        assertEquals(7, yt.inserted)
        assertEquals(3, yt.filteredOut)
        assertEquals(listOf("minecraft speedrun", "space documentary"), yt.queries)
        assertEquals(mapOf("en" to 8, "cs" to 2), yt.languageHistogram)

        state = DiscoveryDiagnosticsPolicy.platformCooldown(
            state,
            "REDDIT",
            waitMs = 90_000L,
            now = 310L,
        )
        assertEquals(PlatformState.COOLDOWN, state.platforms.getValue("REDDIT").state)
        assertEquals(90_000L, state.platforms.getValue("REDDIT").cooldownRemainingMs)

        state = DiscoveryDiagnosticsPolicy.platformFinished(
            state = state,
            source = "X",
            fetched = 0,
            inserted = 0,
            filteredOut = 0,
            languageHistogram = emptyMap(),
            queries = emptyList(),
            error = "all X search surfaces failed",
            throttled = false,
            now = 320L,
        )
        assertEquals(PlatformState.ERROR, state.platforms.getValue("X").state)
        assertEquals(
            "all X search surfaces failed",
            state.platforms.getValue("X").lastError,
        )

        state = DiscoveryDiagnosticsPolicy.platformFinished(
            state = state,
            source = "TIKTOK",
            fetched = 0,
            inserted = 0,
            filteredOut = 0,
            languageHistogram = emptyMap(),
            queries = emptyList(),
            error = null,
            throttled = true,
            now = 330L,
        )
        assertEquals(PlatformState.THROTTLED, state.platforms.getValue("TIKTOK").state)
    }

    @Test
    fun queueingWhileAWorkerIsRunningDoesNotClobberLiveStates() {
        var state = DiscoveryDiagnosticsPolicy.runStarted(
            DiscoveryDiagnosticsPolicy.empty(),
            now = 1L,
            languageFilter = emptyList(),
        )
        state = DiscoveryDiagnosticsPolicy.platformRunning(state, "YOUTUBE", now = 2L)
        state = DiscoveryDiagnosticsPolicy.platformFinished(
            state, "REDDIT", 3, 2, 1, mapOf("en" to 3), listOf("q"), null, false, 3L,
        )
        val queued = DiscoveryDiagnosticsPolicy.markQueued(state, now = 4L)
        assertEquals(state, queued)
        assertEquals(PlatformState.RUNNING, queued.platforms.getValue("YOUTUBE").state)
        assertEquals(PlatformState.DONE, queued.platforms.getValue("REDDIT").state)
    }

    @Test
    fun skipReasonsAndWorkerErrorsAreCaptured() {
        val started = DiscoveryDiagnosticsPolicy.runStarted(
            DiscoveryDiagnosticsPolicy.empty(),
            now = 1L,
            languageFilter = emptyList(),
        )
        val skipped = DiscoveryDiagnosticsPolicy.runSkipped(
            started,
            reason = "buffer full above high-water mark",
            now = 2L,
        )
        assertFalse(skipped.workerRunning)
        assertEquals("buffer full above high-water mark", skipped.skipReason)

        val running = DiscoveryDiagnosticsPolicy.platformRunning(skipped, "REDDIT", now = 3L)
        val failed = DiscoveryDiagnosticsPolicy.runFinished(
            running,
            error = "storage unavailable",
            now = 4L,
        )
        assertFalse(failed.workerRunning)
        assertEquals("storage unavailable", failed.lastWorkerError)
        assertEquals(PlatformState.ERROR, failed.platforms.getValue("REDDIT").state)
    }

    @Test
    fun cancelledRunStopsWithoutInventingAnError() {
        val running = DiscoveryDiagnosticsPolicy.platformRunning(
            DiscoveryDiagnosticsPolicy.runStarted(
                DiscoveryDiagnosticsPolicy.empty(),
                now = 1L,
                languageFilter = emptyList(),
            ),
            "YOUTUBE",
            now = 2L,
        )
        val stopped = DiscoveryDiagnosticsPolicy.stopIfRunning(running, now = 3L)
        assertFalse(stopped.workerRunning)
        assertEquals(PlatformState.IDLE, stopped.platforms.getValue("YOUTUBE").state)
        assertEquals(null, stopped.lastWorkerError)
        // Already stopped: untouched.
        assertEquals(stopped, DiscoveryDiagnosticsPolicy.stopIfRunning(stopped, now = 4L))
    }

    @Test
    fun followUpQueuedAndSkippedFillPreservesCompletedRefeedStats() {
        var state = DiscoveryDiagnosticsPolicy.runStarted(
            DiscoveryDiagnosticsPolicy.empty(),
            now = 1L,
            languageFilter = listOf("en"),
        )
        state = DiscoveryDiagnosticsPolicy.platformFinished(
            state = state,
            source = "YOUTUBE",
            fetched = 75,
            inserted = 25,
            filteredOut = 10,
            languageHistogram = mapOf("en" to 75),
            queries = listOf("minecraft"),
            error = null,
            throttled = false,
            now = 2L,
            quota = 25,
            current = 25,
            deficit = 0,
            endpointsUsed = listOf("innertube"),
        )
        state = DiscoveryDiagnosticsPolicy.runFinished(state, now = 3L)

        // Follow-up enqueue + skipped fill must not wipe the completed stats.
        state = DiscoveryDiagnosticsPolicy.markQueued(state, now = 4L)
        var yt = state.platforms.getValue("YOUTUBE")
        assertEquals(PlatformState.DONE, yt.state)
        assertEquals(75, yt.fetched)
        assertEquals(25, yt.inserted)
        assertEquals("minecraft", yt.queries.single())

        state = DiscoveryDiagnosticsPolicy.runStarted(state, now = 5L, languageFilter = listOf("en"))
        yt = state.platforms.getValue("YOUTUBE")
        assertEquals(PlatformState.DONE, yt.state)
        assertEquals(75, yt.fetched)
        assertEquals(mapOf("en" to 75), yt.languageHistogram)

        state = DiscoveryDiagnosticsPolicy.runSkipped(state, "pool balanced at quota", now = 6L)
        yt = state.platforms.getValue("YOUTUBE")
        assertEquals(PlatformState.DONE, yt.state)
        assertEquals(75, yt.fetched)
        assertEquals(25, yt.inserted)
        assertEquals(mapOf("en" to 75), yt.languageHistogram)
        assertEquals(listOf("minecraft"), yt.queries)
    }

    @Test
    fun quarantineStatsUseCandidateStorageAndRuntimeErrors() {
        val candidates = listOf(
            item(1, "YOUTUBE"),
            item(2, "YOUTUBE", rejected = true),
            item(3, "YOUTUBE", rejected = true),
            item(4, "YOUTUBE"),
            item(5, "REDDIT"),
        )
        val stats = DiscoveryDiagnosticsPolicy.quarantineStats(
            candidates,
            runtimeErrors = mapOf("YOUTUBE" to "HTTP 404 stream", "X" to "resolver failed"),
        )
        val yt = stats.getValue("YOUTUBE")
        assertEquals(2, yt.rejected)
        assertEquals(4, yt.total)
        assertEquals(0.5, yt.rate, 0.0001)
        assertEquals("HTTP 404 stream", yt.lastError)
        val reddit = stats.getValue("REDDIT")
        assertEquals(0, reddit.rejected)
        assertEquals(1, reddit.total)
        assertEquals(0.0, reddit.rate, 0.0001)
        assertEquals(0, stats.getValue("X").total)
        assertEquals("resolver failed", stats.getValue("X").lastError)
        assertFalse(stats.containsKey("TIKTOK"))

        val refreshed = DiscoveryDiagnosticsPolicy.refreshQuarantine(
            DiscoveryDiagnostics(runtimeErrors = mapOf("YOUTUBE" to "boom")),
            candidates,
        )
        assertEquals(2, refreshed.quarantine.getValue("YOUTUBE").rejected)
        assertEquals("boom", refreshed.quarantine.getValue("YOUTUBE").lastError)
    }

    @Test
    fun runtimeErrorUpdatesQuarantineLastErrorAndPersistsInState() {
        val withQuarantine = DiscoveryDiagnosticsPolicy.refreshQuarantine(
            DiscoveryDiagnostics(),
            listOf(item(1, "TIKTOK"), item(2, "TIKTOK", rejected = true)),
        )
        val updated = DiscoveryDiagnosticsPolicy.recordRuntimeError(
            withQuarantine,
            source = "tiktok",
            reason = "embed player died",
            now = 99L,
        )
        assertEquals("embed player died", updated.runtimeErrors.getValue("TIKTOK"))
        assertEquals(
            "embed player died",
            updated.quarantine.getValue("TIKTOK").lastError,
        )
        assertEquals(1, updated.quarantine.getValue("TIKTOK").rejected)
    }

    @Test
    fun overlayLinesShowEveryPlatformQueryHistogramSkipAndQuarantine() {
        var state = DiscoveryDiagnosticsPolicy.runStarted(
            DiscoveryDiagnosticsPolicy.empty(),
            now = 100L,
            languageFilter = listOf("en", "cs"),
        )
        state = DiscoveryDiagnosticsPolicy.platformFinished(
            state = state,
            source = "YOUTUBE",
            fetched = 4,
            inserted = 2,
            filteredOut = 2,
            languageHistogram = mapOf("en" to 2, "cs" to 1, "de" to 1),
            queries = listOf("minecraft speedrun"),
            error = null,
            throttled = false,
            now = 110L,
        )
        state = DiscoveryDiagnosticsPolicy.platformCooldown(state, "REDDIT", 75_000L, 120L)
        state = DiscoveryDiagnosticsPolicy.platformFinished(
            state, "X", 0, 0, 0, emptyMap(), emptyList(), "boom", false, 130L,
        )
        state = DiscoveryDiagnosticsPolicy.refreshQuarantine(
            state,
            listOf(item(1, "TIKTOK"), item(2, "TIKTOK", rejected = true)),
        )
        state = DiscoveryDiagnosticsPolicy.recordRuntimeError(
            state, "TIKTOK", "HTTP 410 gone", 140L,
        )
        state = DiscoveryDiagnosticsPolicy.runSkipped(state, "no discovery queries available", 150L)

        val lines = DiscoveryDiagnosticsPolicy.overlayLines(state)
        val text = lines.joinToString("\n")
        for (source in SourceWeightPolicy.SOURCES) {
            assertTrue("missing $source in:\n$text", lines.any { it.startsWith(source.padEnd(9)) })
        }
        assertTrue(text.contains("lang=en,cs"))
        assertTrue(text.contains("skip=no discovery queries available"))
        assertTrue(text.contains("queries: minecraft speedrun"))
        assertTrue(text.contains("langs: en=2 cs=1 de=1"))
        assertTrue(text.contains("REDDIT") && text.contains("75s"))
        assertTrue(text.contains("error: boom"))
        assertTrue(text.contains("TIKTOK quarantine 1/2 (50%)"))
        assertTrue(text.contains("HTTP 410 gone"))
    }

    @Test
    fun diagnosticsSnapshotRoundTripsThroughJson() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val state = DiscoveryDiagnosticsPolicy.platformFinished(
            DiscoveryDiagnosticsPolicy.runStarted(
                DiscoveryDiagnosticsPolicy.empty(),
                now = 1L,
                languageFilter = listOf("cs"),
            ),
            "INSTAGRAM",
            fetched = 3,
            inserted = 1,
            filteredOut = 2,
            languageHistogram = mapOf("cs" to 2, "und" to 1),
            queries = listOf("české vaření"),
            error = null,
            throttled = false,
            now = 2L,
        )
        val encoded = json.encodeToString(state)
        val decoded = json.decodeFromString<DiscoveryDiagnostics>(encoded)
        assertEquals(state, DiscoveryDiagnosticsPolicy.ensurePlatforms(decoded))
        // Unknown/older persisted payloads degrade to a fresh full snapshot.
        val fresh = DiscoveryDiagnosticsPolicy.ensurePlatforms(
            json.decodeFromString<DiscoveryDiagnostics>("{}"),
        )
        assertEquals(SourceWeightPolicy.SOURCES, fresh.platforms.keys.toList())
    }
}
