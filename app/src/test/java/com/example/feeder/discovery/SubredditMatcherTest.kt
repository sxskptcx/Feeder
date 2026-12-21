package com.example.feeder.discovery

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubredditMatcherTest {

    private val entries = listOf(
        SubredditEntry("Minecraft", "Gaming", "gaming minecraft builds survival speedrun"),
        SubredditEntry("MinecraftBuilds", "Gaming", "minecraft builds architecture"),
        SubredditEntry("MinecraftMemes", "Comedy", "minecraft memes funny"),
        SubredditEntry("feedthebeast", "Gaming", "minecraft mods modded"),
        SubredditEntry("formula1", "Formula 1", "formula1 f1 motorsport racing grand prix"),
        SubredditEntry("F1", "Formula 1", "f1 formula1 racing"),
        SubredditEntry("chess", "Gaming", "chess openings tactics puzzles"),
        SubredditEntry("chessbeginners", "Gaming", "chess beginner help"),
        SubredditEntry("chesspuzzles", "Gaming", "chess puzzles tactics"),
        SubredditEntry("cooking", "Food", "food recipes kitchen"),
        SubredditEntry("gaming", "Gaming", "games discussion"),
        SubredditEntry("motorsport", "Cars", "racing formula f1 grand prix"),
    )

    @Test
    fun `exact normalized names and aliases match with top score`() = runBlocking {
        val minecraft = SubredditMatcher.match(
            entries,
            SubredditMenuTarget("Minecraft"),
            limit = 4,
        )
        assertEquals("Minecraft", minecraft.first().entry.name)
        assertEquals(1.0, minecraft.first().score, 0.001)

        val f1 = SubredditMatcher.match(
            entries,
            SubredditMenuTarget("Formula 1"),
            limit = 4,
        )
        assertEquals("formula1", f1.first().entry.name.lowercase())
        assertTrue(f1.any { it.entry.name.equals("F1", ignoreCase = true) })

        val alias = SubredditMatcher.match(
            entries,
            SubredditMenuTarget("F1"),
            limit = 2,
        )
        assertTrue(alias.any { it.entry.name == "formula1" })
    }

    @Test
    fun `lexical token overlap works while irrelevant topics are skipped`() = runBlocking {
        val chess = SubredditMatcher.match(
            entries,
            SubredditMenuTarget("Chess tactics"),
            limit = 4,
        )
        assertTrue(chess.isNotEmpty())
        assertEquals("chess", chess.first().entry.name)
        assertTrue(chess.any { it.entry.name == "chesspuzzles" })

        val unrelated = SubredditMatcher.match(
            entries,
            SubredditMenuTarget("Quantum Crocheting"),
            limit = 4,
        )
        assertTrue("strict threshold must skip random spam", unrelated.isEmpty())
    }

    @Test
    fun `embedding rerank lifts semantic match and rejects low cosine`() = runBlocking {
        val target = SubredditMenuTarget("Grand Prix racing")
        val embedder: suspend (List<String>) -> List<FloatArray>? = { texts ->
            texts.map { text ->
                if (text.contains("Grand Prix", ignoreCase = true) ||
                    text.contains("motorsport", ignoreCase = true)
                ) {
                    floatArrayOf(1f, 0f)
                } else {
                    floatArrayOf(0f, 1f)
                }
            }
        }
        val matched = SubredditMatcher.match(entries, target, limit = 2, embedder = embedder)
        assertTrue(matched.isNotEmpty())
        assertTrue(matched.any { it.entry.name == "motorsport" && it.semantic })
        assertTrue(matched.all { m -> entries.any { it.name == m.entry.name } })

        val orthogonal: suspend (List<String>) -> List<FloatArray>? = { texts ->
            texts.mapIndexed { index, _ ->
                if (index == 0) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f)
            }
        }
        val rejected = SubredditMatcher.match(entries, target, limit = 2, embedder = orthogonal)
        assertFalse(rejected.any { it.semantic })
        assertTrue(rejected.all { m -> entries.any { it.name == m.entry.name } })
    }

    @Test
    fun `strong lexical match stays fast and does not load the embedder`() = runBlocking {
        var embedderCalled = false
        val embedder: suspend (List<String>) -> List<FloatArray>? = {
            embedderCalled = true
            null
        }
        val matched = SubredditMatcher.match(
            entries,
            SubredditMenuTarget("Minecraft"),
            limit = 2,
            embedder = embedder,
        )
        assertEquals("Minecraft", matched.first().entry.name)
        assertFalse("exact lexical match must not load MiniLM", embedderCalled)
    }

    @Test
    fun `multi item menu splits unique subreddits fairly across all items`() = runBlocking {
        val groups = SubredditMatcher.matchMenu(
            entries,
            listOf(
                SubredditMenuTarget("Minecraft", subcategory = "Minecraft"),
                SubredditMenuTarget("Formula 1", subcategory = "Formula 1"),
                SubredditMenuTarget("Chess", subcategory = "Chess"),
            ),
            perItem = 2,
        )
        assertEquals(3, groups.size)
        assertTrue(groups.all { it.matches.isNotEmpty() })
        assertTrue(groups.all { it.matches.size <= 2 })
        val names = groups.flatMap { group -> group.matches.map { it.entry.name.lowercase() } }
        assertEquals(names.size, names.distinct().size)
        assertTrue(groups[0].matches.any { it.entry.name == "Minecraft" })
        assertTrue(groups[1].matches.any { it.entry.name.equals("formula1", ignoreCase = true) })
        assertTrue(groups[2].matches.any { it.entry.name == "chess" })
    }

    @Test
    fun `asset parser skips malformed rows and dedupes names`() {
        val parsed = SubredditIndex.parse(
            """
            Minecraft	Gaming	gaming minecraft
            minecraft	Duplicate	dup
            # comment

            badrow
            Chess	Gaming	chess tactics
            """.trimIndent(),
        )
        assertEquals(listOf("Minecraft", "Chess"), parsed.map { it.name })
        assertEquals("Gaming", parsed.first().category)
        assertEquals("gaming minecraft", parsed.first().keywords)
    }
}
