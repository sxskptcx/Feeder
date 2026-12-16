package com.example.feeder.ai

import com.example.feeder.menu.MenuPolicy
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuRebuildPolicyTest {

    private fun item(
        id: String,
        topic: String,
        source: String = "AI",
        locked: Boolean = false,
        category: String = "",
    ) = StoredMenuItem(
        id = id,
        topic = topic,
        source = source,
        locked = locked,
        category = category,
    )

    private fun output(
        vararg items: MenuRebuildItem,
        categories: List<String> = emptyList(),
        generation: Long = 1,
    ) = MenuRebuildOutput(generation, categories, items.toList())

    private fun rebuild(
        topic: String,
        category: String = "",
        portion: Int = 3,
        weight: Double = 0.5,
    ) = MenuRebuildItem(topic, category, portion, weight, "why")

    private fun image(vararg suppressed: String): UserImage {
        var image = UserImage()
        for (label in suppressed) {
            image = UserImagePolicy.suppress(image, label, ProfileViewerPolicy.REASON_NOT_INTERESTED)
        }
        return image
    }

    @Test
    fun `replaces AI items and keeps USER and locked items`() {
        val current = StoredUserProfile(
            menuItems = listOf(
                item("1", "old ai"),
                item("2", "my own", source = "USER"),
                item("3", "kept ai", locked = true),
            ),
        )
        val plan = MenuRebuildPolicy.plan(
            current,
            output(rebuild("new ai", "Gaming")),
            image(),
            nowMs = 100,
        )
        assertEquals(
            listOf("my own", "kept ai", "new ai"),
            plan.profile.menuItems.map { it.topic },
        )
        assertEquals(1, plan.keptUser)
        assertEquals(1, plan.keptLocked)
        assertEquals(1, plan.added)
        assertEquals(1, plan.removed)
        assertTrue(plan.changes.any { it.contains("Removed \"old ai\"") })
        assertTrue(plan.changes.any { it.contains("Added \"new ai\"") })
        assertEquals(100, plan.profile.lastUpdated)
    }

    @Test
    fun `blacklisted topics are never re-added`() {
        val plan = MenuRebuildPolicy.plan(
            StoredUserProfile(),
            output(rebuild("rain world"), rebuild("vulkan")),
            image("rain world"),
        )
        assertEquals(listOf("vulkan"), plan.profile.menuItems.map { it.topic })
        assertTrue(plan.skipped.any { it.contains("blacklisted") })
    }

    @Test
    fun `placeholder and duplicate topics are skipped`() {
        val plan = MenuRebuildPolicy.plan(
            StoredUserProfile(),
            output(
                rebuild("group"),
                rebuild("https://example.com"),
                rebuild("Rain World"),
                rebuild("rain  world"),
            ),
            image(),
        )
        assertEquals(listOf("Rain World"), plan.profile.menuItems.map { it.topic })
        assertEquals(2, plan.skipped.size)
    }

    @Test
    fun `an empty proposal keeps the current menu`() {
        val current = StoredUserProfile(menuItems = listOf(item("1", "old ai")))
        val plan = MenuRebuildPolicy.plan(current, output(), image())
        assertFalse(plan.changed)
        assertEquals(current.menuItems, plan.profile.menuItems)
        assertTrue(plan.skipped.isNotEmpty())
    }

    @Test
    fun `all proposal items filtered keeps the current menu`() {
        val current = StoredUserProfile(menuItems = listOf(item("1", "old ai")))
        val plan = MenuRebuildPolicy.plan(current, output(rebuild("group")), image())
        assertFalse(plan.changed)
        assertEquals(current.menuItems, plan.profile.menuItems)
    }

    @Test
    fun `item values are normalized and bounded`() {
        val plan = MenuRebuildPolicy.plan(
            StoredUserProfile(),
            output(
                rebuild("a", "  Game   Dev  ", portion = 99, weight = 7.0),
                rebuild("b", "b", portion = -1, weight = Double.NaN),
                rebuild("c", "x".repeat(100), portion = 3, weight = 0.4),
            ),
            image(),
        )
        val byTopic = plan.profile.menuItems.associateBy { it.topic }
        assertEquals("Game Dev", byTopic["a"]!!.category)
        assertEquals(MenuPolicy.MAX_PORTION, byTopic["a"]!!.portion)
        assertEquals(1.0, byTopic["a"]!!.weight, 1e-9)
        assertEquals("", byTopic["b"]!!.category)
        assertEquals(MenuPolicy.MIN_PORTION, byTopic["b"]!!.portion)
        assertEquals(MenuPolicy.MAX_CATEGORY_LENGTH, byTopic["c"]!!.category.length)
        assertTrue(plan.profile.menuItems.all { it.source == "AI" })
        assertTrue(
            plan.profile.menuItems.all {
                it.categorySource == if (it.category.isEmpty()) "" else MenuPolicy.CATEGORY_SOURCE_AI
            },
        )
    }

    @Test
    fun `ids are stable for the same topic`() {
        val first = MenuRebuildPolicy.plan(
            StoredUserProfile(),
            output(rebuild("rain world")),
            image(),
        ).profile.menuItems.single().id
        val second = MenuRebuildPolicy.plan(
            StoredUserProfile(),
            output(rebuild("Rain   World")),
            image(),
        ).profile.menuItems.single().id
        assertEquals(first, second)
        assertTrue(first.startsWith("ai_"))
    }

    @Test
    fun `a kept item is not duplicated by the proposal`() {
        val current = StoredUserProfile(menuItems = listOf(item("1", "rain world", source = "USER")))
        val plan = MenuRebuildPolicy.plan(current, output(rebuild("rain world")), image())
        assertEquals(1, plan.profile.menuItems.size)
        assertTrue(plan.skipped.any { it.contains("already have") })
    }

    @Test
    fun `totalEats is adopted when the cook knows it`() {
        val plan = MenuRebuildPolicy.plan(
            StoredUserProfile(totalEats = 3),
            output(rebuild("rain world")),
            image(),
            totalEats = 42,
        )
        assertEquals(42, plan.profile.totalEats)
        val untouched = MenuRebuildPolicy.plan(
            StoredUserProfile(totalEats = 3),
            output(rebuild("rain world")),
            image(),
        )
        assertEquals(3, untouched.profile.totalEats)
    }
}
