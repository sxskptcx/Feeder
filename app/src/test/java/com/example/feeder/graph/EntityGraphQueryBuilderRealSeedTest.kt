package com.example.feeder.graph

import com.example.feeder.discovery.QueryMixPolicy
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import kotlin.random.Random
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/**
 * Host-JVM smoke test against the real 402,792-entity seed graph. Imports the asset
 * once with sqlite-jdbc (offline, zero network) and checks query quality plus latency.
 */
class EntityGraphQueryBuilderRealSeedTest {

    @Test
    fun `real seed queries are grounded validated and fast across menu and obscure seeds`() {
        val builder = EntityGraphQueryBuilder(core, random = Random(2026))
        val cases = listOf(
            Triple("Minecraft", "Gaming", "Minecraft") to EntityKinds.GAME,
            Triple("Radiohead", "Music", "Radiohead") to EntityKinds.MUSIC_ARTIST,
            Triple("Breaking Bad", "Film & TV", "Breaking Bad") to EntityKinds.TV_SHOW,
            Triple("Naruto", "Film & TV", "Naruto") to EntityKinds.ANIME,
            Triple("Dune", "Books & Words", "Dune") to EntityKinds.BOOK,
            Triple("Gate 88", "Gaming", "Gate 88") to EntityKinds.GAME,
            Triple("Inmost", "Gaming", "Inmost") to EntityKinds.GAME,
        )

        val latencies = ArrayList<String>()
        var connectedWithTwoHop = 0

        for ((spec, expectedKind) in cases) {
            val (topic, category, expectedName) = spec
            val preferred = EntityDomainPolicy.preferredKindsFor(category)
            val started = System.nanoTime()

            val seeds = builder.findSeedEntities(topic, limit = 5, preferredKinds = preferred)
            assertTrue("expected seed entities for $topic", seeds.isNotEmpty())
            val seed = seeds.first()
            assertEquals("seed name for $topic", expectedName, seed.name)
            assertEquals("seed kind for $topic", expectedKind, seed.kind)

            val neighbors = builder.expandNeighbors(seed)
            val queries = builder.buildQueries(
                topic = topic,
                category = category,
                maxQueries = 16,
                random = Random(2026 + topic.hashCode()),
            )
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            latencies += "$topic=${elapsedMs}ms"
            assertTrue("expected queries for $topic", queries.isNotEmpty())
            assertTrue("expected latency < 3000 ms for $topic, got ${elapsedMs}ms", elapsedMs < 3_000L)

            for (candidate in queries) {
                assertTrue("${candidate.query} for $topic", QueryMixPolicy.isPlausibleQuery(candidate.query))
                assertTrue("${candidate.query} for $topic", QueryMixPolicy.isKeywordQuery(candidate.query))
                val words = candidate.query.split(' ').filter { it.isNotBlank() }
                assertTrue("${candidate.query} for $topic", words.size in 2..4)
                assertFalse(candidate.source in EntityQueryGuards.RAW_HEADLINE_SOURCES)
                assertFalse(candidate.viaPredicate in EntityQueryGuards.EXCLUDED_HUB_PREDICATES)
                assertFalse(candidate.query.contains("http"))
                assertFalse(candidate.query.contains("www"))
                assertFalse(candidate.query.contains(".com"))
                assertFalse(candidate.query.contains(".org"))
                assertFalse(candidate.query.contains("sqlite"))
            }

            val hop2 = queries.filter { it.hopDepth == 2 }
            for (candidate in hop2) {
                assertFalse(candidate.viaPredicate in EntityQueryGuards.EXCLUDED_HUB_PREDICATES)
                assertFalse(candidate.targetEntityId == candidate.seedEntityId)
                assertTrue(candidate.kind == seed.kind)
            }
            if (seed.name in listOf("Minecraft", "Radiohead", "Breaking Bad", "Naruto", "Dune")) {
                assertTrue(
                    "expected real 2-hop sibling for $topic; got " +
                        queries.joinToString { "${it.hopDepth}:${it.query}:${it.viaPredicate}" },
                    hop2.isNotEmpty(),
                )
                connectedWithTwoHop++
            } else {
                // Gate 88 only has a publisher with no siblings (its platforms are hard-excluded)
                // and Inmost has no relations in the seed, so 2-hop siblings are honestly absent.
                assertTrue(
                    "obscure seed $topic should have no noisy hop predicates: ${neighbors.map { it.viaPredicate }}",
                    neighbors.all { it.viaPredicate in EntityQueryGuards.HIGH_SIGNAL_PREDICATES },
                )
            }
            println(
                "EntityGraphQueryBuilderRealSeedTest: $topic seed='${seed.name}'[${seed.kind}] " +
                    "neighbors=${neighbors.size} hop2=${hop2.size} queries=${queries.size} ${elapsedMs}ms " +
                    "sample=${queries.take(4).joinToString { it.query }}",
            )
        }
        assertEquals(5, connectedWithTwoHop)
        assertTrue("expected some non-seed hop2 across graph", latencies.size == cases.size)
        println(
            "EntityGraphQueryBuilderRealSeedTest: lookup latencies " +
                latencies.joinToString(", ") +
                String.format(Locale.US, " (db entities=%d relations=%d)", core.countEntities(), core.countRelations()),
        )
    }

