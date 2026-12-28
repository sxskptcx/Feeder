package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityGraphComponents
import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntityRecord
import com.example.feeder.graph.EntitySeedImporter
import com.example.feeder.graph.EntityTextPolicy
import com.example.feeder.graph.JdbcSqlDriver
import com.example.feeder.graph.SeedImportResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

class EntitySyncCoordinatorTest {

    private class FakeAdapter(
        override val sourceId: String,
        override val bucketKey: String = sourceId,
        override val defaultCadenceMs: Long = 60_000L,
        override val enabledByDefault: Boolean = true,
        private val block: suspend (SyncCursor?, EntityHttpClient) -> EntitySyncResult,
    ) : EntitySourceAdapter {
        var fetches: Int = 0
        val cursors = ArrayList<SyncCursor?>()

        override suspend fun fetchBatch(
            cursor: SyncCursor?,
            httpClient: EntityHttpClient,
        ): EntitySyncResult {
            fetches += 1
            cursors += cursor
            return block(cursor, httpClient)
        }
    }

    private fun sampleBatch(
        source: String,
        sourceId: String = "1",
        name: String = "Synced Entity $source",
        nextCursor: String? = "next-page",
        etag: String? = "\"etag-$source\"",
        lastModified: String? = "Mon, 28 Dec 2026 12:00:00 GMT",
        hasMore: Boolean = true,
        rawCount: Int = 3,
    ): EntitySyncResult.Batch = EntitySyncResult.Batch(
        entities = listOf(
            EntityRecord(
                source = source,
                sourceId = sourceId,
                name = name,
                kind = EntityKinds.GAME,
                categories = listOf("Games"),
                tags = listOf("live"),
                popularity = 0.7,
            ),
        ),
        nextCursor = nextCursor?.let { SyncCursor(cursor = it) },
        hasMore = hasMore,
        etag = etag,
        lastModified = lastModified,
        skippedCount = 1,
        rawCount = rawCount,
    )

