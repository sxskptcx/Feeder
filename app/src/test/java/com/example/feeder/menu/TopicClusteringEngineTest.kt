package com.example.feeder.menu

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntityLinker
import com.example.feeder.graph.EntityRecord
import com.example.feeder.graph.JdbcSqlDriver
import com.example.feeder.graph.LinkedEntity
import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredMenuItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TopicClusteringEngineTest {

    private fun event(
        id: String,
        title: String,
        description: String = "",
        tags: List<String> = emptyList(),
        categories: List<String> = emptyList(),
        creator: String = "",
        durationSec: Int = 0,
        timestamp: Long = 1_760_000_000_000,
    ): StoredEatEvent = StoredEatEvent(
        videoId = id,
        platform = "YOUTUBE",
        pageUrl = "https://www.youtube.com/watch?v=$id",
        title = title,
        creator = creator,
        timestamp = timestamp,
        foodEmoji = "🍕",
        evidence = EatEvidence(
            description = description,
            tags = tags,
            categories = categories,
            durationSec = durationSec,
            language = "en",
            enrichmentSource = "feed-metadata",
        ),
    )

    private fun link(
        entityId: Long,
        name: String,
        kind: String,
        domain: String,
        categories: List<String> = emptyList(),
        confidence: Double = 0.8,
        matchedSpan: String = name.lowercase(),
    ): LinkedEntity {
        val normalized = name.lowercase()
            .replace("&", " and ")
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
        return LinkedEntity(
            entityId = entityId,
            name = name,
            normalizedName = normalized,
            kind = kind,
            domain = domain,
            categories = categories,
            popularityScore = 0.6,
            releaseYear = null,
            source = "seed",
            matchedSpan = matchedSpan,
            matchSource = "title",
            matchType = "exact_name",
            confidence = confidence,
            scoreBreakdown = mapOf("base" to confidence),
        )
    }

    private fun keyphrase(
        phrase: String,
        relevance: Double = 0.8,
        ngramSize: Int = phrase.split(' ').size,
    ): ExtractedKeyphrase = ExtractedKeyphrase(
        phrase = phrase,
        normalizedPhrase = phrase.lowercase(),
        ngramSize = ngramSize,
        score = (1.0 / relevance) - 1.0,
        relevance = relevance,
        frequency = 1,
        firstSentenceIndex = 0,
        language = "en",
        features = KeyphraseFeatures(0.5, 0.5, 0.5, 1.5, 0.5, 0.5),
    )

    private fun item(
        event: StoredEatEvent,
        links: List<LinkedEntity> = emptyList(),
        keyphrases: List<ExtractedKeyphrase> = emptyList(),
    ): TopicClusteringItem = TopicClusteringItem(event, links, keyphrases)

    private fun engine(): TopicClusteringEngine = TopicClusteringEngine()

    private fun assertNoBlacklist(
        result: TopicClusteringResult,
        blocked: List<String>,
        where: String,
    ) {
        val keys = listOf("fortnite", "gacha")
        for (cluster in result.clusters) {
            val texts = listOfNotNull(cluster.topic, cluster.normalizedTopic, cluster.subcategory) +
                cluster.aliases
            for (text in texts) {
                val lower = text.lowercase()
                for (term in blocked + keys) {
                    assertFalse(
                        "$where leaked blacklist '$term' in '$text'",
                        lower.split(Regex("[^a-z0-9]+")).contains(term),
                    )
                }
            }
        }
    }

    @Test
    fun `graph entity anchoring merges aliases and preserves shorter canonical names`() {
        val full = link(
            entityId = 10L,
            name = "King Gizzard & The Lizard Wizard",
            kind = EntityKinds.MUSIC_ARTIST,
            domain = "Music",
            categories = listOf("Music"),
            confidence = 0.82,
            matchedSpan = "king gizzard",
        )
        val short = link(
            entityId = 11L,
            name = "King Gizzard",
            kind = EntityKinds.MUSIC_ARTIST,
            domain = "Music",
            categories = listOf("Music"),
            confidence = 0.80,
            matchedSpan = "king gizzard",
        )
        val albumFull = link(
            entityId = 21L,
            name = "Selected Ambient Works 85-92",
            kind = EntityKinds.ALBUM,
            domain = "Music",
            categories = listOf("Music"),
            confidence = 0.82,
            matchedSpan = "selected ambient works 85 92",
        )
        val albumShort = link(
            entityId = 22L,
            name = "Selected Ambient Works",
            kind = EntityKinds.ALBUM,
            domain = "Music",
            categories = listOf("Music"),
            confidence = 0.80,
            matchedSpan = "selected ambient works",
        )
        val items = listOf(
            item(
                event("g1", "King Gizzard Live in Sydney", durationSec = 3600, timestamp = 1),
                listOf(full),
            ),
            item(
                event("g2", "King Gizzard Live at Red Rocks", durationSec = 4200, timestamp = 2),
                listOf(short),
            ),
            item(
                event(
                    "a1",
                    "Aphex Twin - Selected Ambient Works 85-92 Review",
                    durationSec = 630,
                    timestamp = 3,
                ),
                listOf(albumFull),
            ),
            item(
                event(
                    "a2",
                    "Aphex Twin Selected Ambient Works Full Album",
                    durationSec = 4200,
                    timestamp = 4,
                ),
                listOf(albumShort),
            ),
        )

        val result = engine().clusterItems(items)
        val gizzard = result.clusters.single { it.normalizedTopic.contains("gizzard") }
        assertEquals("King Gizzard", gizzard.topic)
        assertEquals(2, gizzard.support)
        assertEquals(TopicClusterProvenance.MERGED, gizzard.provenance)
        assertEquals(listOf(10L, 11L), gizzard.matchedEntityIds)
        assertTrue(
            "expected full-name alias, got ${gizzard.aliases}",
            gizzard.aliases.any { it.equals("King Gizzard & The Lizard Wizard", ignoreCase = true) },
        )
        assertEquals("Music", gizzard.category)

        val ambient = result.clusters.single { it.normalizedTopic.contains("selected ambient works") }
        assertEquals("Selected Ambient Works", ambient.topic)
        assertEquals(TopicClusterProvenance.GRAPH_ENTITY, ambient.provenance)
        assertEquals("Music", ambient.category)
        assertEquals(
            "review and full album eats should collapse into one evidence unit",
            1,
            ambient.support,
        )
        assertEquals(1, result.diagnostics.mergedDuplicates)
        assertTrue(result.diagnostics.collapsedAliases >= 1)
        assertEquals(2, result.clusters.size)
    }

    @Test
    fun `residual TF-IDF keyphrase clustering groups linked-free niche eats and keeps others apart`() {
        val items = listOf(
            item(
                event(
                    "r1",
                    "Risk of Rain Speedrun Lore",
                    tags = listOf("risk of rain", "roguelike"),
                    categories = listOf("Gaming"),
                    timestamp = 1,
                ),
                keyphrases = listOf(
                    keyphrase("Risk of Rain", 0.82, 2),
                    keyphrase("Risk of Rain Speedrun", 0.7, 3),
                ),
            ),
            item(
                event(
                    "r2",
                    "Risk of Rain Character Guide",
                    tags = listOf("risk of rain"),
                    categories = listOf("Gaming"),
                    timestamp = 2,
                ),
                keyphrases = listOf(
                    keyphrase("Risk of Rain", 0.8, 2),
                    keyphrase("Character Guide", 0.6, 2),
                ),
            ),
            item(
                event(
                    "s1",
                    "Sourdough Bread Baking Crash Course",
                    tags = listOf("sourdough", "baking"),
                    categories = listOf("Food & Cooking"),
                    timestamp = 3,
                ),
                keyphrases = listOf(keyphrase("Sourdough Bread", 0.84, 2)),
            ),
        )

        val result = engine().clusterItems(items)
        assertEquals(2, result.clusters.size)
        val rain = result.clusters.single { it.normalizedTopic.contains("risk of rain") }
        assertEquals(2, rain.support)
        assertEquals(TopicClusterProvenance.YAKE_TFIDF, rain.provenance)
        assertEquals("Gaming", rain.category)
        assertTrue(rain.matchedEntityIds.isEmpty())
        assertEquals(setOf("r1", "r2"), rain.sourceEatIds.toSet())

        val sourdough = result.clusters.single { it.normalizedTopic.contains("sourdough") }
        assertEquals(1, sourdough.support)
        assertEquals("Food & Cooking", sourdough.category)
        assertEquals(listOf("s1"), sourdough.sourceEatIds)
    }

    @Test
    fun `category and hierarchy inference ignores tutorial noise and suppresses redundant subcategories`() {
        val minecraft = link(
            entityId = 30L,
            name = "Minecraft",
            kind = EntityKinds.GAME,
            domain = "Gaming",
            categories = listOf("Gaming", "Minecraft"),
            confidence = 0.86,
            matchedSpan = "minecraft",
        )
        val tutorial = item(
            event(
                "t1",
                "How to build a Minecraft castle tutorial",
                tags = listOf("minecraft", "tutorial", "castle"),
                categories = listOf("Gaming", "Howto & Style"),
                timestamp = 1,
            ),
            links = listOf(minecraft),
            keyphrases = listOf(
                keyphrase("tutorial", 0.9, 1),
                keyphrase("Minecraft Castle", 0.8, 2),
            ),
        )
        val album = item(
            event(
                "m1",
                "Nala Sinephro - Space 1.8 (Full Album)",
                tags = listOf("nala sinephro", "ambient jazz", "album"),
                categories = listOf("Music"),
                timestamp = 2,
            ),
            links = listOf(
                link(
                    entityId = 40L,
                    name = "Space 1.8",
                    kind = EntityKinds.ALBUM,
                    domain = "Music",
                    categories = listOf("Music"),
                    confidence = 0.9,
                ),
                link(
                    entityId = 41L,
                    name = "Nala Sinephro",
                    kind = EntityKinds.MUSIC_ARTIST,
                    domain = "Music",
                    categories = listOf("Music"),
                    confidence = 0.4,
                ),
            ),
            keyphrases = listOf(keyphrase("Nala Sinephro", 0.85, 2)),
        )

        val result = engine().clusterItems(listOf(tutorial, album))
        assertEquals(1, result.diagnostics.tutorialEatsTagged)
        val mc = result.clusters.single { it.normalizedTopic == "minecraft" }
        assertEquals("Minecraft", mc.topic)
        assertEquals("Gaming", mc.category)
        assertNull("redundant Minecraft/Minecraft hierarchy must be nulled", mc.subcategory)
        assertTrue(
            "tutorial/guide must not spawn topics: ${result.clusters.map { it.topic }}",
            result.clusters.none { cluster ->
                val key = cluster.normalizedTopic
                key.contains("tutorial") || key.contains("guide") || key.contains("howto") ||
                    key.contains("how to")
            },
        )

        val space = result.clusters.single { it.normalizedTopic.startsWith("space 1") }
        assertEquals("Music", space.category)
        assertEquals("Nala Sinephro", space.subcategory)
        assertTrue(space.subcategory != space.topic && space.subcategory != space.category)
    }

    @Test
    fun `blacklist filters eats across title tags keyphrase entity and inferred subcategory`() {
        val result = engine().clusterItems(
            listOf(
                item(event("b1", "Fortnite Chapter 6 Gameplay", tags = listOf("fortnite"))),
                item(event("b2", "Innocent Looking Video", tags = listOf("gacha"))),
                item(
                    event("b3", "Innocent Lore Video"),
                    keyphrases = listOf(keyphrase("Gacha Life", 0.9, 2)),
                ),
                item(
                    event("b4", "Mystery Build Timelapse"),
                    links = listOf(
                        link(50L, "Fortnite", EntityKinds.GAME, "Gaming", listOf("Gaming")),
                    ),
                ),
                item(
                    event(
                        "b5",
                        "Minecraft Survival Episode",
                        tags = listOf("minecraft", "survival"),
                        categories = listOf("Gaming"),
                    ),
                    links = listOf(
                        link(
                            51L,
                            "Minecraft",
                            EntityKinds.GAME,
                            "Gaming",
                            categories = listOf("Gaming", "Fortnite"),
                        ),
                    ),
                    keyphrases = listOf(keyphrase("Minecraft", 0.85, 1)),
                ),
            ),
            blacklist = listOf("fortnite", "gacha"),
        )

        assertEquals(4, result.diagnostics.filteredBlacklistEats)
        assertTrue(
            "blacklisted inferred subcategory must reject candidate",
            result.diagnostics.filteredBlacklistTopics >= 1,
        )
        assertTrue(result.clusters.isEmpty())
        assertNoBlacklist(result, listOf("fortnite", "gacha"), "blacklist test")
    }

    @Test
    fun `protected user row is never renamed downgraded or merged away and reports reinforcing support`() {
        val protectedRow = StoredMenuItem(
            id = "user_mc",
            topic = "Minecraft",
            weight = 0.9,
            source = "USER",
            aliases = listOf("My Blocks"),
            category = "My Games",
            categorySource = "USER",
            subcategory = "Sandbox",
            support = 4,
            locked = true,
        )
        val minecraft = link(
            60L,
            "Minecraft: Java Edition",
            EntityKinds.GAME,
            "Gaming",
            categories = listOf("Gaming", "Sandbox"),
            confidence = 0.88,
            matchedSpan = "minecraft",
        )
        val items = listOf(
            item(
                event("p1", "Minecraft Hardcore Survival Episode 1", tags = listOf("minecraft"), timestamp = 1),
                listOf(minecraft),
                listOf(keyphrase("Minecraft", 0.8, 1)),
            ),
            item(
                event("p2", "Minecraft Castle Build Timelapse", tags = listOf("minecraft"), timestamp = 2),
                listOf(minecraft.copy(entityId = 61L, name = "Minecraft: Java Edition")),
                listOf(keyphrase("Minecraft", 0.8, 1)),
            ),
        )

        val result = engine().clusterItems(items, menuItems = listOf(protectedRow))
        assertEquals(1, result.clusters.size)
        val cluster = result.clusters.single()
        assertTrue(cluster.protectedMatch)
        assertEquals("Minecraft", cluster.topic)
        assertEquals("My Games", cluster.category)
        assertEquals("Sandbox", cluster.subcategory)
        assertEquals(2, cluster.support)
        assertTrue(cluster.weight >= 0.9)
        assertTrue(cluster.sourceEatIds.containsAll(listOf("p1", "p2")))
        assertTrue(cluster.aliases.contains("My Blocks"))
        assertEquals("USER", protectedRow.source)
        assertEquals("Minecraft", protectedRow.topic)
    }

    @Test
    fun `degenerate batches are deterministic and behave cleanly`() {
        val engine = engine()

        val empty = engine.clusterItems(emptyList())
        assertTrue(empty.clusters.isEmpty())
        assertEquals(TopicClusteringDiagnostics(), empty.diagnostics)

        val blocked = engine.clusterItems(
            listOf(item(event("x1", "Fortnite Highlights", tags = listOf("fortnite")))),
            blacklist = listOf("fortnite"),
        )
        assertTrue(blocked.clusters.isEmpty())
        assertEquals(1, blocked.diagnostics.filteredBlacklistEats)

        val single = item(
            event(
                "u1",
                "Sourdough Bread Baking",
                tags = listOf("sourdough"),
                categories = listOf("Food & Cooking"),
            ),
            keyphrases = listOf(keyphrase("Sourdough Bread", 0.82, 2)),
        )
        val singleResult = engine.clusterItems(listOf(single))
        assertEquals(1, singleResult.clusters.size)
        assertEquals("Sourdough Bread", singleResult.clusters.single().topic)
        assertEquals(TopicClusterProvenance.YAKE_TFIDF, singleResult.clusters.single().provenance)
        assertEquals(1, singleResult.clusters.single().support)

        val repeated = listOf(
            item(
                event("dup1", "Identical Niche Video", tags = listOf("niche"), timestamp = 1),
                keyphrases = listOf(keyphrase("Identical Niche Video", 0.8, 3)),
            ),
            item(
                event("dup2", "Identical Niche Video", tags = listOf("niche"), timestamp = 2),
                keyphrases = listOf(keyphrase("Identical Niche Video", 0.8, 3)),
            ),
        )
        val repeatedResult = engine.clusterItems(repeated)
        assertEquals(1, repeatedResult.clusters.size)
        assertEquals(1, repeatedResult.clusters.single().support)
        assertEquals(1, repeatedResult.diagnostics.mergedDuplicates)
        assertEquals(setOf("dup1", "dup2"), repeatedResult.clusters.single().sourceEatIds.toSet())

        val batch = listOf(single, repeated.first())
        assertEquals(engine.clusterItems(batch), engine.clusterItems(batch))
    }

    @Test
    fun `SQLite orchestration path runs linker extractor and clustering deterministically`() {
        val driver = JdbcSqlDriver.inMemory()
        driver.use {
            val core = EntityGraphCore(driver)
            core.initialize()
            core.upsertEntity(
                EntityRecord(
                    source = "seed",
                    sourceId = "game:minecraft",
                    name = "Minecraft",
                    kind = EntityKinds.GAME,
                    categories = listOf("Gaming"),
                    popularity = 0.75,
                    releaseYear = 2011,
                ),
            )
            val event = event(
                id = "sql1",
                title = "Minecraft Hardcore Survival Episode 1",
                description = "Hardcore survival in a new world.",
                tags = listOf("minecraft", "hardcore", "survival"),
                categories = listOf("Gaming"),
                creator = "Ph1LzA",
            )
            val linker = EntityLinker(core)
            val engine = TopicClusteringEngine()

            val first = engine.cluster(
                events = listOf(event),
                linker = linker,
                blacklist = listOf("fortnite", "gacha"),
            )
            val second = engine.cluster(
                events = listOf(event),
                linker = linker,
                blacklist = listOf("fortnite", "gacha"),
            )
            assertEquals(first, second)
            val cluster = first.clusters.single()
            assertEquals("Minecraft", cluster.topic)
            assertEquals("Gaming", cluster.category)
            assertEquals(TopicClusterProvenance.GRAPH_ENTITY, cluster.provenance)
            assertNotNull(cluster.matchedEntityIds.firstOrNull())
            assertEquals(listOf("sql1"), cluster.sourceEatIds)
        }
    }
}
