package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntityRecord
import com.example.feeder.graph.JdbcSqlDriver
import com.example.feeder.graph.SyncQuota
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EntitySourceRegistryTest {

    @Test
    fun `registry includes every implemented adapter and excludes disabled defaults`() {
        val expectedAll = setOf(
            "steamspy",
            "steam_store",
            "freetogame",
            "cheapshark",
            "itchio",
            "musicbrainz",
            "tvmaze",
            "anilist",
            "jikan",
            "itunes_rss",
            "itunes_search",
            "wikidata",
            "wikipedia",
            "open_library",
            "hn_firebase",
            "hn_algolia",
            "arxiv",
            "thesportsdb",
            "openf1",
            "jolpica",
            "nhl",
            "mlb",
            "openligadb",
        )
        val all = EntitySourceRegistry.allAdapters()
        assertEquals(expectedAll, all.map { it.sourceId }.toSet())
        assertEquals(expectedAll.size, all.size)

        val enabled = EntitySourceRegistry.enabledAdapters()
        val enabledIds = enabled.map { it.sourceId }.toSet()
        assertFalse("itchio must stay skipped by default", "itchio" in enabledIds)
        assertFalse("jikan must stay skipped by default", "jikan" in enabledIds)
        assertEquals(expectedAll - setOf("itchio", "jikan"), enabledIds)
        assertTrue(enabled.all { it.enabledByDefault })

        val withExplicit = EntitySourceRegistry
            .adaptersFor(requestedSourceIds = setOf("itchio", "jikan"))
            .map { it.sourceId }
            .toSet()
        assertEquals(expectedAll, withExplicit)
        assertTrue(EntitySourceRegistry.adaptersFor(setOf("jikan")).any { it.sourceId == "jikan" })
        assertFalse(EntitySourceRegistry.adaptersFor().any { it.sourceId == "itchio" })

        val descriptors = EntitySourceRegistry.listSources(includeDisabled = true)
        assertEquals(expectedAll, descriptors.map { it.sourceId }.toSet())
        assertEquals(expectedAll - setOf("itchio", "jikan"), EntitySourceRegistry.listSources().map { it.sourceId }.toSet())
        val itchio = descriptors.first { it.sourceId == "itchio" }
        val jikan = descriptors.first { it.sourceId == "jikan" }
        assertFalse(itchio.enabledByDefault)
        assertFalse(jikan.enabledByDefault)
        assertNotNull(itchio.disabledReason)
        assertNotNull(jikan.disabledReason)
        assertTrue(itchio.disabledReason!!.contains("Blocked"))
        assertTrue(jikan.disabledReason!!.contains("Disabled"))
    }

    @Test
    fun `metadata helpers expose sync state cooldowns and entity counts by kind and domain`() {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver).also { it.initialize() }
            val clock = RateClock { 5_000L }
            val cursorStore = SyncCursorStore(core, clock)
            cursorStore.markSuccess(
                source = "musicbrainz",
                nowMs = 4_000L,
                cursor = "slice=3",
                etag = "\"mb-etag\"",
                itemCount = 12,
                totalCount = 30,
            )
            core.saveQuota(
                SyncQuota(
                    source = "musicbrainz",
                    window = HostRateLimiter.WINDOW_BACKOFF,
                    resetAt = 9_000L,
                ),
            )
            core.saveQuota(
                SyncQuota(
                    source = "musicbrainz",
                    window = HostRateLimiter.WINDOW_RATE,
                    used = 4,
                    limit = 1,
                    resetAt = 6_000L,
                ),
            )

            val gameId = core.upsertEntity(
                EntityRecord(source = "seed", sourceId = "g1", name = "Counting Game", kind = EntityKinds.GAME),
            )
            val artistId = core.upsertEntity(
                EntityRecord(source = "seed", sourceId = "a1", name = "Counting Artist", kind = EntityKinds.MUSIC_ARTIST),
            )
            core.upsertEntity(
                EntityRecord(source = "seed", sourceId = "t1", name = "Counting Team", kind = EntityKinds.TEAM),
            )
            core.upsertEntity(
                EntityRecord(source = "seed", sourceId = "s1", name = "Counting Topic", kind = EntityKinds.TOPIC),
            )
            core.insertRelation(gameId, "by", artistId, 0.8)

            val counts = EntitySourceRegistry.entityCounts(core)
            assertEquals(4L, counts.totalEntities)
            assertEquals(1L, counts.totalRelations)
            assertEquals(1L, counts.byKind[EntityKinds.GAME])
            assertEquals(1L, counts.byKind[EntityKinds.MUSIC_ARTIST])
            assertEquals(1L, counts.byKind[EntityKinds.TEAM])
            assertEquals(1L, counts.byKind[EntityKinds.TOPIC])
            assertEquals(1L, counts.byDomain[EntityDomains.GAMING])
            assertEquals(1L, counts.byDomain[EntityDomains.MEDIA])
            assertEquals(1L, counts.byDomain[EntityDomains.SPORTS])
            assertEquals(1L, counts.byDomain[EntityDomains.KNOWLEDGE])

            val adapter = checkNotNull(EntitySourceRegistry.adapterById("musicbrainz"))
            val snapshot = EntitySourceRegistry.snapshot(core, adapter, cursorStore)
            assertEquals("musicbrainz", snapshot.descriptor.sourceId)
            val checkpoint = checkNotNull(snapshot.checkpoint)
            assertEquals("slice=3", checkpoint.cursor)
            assertEquals("\"mb-etag\"", checkpoint.etag)
            assertEquals(4_000L, checkpoint.lastSuccessAt)
            assertEquals(12, checkpoint.itemCount)
            assertEquals(30, checkpoint.totalCount)
            assertEquals(9_000L, snapshot.backoffUntilAt)
            assertEquals(4, snapshot.rateUsed)
            assertEquals(1, snapshot.rateLimit)
            assertEquals(6_000L, snapshot.rateWindowResetAt)

            val allSnapshots = EntitySourceRegistry.snapshots(
                core = core,
                adapters = EntitySourceRegistry.enabledAdapters(),
                cursorStore = cursorStore,
            )
            assertEquals(EntitySourceRegistry.enabledAdapters().size, allSnapshots.size)
            assertTrue(allSnapshots.none { it.descriptor.sourceId == "itchio" || it.descriptor.sourceId == "jikan" })
        }
    }
}