    private fun seedBytes(
        contentShaOverride: String? = null,
    ): ByteArray {
        val entityLines = listOf(
            listOf(
                "E",
                "1",
                "seed_source",
                "s1",
                "Seed Alpha",
                EntityTextPolicy.normalizeName("Seed Alpha"),
                EntityKinds.GAME,
                "[\"Games\"]",
                "[\"seed\"]",
                "[]",
                "0.400000",
                "",
                "",
                """{"refs":[["seed_source","s1"]]}""",
                "1798466971000",
            ).joinToString("\t"),
            listOf(
                "E",
                "2",
                "seed_source",
                "s2",
                "Seed Beta",
                EntityTextPolicy.normalizeName("Seed Beta"),
                EntityKinds.TOPIC,
                "[\"Topics\"]",
                "[]",
                "[]",
                "0.300000",
                "",
                "",
                """{"refs":[["seed_source","s2"]]}""",
                "1798466971000",
            ).joinToString("\t"),
        )
        val relationLine = listOf("R", "1", "tag", "2", "0.600000").joinToString("\t")
        val contentLines = entityLines + relationLine
        val canonical = contentLines.joinToString("\n") + "\n"
        val contentSha = contentShaOverride ?: sha256Hex(canonical.toByteArray(Charsets.UTF_8))
        val manifest = buildString {
            append("{\"format\":\"feeder.entity_seed\",")
            append("\"magic\":\"${EntitySeedImporter.MAGIC}\",")
            append("\"schema_version\":1,")
            append("\"entity_count\":2,")
            append("\"relation_count\":1,")
            append("\"content_sha256\":\"$contentSha\"}")
        }
        val payload = "${EntitySeedImporter.MAGIC}\nM\t$manifest\n$canonical"
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { gzip ->
            gzip.write(payload.toByteArray(Charsets.UTF_8))
        }
        return out.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private inner class Fixture(
        val driver: JdbcSqlDriver,
        val core: EntityGraphCore,
        val importer: EntitySeedImporter,
        val nowMs: Long = 100_000L,
    ) {
        var now: Long = nowMs
        val clock = RateClock { now }
        val sleeper = RateSleeper { ms -> now += ms }
        var seedOpens: Int = 0

        fun coordinator(
            seed: ByteArray = seedBytes(),
            adapters: List<EntitySourceAdapter>,
            perSourceTimeoutMs: Long = 45_000L,
            runBudgetMs: Long = 180_000L,
        ): EntitySyncCoordinator = EntitySyncCoordinator(
            openGraph = {
                EntityGraphComponents(
                    core = core,
                    seedImporter = importer,
                    seedInputProvider = {
                        seedOpens += 1
                        ByteArrayInputStream(seed)
                    },
                )
            },
            adapterProvider = { adapters },
            clock = clock,
            sleeper = sleeper,
            perSourceTimeoutMs = perSourceTimeoutMs,
            runBudgetMs = runBudgetMs,
        )
    }

    private fun withFixture(block: suspend CoroutineScope.(Fixture) -> Unit) = runBlocking {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver).also { it.initialize() }
            block(Fixture(driver, core, EntitySeedImporter(core, driver)))
        }
    }

    @Test
    fun `seed import always runs before adapters and failed seed skips adapters without wiping`() = withFixture { fixture ->
        val events = ArrayList<String>()
        val adapter = FakeAdapter("alpha") { _, _ ->
            events += "adapter"
            assertEquals(2L, fixture.core.countEntities())
            assertEquals(1L, fixture.core.countRelations())
            EntitySyncResult.Batch(entities = emptyList())
        }
        val coordinator = fixture.coordinator(adapters = listOf(adapter))
        val summary = coordinator.runSync(mode = SyncMode.DELTA)
        assertTrue(summary.seedResult is SeedImportResult.Imported)
        assertEquals(1, fixture.seedOpens)
        assertEquals(listOf("adapter"), events)
        assertEquals(1, adapter.fetches)
        assertTrue(coordinator.status.value is EntityHydrationStatus.Complete)

        // Second run is an AlreadyCurrent no-op and still precedes adapter execution.
        val second = coordinator.runSync(mode = SyncMode.MANUAL)
        assertTrue(second.seedResult is SeedImportResult.AlreadyCurrent)
        assertEquals(2, fixture.seedOpens)
        assertEquals(2, adapter.fetches)

        // Live row + state that must survive a corrupt seed import failure.
        val liveId = fixture.core.upsertEntity(
            EntityRecord(
                source = "live",
                sourceId = "keep",
                name = "Keep Me",
                kind = EntityKinds.GAME,
            ),
        )
        val badAdapter = FakeAdapter("never") { _, _ ->
            fail("adapter must not run after failed seed import")
            EntitySyncResult.Batch(entities = emptyList())
        }
        val failing = fixture.coordinator(seed = seedBytes(contentShaOverride = "0".repeat(64)), adapters = listOf(badAdapter))
        val failedSummary = failing.runSync(mode = SyncMode.DELTA)
        val seedFailure = failedSummary.seedResult
        assertTrue("expected Failed seed, got $seedFailure", seedFailure is SeedImportResult.Failed)
        assertTrue(failedSummary.outcomes.isEmpty())
        assertEquals(0, badAdapter.fetches)
        assertTrue(failing.status.value is EntityHydrationStatus.Error)
        assertNotNull(fixture.core.entityById(liveId))
        assertEquals(3L, fixture.core.countEntities())
        assertEquals(1L, fixture.core.countRelations())
    }

    @Test
    fun `delta skips not due and cooling sources while committing due batch cursor and counts immediately`() =
        withFixture { fixture ->
            val now = fixture.now
            val store = SyncCursorStore(fixture.core, fixture.clock)
            store.markSuccess(
                source = "notdue",
                nowMs = now - 1_000L,
                cursor = "stale-page",
            )
            fixture.core.saveQuota(
                com.example.feeder.graph.SyncQuota(
                    source = "cooling",
                    window = HostRateLimiter.WINDOW_BACKOFF,
                    used = 0,
                    limit = 0,
                    resetAt = now + 60_000L,
                ),
            )
            var observerSawCursor: String? = null
            var observerSawEtag: String? = null
            val notDue = FakeAdapter("notdue", defaultCadenceMs = 60_000L) { _, _ ->
                EntitySyncResult.Batch(entities = emptyList())
            }
            val cooling = FakeAdapter("cooling") { _, _ ->
                EntitySyncResult.Batch(entities = emptyList())
            }
            val due = FakeAdapter("due") { _, _ ->
                sampleBatch(
                    source = "due",
                    name = "Due Entity",
                    nextCursor = "page-2",
                    etag = "\"due-etag\"",
                    lastModified = "Mon, 28 Dec 2026 12:00:00 GMT",
                    rawCount = 5,
                )
            }
            val observer = FakeAdapter("observer") { _, _ ->
                val persisted = SyncCursorStore(fixture.core, fixture.clock).read("due")
                observerSawCursor = persisted?.cursor
                observerSawEtag = persisted?.etag
                EntitySyncResult.Batch(entities = emptyList())
            }
            val coordinator = fixture.coordinator(adapters = listOf(notDue, cooling, due, observer))
            val summary = coordinator.runSync(mode = SyncMode.DELTA)

            assertTrue(summary.seedResult is SeedImportResult.Imported)
            val bySource = summary.outcomes.associateBy { it.sourceId }
            assertEquals(SourceSyncStatus.SKIPPED_NOT_DUE, bySource.getValue("notdue").status)
            assertEquals(SourceSyncStatus.SKIPPED_BACKOFF, bySource.getValue("cooling").status)
            assertEquals(SourceSyncStatus.SYNCED, bySource.getValue("due").status)
            assertEquals(SourceSyncStatus.SYNCED, bySource.getValue("observer").status)
            assertEquals(0, notDue.fetches)
            assertEquals(0, cooling.fetches)
            assertEquals(1, due.fetches)
            assertEquals(1, observer.fetches)

            // Committed before the next adapter ran.
            assertEquals("page-2", observerSawCursor)
            assertEquals("\"due-etag\"", observerSawEtag)
            val checkpoint = checkNotNull(store.read("due"))
            assertEquals("page-2", checkpoint.cursor)
            assertEquals("\"due-etag\"", checkpoint.etag)
            assertEquals("Mon, 28 Dec 2026 12:00:00 GMT", checkpoint.lastModified)
            assertEquals(now, checkpoint.lastSuccessAt)
            assertEquals(SyncStatus.OK, checkpoint.status)
            assertEquals(1, checkpoint.itemCount)
            assertEquals(5, checkpoint.totalCount)
            assertTrue(fixture.core.searchEntities("Due Entity").any { it.entity.name == "Due Entity" })
        }

    @Test
    fun `fault isolation maps failures and cancellation propagates`() = withFixture { fixture ->
        val now = fixture.now
        val failed = FakeAdapter("failed") { _, _ ->
            EntitySyncResult.Failed("upstream exploded", retryable = true)
        }
        val io = FakeAdapter("io") { _, _ -> throw IOException("socket down") }
        val rate = FakeAdapter("rate") { _, _ -> EntitySyncResult.RateLimited(30_000L) }
        val unavailable = FakeAdapter("unavailable") { _, _ -> EntitySyncResult.Unavailable("blocked feed") }
        val notModified = FakeAdapter("notmod") { _, _ -> EntitySyncResult.NotModified(etag = "\"cached-etag\"") }
        val success = FakeAdapter("success") { _, _ ->
            sampleBatch(source = "success", name = "Survivor", nextCursor = null, hasMore = false, rawCount = 1)
        }
        val coordinator = fixture.coordinator(
            adapters = listOf(failed, io, rate, unavailable, notModified, success),
        )
        val summary = coordinator.runSync(mode = SyncMode.DELTA)
        val bySource = summary.outcomes.associateBy { it.sourceId }
        assertEquals(SourceSyncStatus.FAILED, bySource.getValue("failed").status)
        assertTrue(bySource.getValue("failed").retryable)
        assertEquals(SourceSyncStatus.FAILED, bySource.getValue("io").status)
        assertTrue(bySource.getValue("io").retryable)
        assertEquals(SourceSyncStatus.RATE_LIMITED, bySource.getValue("rate").status)
        assertFalse(bySource.getValue("rate").retryable)
        assertEquals(SourceSyncStatus.UNAVAILABLE, bySource.getValue("unavailable").status)
        assertEquals(SourceSyncStatus.NOT_MODIFIED, bySource.getValue("notmod").status)
        assertEquals(SourceSyncStatus.SYNCED, bySource.getValue("success").status)
        assertTrue(fixture.core.searchEntities("Survivor").any { it.entity.name == "Survivor" })

        val store = SyncCursorStore(fixture.core, fixture.clock)
        val failedState = checkNotNull(store.read("failed"))
        assertEquals(SyncStatus.ERROR, failedState.status)
        assertEquals("upstream exploded", failedState.error)
        val ioState = checkNotNull(store.read("io"))
        assertEquals(SyncStatus.ERROR, ioState.status)
        assertTrue(ioState.error.contains("socket down"))
        val rateState = checkNotNull(store.read("rate"))
        assertEquals(SyncStatus.ERROR, rateState.status)
        assertTrue(rateState.error.contains("Rate limited"))
        assertEquals(now + 30_000L, rateState.nextAllowedAt)
        assertEquals(
            now + 30_000L,
            fixture.core.loadQuota("rate", HostRateLimiter.WINDOW_BACKOFF)?.resetAt,
        )
        val unavailableState = checkNotNull(store.read("unavailable"))
        assertEquals(SyncStatus.ERROR, unavailableState.status)
        assertTrue(unavailableState.error.contains("Unavailable"))
        val notModifiedState = checkNotNull(store.read("notmod"))
        assertEquals(SyncStatus.OK, notModifiedState.status)
        assertEquals(now, notModifiedState.lastSuccessAt)
        assertEquals("\"cached-etag\"", notModifiedState.etag)

        val never = FakeAdapter("never") { _, _ -> EntitySyncResult.Batch(entities = emptyList()) }
        val cancelling = FakeAdapter("cancel") { _, _ -> throw CancellationException("stop now") }
        val cancelCoordinator = fixture.coordinator(adapters = listOf(cancelling, never))
        try {
            cancelCoordinator.runSync(mode = SyncMode.MANUAL)
            fail("expected CancellationException to propagate")
        } catch (error: CancellationException) {
            assertEquals("stop now", error.message)
        }
        assertEquals(0, never.fetches)
        assertEquals(EntityHydrationStatus.Idle, cancelCoordinator.status.value)
    }

    @Test
    fun `manual sync bypasses cadence but still honors persisted backoff`() = withFixture { fixture ->
        val now = fixture.now
        val store = SyncCursorStore(fixture.core, fixture.clock)
        store.markSuccess(source = "manual", nowMs = now - 500L, cursor = "keep-cursor")
        val adapter = FakeAdapter("manual", defaultCadenceMs = 3_600_000L) { cursor, _ ->
            sampleBatch(
                source = "manual",
                name = "Manual Entity",
                nextCursor = cursor?.cursor?.let { "$it-next" },
                rawCount = 1,
            )
        }
        val coordinator = fixture.coordinator(adapters = listOf(adapter))

        val delta = coordinator.runSync(mode = SyncMode.DELTA)
        assertEquals(SourceSyncStatus.SKIPPED_NOT_DUE, delta.outcomes.single().status)
        assertEquals(0, adapter.fetches)

        val manual = coordinator.runSync(mode = SyncMode.MANUAL)
        assertEquals(SourceSyncStatus.SYNCED, manual.outcomes.single().status)
        assertEquals(1, adapter.fetches)
        assertEquals("keep-cursor", adapter.cursors.single()?.cursor)

        HostRateLimiter(fixture.core, fixture.clock, fixture.sleeper)
            .recordBackoff("manual", 120_000L, nowMs = now)
        val manualCooling = coordinator.runSync(mode = SyncMode.MANUAL)
        assertEquals(SourceSyncStatus.SKIPPED_BACKOFF, manualCooling.outcomes.single().status)
        assertEquals(1, adapter.fetches)
    }

    @Test
    fun `tvmaze prefers update feed cursor after a successful checkpoint`() = withFixture { fixture ->
        val store = SyncCursorStore(fixture.core, fixture.clock)
        store.markSuccess(source = "tvmaze", nowMs = fixture.now - 60_000L, cursor = "4")
        val adapter = FakeAdapter("tvmaze") { cursor, _ ->
            assertEquals("updates:week:0", cursor?.cursor)
            assertEquals(null, cursor?.etag)
            sampleBatch(source = "tvmaze", name = "TV Update", nextCursor = null, hasMore = false, rawCount = 1)
        }
        val coordinator = fixture.coordinator(adapters = listOf(adapter))
        val summary = coordinator.runSync(mode = SyncMode.DELTA)
        assertEquals(SourceSyncStatus.SYNCED, summary.outcomes.single().status)
        assertEquals(1, adapter.fetches)
    }

    @Test
    fun `retry decision retries only transient all-retryable failures within max attempts`() = withFixture { fixture ->
        val seedOk = SeedImportResult.AlreadyCurrent(2, 1, 1, "sha")
        val seedBad = SeedImportResult.Failed("bad seed")
        fun summary(
            seed: SeedImportResult = seedOk,
            outcomes: List<SourceSyncOutcome> = emptyList(),
        ) = SyncRunSummary(
            mode = SyncMode.DELTA,
            seedResult = seed,
            outcomes = outcomes,
            startedAt = 0L,
            finishedAt = 1L,
            durationMs = 1L,
            finalEntityCount = 2L,
            finalRelationCount = 1L,
        )

        val seedFailure = summary(seed = seedBad)
        assertEquals(SyncRetryDecision.RETRY, EntitySyncCoordinator.retryDecision(seedFailure, runAttemptCount = 0, maxAttempts = 3))
        assertEquals(SyncRetryDecision.SUCCESS, EntitySyncCoordinator.retryDecision(seedFailure, runAttemptCount = 2, maxAttempts = 3))

        val allRetryable = summary(
            outcomes = listOf(
                SourceSyncOutcome(sourceId = "a", status = SourceSyncStatus.FAILED, retryable = true, error = "io"),
                SourceSyncOutcome(sourceId = "b", status = SourceSyncStatus.TIMED_OUT, retryable = true, error = "timeout"),
            ),
        )
        assertEquals(SyncRetryDecision.RETRY, EntitySyncCoordinator.retryDecision(allRetryable, runAttemptCount = 0, maxAttempts = 3))
        assertEquals(SyncRetryDecision.RETRY, EntitySyncCoordinator.retryDecision(allRetryable, runAttemptCount = 1, maxAttempts = 3))
        assertEquals(SyncRetryDecision.SUCCESS, EntitySyncCoordinator.retryDecision(allRetryable, runAttemptCount = 2, maxAttempts = 3))

        val partial = summary(
            outcomes = listOf(
                SourceSyncOutcome(sourceId = "a", status = SourceSyncStatus.SYNCED),
                SourceSyncOutcome(sourceId = "b", status = SourceSyncStatus.FAILED, retryable = true),
            ),
        )
        assertEquals(SyncRetryDecision.SUCCESS, EntitySyncCoordinator.retryDecision(partial, runAttemptCount = 0, maxAttempts = 5))

        val plusNotModified = summary(
            outcomes = listOf(
                SourceSyncOutcome(sourceId = "a", status = SourceSyncStatus.NOT_MODIFIED),
                SourceSyncOutcome(sourceId = "b", status = SourceSyncStatus.FAILED, retryable = true),
            ),
        )
        assertEquals(SyncRetryDecision.SUCCESS, EntitySyncCoordinator.retryDecision(plusNotModified, runAttemptCount = 0, maxAttempts = 5))

        val skipped = summary(
            outcomes = listOf(
                SourceSyncOutcome(sourceId = "a", status = SourceSyncStatus.SKIPPED_NOT_DUE),
                SourceSyncOutcome(sourceId = "b", status = SourceSyncStatus.SKIPPED_BACKOFF),
            ),
        )
        assertEquals(SyncRetryDecision.SUCCESS, EntitySyncCoordinator.retryDecision(skipped, runAttemptCount = 0, maxAttempts = 5))
        assertEquals(SyncRetryDecision.SUCCESS, EntitySyncCoordinator.retryDecision(summary(), runAttemptCount = 0, maxAttempts = 5))

        val rateLimited = summary(outcomes = listOf(SourceSyncOutcome(sourceId = "r", status = SourceSyncStatus.RATE_LIMITED)))
        assertEquals(SyncRetryDecision.SUCCESS, EntitySyncCoordinator.retryDecision(rateLimited, runAttemptCount = 0, maxAttempts = 5))

        val mixedNonRetryable = summary(
            outcomes = listOf(
                SourceSyncOutcome(sourceId = "a", status = SourceSyncStatus.FAILED, retryable = true),
                SourceSyncOutcome(sourceId = "b", status = SourceSyncStatus.UNAVAILABLE),
            ),
        )
        assertEquals(SyncRetryDecision.SUCCESS, EntitySyncCoordinator.retryDecision(mixedNonRetryable, runAttemptCount = 0, maxAttempts = 5))
        // Touch fixture so the helper stays exercised inside a real DB context.
        assertEquals(0L, fixture.core.countEntities())
    }

    @Test
    fun `mutex serializes overlapping seed and sync runs`() = withFixture { fixture ->
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val sequence = AtomicInteger(0)
        val events = Collections.synchronizedList(ArrayList<String>())
        val adapter = FakeAdapter("slow") { _, _ ->
            val index = sequence.getAndIncrement()
            events += "enter:$index"
            if (index == 0) {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
            events += "exit:$index"
            EntitySyncResult.Batch(
                entities = listOf(
                    EntityRecord(
                        source = "slow",
                        sourceId = "entity-$index",
                        name = "Slow Entity $index",
                        kind = EntityKinds.GAME,
                    ),
                ),
            )
        }
        val coordinator = fixture.coordinator(adapters = listOf(adapter))
        val first = async { coordinator.runSync(mode = SyncMode.MANUAL) }
        firstEntered.await()
        val second = async { coordinator.runSync(mode = SyncMode.MANUAL) }
        // Give the second run time to reach the mutex entrance; it must wait.
        yield()
        delay(50)
        assertEquals(1, sequence.get())
        releaseFirst.complete(Unit)
        val firstSummary = first.await()
        val secondSummary = second.await()
        assertEquals(2, adapter.fetches)
        assertEquals(listOf("enter:0", "exit:0", "enter:1", "exit:1"), events.toList())
        assertEquals(2, fixture.seedOpens)
        assertTrue(firstSummary.seedResult is SeedImportResult.Imported)
        assertTrue(secondSummary.seedResult is SeedImportResult.AlreadyCurrent)
        assertEquals(SourceSyncStatus.SYNCED, firstSummary.outcomes.single().status)
        assertEquals(SourceSyncStatus.SYNCED, secondSummary.outcomes.single().status)
        assertEquals(4L, fixture.core.countEntities())
    }

    @Test
    fun `reset and rebuild clears live rows and reimports seed`() = withFixture { fixture ->
        val adapter = FakeAdapter("alpha") { _, _ -> EntitySyncResult.Batch(entities = emptyList()) }
        val coordinator = fixture.coordinator(adapters = listOf(adapter))
        coordinator.runSync(mode = SyncMode.DELTA)
        assertEquals(1, adapter.fetches)
        assertNotNull(fixture.core.loadSyncState("alpha"))
        fixture.core.saveQuota(
            com.example.feeder.graph.SyncQuota(
                source = "alpha",
                window = "test",
                used = 1,
                limit = 1,
                resetAt = fixture.now,
            ),
        )
        val liveId = fixture.core.upsertEntity(
            EntityRecord(source = "live", sourceId = "x", name = "Live Row", kind = EntityKinds.GAME),
        )
        assertEquals(3L, fixture.core.countEntities())
        val rebuilt = coordinator.resetAndRebuild()
        assertTrue(rebuilt.seedResult is SeedImportResult.Imported)
        assertEquals(null, rebuilt.mode)
        assertTrue(rebuilt.outcomes.isEmpty())
        assertEquals("reset must not contact live adapters", 1, adapter.fetches)
        assertEquals(2L, fixture.core.countEntities())
        assertEquals(1L, fixture.core.countRelations())
        assertEquals(null, fixture.core.loadSyncState("alpha"))
        assertEquals(null, fixture.core.loadQuota("alpha", "test"))
        assertNotNull(fixture.core.meta(EntitySeedImporter.META_SEED_IMPORTED_AT))
        val complete = coordinator.status.value as? EntityHydrationStatus.Complete
        assertNotNull(complete)
        assertEquals(null, complete!!.summary.mode)
        // Old live row id is gone after the clear.
        assertEquals(null, fixture.core.entityById(liveId))
    }

    @Test
    fun `reset and rebuild is seed only and leaves live sync state cleared`() = withFixture { fixture ->
        val adapter = FakeAdapter("alpha") { _, _ ->
            fail("resetAndRebuild must not contact live adapters")
            EntitySyncResult.Batch(entities = emptyList())
        }
        val coordinator = fixture.coordinator(adapters = listOf(adapter))
        SyncCursorStore(fixture.core, fixture.clock)
            .markSuccess("alpha", nowMs = fixture.now, cursor = "stale-cursor")
        fixture.core.saveQuota(
            com.example.feeder.graph.SyncQuota(
                source = "alpha",
                window = HostRateLimiter.WINDOW_BACKOFF,
                used = 0,
                limit = 0,
                resetAt = fixture.now + 60_000L,
            ),
        )
        val summary = coordinator.resetAndRebuild()
        assertTrue(summary.seedResult is SeedImportResult.Imported)
        assertEquals(null, summary.mode)
        assertTrue(summary.outcomes.isEmpty())
        assertEquals(0, adapter.fetches)
        assertEquals(2L, fixture.core.countEntities())
        assertEquals(1L, fixture.core.countRelations())
        assertEquals(null, fixture.core.loadSyncState("alpha"))
        assertEquals(null, fixture.core.loadQuota("alpha", HostRateLimiter.WINDOW_BACKOFF))
        val complete = coordinator.status.value as? EntityHydrationStatus.Complete
        assertNotNull(complete)
        assertEquals(null, complete!!.summary.mode)
    }
}
