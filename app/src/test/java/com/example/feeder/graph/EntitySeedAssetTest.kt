package com.example.feeder.graph

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

class EntitySeedAssetTest {

    private fun assetFile(): File {
        var root = File("").absoluteFile
        while (!File(root, "settings.gradle.kts").exists()) {
            val parent = root.parentFile ?: break
            root = parent
        }
        return File(root, "app/src/main/assets/entities_seed.bin")
    }

    private fun parseStringList(raw: String): List<String> {
        val element = Json.parseToJsonElement(raw)
        assertTrue("Expected JSON array, got $raw", element is JsonArray)
        return element.jsonArray.map { it.jsonPrimitive.content }
    }

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @Test
    fun `seed asset is gzip with valid magic manifest counts and checksum`() {
        val asset = assetFile()
        assertTrue("entities_seed.bin is missing at ${asset.absolutePath}", asset.isFile)
        assertTrue("entities_seed.bin should be non-trivial compressed seed", asset.length() > 100_000)
        assertTrue(
            "entities_seed.bin should stay under 25 MB compressed, got ${asset.length()}",
            asset.length() <= 25L * 1024L * 1024L,
        )

        val prefix = ByteArray(2)
        FileInputStream(asset).use { it.read(prefix) }
        assertEquals(0x1f, prefix[0].toInt() and 0xff)
        assertEquals(0x8b, prefix[1].toInt() and 0xff)

        GZIPInputStream(FileInputStream(asset)).use { gzip ->
            BufferedReader(InputStreamReader(gzip, Charsets.UTF_8)).use { reader ->
                assertEquals("FEEDER_ENTITY_SEED_V1", reader.readLine())
                val manifestLine = reader.readLine()
                assertTrue("Manifest row must start with M\\t", manifestLine.startsWith("M\t"))
                val manifest = Json.parseToJsonElement(manifestLine.substring(2)).jsonObject
                assertEquals("feeder.entity_seed", manifest.getValue("format").jsonPrimitive.content)
                assertEquals("FEEDER_ENTITY_SEED_V1", manifest.getValue("magic").jsonPrimitive.content)
                assertEquals(1, manifest.getValue("schema_version").jsonPrimitive.content.toInt())
                assertTrue(manifest.getValue("generated_at").jsonPrimitive.content.isNotBlank())
                val entityCount = manifest.getValue("entity_count").jsonPrimitive.content.toInt()
                val relationCount = manifest.getValue("relation_count").jsonPrimitive.content.toInt()
                val sourceBreakdown = manifest.getValue("source_breakdown").jsonObject
                val kindBreakdown = manifest.getValue("kind_breakdown").jsonObject
                val expectedHash = manifest.getValue("content_sha256").jsonPrimitive.content
                assertTrue(sourceBreakdown.isNotEmpty())
                assertTrue(kindBreakdown.isNotEmpty())
                assertTrue(expectedHash.matches(Regex("[0-9a-f]{64}")))

                val digest = MessageDigest.getInstance("SHA-256")
                var seenEntities = 0
                var seenRelations = 0
                var lastEntityId = 0L
                var lastRelationKey: Triple<Long, String, Long>? = null
                val relationKeys = HashSet<Triple<Long, String, Long>>()
                val kinds = HashMap<String, Int>()
                val obscureKinds = HashMap<String, Int>()
                var obscureCount = 0
                var releaseYearCount = 0
                var rawHeadlineSourceEntities = 0
                val releaseYears = HashSet<Int>()
                val kindsWithReleaseYear = HashMap<String, Int>()

                while (true) {
                    val line = reader.readLine() ?: break
                    digest.update(line.toByteArray(Charsets.UTF_8))
                    digest.update('\n'.code.toByte())

                    if (line.startsWith("E\t")) {
                        seenEntities++
                        val fields = line.split('\t')
                        assertEquals("Entity row must have 15 columns: $line", 15, fields.size)
                        assertEquals("E", fields[0])
                        val id = fields[1].toLong()
                        assertEquals("Entity ids must be sequential sorted", lastEntityId + 1, id)
                        lastEntityId = id
                        val source = fields[2]
                        if (source in EntityQueryGuards.RAW_HEADLINE_SOURCES) rawHeadlineSourceEntities++
                        val sourceId = fields[3]
                        val name = fields[4]
                        val normalizedName = fields[5]
                        val kind = fields[6]
                        assertTrue("blank name on id=$id", name.isNotBlank())
                        assertTrue("blank normalized_name on id=$id", normalizedName.isNotBlank())
                        assertTrue("blank source on id=$id", source.isNotBlank())
                        assertTrue("blank source_id on id=$id", sourceId.isNotBlank())
                        assertTrue("kind must be known: $kind", kind in ALLOWED_KINDS)
                        assertEquals(
                            "normalized_name mismatch for '$name' (id=$id)",
                            EntityTextPolicy.normalizeName(name),
                            normalizedName,
                        )
                        val categories = parseStringList(fields[7])
                        val tags = parseStringList(fields[8])
                        val aliases = parseStringList(fields[9])
                        assertTrue(categories.all { it.isNotBlank() })
                        assertTrue(tags.all { it.isNotBlank() })
                        assertTrue(aliases.all { it.isNotBlank() })
                        val popularity = fields[10].toDouble()
                        assertTrue("popularity out of range: $name=$popularity", popularity in 0.0..1.0)
                        if (fields[11].isNotEmpty()) {
                            val year = fields[11].toInt()
                            assertTrue("release_year out of range: $name=$year", year in 1000..2100)
                            releaseYearCount++
                            releaseYears += year
                            kindsWithReleaseYear.merge(kind, 1, Int::plus)
                        }
                        if (fields[12].isNotEmpty()) {
                            val startYear = fields[12].toInt()
                            assertTrue("start_year out of range: $name=$startYear", startYear in 1000..2100)
                        }
                        val extra = Json.parseToJsonElement(fields[13])
                        assertTrue("extra must be object for $name", extra is JsonObject)
                        val refs = extra.jsonObject["refs"]
                        assertTrue("extra.refs required for $name", refs is JsonArray && refs.jsonArray.isNotEmpty())
                        assertTrue("extra field too long for $name", fields[13].length <= 512)
                        assertTrue("last_synced must be positive on $name", fields[14].toLong() > 0L)

                        kinds.merge(kind, 1, Int::plus)
                        if (popularity < 0.25) {
                            obscureCount++
                            obscureKinds.merge(kind, 1, Int::plus)
                        }
                    } else if (line.startsWith("R\t")) {
                        seenRelations++
                        val fields = line.split('\t')
                        assertEquals("Relation row must have 5 columns: $line", 5, fields.size)
                        assertEquals("R", fields[0])
                        val subjectId = fields[1].toLong()
                        val predicate = fields[2]
                        val objectId = fields[3].toLong()
                        val weight = fields[4].toDouble()
                        assertTrue("subject id out of range", subjectId in 1..seenEntities)
                        assertTrue("object id out of range", objectId in 1..seenEntities)
                        assertTrue("subject and object must differ", subjectId != objectId)
                        assertTrue("bad predicate: $predicate", predicate.matches(Regex("[a-z][a-z0-9_]*")))
                        assertTrue("weight out of range", weight in 0.0..1.0)
                        val key = Triple(subjectId, predicate, objectId)
                        assertTrue("duplicate relation $key", relationKeys.add(key))
                        val previous = lastRelationKey
                        if (previous != null) {
                            val order = compareValuesBy(
                                key,
                                previous,
                                { it.first },
                                { it.second },
                                { it.third },
                            )
                            assertTrue("relation rows must be sorted", order > 0)
                        }
                        lastRelationKey = key
                    } else {
                        throw AssertionError("Unexpected seed row prefix: ${line.take(40)}")
                    }
                }

                assertEquals("manifest entity_count mismatch", entityCount, seenEntities)
                assertEquals("manifest relation_count mismatch", relationCount, seenRelations)
                assertTrue("expected expanded entity volume, got $seenEntities", seenEntities >= 380_000)
                assertTrue("expected expanded relation volume, got $seenRelations", seenRelations >= 350_000)
                assertEquals(
                    "dead HN/arXiv headline rows must not be primary entities",
                    0,
                    rawHeadlineSourceEntities,
                )
                for (dropped in EntityQueryGuards.RAW_HEADLINE_SOURCES) {
                    assertTrue(
                        "source_breakdown must not contain dropped source $dropped",
                        sourceBreakdown[dropped] == null,
                    )
                }
                assertEquals(expectedHash, hex(digest.digest()))

                // Manifest breakdowns must match parsed rows.
                assertEquals(seenEntities.toLong(), kindBreakdown.values.sumOf { it.jsonPrimitive.content.toLong() })
                for ((kind, count) in kinds) {
                    assertEquals(count.toLong(), kindBreakdown.getValue(kind).jsonPrimitive.content.toLong())
                }

                // All target domains are represented with meaningful volume.
                val minimumByKind = mapOf(
                    EntityKinds.GAME to 30_000,
                    EntityKinds.MUSIC_ARTIST to 15_000,
                    EntityKinds.ALBUM to 40_000,
                    EntityKinds.FILM to 20_000,
                    EntityKinds.TV_SHOW to 75_000,
                    EntityKinds.ANIME to 9_500,
                    EntityKinds.BOOK to 44_000,
                    EntityKinds.ATHLETE to 10_000,
                    EntityKinds.TEAM to 10_000,
                    EntityKinds.CREATOR to 30_000,
                    EntityKinds.TECH to 15_000,
                    EntityKinds.SCIENCE to 10_000,
                    EntityKinds.HISTORY to 10_000,
                    EntityKinds.PLACE to 3_000,
                    EntityKinds.TOPIC to 10_000,
                )
                for ((kind, minimum) in minimumByKind) {
                    assertTrue(
                        "expected >= $minimum $kind entities, got ${kinds[kind] ?: 0}",
                        (kinds[kind] ?: 0) >= minimum,
                    )
                }

                // Obscure entries must be a substantial share and cover games/music.
                assertTrue("obscure count too low: $obscureCount", obscureCount > seenEntities / 2)
                assertTrue("expected obscure games", (obscureKinds[EntityKinds.GAME] ?: 0) > 20_000)
                assertTrue("expected obscure music artists", (obscureKinds[EntityKinds.MUSIC_ARTIST] ?: 0) > 8_000)

                // Release year coverage spread across major work kinds and recent years.
                assertTrue(
                    "release_year coverage too low: $releaseYearCount/$seenEntities",
                    releaseYearCount > seenEntities / 2,
                )
                assertTrue("too few distinct release years: ${releaseYears.size}", releaseYears.size >= 40)
                assertTrue("missing older release years", releaseYears.any { it <= 1980 })
                assertTrue("missing recent/upcoming release years", releaseYears.any { it >= 2020 })
                for (kind in listOf(
                    EntityKinds.GAME, EntityKinds.ALBUM, EntityKinds.FILM,
                    EntityKinds.TV_SHOW, EntityKinds.ANIME, EntityKinds.BOOK,
                )) {
                    assertTrue("expected release years for $kind", (kindsWithReleaseYear[kind] ?: 0) > 50)
                }
            }
        }
    }

