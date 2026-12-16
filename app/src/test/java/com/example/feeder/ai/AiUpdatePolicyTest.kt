package com.example.feeder.ai

import com.example.feeder.storage.StoredEatEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AiUpdatePolicyTest {

    private fun gate(
        modelInstalled: Boolean = true,
        running: Boolean = false,
        battery: Int = 80,
        charging: Boolean = false,
        totalEats: Int = 10,
        lastEatCount: Int = 5,
        lastRunAt: Long = 0,
        lastSucceeded: Boolean = true,
        now: Long = 100_000_000L,
        manual: Boolean = false,
    ) = AiUpdatePolicy.Gate(
        modelInstalled = modelInstalled,
        running = running,
        batteryPercent = battery,
        charging = charging,
        totalEats = totalEats,
        lastEatCount = lastEatCount,
        lastRunAt = lastRunAt,
        lastRunSucceeded = lastSucceeded,
        nowMs = now,
        manual = manual,
    )

    @Test
    fun manualIgnoresCooldownAndBatteryButNotModelOrRunning() {
        assertEquals(
            AiUpdatePolicy.Decision.Ready,
            AiUpdatePolicy.decide(gate(manual = true, battery = 1, lastRunAt = 99_999_999)),
        )
        assertTrue(
            AiUpdatePolicy.decide(gate(manual = true, modelInstalled = false)) is
                AiUpdatePolicy.Decision.Blocked,
        )
        assertTrue(
            AiUpdatePolicy.decide(gate(manual = true, running = true)) is
                AiUpdatePolicy.Decision.Blocked,
        )
    }

    @Test
    fun automaticNeedsHungryProfileAndNewEats() {
        assertTrue(
            AiUpdatePolicy.decide(gate(totalEats = 2, lastEatCount = 2)) is
                AiUpdatePolicy.Decision.Blocked,
        )
        assertTrue(
            AiUpdatePolicy.decide(gate(totalEats = 10, lastEatCount = 10)) is
                AiUpdatePolicy.Decision.Blocked,
        )
        assertEquals(
            AiUpdatePolicy.Decision.Ready,
            AiUpdatePolicy.decide(gate(totalEats = 11, lastEatCount = 10)),
        )
    }

    @Test
    fun cooldownDependsOnLastOutcome() {
        val now = 100_000_000L
        assertTrue(
            AiUpdatePolicy.decide(
                gate(now = now, lastRunAt = now - 60_000, lastSucceeded = true),
            ) is AiUpdatePolicy.Decision.Blocked,
        )
        assertEquals(
            AiUpdatePolicy.Decision.Ready,
            AiUpdatePolicy.decide(
                gate(now = now, lastRunAt = now - 16 * 60_000, lastSucceeded = false),
            ),
        )
        assertEquals(
            AiUpdatePolicy.Decision.Ready,
            AiUpdatePolicy.decide(
                gate(now = now, lastRunAt = now - AiUpdatePolicy.SUCCESS_COOLDOWN_MS),
            ),
        )
    }

    @Test
    fun batteryGateOnlyForAutomatic() {
        assertTrue(
            AiUpdatePolicy.decide(gate(battery = 5)) is AiUpdatePolicy.Decision.Blocked,
        )
        assertEquals(
            AiUpdatePolicy.Decision.Ready,
            AiUpdatePolicy.decide(gate(battery = 5, charging = true)),
        )
        // Unknown battery (-1) is treated as low for automatic runs.
        assertTrue(
            AiUpdatePolicy.decide(gate(battery = -1)) is AiUpdatePolicy.Decision.Blocked,
        )
    }

    @Test
    fun mergeKeepsProposalLastWordAndCap() {
        val category = listOf(
            MenuOperation.Recategorize("1", "Gaming"),
            MenuOperation.Recategorize("2", "Music"),
        )
        val proposal = listOf(
            MenuOperation.Recategorize("1", "Games"),
            MenuOperation.Add("rain world", "Gaming", 3, 0.5, ""),
        )
        val merged = AiUpdatePolicy.mergeMenuOperations(category, proposal)
        assertEquals(3, merged.size)
        val first = merged.first { it is MenuOperation.Recategorize && it.id == "1" }
        assertEquals("Games", (first as MenuOperation.Recategorize).category)
        assertEquals(2, AiUpdatePolicy.mergeMenuOperations(category, proposal, 2).size)
        assertTrue(AiUpdatePolicy.mergeMenuOperations(category, proposal, 0).isEmpty())
    }

    @Test
    fun implausibleCategoriesAreDropped() {
        val merged = AiUpdatePolicy.mergeMenuOperations(
            categoryOperations = listOf(
                MenuOperation.Recategorize("1", "<=40"),
                MenuOperation.Recategorize("2", "u/Someone"),
                MenuOperation.Recategorize("3", "Gaming"),
            ),
            proposalOperations = listOf(
                MenuOperation.Add("topic", "https://example.com", 3, 0.5, ""),
                MenuOperation.Add("topic2", "", 3, 0.5, ""),
            ),
        )
        assertEquals(2, merged.size)
        assertTrue(merged.any { it is MenuOperation.Recategorize && it.id == "3" })
        assertTrue(merged.any { it is MenuOperation.Add && it.topic == "topic2" })
        assertTrue(AiUpdatePolicy.isPlausibleCategory("Documentaries"))
        assertTrue(!AiUpdatePolicy.isPlausibleCategory("  "))
        assertTrue(!AiUpdatePolicy.isPlausibleCategory("x".repeat(41)))
        assertTrue(AiUpdatePolicy.isPlausibleTopic("rain world"))
        assertTrue(!AiUpdatePolicy.isPlausibleTopic("group"))
        assertTrue(!AiUpdatePolicy.isPlausibleTopic(""))
    }

    @Test
    fun operationKeysMatchValidatorRules() {
        assertEquals(
            AiUpdatePolicy.operationKey(MenuOperation.Add("Rain  World", "", 3, 0.5, "")),
            AiUpdatePolicy.operationKey(MenuOperation.Add("rain world", "", 1, 0.9, "")),
        )
        assertEquals(
            "recat:abc",
            AiUpdatePolicy.operationKey(MenuOperation.Recategorize("abc", "X")),
        )
    }

    @Test
    fun recentEvidenceIsChronologicalAndCapped() {
        val events = (1..5).map {
            StoredEatEvent(
                videoId = "$it",
                platform = "YOUTUBE",
                pageUrl = "https://example.com/$it",
                title = "t$it",
                creator = "c",
                timestamp = it.toLong(),
                foodEmoji = "🍕",
            )
        }.shuffled()
        val recent = AiUpdatePolicy.recentEvidence(events, max = 3)
        assertEquals(listOf(3L, 4L, 5L), recent.map { it.timestamp })
        assertTrue(AiUpdatePolicy.recentEvidence(events, 0).isEmpty())
    }

    @Test
    fun repairHintsAreConcrete() {
        assertTrue(
            AiUpdatePolicy.repairHint(AiTask.ProfileUpdate, "baseGeneration must be a non-negative number", 7)
                .contains("bare number 7"),
        )
        assertTrue(
            AiUpdatePolicy.repairHint(AiTask.MenuProposal, "missing task", null)
                .contains("menu_proposal"),
        )
        assertTrue(
            AiUpdatePolicy.repairHint(AiTask.ProfileUpdate, "not a JSON object", null)
                .contains("one JSON object"),
        )
        assertTrue(
            AiUpdatePolicy.repairHint(AiTask.ProfileUpdate, "merges[0] merges a label into itself", null)
                .contains("different from and into"),
        )
        assertEquals("", AiUpdatePolicy.repairHint(AiTask.ProfileUpdate, "something else", null))
    }

    @Test
    fun shapeDescriptionNamesTypesButNeverValues() {
        val raw = """{"task":"profile_update","baseGeneration":"3","facets":[],"summary":null}"""
        val shape = AiUpdatePolicy.describeShape(raw)
        assertTrue(shape.contains("task:string"))
        assertTrue(shape.contains("baseGeneration:string"))
        assertTrue(shape.contains("facets:array"))
        assertTrue(shape.contains("summary:null"))
        assertTrue(!shape.contains("profile_update"))
        assertEquals("not a JSON object", AiUpdatePolicy.describeShape("hello"))
    }

    @Test
    fun taskLineIsReadable() {
        assertEquals(
            "Taste profile updated: 3 topics",
            AiUpdatePolicy.taskLine(AiTask.ProfileUpdate, true, "3 topics"),
        )
        assertEquals(
            "Menu skipped",
            AiUpdatePolicy.taskLine(AiTask.MenuProposal, false, ""),
        )
    }
}
