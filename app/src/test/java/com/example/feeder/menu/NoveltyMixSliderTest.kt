package com.example.feeder.menu

import com.example.feeder.graph.EntityAutocompleteMatchTypes
import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntitySuggestion
import com.example.feeder.storage.StoredUserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoveltyMixSliderTest {

    private fun suggestion(
        name: String = "Dune",
        kind: String = EntityKinds.BOOK,
        domain: String = "Books & Words",
        suggestedCategory: String = "Books & Words",
        releaseYear: Int? = 1965,
    ) = EntitySuggestion(
        entityId = 42L,
        name = name,
        kind = kind,
        domain = domain,
        suggestedCategory = suggestedCategory,
        releaseYear = releaseYear,
        popularityScore = 0.66,
        source = "open_library",
        matchType = EntityAutocompleteMatchTypes.EXACT_NAME,
    )

    @Test
    fun `novelty slider mode captions and buckets clamp safely`() {
        assertEquals("Retro / archive", MenuPolicy.noveltyMixModeLabel(0.0))
        assertEquals("Retro / archive", MenuPolicy.noveltyMixModeLabel(0.25))
        assertEquals("Balanced", MenuPolicy.noveltyMixModeLabel(0.5))
        assertEquals("Fresh & upcoming", MenuPolicy.noveltyMixModeLabel(0.75))
        assertEquals("Fresh & upcoming", MenuPolicy.noveltyMixModeLabel(1.0))
        assertEquals("Balanced", MenuPolicy.noveltyMixModeLabel(Double.NaN))
        assertEquals("Retro / archive", MenuPolicy.noveltyMixModeLabel(-3.0))
        assertEquals("Fresh & upcoming", MenuPolicy.noveltyMixModeLabel(3.0))

        assertTrue(MenuPolicy.noveltyMixLabel(0.0).contains("retro", ignoreCase = true))
        assertTrue(MenuPolicy.noveltyMixLabel(0.5).contains("balanced", ignoreCase = true))
        assertTrue(MenuPolicy.noveltyMixLabel(1.0).contains("new", ignoreCase = true))
        assertTrue(MenuPolicy.noveltyMixLabel(Double.NaN).isNotBlank())

        val profile = StoredUserProfile(noveltyMix = 0.5)
        assertEquals(0.0, MenuPolicy.setNoveltyMix(profile, -1.0).noveltyMix, 0.0)
        assertEquals(1.0, MenuPolicy.setNoveltyMix(profile, 4.0).noveltyMix, 0.0)
        assertEquals(0.5, MenuPolicy.setNoveltyMix(profile, Double.NaN).noveltyMix, 0.0)
        assertEquals(0.5, MenuPolicy.sanitizeProfile(profile.copy(noveltyMix = Double.NaN)).noveltyMix, 0.0)
    }

    @Test
    fun `suggestion selection fills topic and pre-fills category only when untouched`() {
        val dune = suggestion()
        val untouched = TopicAutocompleteUi.applySuggestion(
            currentCategory = "",
            categoryManuallyEdited = false,
            suggestion = dune,
        )
        assertEquals("Dune", untouched.topic)
        assertEquals("Books & Words", untouched.category)

        val manual = TopicAutocompleteUi.applySuggestion(
            currentCategory = "Gaming",
            categoryManuallyEdited = true,
            suggestion = dune,
        )
        assertEquals("Dune", manual.topic)
        assertEquals("Gaming", manual.category)

        val blankSuggestion = TopicAutocompleteUi.applySuggestion(
            currentCategory = "Gaming",
            categoryManuallyEdited = false,
            suggestion = suggestion(suggestedCategory = ""),
        )
        assertEquals("Gaming", blankSuggestion.category)
    }

    @Test
    fun `suggestion meta shows kind domain and year without raw source or AI wording`() {
        val meta = TopicAutocompleteUi.suggestionMeta(
            suggestion(
                name = "Minecraft",
                kind = EntityKinds.GAME,
                domain = "Gaming",
                suggestedCategory = "Gaming",
                releaseYear = 2011,
            ),
        )
        assertEquals("Game · Gaming · 2011", meta)
        assertFalse(meta.contains("open_library", ignoreCase = true))
        assertFalse(meta.contains("source", ignoreCase = true))
        assertFalse(Regex("\\bAI\\b").containsMatchIn(meta))
        assertFalse(meta.contains("LLM", ignoreCase = true))

        val withoutYear = TopicAutocompleteUi.suggestionMeta(
            suggestion(
                name = "Radiohead",
                kind = EntityKinds.MUSIC_ARTIST,
                domain = "Music",
                suggestedCategory = "Music",
                releaseYear = null,
            ),
        )
        assertEquals("Artist · Music", withoutYear)
    }

    @Test
    fun `autocomplete query eligibility requires two alphanumeric characters`() {
        assertFalse(TopicAutocompleteUi.shouldRequest(""))
        assertFalse(TopicAutocompleteUi.shouldRequest("a"))
        assertFalse(TopicAutocompleteUi.shouldRequest("  a "))
        assertFalse(TopicAutocompleteUi.shouldRequest("!!"))
        assertTrue(TopicAutocompleteUi.shouldRequest("du"))
        assertTrue(TopicAutocompleteUi.shouldRequest("  dune  "))
        assertEquals(150L, TopicAutocompleteUi.DEBOUNCE_MS)
        assertTrue(TopicAutocompleteUi.DEBOUNCE_MS in 120L..180L)
        assertEquals(8, TopicAutocompleteUi.MAX_SUGGESTIONS)
    }

    @Test
    fun `adding a user topic persists selected category and manual free text still works`() {
        val added = MenuPolicy.addUserMenuItem(
            profile = StoredUserProfile(),
            rawTopic = "Dune",
            rawCategory = "Books & Words",
        )
        assertNotNull(added)
        val item = added!!.menuItems.single()
        assertEquals("Dune", item.topic)
        assertEquals("Books & Words", item.category)
        assertEquals(MenuPolicy.CATEGORY_SOURCE_USER, item.categorySource)

        val freeText = MenuPolicy.addUserMenuItem(
            profile = StoredUserProfile(),
            rawTopic = "My own niche topic",
            rawCategory = "",
        )!!.menuItems.single()
        assertEquals("My own niche topic", freeText.topic)
        assertEquals("", freeText.category)
    }
}
