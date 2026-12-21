package com.example.feeder.menu

import com.example.feeder.ai.MenuRebuildPolicy
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuPolishFixesTest {

    private fun item(
        id: String,
        topic: String,
        source: String = "AI",
        locked: Boolean = false,
        category: String = "",
        subcategory: String = "",
        support: Int = 0,
    ) = StoredMenuItem(
        id = id,
        topic = topic,
        source = source,
        locked = locked,
        category = category,
        subcategory = subcategory,
        support = support,
    )

    @Test
    fun `protected USER and locked AI category groups sort first`() {
        val items = listOf(
            item("ai1", "AI topic", source = "AI", category = "Gaming", support = 9),
            item("ai2", "AI topic 2", source = "AI", category = "Tech", support = 8),
            item("user1", "My topic", source = "USER", category = "", support = 0),
            item("locked1", "Locked topic", source = "AI", locked = true, category = "Cooking", support = 1),
        )
        val groups = MenuPolicy.groupByCategory(items)
        assertEquals("Uncategorized", groups.first().name)
        assertTrue(groups.first().items.any { it.source == "USER" })
        assertEquals("Cooking", groups[1].name)
        assertEquals(listOf("Gaming", "Tech"), groups.drop(2).map { it.name })
    }

    @Test
    fun `letterless and single letter topics are rejected with clear validation`() {
        assertTrue(MenuPolicy.validateNewTopic("🔥", emptyList()) is MenuPolicy.TopicValidation.TooShort)
        assertTrue(MenuPolicy.validateNewTopic("a", emptyList()) is MenuPolicy.TopicValidation.TooShort)
        assertTrue(MenuPolicy.validateNewTopic("!!", emptyList()) is MenuPolicy.TopicValidation.TooShort)
        val ok = MenuPolicy.validateNewTopic("Chess", emptyList())
        assertTrue(ok is MenuPolicy.TopicValidation.Valid)
        val added = MenuPolicy.addUserMenuItem(StoredUserProfile(), "🔥")
        assertEquals(null, added)
    }

    @Test
    fun `sanitize heals duplicate unlocked AI rows while preserving USER and locked rows`() {
        val profile = StoredUserProfile(
            menuItems = listOf(
                item("u1", "Minecraft", source = "USER"),
                item("l1", "Minecraft", source = "AI", locked = true),
                item("a1", "queen sacrifice", source = "AI", category = "Gaming", subcategory = "Chess", support = 2),
                item("a2", "queen sacrifice", source = "AI", category = "Gaming", subcategory = "Chess", support = 3),
                item("a3", "speedrun", source = "AI", category = "Gaming", subcategory = "Minecraft"),
            ),
        )
        val safe = MenuPolicy.sanitizeProfile(profile)
        assertEquals(4, safe.menuItems.size)
        assertTrue(safe.menuItems.any { it.id == "u1" })
        assertTrue(safe.menuItems.any { it.id == "l1" })
        // USER and locked rows survive untouched (sacred, never merged).
        assertEquals(2, safe.menuItems.count { it.topic == "Minecraft" })
        val merged = safe.menuItems.single { it.topic == "queen sacrifice" }
        assertTrue(merged.support >= 5)
        assertNotNull(MenuRebuildPolicy.dedupeForSanitize(safe))
    }
}
