package com.example.feeder.ai

import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptViewBuilderTest {

    @Test
    fun `menu rebuild view includes digest menu dials and blacklist`() {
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
            AiTask.MenuRebuild,
            PromptContext(
                menu = menu,
                digest = "Clustered from 5 eaten videos\n- 5 eats: \"minecraft\"",
                blacklist = listOf("Spiders"),
            ),
        )
        assertTrue(view.text.startsWith("WHAT THE EATS SHOW"))
        assertTrue(view.text.contains("minecraft"))
        assertTrue(view.text.contains("ALREADY ON MENU — do NOT re-propose these"))
        assertTrue(view.text.contains("- Gaming"))
        // Menu items are passed as compact labels only, not full IDs/weights.
        assertFalse(view.text.contains("m1 [USER]"))
        assertFalse(view.text.contains("comfort=30%"))
        assertTrue(view.text.contains("AVOID"))
        assertTrue(view.text.contains("Spiders"))
        assertEquals(AiTask.MenuRebuild.promptId, view.promptId)
        assertTrue(view.estimatedTokens > 0)
    }

    @Test
    fun `random queries view explains allowed languages paired with menu topics`() {
        val menu = StoredUserProfile(
            menuItems = listOf(
                StoredMenuItem(id = "m1", topic = "Minecraft", category = "Gaming"),
            ),
        )
        val view = PromptViewBuilder.build(
            AiTask.RandomQueries,
            PromptContext(menu = menu, allowedLanguages = listOf("cs")),
        )
        assertTrue(view.text.contains("ALLOWED LANGUAGES"))
        assertTrue(view.text.contains("Czech (cs)"))
        assertTrue(view.text.contains("Pair CURRENT MENU topics", ignoreCase = true))
        assertTrue(view.text.contains("instead of literally translating", ignoreCase = true))
        assertTrue(view.includedSections.contains("languages"))
        assertEquals(PromptRegistry.promptId(AiTask.RandomQueries), view.promptId)
        assertTrue(
            PromptRegistry.system(AiTask.RandomQueries)
                .contains("ALLOWED LANGUAGES", ignoreCase = true),
        )
    }

    @Test
    fun `random queries view aligns menu dials format and recent eats`() {
        val menu = StoredUserProfile(
            menuItems = listOf(
                StoredMenuItem(
                    id = "m1",
                    topic = "Minecraft",
                    category = "Gaming",
                    subcategory = "Minecraft",
                    weight = 0.9,
                ),
                StoredMenuItem(
                    id = "m2",
                    topic = "Kotlin",
                    category = "Tech",
                    weight = 0.2,
                ),
            ),
            comfortMix = 0.75,
            formatMix = 0.9,
        )
        val evidence = listOf(
            PromptEvidence(
                title = "Minecraft speedrun world record",
                creator = "Runner",
                platform = "YOUTUBE",
                durationSec = 1200,
                tags = listOf("speedrun"),
                language = "en",
            ),
        )
        val view = PromptViewBuilder.build(
            AiTask.RandomQueries,
            PromptContext(menu = menu, evidence = evidence),
        )
        assertTrue(view.text.contains("QUERY MIX DIALS"))
        assertTrue(view.text.contains("Comfort 75%"))
        assertTrue(view.text.contains("Format 90% long-form"))
        assertTrue(view.text.contains("Popularity 50% popular"))
        assertTrue(view.text.contains("long documentaries", ignoreCase = true))
        assertTrue(view.text.contains("CURRENT MENU"))
        assertTrue(view.text.contains("weight 0.90"))
        assertTrue(view.text.contains("RECENT EATS"))
        assertTrue(view.text.contains("Minecraft speedrun world record"))
        assertTrue(view.text.contains("(tags: speedrun)"))
        // Heavier menu items are listed before lighter ones.
        assertTrue(view.text.indexOf("- Minecraft") < view.text.indexOf("- Kotlin"))
    }

    @Test
    fun `random queries system prompt states dials and placeholder boundaries`() {
        val system = PromptRegistry.system(AiTask.RandomQueries)
        assertTrue(system.contains("QUERY MIX DIALS", ignoreCase = true))
        assertTrue(system.contains("RECENT EATS", ignoreCase = true))
        assertTrue(system.contains("placeholder", ignoreCase = true))
        // Weak 0.6B models echo literal schema example strings verbatim.
        assertFalse(system.contains("\"q1\"") || system.contains("[\"q1\""))
        assertTrue(PromptRegistry.budgetChars(AiTask.RandomQueries) >= 2_400)
        assertTrue(AiTask.RandomQueries.maxOutputTokens <= 400)
    }

    @Test
    fun `random queries language rule survives a long menu budget`() {
        val menu = StoredUserProfile(
            menuItems = (0 until 40).map {
                StoredMenuItem(
                    id = "item-$it",
                    topic = "A fairly long menu topic number $it",
                    category = "Some Category $it",
                )
            },
        )
        val view = PromptViewBuilder.build(
            AiTask.RandomQueries,
            PromptContext(menu = menu, allowedLanguages = listOf("cs")),
        )
        assertTrue(view.text.length <= PromptRegistry.budgetChars(AiTask.RandomQueries))
        assertTrue(view.includedSections.contains("languages"))
        assertTrue(view.text.contains("Czech (cs)"))
    }

    @Test
    fun `budget is respected and rendering is deterministic`() {
        val menu = StoredUserProfile(
            menuItems = (0 until 100).map {
                StoredMenuItem(
                    id = "item-$it",
                    topic = "A fairly long menu topic number $it",
                    category = "Some Category $it",
                )
            },
        )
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
        val context = PromptContext(menu = menu, evidence = evidence)
        val first = PromptViewBuilder.build(AiTask.RandomQueries, context, budgetChars = 500)
        val second = PromptViewBuilder.build(AiTask.RandomQueries, context, budgetChars = 500)
        assertTrue(first.text.length <= 500)
        assertTrue(first.truncated)
        assertEquals(first, second)
    }

    @Test
    fun `empty context still renders a usable view`() {
        val view = PromptViewBuilder.build(
            AiTask.MenuRebuild,
            PromptContext(),
        )
        assertTrue(view.text.contains("ALREADY ON MENU"))
        assertTrue(view.text.contains("(empty)"))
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

    @Test
    fun `menu rebuild prompt is menu-only and polish view keeps every item`() {
        val system = PromptRegistry.system(AiTask.MenuRebuild)
        assertTrue(system.contains("eat evidence digest", ignoreCase = true))
        assertFalse(system.contains("taste profile", ignoreCase = true))
        val output = MenuRebuildOutput(
            baseGeneration = 0,
            categories = listOf("Gaming"),
            items = listOf(
                MenuRebuildItem("Minecraft parkour", "Gaming", 3, 0.8, subcategory = "Minecraft"),
            ),
        )
        val view = PromptViewBuilder.polishMenu(output)
        assertTrue(view.text.contains("POLISH THIS MENU"))
        assertTrue(view.text.contains("Minecraft parkour [Gaming / Minecraft]"))
        assertEquals(PromptId("menu-polish", 2), view.promptId)
    }
}
