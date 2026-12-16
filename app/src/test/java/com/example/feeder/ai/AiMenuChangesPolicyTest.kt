package com.example.feeder.ai

import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiMenuChangesPolicyTest {

    private fun change(
        id: String,
        at: Long,
        summary: List<String> = listOf("Added rain world"),
        previous: StoredUserProfile = StoredUserProfile(),
    ) = AiMenuChange(
        id = id,
        at = at,
        trigger = "manual",
        promptId = "menu-proposal.v1",
        summary = summary,
        previous = previous,
    )

    @Test
    fun appendIsNewestFirstDedupedAndCapped() {
        var items = emptyList<AiMenuChange>()
        items = AiMenuChangesPolicy.append(items, change("a", 1))
        items = AiMenuChangesPolicy.append(items, change("b", 2))
        items = AiMenuChangesPolicy.append(items, change("a", 3))
        assertEquals(listOf("a", "b"), items.map { it.id })
        assertEquals(3, items.first().at)
        items = AiMenuChangesPolicy.append(items, change("c", 4), maxEntries = 2)
        assertEquals(listOf("c", "a"), items.map { it.id })
    }

    @Test
    fun newestAndRemove() {
        val items = listOf(change("a", 1), change("b", 5), change("c", 3))
        assertEquals("b", AiMenuChangesPolicy.newest(items)?.id)
        assertEquals(listOf("a", "c"), AiMenuChangesPolicy.remove(items, "b").map { it.id })
        assertNull(AiMenuChangesPolicy.newest(emptyList()))
    }

    @Test
    fun sanitizeBoundsHostileFields() {
        val raw = AiMenuChange(
            id = "x".repeat(200),
            at = -5,
            trigger = "MANUAL\u0000",
            promptId = "p".repeat(200),
            summary = listOf("  ", "line\u0007".repeat(100)),
            skipped = listOf("reason"),
            previous = StoredUserProfile(
                menuItems = listOf(StoredMenuItem(id = "", topic = "  ")),
            ),
        )
        val clean = AiMenuChangesPolicy.sanitize(raw)!!
        assertEquals(80, clean.id.length)
        assertEquals(0, clean.at)
        assertEquals("manual", clean.trigger)
        assertTrue(clean.promptId.length <= 80)
        assertTrue(clean.summary.size == 1)
        assertTrue(clean.summary.all { it.length <= AiMenuChangesPolicy.MAX_LINE_CHARS })
        assertTrue(clean.previous.menuItems.all { it.id.isNotBlank() })
    }

    @Test
    fun blankIdIsRejected() {
        assertNull(AiMenuChangesPolicy.sanitize(change("   ", 1)))
    }

    @Test
    fun sanitizeAllDedupesAndCaps() {
        val items = (1..20).map { change("id$it", it.toLong()) } + change("id1", 100)
        val clean = AiMenuChangesPolicy.sanitizeAll(items)
        assertEquals(AiMenuChangesPolicy.MAX_ENTRIES, clean.size)
        assertEquals(clean.size, clean.map { it.id }.distinct().size)
        assertEquals("id1", clean.first().id)
    }

    @Test
    fun summarizesPlanAndSkips() {
        val plan = MenuProposalPolicy.MenuPlan(
            profile = StoredUserProfile(),
            changes = listOf(
                MenuProposalPolicy.MenuChange("add", "rain world", "Gaming · 70% frequency"),
                MenuProposalPolicy.MenuChange("merge", "a → b", "Merged into one item"),
            ),
            skipped = listOf(
                MenuProposalPolicy.MenuChange("skip", "dupe", "Already on your menu"),
            ),
        )
        val lines = AiMenuChangesPolicy.summarize(plan)
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("rain world"))
        assertTrue(lines[0].contains("Gaming"))
        val skipped = AiMenuChangesPolicy.summarizeSkipped(plan)
        assertEquals(listOf("dupe: Already on your menu"), skipped)
    }

    @Test
    fun jsonRoundTrip() {
        val stored = StoredAiMenuChanges(items = listOf(change("a", 7)))
        val text = Json.encodeToString(StoredAiMenuChanges.serializer(), stored)
        val back = Json.decodeFromString(StoredAiMenuChanges.serializer(), text)
        assertEquals(stored, back)
    }
}
