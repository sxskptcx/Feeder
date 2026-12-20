package com.example.feeder.ai

import com.example.feeder.storage.StoredUserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CookStateStoreTest {

    @Test
    fun `cursor encodes and parses timestamp and page url`() {
        val cursor = CookCursor(1_700_000_000_000L, "https://example.com/watch?v=a|b")
        val encoded = cursor.encode()
        assertEquals("1700000000000|https://example.com/watch?v=a|b", encoded)
        assertEquals(cursor, CookCursor.parse(encoded))
        assertNull(CookCursor.parse(null))
        assertNull(CookCursor.parse(""))
        assertNull(CookCursor.parse("not-a-timestamp|url"))
        assertNull(CookCursor.parse("100|"))
        assertNull(CookCursor.parse("100"))
    }

    @Test
    fun `proposal round trips with menu output plan and matched support`() {
        val output = MenuRebuildOutput(
            baseGeneration = 0,
            categories = listOf("Gaming"),
            items = listOf(MenuRebuildItem("speedrun", "Gaming", 3, 0.8, subcategory = "Minecraft")),
        )
        val menu = StoredUserProfile(
            menuItems = listOf(
                com.example.feeder.storage.StoredMenuItem(
                    id = "ai_1",
                    topic = "Minecraft",
                    category = "Gaming",
                    support = 2,
                ),
            ),
            totalEats = 4,
        )
        val proposal = CookProposal(
            id = "cook_1",
            trigger = "automatic",
            startedAt = 100,
            finishedAt = 200,
            eats = 3,
            batches = 0,
            modelId = "model",
            promptIds = listOf("menu-rebuild.v2"),
            menuBefore = menu,
            menuOutput = output,
            menuPlan = MenuRebuildPolicy.planIncremental(
                menu,
                output,
                emptyList(),
                nowMs = 200,
                totalEats = 4,
            ),
            menuSkipped = listOf("note"),
            matchedSupport = mapOf("ai_1" to 3),
        )
        val encoded = CookStateCodec.encodeProposal(proposal)
        val decoded = CookStateCodec.decodeProposal(encoded)
        assertEquals(proposal, decoded)
        assertTrue(decoded!!.matchedSupport.isNotEmpty())
        assertNull(CookStateCodec.decodeProposal("{broken"))
    }

    @Test
    fun `checkpoint round trips stage outputs and eat snapshot`() {
        val checkpoint = CookCheckpoint(
            id = "cook_1",
            trigger = "manual",
            startedAt = 100,
            eventKeys = listOf("1|https://example.com/1", "2|https://example.com/2"),
            eats = 2,
            stage = CookCheckpointStage.REBUILD_DONE,
            modelId = "m",
            menuBefore = StoredUserProfile(totalEats = 2),
            digestText = "Raw eaten videos (2)\n- \"A\"",
            matchedSupport = mapOf("item" to 2),
            matchedLabels = listOf("Minecraft"),
            menuOutput = MenuRebuildOutput(
                baseGeneration = 0,
                categories = listOf("Gaming"),
                items = listOf(MenuRebuildItem("parkour", "Gaming", 3, 0.7, subcategory = "Minecraft")),
            ),
            promptIds = listOf("menu-rebuild.v2"),
            menuSkipped = listOf("skipped"),
        )
        val decoded = CookStateCodec.decodeCheckpoint(CookStateCodec.encodeCheckpoint(checkpoint))
        assertEquals(checkpoint, decoded)
        assertNotNull(decoded)
        assertTrue(decoded!!.stage == CookCheckpointStage.REBUILD_DONE)
        assertFalse(CookStateCodec.encodeCheckpoint(checkpoint).isBlank())
    }
}
