package com.example.feeder.graph

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EntityGraphCoreTest {

    private fun open(): Pair<EntityGraphCore, JdbcSqlDriver> {
        val driver = JdbcSqlDriver.inMemory()
        val core = EntityGraphCore(driver)
        core.initialize()
        return core to driver
    }

    @Test
    fun `schema initializes with meta tables and version`() {
        val (core, driver) = open()
        driver.use {
            assertEquals("1", core.meta("schema_version"))
            assertEquals(0L, core.countEntities())
            assertEquals(0L, core.countRelations())
        }
    }

    @Test
    fun `upsert is idempotent and updates mutable fields`() {
        val (core, driver) = open()
        driver.use {
            val id1 = core.upsertEntity(
                EntityRecord(
                    source = "steam",
                    sourceId = "1672970",
                    name = "Signalis",
                    kind = EntityKinds.GAME,
                    categories = listOf("Indie", "Horror"),
                    tags = listOf("survival horror", "pixel art"),
                    aliases = listOf("SIGNALIS"),
                    popularity = 0.42,
                    releaseYear = 2022,
                ),
                nowMs = 1000,
            )
            val id2 = core.upsertEntity(
                EntityRecord(
                    source = "steam",
                    sourceId = "1672970",
                    name = "Signalis",
                    kind = EntityKinds.GAME,
                    tags = listOf("survival horror"),
                    popularity = 0.55,
                    releaseYear = 2022,
                ),
                nowMs = 2000,
            )
            assertEquals(id1, id2)
            assertEquals(1L, core.countEntities())
            val saved = core.entityById(id1)
            assertNotNull(saved)
            assertEquals("Signalis", saved!!.name)
            assertEquals("signalis", saved.normalizedName)
            assertEquals(listOf("survival horror"), saved.tags)
            assertEquals(listOf("steam"), listOf(saved.source))
            assertEquals(0.55, saved.popularity, 1e-9)
            assertEquals(2022, saved.releaseYear)
            assertEquals(2000L, saved.lastSynced)
        }
    }

    @Test
    fun `fts5 prefix search finds entities and bm25 ranks exact name first`() {
        val (core, driver) = open()
        driver.use {
            core.upsertEntity(
                EntityRecord(
                    source = "seed", sourceId = "1", name = "Minecraft",
                    kind = EntityKinds.GAME, tags = listOf("sandbox", "survival"),
                    popularity = 0.95,
                ),
            )
            core.upsertEntity(
                EntityRecord(
                    source = "seed", sourceId = "2", name = "Minecraft Dungeons",
                    kind = EntityKinds.GAME, tags = listOf("dungeon crawler"),
                    popularity = 0.65,
                ),
            )
            core.upsertEntity(
                EntityRecord(
                    source = "seed", sourceId = "3", name = "Terraria",
                    kind = EntityKinds.GAME, tags = listOf("minecraft-like", "sandbox"),
                    popularity = 0.8,
                ),
            )
            val matches = core.searchEntities("mine", limit = 10)
            assertTrue(matches.isNotEmpty())
            assertEquals("Minecraft", matches.first().entity.name)
            assertTrue(matches.all { it.bm25 < 0.0 })
            assertTrue(matches.any { it.entity.name == "Minecraft Dungeons" })
            // tag-only match still found through FTS index
            assertTrue(core.searchEntities("minecraft-like").any { it.entity.name == "Terraria" })
            // diacritic-insensitive / punctuation-safe
            assertEquals(3, core.searchEntities("Minecraft").count { it.entity.kind == EntityKinds.GAME })
            assertTrue(core.searchEntities("zzzz-no-match").isEmpty())
            assertTrue(core.searchEntities("!!!").isEmpty())
        }
    }

    @Test
    fun `search filters by kind and popularity band`() {
        val (core, driver) = open()
        driver.use {
            core.upsertEntity(
                EntityRecord(
                    source = "seed", sourceId = "1", name = "Signalis",
                    kind = EntityKinds.GAME, popularity = 0.2,
                ),
            )
            core.upsertEntity(
                EntityRecord(
                    source = "seed", sourceId = "2", name = "Signalis Soundtrack",
                    kind = EntityKinds.ALBUM, popularity = 0.1,
                ),
            )
            core.upsertEntity(
                EntityRecord(
                    source = "seed", sourceId = "3", name = "Signalis Deluxe",
                    kind = EntityKinds.GAME, popularity = 0.9,
                ),
            )
            val games = core.searchEntities("signalis", kinds = listOf(EntityKinds.GAME))
            assertEquals(listOf("Signalis", "Signalis Deluxe").toSet(), games.map { it.entity.name }.toSet())
            val obscure = core.searchEntities("signalis", maxPopularity = 0.5)
            assertEquals(listOf("Signalis", "Signalis Soundtrack").toSet(), obscure.map { it.entity.name }.toSet())
        }
    }

    @Test
    fun `relations dedupe and neighbors return both directions strongest first`() {
        val (core, driver) = open()
        driver.use {
            val minecraft = core.upsertEntity(
                EntityRecord(source = "seed", sourceId = "1", name = "Minecraft", kind = EntityKinds.GAME, popularity = 0.9),
            )
            val c418 = core.upsertEntity(
                EntityRecord(source = "seed", sourceId = "2", name = "C418", kind = EntityKinds.MUSIC_ARTIST, popularity = 0.5),
            )
            val sweden = core.upsertEntity(
                EntityRecord(source = "seed", sourceId = "3", name = "Sweden", kind = EntityKinds.ALBUM, popularity = 0.4),
            )
            core.insertRelation(minecraft, "soundtrack_artist", c418, 0.9)
            core.insertRelation(minecraft, "soundtrack_artist", c418, 0.95)
            core.insertRelation(c418, "composed", sweden, 0.8)
            assertEquals(2L, core.countRelations())
            val near = core.neighbors(minecraft, limit = 10)
            assertEquals(1, near.size)
            assertEquals("C418", near.first().entity.name)
            assertEquals(0.95, near.first().weight, 1e-9)
            val twoHop = core.neighbors(c418, limit = 10)
            assertEquals(listOf("Minecraft", "Sweden").toSet(), twoHop.map { it.entity.name }.toSet())
            val filtered = core.neighbors(c418, predicates = listOf("composed"))
            assertEquals(listOf("Sweden"), filtered.map { it.entity.name })
        }
    }

    @Test
    fun `sync state meta quotas and transactions persist`() {
        val (core, driver) = open()
        driver.use {
            assertNull(core.loadSyncState("steam"))
            core.saveSyncState(
                SyncState(
                    source = "steam",
                    cursor = "page=3",
                    lastSyncedAt = 100,
                    nextAllowedAt = 200,
                    status = "ok",
                    error = "",
                    updatedAt = 150,
                ),
            )
            val state = core.loadSyncState("steam")
            assertEquals("page=3", state?.cursor)
            assertEquals(200L, state?.nextAllowedAt)
            core.saveSyncState(state!!.copy(cursor = "page=4"))
            assertEquals("page=4", core.loadSyncState("steam")?.cursor)

            core.saveQuota(SyncQuota("musicbrainz", "day", used = 3, limit = 80, resetAt = 999))
            assertEquals(3, core.loadQuota("musicbrainz", "day")?.used)
            core.saveQuota(SyncQuota("musicbrainz", "day", used = 4, limit = 80, resetAt = 999))
            assertEquals(4, core.loadQuota("musicbrainz", "day")?.used)

            core.transaction {
                core.upsertEntity(EntityRecord(source = "seed", sourceId = "t1", name = "Balatro", kind = EntityKinds.GAME))
            }
            assertEquals(1L, core.countEntities())
            var threw = false
            try {
                core.transaction {
                    core.upsertEntity(EntityRecord(source = "seed", sourceId = "t2", name = "Hades II", kind = EntityKinds.GAME))
                    error("rollback me")
                }
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue(threw)
            assertEquals(1L, core.countEntities())
        }
    }

    @Test
    fun `deleting entity cascades relations and updates fts`() {
        val (core, driver) = open()
        driver.use {
            val a = core.upsertEntity(EntityRecord(source = "seed", sourceId = "1", name = "Hades", kind = EntityKinds.GAME))
            val b = core.upsertEntity(EntityRecord(source = "seed", sourceId = "2", name = "Supergiant Games", kind = EntityKinds.TECH))
            core.insertRelation(a, "developer", b, 1.0)
            assertEquals(2L, core.countEntities())
            core.deleteEntity(a)
            assertEquals(1L, core.countEntities())
            assertEquals(0L, core.countRelations())
            assertTrue(core.searchEntities("hades").isEmpty())
        }
    }
}
