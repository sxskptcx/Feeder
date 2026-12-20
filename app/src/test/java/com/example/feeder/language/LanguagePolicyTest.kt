package com.example.feeder.language

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguagePolicyTest {

    @Test
    fun emptySelectionMeansEverything() {
        assertTrue(LanguagePolicy.allows("hi", emptyList()))
        assertTrue(LanguagePolicy.allows("en", emptyList()))
        assertEquals("All languages", LanguagePolicy.summary(emptyList()))
    }

    @Test
    fun aFilterHidesConfidentlyForeignContent() {
        val allowed = listOf("en")
        assertTrue(LanguagePolicy.allows("en", allowed))
        assertFalse(LanguagePolicy.allows("hi", allowed))
        assertFalse(LanguagePolicy.allows("de", allowed))
    }

    @Test
    fun unknownLanguagePassesExplicitFilterSoShortTitlesNeverStarve() {
        assertTrue(LanguagePolicy.allows("und", listOf("en")))
        assertTrue(LanguagePolicy.allows("", listOf("hi")))
        assertTrue(LanguagePolicy.allows("und", emptyList()))
    }

    @Test
    fun sanitizeDropsUnknownDedupesAndSorts() {
        assertEquals(
            listOf("de", "en", "hi"),
            LanguagePolicy.sanitize(listOf("HI", "en", "xx", "de", "en", " ")),
        )
    }

    @Test
    fun toggleAddsAndRemovesButNeverEmpties() {
        assertEquals(listOf("en", "hi"), LanguagePolicy.toggle(listOf("en"), "hi"))
        assertEquals(listOf("hi"), LanguagePolicy.toggle(listOf("en", "hi"), "en"))
        // Removing the last one falls back to "all" rather than an empty feed.
        assertEquals(emptyList<String>(), LanguagePolicy.toggle(listOf("en"), "en"))
        assertEquals(listOf("en"), LanguagePolicy.toggle(listOf("en"), "not-a-language"))
    }

    @Test
    fun summaryIsHumanReadable() {
        assertEquals("English", LanguagePolicy.summary(listOf("en")))
        assertEquals("3 languages", LanguagePolicy.summary(listOf("de", "en", "hi")))
    }

    @Test
    fun queryFilterDropsConfidentOffLanguageButKeepsUnknownAndProperNouns() {
        val allowed = listOf("cs")
        assertFalse(
            LanguagePolicy.allowsText(
                "The best minecraft castle tutorial you will ever see",
                allowed,
            ),
        )
        assertTrue(LanguagePolicy.allowsText("Nejlepší momenty z této sezóny", allowed))
        // Unknown / proper nouns pass so filters never starve to zero.
        assertTrue(LanguagePolicy.allowsText("Minecraft", allowed))
        assertTrue(LanguagePolicy.allowsText("Rain World speedrun", allowed))
        assertEquals(
            listOf("Nejlepší momenty", "Minecraft"),
            LanguagePolicy.filterAllowed(
                listOf(
                    "The best castle tutorial you will see today",
                    "Nejlepší momenty",
                    "Minecraft",
                ),
                allowed,
            ),
        )
    }
}
