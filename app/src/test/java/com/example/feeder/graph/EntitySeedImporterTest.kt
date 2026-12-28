package com.example.feeder.graph

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class EntitySeedImporterTest {

    @Test
    fun `real seed imports exact counts metadata and progress phases`() {
        assertTrue("expected expanded seed volume", expectedEntityCount >= 350_000)
        assertEquals(expectedEntityCount, realCore.countEntities())
        assertEquals(expectedRelationCount, realCore.countRelations())

        val imported = realImportResult
        assertEquals((expectedEntityCount).toInt(), imported.entityCount)
        assertEquals((expectedRelationCount).toInt(), imported.relationCount)
        assertEquals(1, imported.schemaVersion)
        assertEquals(expectedContentSha256, imported.contentSha256)
        assertEquals(expectedFileSha256, imported.fileSha256)
        assertTrue("import duration should be measured", imported.durationMs >= 0)

        assertEquals("1", realCore.meta(EntitySeedImporter.META_SEED_SCHEMA_VERSION))
        assertEquals(expectedContentSha256, realCore.meta(EntitySeedImporter.META_SEED_CONTENT_SHA256))
        assertEquals(expectedFileSha256, realCore.meta(EntitySeedImporter.META_SEED_FILE_SHA256))
        assertEquals(expectedEntityCount.toString(), realCore.meta(EntitySeedImporter.META_SEED_ENTITY_COUNT))
        assertEquals(expectedRelationCount.toString(), realCore.meta(EntitySeedImporter.META_SEED_RELATION_COUNT))
        val importedAt = realCore.meta(EntitySeedImporter.META_SEED_IMPORTED_AT)?.toLongOrNull()
        assertNotNull(importedAt)
        assertTrue(importedAt!! > 0L)

        assertEquals(SeedImportPhase.Checking, realImportPhases.first())
        assertEquals(SeedImportPhase.Complete, realImportPhases.last())
        assertTrue(realImportPhases.any { it is SeedImportPhase.Importing })
        assertTrue(realImportPhases.any { it is SeedImportPhase.IndexingFts })
        val progress = realImportPhases.filterIsInstance<SeedImportPhase.Importing>()
        val last = progress.last()
        assertEquals(expectedEntityCount.toInt(), last.entities)
        assertEquals(expectedRelationCount.toInt(), last.relations)
        assertEquals(expectedEntityCount.toInt(), last.totalEntities)
        assertEquals(expectedRelationCount.toInt(), last.totalRelations)
        assertTrue(
            progress.zipWithNext().all { (a, b) ->
                b.entities >= a.entities && b.relations >= a.relations
            },
        )
    }

    @Test
    fun `second import is a fast no-op with unchanged rows and metadata`() {
        val entitiesBefore = realCore.countEntities()
        val relationsBefore = realCore.countRelations()
        val importedAtBefore = realCore.meta(EntitySeedImporter.META_SEED_IMPORTED_AT)
        val fileShaBefore = realCore.meta(EntitySeedImporter.META_SEED_FILE_SHA256)
        val phases = ArrayList<SeedImportPhase>()

        val startedAt = System.nanoTime()
        val result = EntitySeedImporter(realCore, realDriver).import(
            FileInputStream(assetFile()),
        ) { phases += it }
        val noOpMs = (System.nanoTime() - startedAt) / 1_000_000L

        assertTrue("expected AlreadyCurrent, got $result", result is SeedImportResult.AlreadyCurrent)
        val current = result as SeedImportResult.AlreadyCurrent
        assertEquals(expectedEntityCount.toInt(), current.entityCount)
        assertEquals(expectedRelationCount.toInt(), current.relationCount)
        assertEquals(1, current.schemaVersion)
        assertEquals(expectedContentSha256, current.contentSha256)
        assertEquals(entitiesBefore, realCore.countEntities())
        assertEquals(relationsBefore, realCore.countRelations())
        assertEquals(importedAtBefore, realCore.meta(EntitySeedImporter.META_SEED_IMPORTED_AT))
        assertEquals(fileShaBefore, realCore.meta(EntitySeedImporter.META_SEED_FILE_SHA256))
        assertEquals(listOf(SeedImportPhase.Checking, SeedImportPhase.Complete), phases)
        assertTrue("no-op took ${noOpMs}ms", noOpMs < 2_000L)
        println("EntitySeedImporterTest: no-op recheck ${noOpMs}ms")
    }

    @Test
    fun `bm25 search covers all domains and neighbors return real edges`() {
        val cases = listOf(
            Triple("Minecraft", EntityKinds.GAME, "Minecraft"),
            Triple("Radiohead", EntityKinds.MUSIC_ARTIST, "Radiohead"),
            Triple("Breaking Bad", EntityKinds.TV_SHOW, "Breaking Bad"),
            Triple("Michael Jordan", EntityKinds.ATHLETE, "Michael Jordan"),
            Triple("Dune", EntityKinds.BOOK, "Dune"),
            Triple("Naruto", EntityKinds.ANIME, "Naruto"),
        )
        for ((query, kind, expectedName) in cases) {
            // 30 gives room for exact-name matches whose longer tag/alias text lowers raw BM25
            // (the planned 3.1/4.1 exact-normalized-name boost addresses this ranking gap).
            val matches = realCore.searchEntities(query, limit = 30, kinds = listOf(kind))
            assertTrue("expected matches for '$query'/$kind", matches.isNotEmpty())
            assertTrue(
                "expected '$expectedName' in ${matches.map { it.entity.name }}",
                matches.any { it.entity.name == expectedName },
            )
            assertTrue(matches.all { it.bm25 < 0.0 })
            assertTrue(matches.zipWithNext().all { (a, b) -> a.bm25 <= b.bm25 })
            println(
                "EntitySeedImporterTest: search '$query' [$kind] -> " +
                    matches.take(3).joinToString { "${it.entity.name} (${"%.3f".format(Locale.US, it.bm25)})" },
            )
        }

        val techMatches = realCore.searchEntities("SQLite", limit = 10, kinds = listOf(EntityKinds.TECH))
        assertTrue(techMatches.isNotEmpty())
        assertTrue(techMatches.all { it.entity.kind == EntityKinds.TECH && it.bm25 < 0.0 })
        assertTrue(techMatches.any { it.entity.name.contains("SQLite", ignoreCase = true) })

        val teamMatches = realCore.searchEntities("Real Madrid", limit = 10, kinds = listOf(EntityKinds.TEAM))
        assertTrue(teamMatches.any { it.entity.name.contains("Real Madrid", ignoreCase = true) })

        val minecraft = realCore.searchEntities(
            "Minecraft",
            limit = 25,
            kinds = listOf(EntityKinds.GAME),
        ).map { it.entity }.first { it.name == "Minecraft" }
        val neighbors = realCore.neighbors(minecraft.id, limit = 40)
        assertTrue("expected real 1-hop edges for Minecraft", neighbors.isNotEmpty())
        assertTrue(neighbors.all { it.entity.id != minecraft.id })
        assertTrue(neighbors.all { it.predicate.isNotBlank() && it.weight in 0.0..1.0 })
        assertTrue(neighbors.zipWithNext().all { (a, b) -> a.weight >= b.weight })
        assertTrue(
            "expected developer neighbors on Minecraft, got " +
                neighbors.joinToString { "${it.predicate}:${it.entity.name}" },
            neighbors.any { it.predicate == "developer" && it.entity.name.contains("Microsoft", ignoreCase = true) },
        )
        assertTrue(neighbors.any { it.predicate == "developer" && it.entity.name.contains("Mojang", ignoreCase = true) })
        println(
            "EntitySeedImporterTest: neighbors of '${minecraft.name}' -> " +
                neighbors.take(5).joinToString { "${it.predicate}:${it.entity.name}" },
        )
    }

    @Test
    fun `fts triggers stay active after seed import for insert update and delete`() {
        val name = "Zqxv Trigger Probe Unique"
        val oldTag = "zqxvoldtokenspecial"
        val newTag = "zqxvnewtokenspecial"
        val id = realCore.upsertEntity(
            EntityRecord(
                source = "test",
                sourceId = "trigger-probe",
                name = name,
                kind = EntityKinds.OTHER,
                tags = listOf(oldTag),
                popularity = 0.5,
            ),
            nowMs = 1_234,
        )
        try {
            assertTrue(realCore.searchEntities(oldTag).any { it.entity.id == id })

            val updatedId = realCore.upsertEntity(
                EntityRecord(
                    source = "test",
                    sourceId = "trigger-probe",
                    name = name,
                    kind = EntityKinds.OTHER,
                    tags = listOf(newTag),
                    popularity = 0.7,
                ),
                nowMs = 2_345,
            )
            assertEquals(id, updatedId)
            assertTrue(realCore.searchEntities(oldTag).none { it.entity.id == id })
            assertTrue(realCore.searchEntities(newTag).any { it.entity.id == id })
        } finally {
            realCore.deleteEntity(id)
        }
        assertTrue(realCore.searchEntities(oldTag).none { it.entity.id == id })
        assertTrue(realCore.searchEntities(newTag).none { it.entity.id == id })
    }

    @Test
    fun `updated seed upserts while preserving live synced entities and sync state`() {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver)
            core.initialize()
            val importer = EntitySeedImporter(core, driver)

            val firstSeed = buildSeed(
                entities = listOf(
                    SeedEntitySpec(
                        source = "seed_source",
                        sourceId = "s1",
                        name = "Seed Alpha",
                        kind = EntityKinds.GAME,
                        categories = listOf("Games"),
                        tags = listOf("alpha"),
                        popularity = 0.4,
                    ),
                    SeedEntitySpec(
                        source = "seed_source",
                        sourceId = "s2",
                        name = "Seed Beta",
                        kind = EntityKinds.TOPIC,
                        categories = listOf("Topics"),
                        popularity = 0.3,
                    ),
                ),
                relations = listOf(SeedRelationSpec(1, "tag", 2, 0.6)),
            )
            val firstResult = importer.import(firstSeed.inputStream(), nowMs = 1_000)
            assertTrue(firstResult is SeedImportResult.Imported)
            assertEquals(2L, core.countEntities())
            assertEquals(1L, core.countRelations())

            val liveId = core.upsertEntity(
                EntityRecord(
                    source = "steam_store",
                    sourceId = "live-1",
                    name = "Live Only Game",
                    kind = EntityKinds.GAME,
                    categories = listOf("Live"),
                    tags = listOf("live-sync"),
                    popularity = 0.91,
                    releaseYear = 2026,
                ),
                nowMs = 999,
            )
            core.saveSyncState(
                SyncState(
                    source = "steam_store",
                    cursor = "cursor-live",
                    lastSyncedAt = 111,
                    nextAllowedAt = 222,
                    status = "ok",
                    error = "",
                    updatedAt = 333,
                ),
            )
            core.saveQuota(
                SyncQuota(
                    source = "steam_store",
                    window = "day",
                    used = 7,
                    limit = 50,
                    resetAt = 444,
                ),
            )

            val secondSeed = buildSeed(
                entities = listOf(
                    SeedEntitySpec(
                        source = "seed_source",
                        sourceId = "s1",
                        name = "Seed Alpha",
                        kind = EntityKinds.GAME,
                        categories = listOf("Games", "Updated"),
                        tags = listOf("alpha-v2"),
                        popularity = 0.62,
                    ),
                    SeedEntitySpec(
                        source = "seed_source",
                        sourceId = "s2",
                        name = "Seed Beta",
                        kind = EntityKinds.TOPIC,
                        categories = listOf("Topics"),
                        popularity = 0.3,
                    ),
                    SeedEntitySpec(
                        source = "seed_source",
                        sourceId = "s3",
                        name = "Seed Gamma",
                        kind = EntityKinds.BOOK,
                        categories = listOf("Books"),
                        popularity = 0.25,
                    ),
                ),
                relations = listOf(
                    SeedRelationSpec(1, "tag", 2, 0.75),
                    SeedRelationSpec(1, "subject", 3, 0.5),
                ),
            )
            val result = importer.import(secondSeed.inputStream(), nowMs = 5_555)
            assertTrue("expected Imported, got $result", result is SeedImportResult.Imported)
            val imported = result as SeedImportResult.Imported
            assertEquals(3, imported.entityCount)
            assertEquals(2, imported.relationCount)
            assertTrue(
                "updated content should change hash",
                imported.contentSha256 != (firstResult as SeedImportResult.Imported).contentSha256,
            )

            val live = core.entityById(liveId)
            assertNotNull(live)
            assertEquals("steam_store", live!!.source)
            assertEquals("live-1", live.sourceId)
            assertEquals("Live Only Game", live.name)
            assertEquals(listOf("live-sync"), live.tags)
            assertEquals(0.91, live.popularity, 1e-9)
            assertEquals(999L, live.lastSynced)

            val state = core.loadSyncState("steam_store")
            assertNotNull(state)
            assertEquals("cursor-live", state!!.cursor)
            assertEquals(111L, state.lastSyncedAt)
            assertEquals(222L, state.nextAllowedAt)
            assertEquals("ok", state.status)
            assertEquals(333L, state.updatedAt)

            val quota = core.loadQuota("steam_store", "day")
            assertNotNull(quota)
            assertEquals(7, quota!!.used)
            assertEquals(50, quota.limit)
            assertEquals(444L, quota.resetAt)

            val alpha = core.searchEntities("Seed Alpha", kinds = listOf(EntityKinds.GAME))
                .map { it.entity }
                .first { it.name == "Seed Alpha" }
            assertEquals(0.62, alpha.popularity, 1e-9)
            assertEquals(listOf("alpha-v2"), alpha.tags)
            assertTrue(core.searchEntities("Seed Gamma", kinds = listOf(EntityKinds.BOOK)).isNotEmpty())
            assertTrue(core.searchEntities("alpha-v2").any { it.entity.name == "Seed Alpha" })
            assertEquals(4L, core.countEntities())
            assertEquals(2L, core.countRelations())

            assertEquals(imported.contentSha256, core.meta(EntitySeedImporter.META_SEED_CONTENT_SHA256))
            assertEquals(imported.fileSha256, core.meta(EntitySeedImporter.META_SEED_FILE_SHA256))
            assertEquals("3", core.meta(EntitySeedImporter.META_SEED_ENTITY_COUNT))
            assertEquals("2", core.meta(EntitySeedImporter.META_SEED_RELATION_COUNT))
            assertEquals("5555", core.meta(EntitySeedImporter.META_SEED_IMPORTED_AT))
        }
    }

    @Test
    fun `hash mismatch and truncated seed roll back rows metadata and triggers`() {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver)
            core.initialize()
            val importer = EntitySeedImporter(core, driver)

            val baseSeed = buildSeed(
                entities = listOf(
                    SeedEntitySpec(
                        source = "seed_source",
                        sourceId = "s1",
                        name = "Rollback Base",
                        kind = EntityKinds.GAME,
                        tags = listOf("base"),
                        popularity = 0.4,
                    ),
                ),
                relations = emptyList(),
            )
            assertTrue(importer.import(baseSeed.inputStream(), nowMs = 1_000) is SeedImportResult.Imported)
            val baseEntities = core.countEntities()
            val baseRelations = core.countRelations()
            val baseContentSha = core.meta(EntitySeedImporter.META_SEED_CONTENT_SHA256)
            val baseFileSha = core.meta(EntitySeedImporter.META_SEED_FILE_SHA256)
            val baseImportedAt = core.meta(EntitySeedImporter.META_SEED_IMPORTED_AT)

            val badHashSeed = buildSeed(
                entities = listOf(
                    SeedEntitySpec(
                        source = "seed_source",
                        sourceId = "s1",
                        name = "Rollback Base",
                        kind = EntityKinds.GAME,
                        tags = listOf("base"),
                        popularity = 0.4,
                    ),
                    SeedEntitySpec(
                        source = "seed_source",
                        sourceId = "s2",
                        name = "Rollback Intruder",
                        kind = EntityKinds.GAME,
                        popularity = 0.9,
                    ),
                ),
                relations = emptyList(),
                contentShaOverride = "0".repeat(64),
            )
            val failedPhases = ArrayList<SeedImportPhase>()
            val badHashResult = importer.import(badHashSeed.inputStream(), nowMs = 2_000) {
                failedPhases += it
            }
            assertTrue("expected Failed, got $badHashResult", badHashResult is SeedImportResult.Failed)
            assertTrue((badHashResult as SeedImportResult.Failed).reason.contains("SHA-256"))
            assertTrue(failedPhases.last() is SeedImportPhase.Failed)
            assertTrue(failedPhases.none { it is SeedImportPhase.Complete })
            assertRollbackIntact(
                core = core,
                baseEntities = baseEntities,
                baseRelations = baseRelations,
                baseContentSha = baseContentSha,
                baseFileSha = baseFileSha,
                baseImportedAt = baseImportedAt,
                intruderQuery = "Rollback Intruder",
            )

            val fullTruncatedSeed = buildSeed(
                entities = listOf(
                    SeedEntitySpec(
                        source = "seed_source",
                        sourceId = "s1",
                        name = "Rollback Base",
                        kind = EntityKinds.GAME,
                        tags = listOf("base"),
                        popularity = 0.4,
                    ),
                    SeedEntitySpec(
                        source = "seed_source",
                        sourceId = "s2",
                        name = "Rollback Truncated Intruder",
                        kind = EntityKinds.GAME,
                        popularity = 0.9,
                    ),
                ),
                relations = emptyList(),
            )
            val truncatedSeed = fullTruncatedSeed.copyOf(fullTruncatedSeed.size / 2)
            val truncatedResult = importer.import(truncatedSeed.inputStream(), nowMs = 3_000)
            assertTrue("expected truncated Failed, got $truncatedResult", truncatedResult is SeedImportResult.Failed)
            assertRollbackIntact(
                core = core,
                baseEntities = baseEntities,
                baseRelations = baseRelations,
                baseContentSha = baseContentSha,
                baseFileSha = baseFileSha,
                baseImportedAt = baseImportedAt,
                intruderQuery = "Rollback Truncated Intruder",
            )

            // Triggers must still be present after failed imports.
            val probeId = core.upsertEntity(
                EntityRecord(
                    source = "test",
                    sourceId = "post-rollback",
                    name = "Post Rollback Probe",
                    kind = EntityKinds.TOPIC,
                    tags = listOf("postrollbacktag"),
                ),
            )
            assertTrue(core.searchEntities("postrollbacktag").any { it.entity.id == probeId })
            core.deleteEntity(probeId)
            assertTrue(core.searchEntities("postrollbacktag").isEmpty())
        }

        // A corrupt seed into a fresh database must not write any seed metadata.
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver)
            core.initialize()
            val importer = EntitySeedImporter(core, driver)
            val badSeed = buildSeed(
                entities = listOf(
                    SeedEntitySpec(
                        source = "seed_source",
                        sourceId = "s1",
                        name = "Fresh Corrupt",
                        kind = EntityKinds.GAME,
                    ),
                ),
                relations = emptyList(),
                contentShaOverride = "1".repeat(64),
            )
            assertTrue(importer.import(badSeed.inputStream()) is SeedImportResult.Failed)
            assertEquals(0L, core.countEntities())
            assertEquals(0L, core.countRelations())
            assertNull(core.meta(EntitySeedImporter.META_SEED_SCHEMA_VERSION))
            assertNull(core.meta(EntitySeedImporter.META_SEED_CONTENT_SHA256))
            assertNull(core.meta(EntitySeedImporter.META_SEED_FILE_SHA256))
            assertNull(core.meta(EntitySeedImporter.META_SEED_ENTITY_COUNT))
            assertNull(core.meta(EntitySeedImporter.META_SEED_RELATION_COUNT))
            assertNull(core.meta(EntitySeedImporter.META_SEED_IMPORTED_AT))
        }
    }

    @Test
    fun `multi row batches map conflicting ids and restore pragmas`() {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver)
            core.initialize()
            val importer = EntitySeedImporter(core, driver)

            fun pragmaLong(name: String): Long {
                var value = -999L
                driver.query("PRAGMA $name") { row -> value = row.long(0) }
                return value
            }

            val beforeSynchronous = pragmaLong("synchronous")
            val beforeCacheSize = pragmaLong("cache_size")
            val beforeTempStore = pragmaLong("temp_store")

            val liveId = core.upsertEntity(
                EntityRecord(
                    source = "live",
                    sourceId = "live-batch-037",
                    name = "Batch 037",
                    kind = EntityKinds.TOPIC,
                    tags = listOf("live-before-upgrade"),
                ),
                nowMs = 123,
            )
            val entities = (1..150).map { index ->
                val isTopic = index == 37
                SeedEntitySpec(
                    source = "seed_source",
                    sourceId = "b$index",
                    name = if (isTopic) "Batch 037" else "Batch %03d".format(Locale.US, index),
                    kind = if (isTopic) EntityKinds.TOPIC else EntityKinds.GAME,
                    tags = listOf("batch$index"),
                    popularity = 0.3 + index / 1000.0,
                )
            }
            val relations = buildList {
                for (index in 2..150) add(SeedRelationSpec(1, "tag", index, 0.5))
                for (index in 1..120) add(SeedRelationSpec(index, "related", (index % 150) + 1, 0.4))
            }.filter { it.subjectId != it.objectId }.distinctBy { Triple(it.subjectId, it.predicate, it.objectId) }

            val result = importer.import(buildSeed(entities, relations).inputStream(), nowMs = 777)
            assertTrue("expected Imported, got $result", result is SeedImportResult.Imported)
            assertEquals(150L, core.countEntities())
            assertEquals(relations.size.toLong(), core.countRelations())

            val batch001 = core.searchEntities("Batch 001", limit = 5, kinds = listOf(EntityKinds.GAME))
                .map { it.entity }.first { it.name == "Batch 001" }
            val neighbors = core.neighbors(batch001.id, limit = 200)
            val linked037 = neighbors.firstOrNull { it.entity.name == "Batch 037" }
            assertNotNull("expected relation to conflicting seed row 037", linked037)
            assertEquals(liveId, linked037!!.entity.id)
            assertTrue("expected row 037 tags updated by seed", linked037.entity.tags.contains("batch37"))
            assertEquals(beforeSynchronous, pragmaLong("synchronous"))
            assertEquals(beforeCacheSize, pragmaLong("cache_size"))
            assertEquals(beforeTempStore, pragmaLong("temp_store"))
        }
    }

    @Test
    fun `file import truncates wal after commit`() {
        val dbFile = File.createTempFile("feeder_wal_test_", ".db")
        dbFile.delete()
        File(dbFile.path + "-wal").delete()
        File(dbFile.path + "-shm").delete()
        try {
            JdbcSqlDriver.file(dbFile).use { driver ->
                val core = EntityGraphCore(driver)
                core.initialize()
                val importer = EntitySeedImporter(core, driver)
                val entities = (1..120).map { index ->
                    SeedEntitySpec(
                        source = "seed_source",
                        sourceId = "w$index",
                        name = "Wal Probe %03d".format(Locale.US, index),
                        kind = EntityKinds.GAME,
                        tags = listOf("wal", "probe$index"),
                    )
                }
                val relations = (2..120).map { SeedRelationSpec(1, "tag", it, 0.5) }
                val result = importer.import(buildSeed(entities, relations).inputStream(), nowMs = 999)
                assertTrue("expected Imported, got $result", result is SeedImportResult.Imported)
                val walFile = File(dbFile.path + "-wal")
                val walBytes = if (walFile.exists()) walFile.length() else 0L
                assertTrue("expected truncated WAL, got $walBytes bytes", walBytes <= 64 * 1024L)
                assertEquals(120L, core.countEntities())
                assertEquals(relations.size.toLong(), core.countRelations())
            }
        } finally {
            dbFile.delete()
            File(dbFile.path + "-wal").delete()
            File(dbFile.path + "-shm").delete()
        }
    }

    private fun assertRollbackIntact(
        core: EntityGraphCore,
        baseEntities: Long,
        baseRelations: Long,
        baseContentSha: String?,
        baseFileSha: String?,
        baseImportedAt: String?,
        intruderQuery: String,
    ) {
        assertEquals(baseEntities, core.countEntities())
        assertEquals(baseRelations, core.countRelations())
        assertTrue(core.searchEntities(intruderQuery).isEmpty())
        assertTrue(core.searchEntities("Rollback Base").any { it.entity.name == "Rollback Base" })
        assertEquals(baseContentSha, core.meta(EntitySeedImporter.META_SEED_CONTENT_SHA256))
        assertEquals(baseFileSha, core.meta(EntitySeedImporter.META_SEED_FILE_SHA256))
        assertEquals(baseImportedAt, core.meta(EntitySeedImporter.META_SEED_IMPORTED_AT))
    }

    private data class SeedEntitySpec(
        val source: String,
        val sourceId: String,
        val name: String,
        val kind: String,
        val categories: List<String> = emptyList(),
        val tags: List<String> = emptyList(),
        val aliases: List<String> = emptyList(),
        val popularity: Double = 0.5,
        val releaseYear: Int? = null,
        val startYear: Int? = null,
    )

    private data class SeedRelationSpec(
        val subjectId: Int,
        val predicate: String,
        val objectId: Int,
        val weight: Double = 0.5,
    )

    private fun buildSeed(
        entities: List<SeedEntitySpec>,
        relations: List<SeedRelationSpec>,
        schemaVersion: Int = 1,
        contentShaOverride: String? = null,
    ): ByteArray {
        val entityLines = entities.mapIndexed { index, entity ->
            val id = index + 1
            listOf(
                "E",
                id.toString(),
                entity.source,
                entity.sourceId,
                entity.name,
                EntityTextPolicy.normalizeName(entity.name),
                entity.kind,
                jsonStringList(entity.categories),
                jsonStringList(entity.tags),
                jsonStringList(entity.aliases),
                String.format(Locale.US, "%.6f", entity.popularity),
                entity.releaseYear?.toString() ?: "",
                entity.startYear?.toString() ?: "",
                """{"refs":[["${entity.source}","${entity.sourceId}"]]}""",
                "1798466971000",
            ).joinToString("\t")
        }
        val relationLines = relations
            .sortedWith(compareBy({ it.subjectId }, { it.predicate }, { it.objectId }))
            .joinToString("\n") { relation ->
                listOf(
                    "R",
                    relation.subjectId.toString(),
                    relation.predicate,
                    relation.objectId.toString(),
                    String.format(Locale.US, "%.6f", relation.weight),
                ).joinToString("\t")
            }
        val contentLines = if (relationLines.isEmpty()) {
            entityLines
        } else {
            entityLines + relationLines.split('\n')
        }
        val canonical = contentLines.joinToString("\n") + "\n"
        val contentSha = contentShaOverride ?: sha256Hex(canonical.toByteArray(Charsets.UTF_8))
        val manifest = buildString {
            append("{\"format\":\"feeder.entity_seed\",")
            append("\"magic\":\"${EntitySeedImporter.MAGIC}\",")
            append("\"schema_version\":$schemaVersion,")
            append("\"generated_at\":\"2026-12-28T00:00:00Z\",")
            append("\"entity_count\":${entities.size},")
            append("\"relation_count\":${relations.size},")
            append("\"source_breakdown\":")
            append(jsonCountMap(entities.groupingBy { it.source }.eachCount()))
            append(",\"kind_breakdown\":")
            append(jsonCountMap(entities.groupingBy { it.kind }.eachCount()))
            append(",\"content_sha256\":\"$contentSha\"}")
        }
        val payload = "${EntitySeedImporter.MAGIC}\nM\t$manifest\n$canonical"
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { gzip ->
            gzip.write(payload.toByteArray(Charsets.UTF_8))
        }
        return out.toByteArray()
    }

    private fun jsonStringList(values: List<String>): String =
        values.joinToString(",", "[", "]") { JsonPrimitive(it).toString() }

    private fun jsonCountMap(counts: Map<String, Int>): String =
        counts.toSortedMap().entries.joinToString(",", "{", "}") { (key, value) ->
            "\"$key\":$value"
        }

    private fun sha256Hex(bytes: ByteArray): String =
        companionSha256Hex(bytes)

    companion object {
        private fun companionSha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        private var expectedEntityCount = 0L
        private var expectedRelationCount = 0L
        private var expectedContentSha256 = ""
        private var expectedFileSha256 = ""

        private fun assetFile(): File {
            var root = File("").absoluteFile
            while (!File(root, "settings.gradle.kts").exists()) {
                val parent = root.parentFile ?: break
                root = parent
            }
            return File(root, "app/src/main/assets/entities_seed.bin")
        }

        private lateinit var realDbFile: File
        private lateinit var realDriver: JdbcSqlDriver
        private lateinit var realCore: EntityGraphCore
        private lateinit var realImportResult: SeedImportResult.Imported
        private var realImportMs = 0L
        private val realImportPhases = ArrayList<SeedImportPhase>()

        @JvmStatic
        @BeforeClass
        fun importRealSeedOnce() {
            realDbFile = File.createTempFile("feeder_seed_test_", ".db")
            realDbFile.delete()
            File(realDbFile.path + "-wal").delete()
            File(realDbFile.path + "-shm").delete()
            realDriver = JdbcSqlDriver.file(realDbFile)
            realCore = EntityGraphCore(realDriver)
            realCore.initialize()

            val asset = assetFile()
            GZIPInputStream(FileInputStream(asset)).use { gzip ->
                BufferedReader(InputStreamReader(gzip, Charsets.UTF_8)).use { reader ->
                    assertEquals(EntitySeedImporter.MAGIC, reader.readLine())
                    val manifestLine = reader.readLine()
                    assertTrue(manifestLine.startsWith("M\t"))
                    val manifest = Json.parseToJsonElement(manifestLine.substring(2)).jsonObject
                    expectedEntityCount = manifest.getValue("entity_count").jsonPrimitive.content.toLong()
                    expectedRelationCount = manifest.getValue("relation_count").jsonPrimitive.content.toLong()
                    expectedContentSha256 = manifest.getValue("content_sha256").jsonPrimitive.content
                }
            }
            expectedFileSha256 = companionSha256Hex(asset.readBytes())

            val startedAt = System.nanoTime()
            val result = EntitySeedImporter(realCore, realDriver).import(
                FileInputStream(asset),
            ) { realImportPhases += it }
            realImportMs = (System.nanoTime() - startedAt) / 1_000_000L
            assertTrue("real seed import failed: $result", result is SeedImportResult.Imported)
            realImportResult = result as SeedImportResult.Imported
            println("EntitySeedImporterTest: host seed import ${realImportMs}ms; result=$result")
        }

        @JvmStatic
        @AfterClass
        fun closeRealSeed() {
            if (::realDriver.isInitialized) realDriver.close()
            if (::realDbFile.isInitialized) {
                realDbFile.delete()
                File(realDbFile.path + "-wal").delete()
                File(realDbFile.path + "-shm").delete()
            }
        }
    }
}
