package com.example.feeder.menu

import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyMenuMigrationTest {

    @Test
    fun `legacy AI and locked rows become protected user rows without data loss`() {
        val raw = StoredUserProfile(
            menuItems = listOf(
                StoredMenuItem(
                    id = "ai_71c036a5832f",
                    topic = "parkour",
                    source = "AI",
                    category = "Gaming",
                    categorySource = MenuPolicy.CATEGORY_SOURCE_AI,
                    subcategory = "Fortnite",
                    support = 2,
                ),
                StoredMenuItem(
                    id = "locked1",
                    topic = "Kotlin",
                    source = "AI",
                    locked = true,
                    category = "Tech",
                    categorySource = MenuPolicy.CATEGORY_SOURCE_USER,
                ),
                StoredMenuItem(
                    id = "user1",
                    topic = "Minecraft",
                    source = "USER",
                    locked = false,
                ),
            ),
        )
        val migrated = MenuPolicy.migrateLegacyMenu(MenuPolicy.sanitizeProfile(raw))
        assertEquals(3, migrated.menuItems.size)
        assertEquals(setOf("parkour", "Kotlin", "Minecraft"), migrated.menuItems.map { it.topic }.toSet())
        assertTrue(migrated.menuItems.all { it.source == "USER" })
        assertTrue(migrated.menuItems.filter { it.id != "user1" }.all { it.locked })
        assertTrue(migrated.menuItems.first { it.id == "user1" }.let { MenuPolicy.isProtected(it) })
        val parkour = migrated.menuItems.single { it.id == "ai_71c036a5832f" }
        assertEquals("Gaming", parkour.category)
        assertEquals("Fortnite", parkour.subcategory)
        assertEquals(MenuPolicy.CATEGORY_SOURCE_USER, parkour.categorySource)
        assertEquals(2, parkour.support)
        // Idempotent: a second migration changes nothing.
        assertEquals(migrated, MenuPolicy.migrateLegacyMenu(migrated))
    }

    @Test
    fun `duplicate legacy AI rows merge before promotion while user rows stay separate`() {
        val raw = StoredUserProfile(
            menuItems = listOf(
                StoredMenuItem(id = "u1", topic = "Minecraft", source = "USER"),
                StoredMenuItem(id = "ai_1", topic = "queen sacrifice", source = "AI", category = "Gaming", support = 2),
                StoredMenuItem(id = "ai_2", topic = "queen sacrifice", source = "AI", category = "Gaming", support = 3),
            ),
        )
        val migrated = MenuPolicy.migrateLegacyMenu(MenuPolicy.sanitizeProfile(raw))
        assertEquals(2, migrated.menuItems.size)
        assertEquals(1, migrated.menuItems.count { it.topic == "Minecraft" })
        val merged = migrated.menuItems.single { it.topic == "queen sacrifice" }
        assertTrue(merged.support >= 5)
        assertTrue(merged.locked)
        assertEquals("USER", merged.source)
    }
}
