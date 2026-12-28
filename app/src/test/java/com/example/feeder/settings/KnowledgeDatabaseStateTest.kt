package com.example.feeder.settings

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntityRecord
import com.example.feeder.graph.EntitySeedImporter
import com.example.feeder.graph.JdbcSqlDriver
import com.example.feeder.graph.SyncQuota
import com.example.feeder.graph.sync.EntityHydrationStatus
import com.example.feeder.graph.sync.EntitySourceAdapter
import com.example.feeder.graph.sync.EntitySourceRegistry
import com.example.feeder.graph.sync.EntitySyncResult
import com.example.feeder.graph.sync.HostRateLimiter
import com.example.feeder.graph.sync.SyncCursor
import com.example.feeder.graph.sync.SyncCursorStore
import com.example.feeder.graph.sync.SyncRunSummary
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KnowledgeDatabaseStateTest {

    private class FakeAttributionAdapter(
        override val sourceId: String,
        override val enabledByDefault: Boolean = true,
        override val attributionNote: String? = null,
        override val disabledReason: String? = null,
    ) : EntitySourceAdapter {
        override val bucketKey: String = sourceId
        override val defaultCadenceMs: Long = 60_000L

        override suspend fun fetchBatch(
            cursor: SyncCursor?,
            httpClient: com.example.feeder.graph.sync.EntityHttpClient,
        ): EntitySyncResult = EntitySyncResult.NotModified()
    }

    @Test
    fun `empty database maps to empty seed state with never synced active and disabled sources`() {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver).also { it.initialize() }
            val state = KnowledgeDatabaseStateMapper.fromCore(
                core = core,
                status = EntityHydrationStatus.Idle,
                nowMs = 1_000_000L,
            )

            assertFalse(state.loading)
            assertEquals(0L, state.totalEntities)
            assertEquals(0L, state.totalRelations)
            assertEquals(KnowledgeSeedStatus.EMPTY, state.seedStatus)
            assertNull(state.seedVersion)
            assertEquals("Never", state.lastSyncedLabel)
            assertTrue(state.kinds.isEmpty())
            assertEquals(21, state.sources.size)
            assertTrue(
                state.sources.all {
                    it.enabled &&
                        it.statusLabel == "Not synced yet" &&
                        it.ingestedLabel == null &&
                        it.cooldownLabel == null &&
                        it.error == null
                },
            )
            assertEquals(listOf("itchio", "jikan"), state.disabledSources.map { it.sourceId })
            assertTrue(state.disabledSources.all { !it.enabled && it.statusLabel == "Disabled" })
            assertTrue(
                state.disabledSources.first { it.sourceId == "itchio" }
                    .disabledReason.orEmpty().contains("Blocked"),
            )
            assertTrue(
                state.disabledSources.first { it.sourceId == "jikan" }
                    .disabledReason.orEmpty().contains("Disabled"),
            )
            assertTrue(state.attributions.any { it.contains("FreeToGame") })
            assertTrue(state.attributions.any { it.contains("CC0") })
            assertTrue(state.attributions.any { it.contains("CC BY-SA 4.0") })
            assertEquals(state.attributions.size, state.attributions.distinct().size)
        }
    }

    @Test
    fun `seeded database exposes counts sorted descending and still reports never synced`() {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver).also { it.initialize() }
            repeat(3) { index ->
                core.upsertEntity(
                    EntityRecord(
                        source = "seed",
                        sourceId = "game-$index",
                        name = "Seeded Game $index",
                        kind = EntityKinds.GAME,
                    ),
                )
            }
            repeat(2) { index ->
                core.upsertEntity(
                    EntityRecord(
                        source = "seed",
                        sourceId = "show-$index",
                        name = "Seeded Show $index",
                        kind = EntityKinds.TV_SHOW,
                    ),
                )
            }
            val creatorId = core.upsertEntity(
                EntityRecord(
                    source = "seed",
                    sourceId = "creator-1",
                    name = "Seeded Creator",
                    kind = EntityKinds.CREATOR,
                ),
            )
            val artistId = core.upsertEntity(
                EntityRecord(
                    source = "seed",
                    sourceId = "artist-1",
                    name = "Seeded Artist",
                    kind = EntityKinds.MUSIC_ARTIST,
                ),
            )
            core.insertRelation(creatorId, "created", artistId, 0.7)
            core.setMeta(EntitySeedImporter.META_SEED_SCHEMA_VERSION, "1")
            core.setMeta(EntitySeedImporter.META_SEED_IMPORTED_AT, "500000")
            core.setMeta(EntitySeedImporter.META_SEED_ENTITY_COUNT, "7")
            core.setMeta(EntitySeedImporter.META_SEED_RELATION_COUNT, "1")

            val state = KnowledgeDatabaseStateMapper.fromCore(
                core = core,
                status = EntityHydrationStatus.Idle,
                nowMs = 1_000_000L,
            )

            assertEquals(KnowledgeSeedStatus.SEEDED, state.seedStatus)
            assertEquals(1, state.seedVersion)
            assertEquals(500_000L, state.seedImportedAt)
            assertEquals(7L, state.totalEntities)
            assertEquals(1L, state.totalRelations)
            assertEquals(
                listOf(
                    EntityKindCount(EntityKinds.GAME, 3L),
                    EntityKindCount(EntityKinds.TV_SHOW, 2L),
                    EntityKindCount(EntityKinds.CREATOR, 1L),
                    EntityKindCount(EntityKinds.MUSIC_ARTIST, 1L),
                ),
                state.kinds,
            )
            assertEquals("Never", state.lastSyncedLabel)
            assertEquals(0L, state.lastSyncedAt)
        }
    }

    @Test
    fun `seeding syncing complete and error hydration states map to progress presentations`() {
        val importing = KnowledgeDatabaseFormat.present(
            EntityHydrationStatus.Seeding(
                com.example.feeder.graph.SeedImportPhase.Importing(
                    entities = 50,
                    relations = 10,
                    totalEntities = 100,
                    totalRelations = 20,
                ),
            ),
        )
        assertEquals("Importing seed", importing.label)
        assertTrue(importing.busy)
        assertFalse(importing.isError)
        assertNotNull(importing.progress)
        assertEquals(0.5f, importing.progress!!, 0.001f)
        assertTrue(importing.detail.orEmpty().contains("50 / 100"))

        val checking = KnowledgeDatabaseFormat.present(
            EntityHydrationStatus.Seeding(com.example.feeder.graph.SeedImportPhase.Checking),
        )
        assertTrue(checking.busy)
        assertNull(checking.progress)

        val syncing = KnowledgeDatabaseFormat.present(
            EntityHydrationStatus.Syncing(
                sourceId = "musicbrainz",
                completed = 3,
                total = 21,
            ),
        )
        assertEquals("Syncing musicbrainz", syncing.label)
        assertTrue(syncing.busy)
        assertEquals("3 / 21 sources", syncing.detail)
        assertEquals(3f / 21f, syncing.progress!!, 0.001f)

        val complete = KnowledgeDatabaseFormat.present(
            EntityHydrationStatus.Complete(
                SyncRunSummary(
                    mode = null,
                    seedResult = com.example.feeder.graph.SeedImportResult.AlreadyCurrent(
                        entityCount = 7,
                        relationCount = 1,
                        schemaVersion = 1,
                        contentSha256 = "sha",
                    ),
                    outcomes = emptyList(),
                    startedAt = 10L,
                    finishedAt = 20L,
                    durationMs = 10L,
                    finalEntityCount = 7L,
                    finalRelationCount = 1L,
                ),
            ),
        )
        assertEquals("Up to date", complete.label)
        assertFalse(complete.busy)
        assertEquals("Bundled seed ready", complete.detail)

        val failed = KnowledgeDatabaseFormat.present(
            EntityHydrationStatus.Error("<html><body>Boom</body></html>"),
        )
        assertEquals("Error", failed.label)
        assertTrue(failed.isError)
        assertEquals("Boom", failed.detail)

        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver).also { it.initialize() }
            val seedingState = KnowledgeDatabaseStateMapper.fromCore(
                core = core,
                status = EntityHydrationStatus.Seeding(
                    com.example.feeder.graph.SeedImportPhase.Importing(1, 0, 10, 0),
                ),
                nowMs = 100L,
            )
            assertEquals(KnowledgeSeedStatus.IMPORTING, seedingState.seedStatus)
            assertTrue(seedingState.hydrationBusy)
            assertEquals(0.1f, seedingState.hydrationProgress!!, 0.001f)

            val errorState = KnowledgeDatabaseStateMapper.fromCore(
                core = core,
                status = EntityHydrationStatus.Error("disk <b>full</b>"),
                nowMs = 100L,
            )
            assertEquals(KnowledgeSeedStatus.ERROR, errorState.seedStatus)
            assertTrue(errorState.hydrationIsError)
            assertEquals("disk full", errorState.hydrationDetail)
        }
    }

    @Test
    fun `cooling source reports backoff countdown ingested counts and last sync age`() {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver).also { it.initialize() }
            val now = 10_000_000L
            val cursorStore = SyncCursorStore(core)
            cursorStore.markSuccess(
                source = "musicbrainz",
                nowMs = now - 300_000L,
                cursor = "slice=2",
                itemCount = 40,
                totalCount = 100,
            )
            core.saveQuota(
                SyncQuota(
                    source = "musicbrainz",
                    window = HostRateLimiter.WINDOW_BACKOFF,
                    resetAt = now + 125_000L,
                ),
            )

            val state = KnowledgeDatabaseStateMapper.fromCore(
                core = core,
                status = EntityHydrationStatus.Idle,
                nowMs = now,
            )
            val row = state.sources.first { it.sourceId == "musicbrainz" }
            assertEquals("Synced", row.statusLabel)
            assertEquals("40 / 100 ingested", row.ingestedLabel)
            assertEquals("Cooling down · 2m 5s", row.cooldownLabel)
            assertEquals("5m ago", row.lastSyncedLabel)
            assertNull(row.error)
            assertEquals(now - 300_000L, state.lastSyncedAt)
            assertEquals("5m ago", state.lastSyncedLabel)
        }
    }

    @Test
    fun `error sanitization strips html and stack traces and truncates source errors`() {
        assertEquals(
            "429 Too Many Requests",
            KnowledgeDatabaseFormat.sanitizeError(
                "<html><body><h1>429 Too Many Requests</h1></body></html>",
            ),
        )
        assertEquals(
            "java.lang.IllegalStateException: boom",
            KnowledgeDatabaseFormat.sanitizeError(
                "java.lang.IllegalStateException: boom\n" +
                    "\tat com.example.Foo.bar(Foo.kt:12)\n" +
                    "\tat com.example.Baz.qux(Baz.kt:99)",
            ),
        )
        val truncated = KnowledgeDatabaseFormat.sanitizeError("x".repeat(300), maxChars = 140)
        assertEquals(140, truncated.length)
        assertTrue(truncated.endsWith("…"))
        assertEquals("", KnowledgeDatabaseFormat.sanitizeError("<div>   </div>"))
        assertEquals("", KnowledgeDatabaseFormat.sanitizeError("   "))

        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver).also { it.initialize() }
            val now = 2_000_000L
            SyncCursorStore(core).markFailure(
                source = "steamspy",
                error = "<div>503 Service Unavailable " + "x".repeat(240) + "</div>",
                nowMs = now,
            )
            val state = KnowledgeDatabaseStateMapper.fromCore(
                core = core,
                status = EntityHydrationStatus.Idle,
                nowMs = now,
            )
            val row = state.sources.first { it.sourceId == "steamspy" }
            assertEquals("Error", row.statusLabel)
            val error = row.error
            assertNotNull(error)
            assertTrue(error!!.contains("503 Service Unavailable"))
            assertFalse(error.contains("<"))
            assertFalse(error.contains(">"))
            assertTrue(error.length <= 140)
            assertTrue(error.endsWith("…"))
        }
    }

    @Test
    fun `attribution list dedupes enabled notes and ignores disabled or blank entries`() {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver).also { it.initialize() }
            val adapters = listOf(
                FakeAttributionAdapter(sourceId = "a", attributionNote = "Same note"),
                FakeAttributionAdapter(sourceId = "b", attributionNote = "Same note "),
                FakeAttributionAdapter(sourceId = "c", attributionNote = "Second note"),
                FakeAttributionAdapter(sourceId = "d", attributionNote = null),
                FakeAttributionAdapter(sourceId = "e", attributionNote = "   "),
                FakeAttributionAdapter(
                    sourceId = "f",
                    enabledByDefault = false,
                    attributionNote = "Disabled source note",
                    disabledReason = "Blocked in tests",
                ),
            )
            val state = KnowledgeDatabaseStateMapper.fromCore(
                core = core,
                status = EntityHydrationStatus.Idle,
                nowMs = 100L,
                adapters = adapters,
            )
            assertEquals(listOf("Same note", "Second note"), state.attributions)
            assertEquals(5, state.sources.size)
            assertEquals(1, state.disabledSources.size)
            assertEquals("f", state.disabledSources.single().sourceId)
            assertEquals("Blocked in tests", state.disabledSources.single().disabledReason)
        }
    }

    @Test
    fun `relative last synced and cooldown formatting helpers cover never and edges`() {
        val now = 1_800_000_000_000L
        assertEquals("Never", KnowledgeDatabaseFormat.formatLastSynced(0L, now))
        assertEquals("Never", KnowledgeDatabaseFormat.formatLastSynced(-1L, now))
        assertEquals("Just now", KnowledgeDatabaseFormat.formatLastSynced(now - 30_000L, now))
        assertEquals("5m ago", KnowledgeDatabaseFormat.formatLastSynced(now - 5 * 60_000L, now))
        assertEquals("2h ago", KnowledgeDatabaseFormat.formatLastSynced(now - 2 * 3_600_000L, now))
        assertEquals("3d ago", KnowledgeDatabaseFormat.formatLastSynced(now - 3 * 86_400_000L, now))
        val older = KnowledgeDatabaseFormat.formatLastSynced(now - 400L * 86_400_000L, now)
        assertFalse(older == "Never")
        assertFalse(older.endsWith("ago"))

        assertNull(KnowledgeDatabaseFormat.formatCooldownRemaining(0L))
        assertNull(KnowledgeDatabaseFormat.formatCooldownRemaining(-5L))
        assertEquals("30s", KnowledgeDatabaseFormat.formatCooldownRemaining(29_001L))
        assertEquals("2m", KnowledgeDatabaseFormat.formatCooldownRemaining(120_000L))
        assertEquals("2m 5s", KnowledgeDatabaseFormat.formatCooldownRemaining(125_000L))
        assertEquals("1h 3m", KnowledgeDatabaseFormat.formatCooldownRemaining(3_780_000L))
        assertEquals(
            "2d 4h",
            KnowledgeDatabaseFormat.formatCooldownRemaining(2 * 86_400_000L + 4 * 3_600_000L),
        )
        assertEquals("78,855", KnowledgeDatabaseFormat.formatCount(78_855L))
    }

    @Test
    fun `loader reads the database off the caller thread and uses the live status provider`() = runBlocking {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver).also { it.initialize() }
            val callerThread = Thread.currentThread()
            var openThread: Thread? = null
            var status: EntityHydrationStatus = EntityHydrationStatus.Idle
            val loader = KnowledgeDatabaseStateLoader(
                openCore = {
                    openThread = Thread.currentThread()
                    core
                },
                statusProvider = { status },
                clock = { 5_000L },
            )

            val idleState = loader.load()
            assertNotNull(openThread)
            assertNotEquals(callerThread, openThread)
            assertFalse(idleState.loading)
            assertEquals(KnowledgeSeedStatus.EMPTY, idleState.seedStatus)
            assertEquals("Ready", idleState.hydrationLabel)

            status = EntityHydrationStatus.Syncing("tvmaze", completed = 1, total = 2)
            val syncingState = loader.load()
            assertEquals("Syncing tvmaze", syncingState.hydrationLabel)
            assertTrue(syncingState.hydrationBusy)
            assertEquals(0.5f, syncingState.hydrationProgress!!, 0.001f)
        }
    }
}
