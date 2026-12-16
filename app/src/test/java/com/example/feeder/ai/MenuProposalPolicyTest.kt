package com.example.feeder.ai

import com.example.feeder.menu.MenuPolicy
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuProposalPolicyTest {

    private fun item(
        id: String,
        topic: String,
        weight: Double = 0.5,
        eatCount: Int = 0,
        category: String = "",
        portion: Int = 3,
        source: String = "AI",
    ) = StoredMenuItem(
        id = id,
        topic = topic,
        weight = weight,
        source = source,
        eatCount = eatCount,
        lastEaten = 0,
        category = category,
        portion = portion,
    )

    private fun profile(vararg items: StoredMenuItem) = StoredUserProfile(
        menuItems = items.toList(),
        totalEats = 7,
        comfortMix = 0.8,
        formatMix = 0.2,
    )

    private fun proposal(vararg operations: MenuOperation) =
        MenuProposalOutput(baseGeneration = 1, operations = operations.toList())

    @Test
    fun `add inserts a bounded item and keeps the dials`() {
        val plan = MenuProposalPolicy.plan(
            profile(),
            proposal(MenuOperation.Add("  Rain   World ", "Games", 7, 1.7, "fits your taste")),
            nowMs = 100,
        )
        assertTrue(plan.changed)
        val added = plan.profile.menuItems.single()
        assertEquals("Rain World", added.topic)
        assertEquals(5, added.portion) // clamped to the menu maximum
        assertEquals(1.0, added.weight, 1e-9)
        assertEquals("Games", added.category)
        assertEquals("AI", added.source)
        assertTrue(added.id.startsWith("ai_"))
        assertEquals(0.8, plan.profile.comfortMix, 1e-9)
        assertEquals(0.2, plan.profile.formatMix, 1e-9)
        assertEquals(7, plan.profile.totalEats)
        assertEquals(100, plan.profile.lastUpdated)
        assertEquals(MenuProposalPolicy.KIND_ADD, plan.changes.single().kind)
    }

    @Test
    fun `add skips blanks, long topics and duplicates`() {
        val base = profile(item("1", "Rain World"))
        val plan = MenuProposalPolicy.plan(
            base,
            proposal(
                MenuOperation.Add("rain world", "", 3, 0.5, ""),
                MenuOperation.Add("   ", "", 3, 0.5, ""),
                MenuOperation.Add("x".repeat(80), "", 3, 0.5, ""),
            ),
        )
        assertFalse(plan.changed)
        assertEquals(3, plan.skipped.size)
        assertEquals(base.menuItems, plan.previous.menuItems)
        assertEquals(base.menuItems, plan.profile.menuItems)
    }

    @Test
    fun `add stops at the menu bound`() {
        val full = profile(
            *Array(1000) { index -> item("id$index", "topic $index") },
        )
        val plan = MenuProposalPolicy.plan(
            full,
            proposal(MenuOperation.Add("one more", "", 3, 0.5, "")),
        )
        assertFalse(plan.changed)
        assertEquals("Your menu is full", plan.skipped.single().detail)
        assertEquals(1000, plan.profile.menuItems.size)
    }

    @Test
    fun `merge folds two topics into the target`() {
        val base = profile(
            item("1", "Rain World", weight = 0.4, eatCount = 2, category = "Games"),
            item("2", "rainworld", weight = 0.7, eatCount = 3, source = "USER"),
        )
        val plan = MenuProposalPolicy.plan(
            base,
            proposal(MenuOperation.Merge("Rain World", "rainworld")),
        )
        val merged = plan.profile.menuItems.single()
        assertEquals("2", merged.id)
        assertEquals(5, merged.eatCount)
        assertEquals(0.7, merged.weight, 1e-9)
        assertEquals("Games", merged.category) // target blank -> source category
        assertEquals("USER", merged.source)
        assertEquals(MenuProposalPolicy.KIND_MERGE, plan.changes.single().kind)
    }

    @Test
    fun `merge renames when the target does not exist yet`() {
        val plan = MenuProposalPolicy.plan(
            profile(item("1", "Rain World", eatCount = 2)),
            proposal(MenuOperation.Merge("Rain World", "Rain World speedruns")),
        )
        val renamed = plan.profile.menuItems.single()
        assertEquals("1", renamed.id)
        assertEquals("Rain World speedruns", renamed.topic)
        assertEquals(2, renamed.eatCount)
        assertEquals(MenuProposalPolicy.KIND_RENAME, plan.changes.single().kind)
    }

    @Test
    fun `merge skips unknown sources and identical targets`() {
        val base = profile(item("1", "Rain World"))
        val plan = MenuProposalPolicy.plan(
            base,
            proposal(
                MenuOperation.Merge("missing", "Rain World"),
                MenuOperation.Merge("Rain World", "rain world"),
                MenuOperation.Merge("Rain World", "   "),
            ),
        )
        assertFalse(plan.changed)
        assertEquals(3, plan.skipped.size)
        assertEquals("Rain World", plan.profile.menuItems.single().topic)
    }

    @Test
    fun `recategorize matches by id then by topic and reports no-ops`() {
        val base = profile(
            item("1", "Rain World", category = ""),
            item("2", "speedrun", category = "Games"),
        )
        val plan = MenuProposalPolicy.plan(
            base,
            proposal(
                MenuOperation.Recategorize("1", "Gaming"),
                MenuOperation.Recategorize("speedrun", "Runs"),
                MenuOperation.Recategorize("missing", "X"),
                MenuOperation.Recategorize("2", "Runs"),
            ),
        )
        assertEquals(2, plan.changes.size)
        assertEquals("Gaming", plan.profile.menuItems.first { it.id == "1" }.category)
        assertEquals("Runs", plan.profile.menuItems.first { it.id == "2" }.category)
        assertEquals(2, plan.skipped.size)
        assertEquals(
            MenuProposalPolicy.KIND_RECATEGORIZE,
            plan.changes.first().kind,
        )
    }

    @Test
    fun `set weight clamps, skips unchanged and unknown ids`() {
        val base = profile(item("1", "Rain World", weight = 0.5))
        val plan = MenuProposalPolicy.plan(
            base,
            proposal(
                MenuOperation.SetWeight("1", 2.0),
                MenuOperation.SetWeight("missing", 0.1),
            ),
        )
        assertEquals(1.0, plan.profile.menuItems.single().weight, 1e-9)
        assertEquals(1, plan.changes.size)
        assertEquals(1, plan.skipped.size)

        val unchanged = MenuProposalPolicy.plan(
            base,
            proposal(MenuOperation.SetWeight("1", 0.5)),
        )
        assertFalse(unchanged.changed)
        assertEquals("Weight unchanged", unchanged.skipped.single().detail)
    }

    @Test
    fun `category provenance follows the caller`() {
        val current = profile(item("1", "rain world"))
        val edit = proposal(MenuOperation.Recategorize("1", "Gaming"))
        val ai = MenuProposalPolicy.plan(
            current,
            edit,
            nowMs = 100,
            categorySource = MenuPolicy.CATEGORY_SOURCE_AI,
        )
        assertEquals(MenuPolicy.CATEGORY_SOURCE_AI, ai.profile.menuItems.first().categorySource)
        val user = MenuProposalPolicy.plan(current, edit, nowMs = 100)
        assertEquals(MenuPolicy.CATEGORY_SOURCE_USER, user.profile.menuItems.first().categorySource)
        val added = MenuProposalPolicy.plan(
            profile(),
            proposal(MenuOperation.Add("vulkan", "Tech", 3, 0.5, "")),
            nowMs = 100,
            categorySource = MenuPolicy.CATEGORY_SOURCE_AI,
        )
        assertEquals(MenuPolicy.CATEGORY_SOURCE_AI, added.profile.menuItems.first().categorySource)
    }

    @Test
    fun `a category that repeats the topic is skipped`() {
        val plan = MenuProposalPolicy.plan(
            profile(item("1", "rain world")),
            proposal(MenuOperation.Recategorize("1", "Rain  World")),
            nowMs = 100,
        )
        assertEquals("", plan.profile.menuItems.first().category)
        assertTrue(plan.skipped.any { it.detail.contains("repeats the topic") })
    }

    @Test
    fun `AI plans protect user items and user categories`() {
        val current = profile(
            item("1", "my own", category = "Mine", source = "USER")
                .copy(categorySource = MenuPolicy.CATEGORY_SOURCE_USER),
            item("2", "learned"),
        )
        val edit = proposal(
            MenuOperation.Merge("my own", "learned"),
            MenuOperation.Recategorize("1", "Other"),
            MenuOperation.Recategorize("2", "Gaming"),
        )
        val protectedPlan = MenuProposalPolicy.plan(
            current,
            edit,
            nowMs = 100,
            categorySource = MenuPolicy.CATEGORY_SOURCE_AI,
            protectUserItems = true,
        )
        assertEquals(2, protectedPlan.profile.menuItems.size)
        assertEquals("Mine", protectedPlan.profile.menuItems.first { it.id == "1" }.category)
        assertEquals("Gaming", protectedPlan.profile.menuItems.first { it.id == "2" }.category)
        assertEquals(MenuPolicy.CATEGORY_SOURCE_AI,
            protectedPlan.profile.menuItems.first { it.id == "2" }.categorySource)
        assertEquals(2, protectedPlan.skipped.size)

        val unprotected = MenuProposalPolicy.plan(current, edit, nowMs = 100)
        assertEquals(1, unprotected.profile.menuItems.size)
        // The merge folds the user item into "learned", then the later
        // recategorize by id sets Gaming on the surviving item.
        assertEquals("Gaming", unprotected.profile.menuItems.first().category)
    }

    @Test
    fun `plan is deterministic and folds duplicate topics`() {
        val base = profile(
            item("1", "Rain World", eatCount = 1),
            item("2", "rain world", eatCount = 2, source = "USER"),
            item("3", "speedrun"),
        )
        val first = MenuProposalPolicy.plan(base, proposal(), nowMs = 42)
        val second = MenuProposalPolicy.plan(base, proposal(), nowMs = 42)
        assertEquals(first, second)
        assertEquals(2, first.profile.menuItems.size)
        val folded = first.profile.menuItems.first { it.topic.equals("Rain World", true) }
        assertEquals(3, folded.eatCount)
        assertEquals("USER", folded.source)
        assertTrue(first.changes.any { it.title == "Duplicate topics" })
    }

    @Test
    fun `hostile operation values fall back safely`() {
        val base = profile(item("1", "Rain World", weight = 0.5))
        val plan = MenuProposalPolicy.plan(
            base,
            MenuProposalOutput(
                baseGeneration = 0,
                operations = listOf(
                    MenuOperation.Add("new", "", Int.MIN_VALUE, Double.NaN, ""),
                    MenuOperation.SetWeight("1", Double.NaN),
                ),
            ),
        )
        val added = plan.profile.menuItems.first { it.topic == "new" }
        assertEquals(1, added.portion)
        assertEquals(0.5, added.weight, 1e-9)
        assertEquals(0.5, plan.profile.menuItems.first { it.id == "1" }.weight, 1e-9)
    }

    @Test
    fun `suggestFromImage proposes strong visible facets only`() {
        val image = UserImage(
            generation = 4,
            facets = listOf(
                facet("f1", "Rain World", FacetKind.SUBJECT, weight = 0.9),
                facet("f2", "speedrun", FacetKind.TOPIC, weight = 0.75),
                facet("f3", "Tutorial", FacetKind.FORM, weight = 0.2),
                facet("f4", "hidden", FacetKind.TOPIC, weight = 0.9),
                facet("f5", "on menu", FacetKind.TOPIC, weight = 0.9),
                facet("f6", "weak", FacetKind.TOPIC, weight = 0.05),
                facet("f7", "creator", FacetKind.CREATOR, weight = 0.9),
                facet("f8", "dormant", FacetKind.TOPIC, weight = 0.9, state = FacetState.DORMANT),
            ),
            suppressed = listOf(SuppressedFacet(facetId = "f4", label = "hidden")),
            length = LengthProfile(total = 1, averageSec = 900.0),
        )
        val proposal = MenuProposalPolicy.suggestFromImage(
            image,
            profile(item("1", "on menu")),
        )
        assertEquals(4, proposal.baseGeneration)
        assertEquals(
            listOf("Rain World", "speedrun", "Tutorial"),
            proposal.operations.map { (it as MenuOperation.Add).topic },
        )
        assertEquals("Subject", (proposal.operations.first() as MenuOperation.Add).category)
        assertEquals(3, (proposal.operations.first() as MenuOperation.Add).portion)
        assertTrue(proposal.operations.all { it is MenuOperation.Add })

        // maxSuggestions bounds the list; zero yields nothing.
        assertEquals(1, MenuProposalPolicy.suggestFromImage(image, profile(), 1).operations.size)
        assertTrue(MenuProposalPolicy.suggestFromImage(image, profile(), 0).operations.isEmpty())
        // Nothing strong enough -> empty proposal, not an error.
        assertTrue(
            MenuProposalPolicy.suggestFromImage(UserImage(), profile()).operations.isEmpty(),
        )
    }

    @Test
    fun `portion follows the typical video length`() {
        assertEquals(3, MenuProposalPolicy.portionForLength(0.0))
        assertEquals(1, MenuProposalPolicy.portionForLength(30.0))
        assertEquals(2, MenuProposalPolicy.portionForLength(120.0))
        assertEquals(3, MenuProposalPolicy.portionForLength(900.0))
        assertEquals(4, MenuProposalPolicy.portionForLength(2_400.0))
        assertEquals(5, MenuProposalPolicy.portionForLength(7_200.0))
        assertEquals(3, MenuProposalPolicy.portionForLength(Double.NaN))
        assertEquals(3, MenuProposalPolicy.portionForLength(-10.0))
    }

    @Test
    fun `undo restores menu items but keeps dials edited after apply`() {
        val previous = profile(item("1", "old topic"))
        val editedAfterApply = previous.copy(
            menuItems = previous.menuItems + item("2", "applied topic"),
            comfortMix = 0.1,
            formatMix = 1.0,
            totalEats = 9,
        )
        val undone = MenuProposalPolicy.undo(editedAfterApply, previous, nowMs = 42)
        assertEquals(listOf("old topic"), undone.menuItems.map { it.topic })
        // The user's later dial/total edits survive the menu undo.
        assertEquals(0.1, undone.comfortMix, 1e-9)
        assertEquals(1.0, undone.formatMix, 1e-9)
        assertEquals(9, undone.totalEats)
        assertEquals(42, undone.lastUpdated)
    }

    @Test
    fun `undo sanitizes hostile previous items and empty menus`() {
        val current = profile(item("1", "current"))
            .copy(formatMix = 0.9, comfortMix = Double.NaN)
        val hostilePrevious = StoredUserProfile(
            menuItems = listOf(item("", " "), item("dup", "a"), item("dup", "b")),
            comfortMix = Double.NaN,
            formatMix = Double.NaN,
        )
        val undone = MenuProposalPolicy.undo(current, hostilePrevious, nowMs = -5)
        assertEquals(0.9, undone.formatMix, 1e-9) // current dial kept and sanitized
        assertTrue(undone.comfortMix in 0.0..1.0)
        // Blank topics are renamed and duplicate ids repaired, never dropped.
        assertEquals(3, undone.menuItems.size)
        assertEquals(3, undone.menuItems.map { it.id }.toSet().size)
        assertEquals(0, undone.lastUpdated) // negative clock clamped
        val empty = MenuProposalPolicy.undo(current, StoredUserProfile(), nowMs = 1)
        assertTrue(empty.menuItems.isEmpty())
    }

    private fun facet(
        id: String,
        label: String,
        kind: String,
        weight: Double,
        state: String = FacetState.ACTIVE,
    ) = UserFacet(
        id = id,
        kind = kind,
        label = label,
        weight = weight,
        eats = 1,
        lastSeen = 1_000,
        state = state,
    )
}