    @Test
    fun `seed relations use canonical predicates and cover graph traversal edges`() {
        val asset = assetFile()
        val predicates = HashMap<String, Int>()
        var entityCount = 0
        var relationCount = 0
        GZIPInputStream(FileInputStream(asset)).use { gzip ->
            BufferedReader(InputStreamReader(gzip, Charsets.UTF_8)).use { reader ->
                reader.readLine()
                val manifest = Json.parseToJsonElement(reader.readLine().substring(2)).jsonObject
                entityCount = manifest.getValue("entity_count").jsonPrimitive.content.toInt()
                relationCount = manifest.getValue("relation_count").jsonPrimitive.content.toInt()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("R\t")) continue
                    val fields = line.split('\t')
                    val subject = fields[1].toLong()
                    val objectId = fields[3].toLong()
                    assertTrue("relation subject out of range", subject in 1..entityCount)
                    assertTrue("relation object out of range", objectId in 1..entityCount)
                    predicates.merge(fields[2], 1, Int::plus)
                }
            }
        }
        assertTrue(entityCount >= 380_000)
        assertTrue(relationCount >= 350_000)
        for (predicate in listOf(
            "genre", "developer", "publisher", "studio",
            "artist", "author", "director", "label", "network",
            "series", "league", "team", "sport", "tag", "subject",
        )) {
            assertTrue(
                "expected relation predicate '$predicate' (have ${predicates.keys.take(30)})",
                (predicates[predicate] ?: 0) > 0,
            )
        }
    }

    @Test
    fun `seed covers obscure entries and release year spread per major kind`() {
        val asset = assetFile()
        val releaseYearsByKind = HashMap<String, MutableList<Int>>()
        var obscure = 0
        var total = 0
        GZIPInputStream(FileInputStream(asset)).use { gzip ->
            BufferedReader(InputStreamReader(gzip, Charsets.UTF_8)).use { reader ->
                reader.readLine()
                reader.readLine()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("E\t")) continue
                    val fields = line.split('\t')
                    total++
                    val kind = fields[6]
                    val pop = fields[10].toDouble()
                    if (pop < 0.25) obscure++
                    if (fields[11].isNotEmpty()) {
                        releaseYearsByKind.getOrPut(kind) { ArrayList() } += fields[11].toInt()
                    }
                }
            }
        }
        assertTrue(total >= 380_000)
        assertTrue(obscure > total / 2)
        for (kind in listOf(
            EntityKinds.GAME, EntityKinds.ALBUM, EntityKinds.FILM,
            EntityKinds.TV_SHOW, EntityKinds.ANIME, EntityKinds.BOOK,
        )) {
            val years = releaseYearsByKind[kind].orEmpty()
            assertTrue("$kind should have release_year values", years.size >= 50)
            assertTrue("$kind should have release_year spread", years.toSet().size >= 10)
        }
        val filmYears = releaseYearsByKind[EntityKinds.FILM].orEmpty()
        assertTrue("film should include pre-1980 works", filmYears.any { it <= 1980 })
        assertTrue("film should include recent works", filmYears.any { it >= 2020 })
        val tvYears = releaseYearsByKind[EntityKinds.TV_SHOW].orEmpty()
        assertTrue("TV should include recent years", tvYears.any { it >= 2020 })
        val animeYears = releaseYearsByKind[EntityKinds.ANIME].orEmpty()
        assertTrue("anime should include recent/upcoming years", animeYears.any { it >= 2024 })
    }

    private companion object {
        val ALLOWED_KINDS = setOf(
            EntityKinds.GAME, EntityKinds.MUSIC_ARTIST, EntityKinds.ALBUM,
            EntityKinds.FILM, EntityKinds.TV_SHOW, EntityKinds.ANIME,
            EntityKinds.BOOK, EntityKinds.ATHLETE, EntityKinds.TEAM,
            EntityKinds.CREATOR, EntityKinds.TECH, EntityKinds.SCIENCE,
            EntityKinds.HISTORY, EntityKinds.PLACE, EntityKinds.TOPIC,
            EntityKinds.OTHER,
        )
    }
}
