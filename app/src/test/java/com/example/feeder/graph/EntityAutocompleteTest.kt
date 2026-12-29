package com.example.feeder.graph

import androidx.sqlite.SQLiteException
import com.example.feeder.discovery.QueryMixPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class EntityAutocompleteTest {

    private fun open(): Pair<EntityGraphCore, JdbcSqlDriver> {
        val driver = JdbcSqlDriver.inMemory()
        val core = EntityGraphCore(driver)
        core.initialize()
        return core to driver
    }

    private fun EntityGraphCore.add(
        name: String,
        kind: String,
        source: String = "wikidata",
        popularity: Double = 0.5,
        releaseYear: Int? = null,
        aliases: List<String> = emptyList(),
        categories: List<String> = emptyList(),
    ): Long = upsertEntity(
        EntityRecord(
            source = source,
            sourceId = "id:$kind:$name",
            name = name,
            kind = kind,
            aliases = aliases,
            categories = categories,
            popularity = popularity,
            releaseYear = releaseYear,
        ),
    )

    @Test
    fun `exact normalized name beats longer titles and prefix matches rank popular first`() = runBlocking {
        val (core, driver) = open()
        driver.use {
            core.add("Dune", EntityKinds.BOOK, popularity = 0.66, releaseYear = 1965)
            core.add("Dune", EntityKinds.FILM, popularity = 0.56, releaseYear = 1984)
            core.add("Chapterhouse Dune", EntityKinds.BOOK, popularity = 0.46, releaseYear = 1985)
            core.add("Minecraft", EntityKinds.GAME, popularity = 0.75, releaseYear = 2011)
            core.add("MinecraftEdu", EntityKinds.GAME, popularity = 0.03, releaseYear = 2011)
            core.add("Elden Ring", EntityKinds.GAME, popularity = 0.86, releaseYear = 2022)
            val autocomplete = EntityAutocomplete(core)

            val dune = autocomplete.suggest("dune")
            assertTrue(dune.isNotEmpty())
            assertEquals("Dune", dune.first().name)
            assertEquals(EntityAutocompleteMatchTypes.EXACT_NAME, dune.first().matchType)
            val firstBookIndex = dune.indexOfFirst { it.name == "Dune" && it.kind == EntityKinds.BOOK }
            val chapterIndex = dune.indexOfFirst { it.name == "Chapterhouse Dune" }
            assertTrue(firstBookIndex >= 0)
            assertTrue(chapterIndex < 0 || firstBookIndex < chapterIndex)
            assertEquals(EntityAutocompleteMatchTypes.TOKEN, dune[chapterIndex].matchType)

            val mine = autocomplete.suggest("mine")
            assertTrue(mine.isNotEmpty())
            assertEquals("Minecraft", mine.first().name)
            assertEquals(EntityAutocompleteMatchTypes.PREFIX, mine.first().matchType)
            assertTrue(mine.any { it.name == "MinecraftEdu" })
            val minecraft = autocomplete.suggest("minecraft")
            assertEquals("Minecraft", minecraft.first().name)
            assertEquals(EntityAutocompleteMatchTypes.EXACT_NAME, minecraft.first().matchType)

            val elden = autocomplete.suggest("elden")
            assertTrue(elden.isNotEmpty())
            assertEquals("Elden Ring", elden.first().name)
            assertEquals(EntityAutocompleteMatchTypes.PREFIX, elden.first().matchType)
        }
    }

    @Test
    fun `alias and token hits are classified`() = runBlocking {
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
            val autocomplete = EntityAutocomplete(core)

            val alias = autocomplete.suggest("kglw")
            assertTrue(alias.isNotEmpty())
            assertEquals("King Gizzard & The Lizard Wizard", alias.first().name)
            assertEquals(EntityAutocompleteMatchTypes.EXACT_ALIAS, alias.first().matchType)
            assertEquals("Music", alias.first().suggestedCategory)

            val aliasPrefix = autocomplete.suggest("king giz")
            assertEquals("King Gizzard & The Lizard Wizard", aliasPrefix.first().name)
            assertEquals(EntityAutocompleteMatchTypes.PREFIX, aliasPrefix.first().matchType)

            val token = autocomplete.suggest("wizard")
            assertTrue(token.isNotEmpty())
            assertEquals("King Gizzard & The Lizard Wizard", token.first().name)
            assertEquals(EntityAutocompleteMatchTypes.TOKEN, token.first().matchType)
        }
    }

    @Test
    fun `junk headline url year and punctuation entities are rejected`() = runBlocking {
        val (core, driver) = open()
        driver.use {
            core.add("Dune", EntityKinds.BOOK, source = "open_library", popularity = 0.66)
            core.add("Dune Headline", EntityKinds.BOOK, source = "hn_algolia", popularity = 1.0)
            core.add("Dune Fire Story", EntityKinds.TECH, source = "hn_firebase", popularity = 1.0)
            core.add("Dune Paper", EntityKinds.GAME, source = "arxiv", popularity = 1.0)
            core.add("dune.com", EntityKinds.GAME, source = "wikidata", popularity = 1.0)
            core.add("https://dune.example", EntityKinds.GAME, source = "wikidata", popularity = 1.0)
            core.add("!!!dune???", EntityKinds.GAME, source = "wikidata", popularity = 1.0)
            core.add("2024", EntityKinds.GAME, source = "wikidata", popularity = 1.0)
            core.add("abc12345", EntityKinds.GAME, source = "wikidata", popularity = 1.0)
            val autocomplete = EntityAutocomplete(core)

            val dune = autocomplete.suggest("dune")
            assertEquals(listOf("Dune"), dune.map { it.name })
            assertTrue(autocomplete.suggest("2024").isEmpty())
            assertTrue(autocomplete.suggest("https://example.com").isEmpty())
            assertTrue(autocomplete.suggest("dune.com").isEmpty())

            for (suggestion in dune) {
                assertFalse(suggestion.source in EntityQueryGuards.RAW_HEADLINE_SOURCES)
                assertFalse(EntityQueryGuards.isUrlOrDomain(suggestion.name))
                assertFalse(EntityQueryGuards.looksLikeBareYearOrCode(suggestion.name))
                assertFalse(EntityQueryGuards.hasPunctuationSpam(suggestion.name))
                assertTrue(QueryMixPolicy.isPlausibleQuery(suggestion.name))
            }
        }
    }

    @Test
    fun `identical normalized name and kind rows dedupe while distinct kinds remain`() = runBlocking {
        val (core, driver) = open()
        driver.use {
            core.add("Dune", EntityKinds.BOOK, popularity = 0.66, releaseYear = 1965)
            core.add("Dune", EntityKinds.FILM, popularity = 0.56, releaseYear = 1984)
            val autocomplete = EntityAutocomplete(core)

            val results = autocomplete.suggest("dune", limit = 10)
            assertEquals(2, results.size)
            assertEquals(
                setOf(EntityKinds.BOOK, EntityKinds.FILM),
                results.map { it.kind }.toSet(),
            )
            assertEquals(
                results.size,
                results.map { it.name.lowercase() to it.kind }.distinct().size,
            )
            assertEquals(results.size, results.map { it.entityId }.distinct().size)
        }
    }

    @Test
    fun `kinds map to feeder menu categories`() = runBlocking {
        val (core, driver) = open()
        driver.use {
            val cases = listOf(
                Triple("Alpha Game", EntityKinds.GAME, "Gaming"),
                Triple("Beta Book", EntityKinds.BOOK, "Books & Words"),
                Triple("Gamma Artist", EntityKinds.MUSIC_ARTIST, "Music"),
                Triple("Delta Show", EntityKinds.TV_SHOW, "Film & TV"),
                Triple("Epsilon Film", EntityKinds.FILM, "Film & TV"),
                Triple("Zeta Anime", EntityKinds.ANIME, "Film & TV"),
                Triple("Eta Runner", EntityKinds.ATHLETE, "Sports & Movement"),
                Triple("Theta Lab", EntityKinds.SCIENCE, "Science"),
                Triple("Iota Chip", EntityKinds.TECH, "Tech"),
                Triple("Kappa Empire", EntityKinds.HISTORY, "History"),
                Triple("Lambda Place", EntityKinds.PLACE, "Travel & Places"),
                Triple("Mu Creator", EntityKinds.CREATOR, "Creators"),
            )
            for ((name, kind, _) in cases) core.add(name, kind)
            val autocomplete = EntityAutocomplete(core)
            for ((name, _, expectedCategory) in cases) {
                val hit = autocomplete.suggest(name).firstOrNull { it.name == name }
                assertTrue("expected suggestion for $name", hit != null)
                assertEquals(name, expectedCategory, hit!!.suggestedCategory)
                assertFalse(hit.domain.isBlank())
            }
        }
    }

    @Test
    fun `results are bounded to default 8 and hard max 10`() = runBlocking {
        val (core, driver) = open()
        driver.use {
            for (index in 0 until 16) {
                core.add(
                    "Mine Variant ${index.toString().padStart(2, '0')}",
                    EntityKinds.GAME,
                    popularity = 0.9 - index * 0.01,
                )
            }
            val autocomplete = EntityAutocomplete(core)
            assertEquals(8, autocomplete.suggest("mine").size)
            assertEquals(10, autocomplete.suggest("mine", limit = 50).size)
            assertTrue(autocomplete.suggest("mine", limit = 0).size in 1..1)
        }
    }

    @Test
    fun `empty missing closed sqlite error and cancellation paths are safe`() = runBlocking {
        JdbcSqlDriver.inMemory().use { driver ->
            val emptyCore = EntityGraphCore(driver).also { it.initialize() }
            assertTrue(EntityAutocomplete(emptyCore).suggest("mine").isEmpty())
        }

        assertTrue(EntityAutocomplete(openCore = { null }).suggest("mine").isEmpty())

        val closedDriver = JdbcSqlDriver.inMemory()
        val closedCore = EntityGraphCore(closedDriver).also { it.initialize() }
        closedCore.add("Minecraft", EntityKinds.GAME)
        closedDriver.close()
        assertTrue(EntityAutocomplete(closedCore).suggest("mine").isEmpty())

        val sqliteFailing = EntityAutocomplete(
            openCore = { throw SQLiteException("boom") },
        )
        assertTrue(sqliteFailing.suggest("mine").isEmpty())

        val cancelled = EntityAutocomplete(
            openCore = { throw CancellationException("cancelled") },
        )
        try {
            cancelled.suggest("mine")
            fail("CancellationException must be rethrown")
        } catch (error: CancellationException) {
            assertEquals("cancelled", error.message)
        }

        var openCalls = 0
        val neverOpened = EntityAutocomplete(
            openCore = {
                openCalls++
                null
            },
        )
        assertTrue(neverOpened.suggest("m").isEmpty())
        assertTrue(neverOpened.suggest("!!").isEmpty())
        assertTrue(neverOpened.suggest("https://example.com").isEmpty())
        assertEquals(0, openCalls)
    }
}
