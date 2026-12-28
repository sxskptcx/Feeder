package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntityRecord
import com.example.feeder.graph.EntityTextPolicy
import com.example.feeder.graph.JdbcSqlDriver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class EntitySourceAdapterSmokeTest {

    private val today = LocalDate.of(2026, 12, 28)

    private fun fixture(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/graph/fixtures/$name")) {
            "Missing test fixture $name"
        }.bufferedReader(Charsets.UTF_8).use { it.readText() }

    private fun batch(parsed: ParsedSourceBatch): EntitySyncResult.Batch =
        EntitySyncResult.Batch(
            entities = parsed.entities,
            relations = parsed.relations,
            skippedCount = parsed.skippedCount,
            rawCount = parsed.rawCount,
        )

    @Test
    fun `gaming parsed batches upsert into real schema with relations fts and seed key compatibility`() {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver)
            core.initialize()

            // Seed-shaped rows (same kind/normalized_name/source ids as the bundled seed).
            val steamspySeedId = core.upsertEntity(
                EntityRecord(
                    source = "steamspy",
                    sourceId = "1077460",
                    name = "Cyber Maze Phantom Blaster",
                    kind = EntityKinds.GAME,
                    categories = listOf("Games", "Steam"),
                    tags = listOf("steamspy"),
                    popularity = 0.15,
                    releaseYear = 2024,
                ),
                nowMs = 100L,
            )
            val steamStoreSeedId = core.upsertEntity(
                EntityRecord(
                    source = "steam_store",
                    sourceId = "10",
                    name = "Counter-Strike",
                    kind = EntityKinds.GAME,
                    categories = listOf("Games", "Steam"),
                    tags = listOf("Action"),
                    popularity = 0.50,
                    releaseYear = 2000,
                ),
                nowMs = 100L,
            )
            assertEquals(2L, core.countEntities())
            assertEquals(0L, core.countRelations())

            val steamSpyBatch = batch(
                SteamSpyParser.parseAll(fixture("steamspy_all_page_0.json"), today),
            )
            val steamStoreBatch = batch(
                SteamStoreParser.parseAppDetails(fixture("steam_store_appdetails.json"), today),
            )
            val freeToGameBatch = batch(
                FreeToGameParser.parseGames(fixture("freetogame_games.json"), today),
            )
            val cheapSharkBatch = batch(
                CheapSharkParser.parseDeals(fixture("cheapshark_deals.json"), today),
            )

            val appliedSpy = EntityBatchApplier.apply(core, steamSpyBatch, nowMs = 1_000L)
            assertEquals(0, appliedSpy.skippedRelations)
            assertEquals(steamSpyBatch.relations.size, appliedSpy.relationCount)
            assertEquals(steamspySeedId, core.upsertEntity(steamSpyBatch.entities.first { it.sourceId == "1077460" }, nowMs = 1_000L))
            val updatedSeedRow = core.entityById(steamspySeedId)
            assertNotNull(updatedSeedRow)
            assertEquals("steamspy", updatedSeedRow!!.source)
            assertEquals("1077460", updatedSeedRow.sourceId)
            assertEquals(EntityTextPolicy.normalizeName("Cyber Maze Phantom Blaster"), updatedSeedRow.normalizedName)
            assertEquals(0.22, updatedSeedRow.popularity, 1e-9)
            assertEquals(2L + steamSpyBatch.entities.size - 1L, core.countEntities())

            val appliedStore = EntityBatchApplier.apply(core, steamStoreBatch, nowMs = 2_000L)
            assertEquals(0, appliedStore.skippedRelations)
            assertEquals(
                steamStoreSeedId,
                core.upsertEntity(steamStoreBatch.entities.first { it.sourceId == "10" }, nowMs = 2_000L),
            )
            val updatedStoreRow = core.entityById(steamStoreSeedId)
            assertNotNull(updatedStoreRow)
            assertEquals("steam_store", updatedStoreRow!!.source)
            assertEquals("10", updatedStoreRow.sourceId)
            assertEquals(EntityTextPolicy.normalizeName("Counter-Strike"), updatedStoreRow.normalizedName)
            assertTrue(updatedStoreRow.tags.contains("Valve"))

            val appliedFreeToGame = EntityBatchApplier.apply(core, freeToGameBatch, nowMs = 3_000L)
            val appliedCheapShark = EntityBatchApplier.apply(core, cheapSharkBatch, nowMs = 4_000L)
            assertEquals(0, appliedFreeToGame.skippedRelations)
            assertEquals(0, appliedCheapShark.skippedRelations)

            // Shared entities/relations across sources (e.g. Terraria + Re-Logic from
            // SteamSpy and Steam Store) must merge, not duplicate.
            val expectedEntities = buildSet {
                add(EntityKey(EntityKinds.GAME, EntityTextPolicy.normalizeName("Cyber Maze Phantom Blaster")))
                add(EntityKey(EntityKinds.GAME, EntityTextPolicy.normalizeName("Counter-Strike")))
                for (sourceBatch in listOf(steamSpyBatch, steamStoreBatch, freeToGameBatch, cheapSharkBatch)) {
                    for (entity in sourceBatch.entities) add(EntityKey.of(entity))
                }
            }
            val expectedRelations = buildSet {
                for (sourceBatch in listOf(steamSpyBatch, steamStoreBatch, freeToGameBatch, cheapSharkBatch)) {
                    for (relation in sourceBatch.relations) {
                        add(Triple(relation.subjectKey, relation.predicate, relation.objectKey))
                    }
                }
            }
            assertEquals(expectedRelations.size.toLong(), core.countRelations())
            assertEquals(expectedEntities.size.toLong(), core.countEntities())

            // No foreign-key violations after relation inserts.
            var foreignKeyViolations = 0
            driver.query("PRAGMA foreign_key_check", {}, { foreignKeyViolations += 1 })
            assertEquals(0, foreignKeyViolations)

            // FTS remains healthy after upserts and relations.
            val terraria = core.searchEntities("Terraria", kinds = listOf(EntityKinds.GAME))
                .map { it.entity }
                .first { it.name == "Terraria" && it.source == "steam_store" }
            assertTrue(core.searchEntities("Overwatch", kinds = listOf(EntityKinds.GAME)).isNotEmpty())
            assertTrue(core.searchEntities("Suicide Squad", kinds = listOf(EntityKinds.GAME)).isNotEmpty())
            assertTrue(core.searchEntities("Respawn", kinds = listOf(EntityKinds.CREATOR)).isNotEmpty())

            val terrariaNeighbors = core.neighbors(terraria.id, limit = 20)
            assertTrue(terrariaNeighbors.any { it.predicate == "developer" && it.entity.name == "Re-Logic" })
            assertTrue(terrariaNeighbors.any { it.predicate == "publisher" && it.entity.name == "Re-Logic" })
            assertTrue(terrariaNeighbors.any { it.predicate == "genre" && it.entity.name == "Indie" })
            assertTrue(terrariaNeighbors.all { it.weight in 0.0..1.0 })

            val overwatch = core.searchEntities("Overwatch", kinds = listOf(EntityKinds.GAME))
                .map { it.entity }
                .first { it.sourceId == "540" }
            val overwatchNeighbors = core.neighbors(overwatch.id, limit = 20)
            assertTrue(overwatchNeighbors.any { it.predicate == "developer" && it.entity.name == "Blizzard Entertainment" })
            assertTrue(overwatchNeighbors.any { it.predicate == "platform" && it.entity.name == "PC (Windows)" })
            assertTrue(overwatchNeighbors.any { it.predicate == "genre" && it.entity.name == "Shooter" })

            val cheapSharkGame = core.searchEntities("Suicide Squad", kinds = listOf(EntityKinds.GAME))
                .map { it.entity }
                .first { it.source == "cheapshark" }
            assertEquals("273928", cheapSharkGame.sourceId)
            assertEquals(2024, cheapSharkGame.releaseYear)
            assertTrue(cheapSharkGame.extra.contains("315210"))
            assertFalse(cheapSharkGame.name.contains("$"))
        }
    }
}
