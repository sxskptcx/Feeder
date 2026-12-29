package com.example.feeder.graph

import androidx.sqlite.SQLiteException
import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class EntityLinkerTest {

    private fun open(): Pair<EntityGraphCore, JdbcSqlDriver> {
        val driver = JdbcSqlDriver.inMemory()
        val core = EntityGraphCore(driver)
        core.initialize()
        return core to driver
    }

    private fun EntityGraphCore.add(
        name: String,
        kind: String,
        source: String = "seed",
        popularity: Double = 0.5,
        releaseYear: Int? = null,
        aliases: List<String> = emptyList(),
        tags: List<String> = emptyList(),
        categories: List<String> = emptyList(),
    ): Long = upsertEntity(
        EntityRecord(
            source = source,
            sourceId = "id:${kind}:$name",
            name = name,
            kind = kind,
            aliases = aliases,
            tags = tags,
            categories = categories,
            popularity = popularity,
            releaseYear = releaseYear,
        ),
    )

    @Test
    fun `exact normalized name wins over prefix matches and obscure variants`() {
        val (core, driver) = open()
        driver.use {
            core.add("Dune", EntityKinds.BOOK, popularity = 0.66, releaseYear = 1965)
            core.add("Dune", EntityKinds.FILM, popularity = 0.56, releaseYear = 1984)
            core.add("Chapterhouse Dune", EntityKinds.BOOK, popularity = 0.46, releaseYear = 1985)
            core.add("Minecraft", EntityKinds.GAME, popularity = 0.75, releaseYear = 2011)
            core.add("MinecraftEdu", EntityKinds.GAME, popularity = 0.03, releaseYear = 2011)
            val linker = EntityLinker(core)

            val dune = linker.link(EntityLinkInput(title = "Dune"))
            assertEquals("Dune", dune.first().name)
            assertEquals(EntityKinds.BOOK, dune.first().kind)
            assertEquals(EntityLinkMatchTypes.EXACT_NAME, dune.first().matchType)
            assertTrue(dune.none { it.normalizedName == "chapterhouse dune" })

            val minecraft = linker.link(
                EntityLinkInput(
                    title = "Minecraft Hardcore Survival Episode 1",
                    tags = listOf("minecraft"),
                    categories = listOf("Gaming"),
                ),
            )
            assertEquals("Minecraft", minecraft.first().name)
            assertEquals(EntityKinds.GAME, minecraft.first().kind)
            assertEquals(EntityLinkMatchTypes.EXACT_NAME, minecraft.first().matchType)
            assertTrue(minecraft.none { it.normalizedName == "minecraftedu" })
        }
    }

    @Test
    fun `alias matches link alternate abbreviation or short artist name`() {
        val (core, driver) = open()
        driver.use {
            core.add(
                name = "King Gizzard & The Lizard Wizard",
                kind = EntityKinds.MUSIC_ARTIST,
                source = "musicbrainz",
                popularity = 0.72,
                aliases = listOf("King Gizzard", "KGLW"),
                categories = listOf("Music"),
            )
            val linker = EntityLinker(core)

            val abbreviation = linker.link(
                EntityLinkInput(
                    title = "KGLW Live in Sydney",
                    categories = listOf("Music"),
                    tags = listOf("psych rock"),
                ),
            )
            val gizz = abbreviation.firstOrNull {
                it.normalizedName == "king gizzard and the lizard wizard"
            }
            assertTrue("expected alias link for KGLW, got $abbreviation", gizz != null)
            assertEquals(EntityLinkMatchTypes.EXACT_ALIAS, gizz!!.matchType)
            assertEquals("kglw", gizz.matchedSpan)

            val shortName = linker.link(
                EntityLinkInput(
                    title = "King Gizzard - Live in Sydney",
                    categories = listOf("Music"),
                ),
            )
            val gizzShort = shortName.firstOrNull {
                it.normalizedName == "king gizzard and the lizard wizard"
            }
            assertTrue("expected alias link for King Gizzard, got $shortName", gizzShort != null)
            assertEquals(EntityLinkMatchTypes.EXACT_ALIAS, gizzShort!!.matchType)
            assertEquals("king gizzard", gizzShort.matchedSpan)
        }
    }

    @Test
    fun `longest span subsumes shorter overlapping entity tokens`() {
        val (core, driver) = open()
        driver.use {
            core.add("Elden Ring", EntityKinds.GAME, popularity = 0.86, releaseYear = 2022)
            core.add("Ring", EntityKinds.FILM, popularity = 0.48, releaseYear = 1998)
            core.add("Breaking Bad", EntityKinds.TV_SHOW, popularity = 0.88)
            core.add("Bad", EntityKinds.ALBUM, popularity = 0.30)
            val linker = EntityLinker(core)

            val elden = linker.link(
                EntityLinkInput(
                    title = "Elden Ring Malenia Boss Fight No Hit",
                    categories = listOf("Gaming"),
                ),
            )
            assertEquals("elden ring", elden.first().normalizedName)
            assertEquals("elden ring", elden.first().matchedSpan)
            assertTrue(elden.none { it.normalizedName == "ring" })

            val breakingBad = linker.link(
                EntityLinkInput(
                    title = "Breaking Bad",
                    categories = listOf("Film & TV"),
                ),
            )
            assertEquals("breaking bad", breakingBad.first().normalizedName)
            assertTrue(breakingBad.none { it.normalizedName == "bad" })
        }
    }

    @Test
    fun `context cues deterministically disambiguate exact name collisions across kinds`() {
        val (core, driver) = open()
        driver.use {
            core.add("Dune", EntityKinds.BOOK, popularity = 0.66, releaseYear = 1965)
            core.add("Dune", EntityKinds.FILM, popularity = 0.56, releaseYear = 1984)
            core.add("Dune", EntityKinds.GAME, popularity = 0.36, releaseYear = 1992)
            core.add("Breaking Bad", EntityKinds.TV_SHOW, popularity = 0.88)
            core.add("Breaking Bad", EntityKinds.CREATOR, popularity = 0.63)
            val linker = EntityLinker(core)

            val duneBook = linker.link(
                EntityLinkInput(
                    title = "Dune",
                    categories = listOf("Books & Words"),
                    tags = listOf("book"),
                ),
            )
            assertEquals(EntityKinds.BOOK, duneBook.first().kind)

            val duneFilm = linker.link(
                EntityLinkInput(
                    title = "Dune Official Trailer",
                    categories = listOf("Film & TV"),
                    tags = listOf("film"),
                ),
            )
            assertEquals(EntityKinds.FILM, duneFilm.first().kind)

            val duneGame = linker.link(
                EntityLinkInput(
                    title = "Dune Gameplay Steam",
                    categories = listOf("Gaming"),
                    subreddit = "r/gaming",
                ),
            )
            assertEquals(EntityKinds.GAME, duneGame.first().kind)

            val tvShow = linker.link(
                EntityLinkInput(
                    title = "Breaking Bad",
                    categories = listOf("Film & TV"),
                ),
            )
            assertEquals(EntityKinds.TV_SHOW, tvShow.first().kind)

            val creator = linker.link(
                EntityLinkInput(
                    title = "Breaking Bad",
                    categories = listOf("Creators"),
                ),
            )
            assertEquals(EntityKinds.CREATOR, creator.first().kind)
        }
    }

    @Test
    fun `evidence tags subreddit hashtags creator and stored eat enrich terse titles`() {
        val (core, driver) = open()
        driver.use {
            core.add("Minecraft", EntityKinds.GAME, popularity = 0.75, releaseYear = 2011)
            core.add("Elden Ring", EntityKinds.GAME, popularity = 0.86, releaseYear = 2022)
            core.add("Aphex Twin", EntityKinds.MUSIC_ARTIST, popularity = 0.42)
            val linker = EntityLinker(core)

            val fromEvidence = linker.link(
                EntityLinkInput(
                    title = "Episode 12",
                    evidence = EatEvidence(
                        description = "Building a giant castle in Minecraft creative mode.",
                        tags = listOf("minecraft"),
                        categories = listOf("Gaming"),
                    ),
                ),
            )
            assertEquals("minecraft", fromEvidence.first().normalizedName)
            assertEquals(EntityKinds.GAME, fromEvidence.first().kind)
            assertEquals(EntityLinkSources.TAG, fromEvidence.first().matchSource)

            val fromDescription = linker.link(
                EntityLinkInput(
                    title = "Video 9",
                    description = "A quiet visit to Elden Ring locations.",
                ),
            )
            assertEquals("elden ring", fromDescription.first().normalizedName)
            assertEquals(EntityKinds.GAME, fromDescription.first().kind)
            assertEquals(EntityLinkSources.DESCRIPTION, fromDescription.first().matchSource)

            val fromSubreddit = linker.link(
                EntityLinkInput(title = "Episode 42", subreddit = "r/minecraft"),
            )
            assertEquals("minecraft", fromSubreddit.first().normalizedName)
            assertEquals(EntityLinkSources.SUBREDDIT, fromSubreddit.first().matchSource)

            val fromHashtag = linker.link(
                EntityLinkInput(
                    title = "Episode 7",
                    hashtags = listOf("#minecraft"),
                    categories = listOf("Gaming"),
                ),
            )
            assertEquals("minecraft", fromHashtag.first().normalizedName)
            assertEquals(EntityLinkSources.TAG, fromHashtag.first().matchSource)

            val fromCreator = linker.link(
                EntityLinkInput(title = "Full Album Stream", creator = "Aphex Twin"),
            )
            assertEquals("aphex twin", fromCreator.first().normalizedName)
            assertEquals(EntityKinds.MUSIC_ARTIST, fromCreator.first().kind)
            assertEquals(EntityLinkSources.CREATOR, fromCreator.first().matchSource)

            val event = StoredEatEvent(
                videoId = "v1",
                platform = "YOUTUBE",
                pageUrl = "https://www.youtube.com/watch?v=v1",
                title = "Episode 1",
                creator = "Somebody",
                timestamp = 1_760_000_000_000,
                foodEmoji = "🍕",
                evidence = EatEvidence(
                    description = "Elden Ring boss guide.",
                    tags = listOf("elden ring"),
                    categories = listOf("Gaming"),
                ),
            )
            val fromEat = linker.linkEat(event)
            assertEquals("elden ring", fromEat.first().normalizedName)
            assertEquals(EntityKinds.GAME, fromEat.first().kind)
        }
    }

    @Test
    fun `precision guards reject boilerplate stopwords years domains and raw headlines`() {
        val (core, driver) = open()
        driver.use {
            core.add("Official Video", EntityKinds.ALBUM, popularity = 0.8)
            core.add("Tutorial", EntityKinds.TECH, popularity = 0.8)
            core.add("The", EntityKinds.TOPIC, popularity = 0.8)
            core.add("How", EntityKinds.TOPIC, popularity = 0.8)
            core.add("New", EntityKinds.TOPIC, popularity = 0.8)
            core.add("Live", EntityKinds.ALBUM, popularity = 0.8)
            core.add("Game", EntityKinds.GAME, popularity = 0.8)
            core.add("Music", EntityKinds.TOPIC, popularity = 0.8)
            core.add("2024", EntityKinds.FILM, popularity = 0.5)
            core.add("github.com", EntityKinds.TECH, popularity = 0.9)
            core.add("sqlite.org", EntityKinds.TECH, popularity = 0.9)
            core.add(
                "Raw HN headline about compilers",
                EntityKinds.BOOK,
                source = "hn_algolia",
                popularity = 0.9,
            )
            core.add(
                "arXiv paper on transformers",
                EntityKinds.SCIENCE,
                source = "arxiv",
                popularity = 0.9,
            )
            core.add("Dune", EntityKinds.BOOK, popularity = 0.66, releaseYear = 1965)
            val linker = EntityLinker(core)

            val junkInputs = listOf(
                EntityLinkInput(title = "Official Video"),
                EntityLinkInput(title = "Tutorial"),
                EntityLinkInput(title = "How to live a new game music"),
                EntityLinkInput(title = "2024"),
                EntityLinkInput(title = "github.com/sqlite"),
                EntityLinkInput(title = "sqlite.org"),
                EntityLinkInput(title = "Raw HN headline about compilers", source = "hn_algolia"),
                EntityLinkInput(title = "arXiv paper on transformers", source = "arxiv"),
            )
            for (input in junkInputs) {
                val result = linker.link(input)
                assertTrue("expected no junk links for '${input.title}', got $result", result.isEmpty())
            }

            val legit = linker.link(
                EntityLinkInput(title = "The Dune Official Video", categories = listOf("Books & Words")),
            )
            assertEquals(listOf("dune"), legit.map { it.normalizedName })
        }
    }

    @Test
    fun `batch linking is deterministic deduplicates sources and honors confidence threshold`() {
        val (core, driver) = open()
        driver.use {
            core.add("Minecraft", EntityKinds.GAME, popularity = 0.75, releaseYear = 2011)
            core.add("Selected Ambient Works 85–92", EntityKinds.ALBUM, popularity = 0.38)
            val linker = EntityLinker(core)

            val inputs = listOf(
                EntityLinkInput(
                    title = "Minecraft Survival",
                    tags = listOf("minecraft"),
                    description = "Minecraft adventure.",
                    categories = listOf("Gaming"),
                ),
                EntityLinkInput(
                    title = "Selected Ambient Works",
                    categories = listOf("Music"),
                ),
            )
            val first = linker.linkBatch(inputs)
            val second = linker.linkBatch(inputs)
            assertEquals(first, second)
            assertEquals(
                first[0],
                inputs.first().let { linker.link(it) },
            )

            val minecraft = first[0].single()
            assertEquals("minecraft", minecraft.normalizedName)
            assertEquals(EntityLinkMatchTypes.EXACT_NAME, minecraft.matchType)
            assertEquals(EntityLinkSources.TITLE, minecraft.matchSource)
            assertTrue(minecraft.scoreBreakdown.containsKey("multiSource"))
            assertTrue(minecraft.confidence in 0.0..0.99)
            assertTrue(minecraft.confidence >= 0.45)
            assertTrue(first[1].isNotEmpty())
            val album = first[1].first()
            assertEquals("selected ambient works 85 92", album.normalizedName)
            assertEquals(EntityLinkMatchTypes.FTS_PHRASE, album.matchType)
            assertEquals(album.confidence, album.scoreBreakdown.values.sum(), 1e-9)
            assertEquals(EntityLinkMatchTypes.FTS_PHRASE, album.matchType)

            val ftsTokens = linker.link(
                EntityLinkInput(title = "Selected Works", categories = listOf("Music")),
            )
            assertEquals(EntityLinkMatchTypes.FTS_TOKENS, ftsTokens.first().matchType)

            assertTrue(linker.link(inputs[1], minConfidence = 0.99).isEmpty())
            assertEquals(1, first[0].size)
        }
    }

    @Test
    fun `empty unready and failing databases return empty lists and cancellation is rethrown`() {
        val (emptyCore, emptyDriver) = open()
        emptyDriver.use {
            val linker = EntityLinker(emptyCore)
            assertTrue(linker.link(EntityLinkInput(title = "Dune")).isEmpty())
            assertEquals(
                listOf(emptyList<LinkedEntity>()),
                linker.linkBatch(listOf(EntityLinkInput(title = "Dune"))),
            )
        }

        val sqliteFailure = object : GraphSqlDriver {
            override fun exec(sql: String) = throw SQLiteException("boom")
            override fun execute(sql: String, bind: (SqlBinder) -> Unit) = throw SQLiteException("boom")
            override fun query(
                sql: String,
                bind: (SqlBinder) -> Unit,
                read: (SqlRow) -> Unit,
            ) = throw SQLiteException("boom")
            override fun prepare(sql: String): GraphStatement = throw SQLiteException("boom")
        }
        val failingLinker = EntityLinker(EntityGraphCore(sqliteFailure))
        assertTrue(failingLinker.link(EntityLinkInput(title = "Dune")).isEmpty())
        assertEquals(
            listOf(emptyList<LinkedEntity>()),
            failingLinker.linkBatch(listOf(EntityLinkInput(title = "Dune"))),
        )

        val cancelled = CancellationException("cancelled")
        val cancelDriver = object : GraphSqlDriver {
            override fun exec(sql: String) = throw cancelled
            override fun execute(sql: String, bind: (SqlBinder) -> Unit) = throw cancelled
            override fun query(
                sql: String,
                bind: (SqlBinder) -> Unit,
                read: (SqlRow) -> Unit,
            ) = throw cancelled
            override fun prepare(sql: String): GraphStatement = throw cancelled
        }
        val cancelLinker = EntityLinker(EntityGraphCore(cancelDriver))
        try {
            cancelLinker.link(EntityLinkInput(title = "Dune"))
            fail("expected CancellationException to be rethrown")
        } catch (expected: CancellationException) {
            assertEquals("cancelled", expected.message)
        }
        try {
            cancelLinker.linkBatch(listOf(EntityLinkInput(title = "Dune")))
            fail("expected CancellationException to be rethrown from batch")
        } catch (expected: CancellationException) {
            assertEquals("cancelled", expected.message)
        }
    }

    @Test
    fun `scores stay bounded sorted and capped by maxResults`() {
        val (core, driver) = open()
        driver.use {
            core.add("Dune", EntityKinds.BOOK, popularity = 0.66, releaseYear = 1965)
            core.add("Elden Ring", EntityKinds.GAME, popularity = 0.86, releaseYear = 2022)
            core.add("Minecraft", EntityKinds.GAME, popularity = 0.75, releaseYear = 2011)
            val linker = EntityLinker(core)
            val result = linker.link(
                EntityLinkInput(
                    title = "Minecraft Elden Ring Dune",
                    categories = listOf("Gaming"),
                ),
                maxResults = 2,
            )
            assertTrue(result.size <= 2)
            assertTrue(result.all { it.confidence in 0.0..0.99 })
            assertTrue(result.zipWithNext().all { (a, b) -> a.confidence >= b.confidence })
            assertFalse(result.any { it.matchedSpan.isBlank() || it.normalizedName.isBlank() })
        }
    }
}
