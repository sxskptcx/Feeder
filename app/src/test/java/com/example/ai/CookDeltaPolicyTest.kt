package com.example.feeder.ai

import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredUserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CookDeltaPolicyTest {

    private fun event(
        index: Int,
        timestamp: Long = index.toLong(),
        url: String = "https://example.com/$index",
    ) = StoredEatEvent(
        videoId = "$index",
        platform = "YOUTUBE",
        pageUrl = url,
        title = "Title $index",
        creator = "Creator $index",
        timestamp = timestamp,
        foodEmoji = "🍕",
    )

    @Test
    fun `zero new eats after cursor returns empty delta`() {
        val events = (1..7).map { event(it) }
        val cursor = CookTriggerPolicy.latestCursor(events)!!
        assertTrue(CookTriggerPolicy.newEats(events, cursor).isEmpty())
        // Even when manual cooks use delta-only, nothing is re-cooked.
        assertEquals(0, CookTriggerPolicy.newEats(events, cursor).size)
    }

    @Test
    fun `delta filtering excludes old eats and keeps only the new ones`() {
        val old = (1..7).map { event(it) }
        val cursor = CookTriggerPolicy.latestCursor(old)!!
        val all = old + listOf(event(8), event(9), event(10))
        val delta = CookTriggerPolicy.newEats(all, cursor)
        assertEquals(listOf(8, 9, 10), delta.map { it.videoId.toInt() })
        assertEquals(7, all.size - delta.size)
    }

    @Test
    fun `same timestamp tie break remembers all seen ids and never drops late same second eats`() {
        val firstBatch = listOf(
            event(1, timestamp = 50, url = "https://example.com/a"),
            event(2, timestamp = 50, url = "https://example.com/c"),
        )
        val cursor = CookTriggerPolicy.latestCursor(firstBatch)!!
        assertEquals(2, cursor.seenKeys.size)
        val lateSameSecond = event(3, timestamp = 50, url = "https://example.com/b")
        val next = firstBatch + lateSameSecond
        assertEquals(
            listOf("https://example.com/b"),
            CookTriggerPolicy.newEats(next, cursor).map { it.pageUrl },
        )
        // Legacy cursor without seenKeys still disambiguates by pageUrl.
        assertEquals(
            listOf("https://example.com/c", "https://example.com/b"),
            CookTriggerPolicy.newEats(
                next,
                CookCursor(50, "https://example.com/a"),
            ).map { it.pageUrl },
        )
    }

    @Test
    fun `cursor encode round trip keeps backward compatibility`() {
        val legacy = CookCursor(1_700_000_000_000L, "https://example.com/watch?v=a|b")
        assertEquals("1700000000000|https://example.com/watch?v=a|b", legacy.encode())
        assertEquals(legacy, CookCursor.parse(legacy.encode()))

        val withSeen = CookCursor(50, "https://example.com/c", listOf("50|https://example.com/a", "50|https://example.com/c"))
        assertEquals(withSeen, CookCursor.parse(withSeen.encode()))
    }

    @Test
    fun `proportional cap bounds small delta batches and never allows 4 eats to add 5 items`() {
        assertEquals(0, CookPolicy.maxNewAdditions(0))
        assertEquals(1, CookPolicy.maxNewAdditions(1))
        assertEquals(1, CookPolicy.maxNewAdditions(3))
        assertEquals(2, CookPolicy.maxNewAdditions(4))
        assertEquals(2, CookPolicy.maxNewAdditions(5))
        assertEquals(3, CookPolicy.maxNewAdditions(6))
        assertEquals(3, CookPolicy.maxNewAdditions(100))
        assertTrue(CookPolicy.maxNewAdditions(4) < 5)
        // Distinct new cluster count can only tighten the cap.
        assertEquals(1, CookPolicy.maxNewAdditions(6, distinctNewClusters = 1))
    }

    @Test
    fun `menu plan enforces maxNewAdditions on the LLM output`() {
        val output = MenuRebuildOutput(
            baseGeneration = 0,
            categories = listOf("Gaming", "Food", "Science", "Travel", "Music"),
            items = listOf(
                MenuRebuildItem("speedrun", "Gaming", 3, 0.8, subcategory = "Minecraft"),
                MenuRebuildItem("recipes", "Food", 3, 0.8, subcategory = "Cooking"),
                MenuRebuildItem("telescopes", "Science", 3, 0.8, subcategory = "Space"),
                MenuRebuildItem("backpacking", "Travel", 3, 0.8, subcategory = "Travel"),
                MenuRebuildItem("vinyl", "Music", 3, 0.8, subcategory = "Music"),
            ),
        )
        val cap = CookPolicy.maxNewAdditions(4)
        val incremental = MenuRebuildPolicy.planIncremental(
            current = StoredUserProfile(),
            output = output,
            blacklist = emptyList(),
            nowMs = 100,
            maxNewAdditions = cap,
        )
        assertEquals(2, incremental.added)
        assertEquals(2, incremental.profile.menuItems.size)
        assertTrue(incremental.skipped.any { it.contains("not enough new eats") })

        val full = MenuRebuildPolicy.plan(
            current = StoredUserProfile(),
            output = output,
            blacklist = emptyList(),
            nowMs = 100,
            maxNewAdditions = cap,
        )
        assertEquals(2, full.added)
        assertEquals(2, full.profile.menuItems.size)
    }

    @Test
    fun `cancel dismiss error and unacknowledged zero-change cooks do not advance cursor`() {
        val old = CookCursor(10, "https://example.com/10")
        val runWatermark = CookCursor(20, "https://example.com/20")
        assertEquals(old, CookCursorPolicy.onCancel(old))
        assertEquals(old, CookCursorPolicy.onDismiss(old))
        assertEquals(old, CookCursorPolicy.onError(old))
        assertEquals(old, CookCursorPolicy.onZeroChangesUnacknowledged(old))
        // Apply and explicit acknowledge advance.
        assertEquals(runWatermark, CookCursorPolicy.onApply(old, runWatermark))
        assertEquals(runWatermark, CookCursorPolicy.onAcknowledge(old, runWatermark))
        // Undo restores the snapshot captured before the AI change.
        assertEquals(old, CookCursorPolicy.onUndo(runWatermark, old))
    }

    @Test
    fun `proposal round trips cursor maxNewAdditions and undo snapshot cursor`() {
        val watermark = CookCursor(20, "https://example.com/20", listOf("20|https://example.com/20"))
        val proposal = CookProposal(
            id = "cook_delta",
            trigger = "manual",
            startedAt = 1,
            finishedAt = 2,
            eats = 4,
            batches = 0,
            modelId = "m",
            promptIds = listOf("menu-rebuild.v3"),
            menuBefore = StoredUserProfile(),
            menuOutput = null,
            menuPlan = null,
            menuSkipped = emptyList(),
            matchedSupport = mapOf("ai_1" to 4),
            cursor = watermark,
            maxNewAdditions = 2,
        )
        val decoded = CookStateCodec.decodeProposal(CookStateCodec.encodeProposal(proposal))
        assertEquals(proposal, decoded)
        assertEquals(watermark, decoded!!.cursor)
        assertEquals(2, decoded.maxNewAdditions)

        val previousCursor = CookCursor(10, "https://example.com/10")
        val change = AiMenuChangesPolicy.sanitize(
            AiMenuChange(
                id = "change1",
                at = 5,
                trigger = "cook",
                promptId = "menu-rebuild.v3",
                previous = StoredUserProfile(),
                previousCursor = previousCursor,
            ),
        )
        assertEquals(previousCursor, change!!.previousCursor)
        assertEquals(previousCursor, change.previousCursor?.let { CookCursor.parse(it.encode()) })
    }

    @Test
    fun `prompt allows zero items and states delta cap without leaking old metadata`() {
        val system = PromptRegistry.system(AiTask.MenuRebuild)
        assertTrue(system.contains("NEW eats", ignoreCase = true))
        assertTrue(system.contains("Returning 0-2 additions", ignoreCase = true))
        assertTrue(system.contains("hard-capped", ignoreCase = true))
        val validator = ModelOutputValidator.validate(
            AiTask.MenuRebuild,
            """{"task":"menu_rebuild","baseGeneration":0,"items":[]}""",
        )
        assertTrue(validator is ValidationResult.Accepted)
        assertTrue(((validator as ValidationResult.Accepted).output as MenuRebuildOutput).items.isEmpty())
    }
}
