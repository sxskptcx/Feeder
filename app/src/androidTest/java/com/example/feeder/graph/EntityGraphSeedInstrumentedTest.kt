package com.example.feeder.graph

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.Locale
import java.util.zip.GZIPInputStream

/**
 * On-device check of the bundled SQLite seed import path (Phase 2.4).
 *
 * Run via:
 *   adb shell am instrument -w -e class \
 *     com.example.feeder.graph.EntityGraphSeedInstrumentedTest \
 *     com.example.feeder.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class EntityGraphSeedInstrumentedTest {

    @Test
    fun importsBundledSeedThroughBundledSqliteDriver() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manifest = readManifest(context)
        val expectedEntities = manifest.getValue("entity_count").jsonPrimitive.content.toLong()
        val expectedRelations = manifest.getValue("relation_count").jsonPrimitive.content.toLong()
        val dbFile = File(context.cacheDir, "entity_seed_check_${System.nanoTime()}.db")
        deleteDb(dbFile)
        try {
            val startedAt = SystemClock.elapsedRealtime()
            EntityGraphDatabase.open(dbFile).use { db ->
                val result = runBlocking { db.importBundledSeed(context) }
                val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                val dbBytes = dbFile.length()
                val walBytes = File(dbFile.path + "-wal").let { if (it.exists()) it.length() else 0L }
                val shmBytes = File(dbFile.path + "-shm").let { if (it.exists()) it.length() else 0L }
                Log.i(
                    TAG,
                    "seed import result=$result; resultDurationMs=${(result as? SeedImportResult.Imported)?.durationMs}; " +
                        "elapsedMs=$elapsedMs; db=$dbBytes; wal=$walBytes; shm=$shmBytes",
                )
                assertTrue("expected Imported, got $result", result is SeedImportResult.Imported)
                assertTrue("expected expanded seed volume, got $expectedEntities", expectedEntities >= 350_000L)
                assertTrue("WAL should be truncated after import, got $walBytes", walBytes <= 1_000_000L)

                val entities = db.core.countEntities()
                val relations = db.core.countRelations()
                Log.i(TAG, "rows entities=$entities relations=$relations")
                assertEquals(expectedEntities, entities)
                assertEquals(expectedRelations, relations)

                val queries = listOf(
                    "Minecraft" to EntityKinds.GAME,
                    "Radiohead" to EntityKinds.MUSIC_ARTIST,
                    "Breaking Bad" to EntityKinds.TV_SHOW,
                )
                for ((query, kind) in queries) {
                    val matches = db.core.searchEntities(query, limit = 3, kinds = listOf(kind))
                    assertTrue("no BM25 matches for '$query'/$kind", matches.isNotEmpty())
                    assertTrue(matches.all { it.bm25 < 0.0 })
                    val rendered = matches.joinToString { match ->
                        "${match.entity.name}(${String.format(Locale.US, "%.3f", match.bm25)})"
                    }
                    Log.i(TAG, "bm25 query='$query' kind=$kind -> $rendered")
                }

                val minecraft = db.core.searchEntities(
                    "Minecraft",
                    limit = 25,
                    kinds = listOf(EntityKinds.GAME),
                ).map { it.entity }.first { it.name == "Minecraft" }
                val neighbors = db.core.neighbors(minecraft.id, limit = 5)
                assertTrue("expected neighbor edges for Minecraft", neighbors.isNotEmpty())
                Log.i(
                    TAG,
                    "neighbors entity='${minecraft.name}' count=${neighbors.size} -> " +
                        neighbors.joinToString { "${it.predicate}:${it.entity.name}(${it.weight})" },
                )

                val noOp = runBlocking { db.importBundledSeed(context) }
                assertTrue("expected AlreadyCurrent on second call, got $noOp", noOp is SeedImportResult.AlreadyCurrent)
                Log.i(TAG, "second import no-op -> $noOp")
            }
        } finally {
            deleteDb(dbFile)
        }
    }

    private fun readManifest(context: android.content.Context): kotlinx.serialization.json.JsonObject {
        context.assets.open(EntitySeedImporter.ASSET_NAME).use { input ->
            GZIPInputStream(input).use { gzip ->
                BufferedReader(InputStreamReader(gzip, Charsets.UTF_8)).use { reader ->
                    assertEquals(EntitySeedImporter.MAGIC, reader.readLine())
                    val manifestLine = reader.readLine()
                    assertTrue(manifestLine.startsWith("M\t"))
                    return Json.parseToJsonElement(manifestLine.substring(2)).jsonObject
                }
            }
        }
    }

    private fun deleteDb(file: File) {
        file.delete()
        File(file.path + "-wal").delete()
        File(file.path + "-shm").delete()
    }

    private companion object {
        const val TAG = "EntitySeedCheck"
    }
}