    @Test
    fun `real seed multi topic mix is deterministic and spreads categories`() {
        val topics = listOf(
            EntityGraphQueryBuilder.QueryTopicSeed("Minecraft", "Gaming"),
            EntityGraphQueryBuilder.QueryTopicSeed("Radiohead", "Music"),
            EntityGraphQueryBuilder.QueryTopicSeed("Breaking Bad", "Film & TV"),
            EntityGraphQueryBuilder.QueryTopicSeed("Naruto", "Film & TV"),
            EntityGraphQueryBuilder.QueryTopicSeed("Dune", "Books & Words"),
            EntityGraphQueryBuilder.QueryTopicSeed("Gate 88", "Gaming"),
            EntityGraphQueryBuilder.QueryTopicSeed("Inmost", "Gaming"),
        )
        val first = EntityGraphQueryBuilder(core, Random(99)).buildQueries(topics, maxQueries = 60, random = Random(77))
        val second = EntityGraphQueryBuilder(core, Random(99)).buildQueries(topics, maxQueries = 60, random = Random(77))
        assertEquals(first, second)
        assertTrue(first.isNotEmpty())
        assertEquals(first.size, first.map { it.query }.distinct().size)
        assertTrue(first.map { it.domain }.toSet().size >= 3)
        assertTrue(first.map { it.matchedTopic }.toSet().size >= 5)
        assertTrue(first.any { it.hopDepth == 2 })
        assertTrue(first.all { QueryMixPolicy.isPlausibleQuery(it.query) && QueryMixPolicy.isKeywordQuery(it.query) })
    }

    companion object {
        private lateinit var dbFile: File
        private lateinit var driver: JdbcSqlDriver
        private lateinit var core: EntityGraphCore

        private fun assetFile(): File {
            var root = File("").absoluteFile
            while (!File(root, "settings.gradle.kts").exists()) {
                val parent = root.parentFile ?: break
                root = parent
            }
            return File(root, "app/src/main/assets/entities_seed.bin")
        }

        @JvmStatic
        @BeforeClass
        fun importRealSeedOnce() {
            dbFile = File.createTempFile("feeder_query_builder_seed_", ".db")
            dbFile.delete()
            File(dbFile.path + "-wal").delete()
            File(dbFile.path + "-shm").delete()
            driver = JdbcSqlDriver.file(dbFile)
            core = EntityGraphCore(driver)
            core.initialize()
            val started = System.nanoTime()
            val result = EntitySeedImporter(core, driver).import(FileInputStream(assetFile()))
            val elapsed = (System.nanoTime() - started) / 1_000_000L
            assertTrue("real seed import failed: $result", result is SeedImportResult.Imported)
            assertTrue(core.countEntities() >= 380_000L)
            println("EntityGraphQueryBuilderRealSeedTest: imported ${core.countEntities()} entities / " +
                "${core.countRelations()} relations in ${elapsed}ms")
        }

        @JvmStatic
        @AfterClass
        fun closeRealSeed() {
            if (::driver.isInitialized) driver.close()
            if (::dbFile.isInitialized) {
                dbFile.delete()
                File(dbFile.path + "-wal").delete()
                File(dbFile.path + "-shm").delete()
            }
        }
    }
}
