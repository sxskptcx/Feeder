package com.example.feeder.preference

import com.example.feeder.storage.StoredMenuItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuMatcherTest {

    private fun topic(name: String, weight: Double = 0.5, id: String = name): StoredMenuItem =
        StoredMenuItem(
            id = id,
            topic = name,
            weight = weight,
            source = "AUTO",
            eatCount = 1,
            lastEaten = 0,
        )

    @Test
    fun `matches on token boundaries only`() {
        assertTrue(MenuMatcher.containsWord("cat video compilation", "cat"))
        assertFalse(MenuMatcher.containsWord("concatenate strings", "cat"))
        assertFalse(MenuMatcher.containsWord("category theory", "cat"))
    }

    @Test
    fun `finds a later standalone occurrence after a glued one`() {
        // The first "art" is glued ("article"), the second is a real word.
        assertTrue(MenuMatcher.containsWord("article about art", "art"))
        assertFalse(MenuMatcher.containsWord("article about artist", "art"))
    }

    @Test
    fun `multi word phrases match across spaces but not glued words`() {
        assertTrue(MenuMatcher.containsWord("rain world speedrun part 2", "rain world"))
        assertTrue(MenuMatcher.containsWord("my rain world: speedrun", "rain world"))
        assertFalse(MenuMatcher.containsWord("rainworldspeedrun", "rain world"))
    }

    @Test
    fun `empty text blank topics and empty menu are safe`() {
        assertEquals(0.0, MenuMatcher.score("", emptyList()), 0.0)
        assertEquals(0.0, MenuMatcher.score("anything", emptyList()), 0.0)
        assertEquals(0.0, MenuMatcher.score("", listOf(topic("cat"))), 0.0)
        assertTrue(MenuMatcher.matches("anything", listOf(topic(""), topic("   "))).isEmpty())
        assertFalse(MenuMatcher.containsWord("", "cat"))
        assertFalse(MenuMatcher.containsWord("cat video", ""))
    }

    @Test
    fun `matching is case insensitive`() {
        val matches = MenuMatcher.matches("RAIN WORLD Speedrun", listOf(topic("Rain World")))
        assertEquals(1, matches.size)
    }

    @Test
    fun `multi word topics get the specificity bonus`() {
        val single = MenuMatcher.matches("rain world", listOf(topic("rain", weight = 0.5))).single()
        val phrase = MenuMatcher.matches("rain world", listOf(topic("rain world", weight = 0.5))).single()
        assertEquals(1.0, single.specificity, 0.0)
        assertEquals(MenuMatcher.PHRASE_SPECIFICITY, phrase.specificity, 0.0)
        assertTrue(phrase.contribution > single.contribution)
    }

    @Test
    fun `hostile weights never poison the score`() {
        val items = listOf(
            topic("a", weight = Double.NaN),
            topic("b", weight = -5.0),
            topic("c", weight = 99.0),
            topic("d", weight = Double.POSITIVE_INFINITY),
        )
        val score = MenuMatcher.score("a b c d video", items)
        assertTrue(score.isFinite())
        assertTrue(score in 0.0..1.0)
        // NaN/Infinity contribute nothing, negatives clamp to 0, 99 clamps to 1.
        assertEquals(1.0, score, 0.0)
    }

    @Test
    fun `each topic counts once even when repeated`() {
        val once = MenuMatcher.score("minecraft video", listOf(topic("minecraft", weight = 0.4)))
        val repeated = MenuMatcher.score(
            "minecraft minecraft minecraft",
            listOf(topic("minecraft", weight = 0.4)),
        )
        assertEquals(once, repeated, 0.0)
    }

    @Test
    fun `score is capped at one with many strong topics`() {
        val items = (0 until 10).map { topic("topic$it", weight = 1.0) }
        val text = items.joinToString(" ") { it.topic }
        assertEquals(1.0, MenuMatcher.score(text, items), 0.0)
    }
}
