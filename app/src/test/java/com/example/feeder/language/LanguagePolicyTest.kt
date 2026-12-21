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

    @Test
    fun layeredEvaluatePrioritizesAudioAndPlatformAndRegionOverTitleText() {
        // Foreign spoken audio with an English title must be rejected under ["en"].
        val foreignAudioEnglishTitle = LanguagePolicy.evaluate(
            allowed = listOf("en"),
            audioLanguage = "es",
            text = "Minecraft 100 Days Hardcore Survival",
        )
        assertFalse(foreignAudioEnglishTitle.allowed)
        assertEquals("audio", foreignAudioEnglishTitle.layer)

        // Platform lang overrides neutral/ambiguous title.
        val xCzechTweet = LanguagePolicy.evaluate(
            allowed = listOf("en"),
            platformLanguage = "cs",
            text = "Minecraft",
        )
        assertFalse(xCzechTweet.allowed)
        assertEquals("platform", xCzechTweet.layer)

        // Matching region allows short neutral title ("Minecraft 100 Days").
        val usNeutral = LanguagePolicy.evaluate(
            allowed = listOf("en"),
            regionCode = "US",
            text = "Minecraft 100 Days",
        )
        assertTrue(usNeutral.allowed)
        assertEquals("region-match", usNeutral.layer)

        // Foreign non-hub region rejects neutral/ambiguous title.
        val myNeutral = LanguagePolicy.evaluate(
            allowed = listOf("en"),
            regionCode = "MY",
            text = "DJ Borneo DJ salting",
        )
        assertFalse(myNeutral.allowed)
        assertEquals("region-mismatch", myNeutral.layer)

        // Locale mapping for Czech upstream search params.
        val csLocale = LanguagePolicy.localeFor(listOf("cs"))
        assertEquals("cs", csLocale?.hl)
        assertEquals("CZ", csLocale?.gl)
        assertEquals("cs-CZ", csLocale?.mkt)
        assertEquals("lang_cs", csLocale?.yahooVl)
    }
}
