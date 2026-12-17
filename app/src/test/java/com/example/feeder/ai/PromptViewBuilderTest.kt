package com.example.feeder.ai

import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptViewBuilderTest {

    private fun image(vararg labels: String): UserImage {
        var image = UserImage()
        labels.forEachIndexed { index, label ->
            image = UserImagePolicy.applyEat(
                image,
                EatObservation(
                    observations = listOf(ProfileObservation(label, FacetKind.SUBJECT)),
                    exemplar = "e$index",
                    timestamp = 1_000L + index,
                    format = "lets_play",
                    durationSec = 600,
                    language = "en",
                    platform = "YOUTUBE",
                ),
                1_000L + index,
            )
        }
        return image
    }

    @Test
    fun `profile update view starts with the summary and includes evidence`() {
        val view = PromptViewBuilder.build(
            AiTask.ProfileUpdate,
            PromptContext(
                image = image("Rain World", "Speedrun"),
                evidence = listOf(
                    PromptEvidence("A video", "Creator", "YOUTUBE", 120, listOf("tag"), "en"),
                ),
            ),
        )
        assertTrue(view.text.startsWith("PROFILE SUMMARY"))
        assertTrue(view.text.contains("TOP FACETS"))
        assertTrue(view.text.contains("NEW EATS"))
        assertTrue(view.text.contains("\"A video\""))
        assertTrue(view.text.contains("tags=tag"))
        assertTrue(view.text.contains("lang=en"))
        assertEquals(AiTask.ProfileUpdate.promptId, view.promptId)
        assertTrue(view.estimatedTokens > 0)
    }

    @Test
    fun `digest comes after the summary and before raw evidence`() {
        val view = PromptViewBuilder.build(
            AiTask.ProfileUpdate,
            PromptContext(
                image = UserImage(),
                digest = "Clustered from 5 eaten videos\n- 5 eats: \"minecraft\"",
            ),
        )
        assertTrue(view.text.startsWith("PROFILE SUMMARY"))
        assertTrue(view.text.contains("WHAT THE EATS SHOW"))
        assertTrue(view.text.contains("minecraft"))
        assertTrue(
            view.text.indexOf("WHAT THE EATS SHOW") < view.text.indexOf("NEW EATS"),
        )
    }

    @Test
    fun `menu view includes item ids and dials`() {
        val menu = StoredUserProfile(
            menuItems = listOf(
                StoredMenuItem(
                    id = "m1",
                    topic = "Gaming",
                    category = "Games",
                    source = "USER",
                    weight = 0.5,
                    portion = 2,
                ),
            ),
            comfortMix = 0.3,
            formatMix = 0.8,
        )
        val view = PromptViewBuilder.build(
            AiTask.MenuProposal,
            PromptContext(image = image("Rain World"), menu = menu),
        )
        assertTrue(view.text.contains("m1 [USER] Gaming"))
        assertTrue(view.text.contains("comfort=30%"))
        assertTrue(view.text.contains("long-form=80%"))
        assertTrue(view.text.contains("COMBINATIONS"))
    }

    @Test
    fun `categorization view lists existing categories and pending topics`() {
        val menu = StoredUserProfile(
            menuItems = listOf(
                StoredMenuItem(id = "m1", topic = "Gaming", category = "Games"),
                StoredMenuItem(id = "m2", topic = "Music"),
            ),
        )
        val view = PromptViewBuilder.build(
            AiTask.CategorizeTopics,
            PromptContext(image = UserImage(), menu = menu),
        )
        assertTrue(view.text.contains("EXISTING CATEGORIES\nGames"))
        assertTrue(view.text.contains("- m2: Music"))

        val explicit = PromptViewBuilder.build(
            AiTask.CategorizeTopics,
            PromptContext(
                image = UserImage(),
                topicsToCategorize = listOf(StoredMenuItem(id = "x", topic = "X")),
            ),
        )
        assertTrue(explicit.text.contains("- x: X"))
    }

    @Test
    fun `query view shows seeds and suppressions`() {
        var image = image("Rain World", "Cooking")
        image = UserImagePolicy.suppress(image, "Cooking")
        val view = PromptViewBuilder.build(
            AiTask.GenerateQueries,
            PromptContext(image = image),
        )
        assertTrue(view.text.contains("QUERY SEEDS"))
        assertTrue(view.text.contains("Rain World"))
        assertTrue(view.text.contains("Avoid: Cooking"))
    }

    @Test
    fun `budget is respected and rendering is deterministic`() {
        val bigImage = image(*(0 until 100).map { "Topic $it" }.toTypedArray())
        val evidence = (0 until 100).map {
            PromptEvidence(
                title = "t".repeat(500),
                creator = "c",
                platform = "YOUTUBE",
                durationSec = 60,
                tags = (0..50).map { "tag" },
                language = "en",
            )
        }
        val context = PromptContext(image = bigImage, evidence = evidence)
        val first = PromptViewBuilder.build(AiTask.ProfileUpdate, context, budgetChars = 500)
        val second = PromptViewBuilder.build(AiTask.ProfileUpdate, context, budgetChars = 500)
        assertTrue(first.text.length <= 500)
        assertTrue(first.truncated)
        assertEquals(first, second)
    }

    @Test
    fun `empty context still renders a usable view`() {
        val view = PromptViewBuilder.build(
            AiTask.ProfileUpdate,
            PromptContext(image = UserImage()),
        )
        assertTrue(view.text.contains("(no profile yet)"))
        assertTrue(view.text.contains("(none)"))
    }

    @Test
    fun `prompt evidence maps event and evidence fields`() {
        val event = StoredEatEvent(
            videoId = "v",
            platform = "REDDIT",
            pageUrl = "https://example.com/v",
            title = "Title",
            creator = "Creator",
            timestamp = 1,
            foodEmoji = "🍕",
        )
        val mapped = PromptEvidence.from(
            event,
            EatEvidence(durationSec = 10, tags = listOf("a"), language = "en"),
        )
        assertEquals("Title", mapped.title)
        assertEquals("Creator", mapped.creator)
        assertEquals("REDDIT", mapped.platform)
        assertEquals(10, mapped.durationSec)
        assertEquals(listOf("a"), mapped.tags)
        assertEquals("en", mapped.language)
    }
}
