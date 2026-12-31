package com.example.feeder.menu

import com.example.feeder.discovery.engine.DiscoveryPlanner
import com.example.feeder.discovery.engine.DiscoveryMenuProjection
import com.example.feeder.storage.MenuItemKind
import com.example.feeder.storage.ScopedTheme
import com.example.feeder.storage.SourcePlatform
import com.example.feeder.storage.StoredCategory
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class MenuCategoryInvarianceTest {

    private fun baseProfile() = StoredUserProfile(
        menuItems = listOf(
            StoredMenuItem(id = "a", topic = "nature", category = "Nature", categorySource = "USER"),
            StoredMenuItem(id = "b", topic = "coffee", category = "Nature", categorySource = "USER"),
            StoredMenuItem(
                id = "c", topic = "@FifqoYT", kind = MenuItemKind.CREATOR,
                platform = SourcePlatform.YOUTUBE, targetHandle = "@FifqoYT",
                category = "Creators", categorySource = "USER",
                scopedThemes = listOf(ScopedTheme("minecraft", true)),
            ),
        ),
    )

    private fun discoveryPlan(profile: StoredUserProfile) = DiscoveryPlanner.plan(
        profile = profile,
        weights = listOf("YOUTUBE", "REDDIT", "X", "INSTAGRAM", "TIKTOK").associateWith { 1.0 },
        random = Random(42),
    )

    @Test
    fun `category CRUD and collapse never change discovery input or plan bit for bit`() {
        val start = MenuCategoryPolicy.sanitize(baseProfile())
        val baselineProjection = DiscoveryMenuProjection.from(start)
        val baselinePlan = discoveryPlan(start)
        assertEquals(3, baselineProjection.size)

        // Create empty category
        val created = MenuCategoryPolicy.createCategory(start, "Watch later")!!
        assertEquals(start.categories.size + 1, created.categories.size)
        assertEquals(baselineProjection, DiscoveryMenuProjection.from(created))
        assertEquals(baselinePlan, discoveryPlan(created))

        // Collapse category
        val natureId = created.categories.first { it.name == "Nature" }.id
        val collapsed = MenuCategoryPolicy.setCollapsed(created, natureId, true)
        assertTrue(collapsed.categories.first { it.id == natureId }.collapsed)
        assertEquals(baselineProjection, DiscoveryMenuProjection.from(collapsed))
        assertEquals(baselinePlan, discoveryPlan(collapsed))

        // Rename category
        val renamed = MenuCategoryPolicy.renameCategory(collapsed, natureId, "Outdoors")!!
        assertEquals("Outdoors", renamed.menuItems.first { it.id == "a" }.category)
        assertEquals(baselineProjection, DiscoveryMenuProjection.from(renamed))
        assertEquals(baselinePlan, discoveryPlan(renamed))

        // Move item to another category
        val watchId = renamed.categories.first { it.name == "Watch later" }.id
        val moved = MenuCategoryPolicy.moveItem(renamed, "b", watchId)
        assertEquals("Watch later", moved.menuItems.first { it.id == "b" }.category)
        assertEquals(baselineProjection, DiscoveryMenuProjection.from(moved))
        assertEquals(baselinePlan, discoveryPlan(moved))

        // Delete category: items survive, never deleted
        val deleted = MenuCategoryPolicy.deleteCategory(moved, watchId)
        assertEquals(3, deleted.menuItems.size)
        assertEquals("", deleted.menuItems.first { it.id == "b" }.category)
        assertFalse(deleted.categories.any { it.id == watchId })
        assertEquals(baselineProjection, DiscoveryMenuProjection.from(deleted))
        assertEquals(baselinePlan, discoveryPlan(deleted))

        // Delete original Nature/Outdoors category too
        val deleted2 = MenuCategoryPolicy.deleteCategory(deleted, natureId)
        assertEquals(3, deleted2.menuItems.size)
        assertEquals(baselineProjection, DiscoveryMenuProjection.from(deleted2))
    }

    @Test
    fun `full category lifecycle preserves item order scope weights filters`() {
        val start = MenuCategoryPolicy.sanitize(baseProfile())
        val created = MenuCategoryPolicy.createCategory(start, "Later")!!
        val laterId = created.categories.first { it.name == "Later" }.id
        val moved = MenuCategoryPolicy.moveItem(created, "a", laterId)
        val creator = moved.menuItems.first { it.id == "c" }
        assertEquals("@FifqoYT", creator.targetHandle)
        assertEquals(SourcePlatform.YOUTUBE, creator.platform)
        assertEquals(MenuItemKind.CREATOR, creator.kind)
        assertEquals(listOf(ScopedTheme("minecraft", true)), creator.scopedThemes)
        assertEquals(listOf("a", "b", "c"), moved.menuItems.map { it.id })
        assertEquals(listOf("a", "b", "c"), start.menuItems.map { it.id })
    }

    @Test
    fun `category names are validated against blanks duplicates and length`() {
        val start = MenuCategoryPolicy.sanitize(baseProfile())
        assertNull(MenuCategoryPolicy.createCategory(start, "   "))
        assertNull(MenuCategoryPolicy.createCategory(start, "nature"))
        val id = start.categories.first { it.name == "Nature" }.id
        assertNull(MenuCategoryPolicy.renameCategory(start, id, "Creators"))
        assertNull(MenuCategoryPolicy.renameCategory(start, id, " "))
        val long = MenuCategoryPolicy.createCategory(start, "x".repeat(100))!!
        assertEquals(40, long.categories.last().name.length)
    }

    @Test
    fun `grouped view includes empty categories and uncategorized last`() {
        val start = MenuCategoryPolicy.sanitize(baseProfile())
        val created = MenuCategoryPolicy.createCategory(start, "Empty")!!
        val moved = MenuCategoryPolicy.moveItem(created, "a", null)
        val groups = MenuCategoryPolicy.grouped(moved)
        val names = groups.map { it.name }
        assertTrue(names.contains("Empty"))
        assertEquals("Uncategorized", names.last())
        assertEquals(1, groups.last().items.size)
        assertTrue(groups.first { it.name == "Empty" }.items.isEmpty())
    }

    @Test
    fun `persistence roundtrip keeps categories collapse state and legacy compatibility`() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val start = MenuCategoryPolicy.sanitize(baseProfile())
        val id = start.categories.first { it.name == "Nature" }.id
        val saved = MenuCategoryPolicy.setCollapsed(start, id, true)
        val encoded = json.encodeToString(saved)
        val decoded = json.decodeFromString<StoredUserProfile>(encoded)
        assertEquals(saved, decoded)
        assertEquals(saved, MenuPolicy.sanitizeProfile(decoded))

        // Legacy user_menu.json payload without categories field decodes cleanly
        // and sanitize reconstructs category entries from item strings.
        val legacy = """{"menuItems":[{"id":"m1","topic":"nature","category":"Nature"}],"comfortMix":1.0}"""
        val legacyDecoded = json.decodeFromString<StoredUserProfile>(legacy)
        assertTrue(legacyDecoded.categories.isEmpty())
        val sanitized = MenuPolicy.sanitizeProfile(legacyDecoded)
        assertEquals(listOf("Nature"), sanitized.categories.map { it.name })
        assertEquals("nature", sanitized.menuItems.single().topic)
    }

    @Test
    fun `old creator category is overridable by user move`() {
        val creator = StoredMenuItem(
            id = "c", topic = "@FifqoYT", kind = MenuItemKind.CREATOR,
            platform = SourcePlatform.YOUTUBE, targetHandle = "@FifqoYT",
            category = "YouTube Creators",
        )
        val profile = MenuPolicy.sanitizeProfile(StoredUserProfile(menuItems = listOf(creator)))
        val createdProfile = MenuCategoryPolicy.createCategory(profile, "Favorites")!!
        val id = createdProfile.categories.first { it.name == "Favorites" }.id
        val moved = MenuPolicy.sanitizeProfile(
            MenuCategoryPolicy.moveItem(createdProfile, "c", id),
        )
        assertEquals("Favorites", moved.menuItems.single().category)
        assertEquals(SourcePlatform.YOUTUBE, moved.menuItems.single().platform)
        assertNotNull(MenuCategoryPolicy.grouped(moved).firstOrNull { it.name == "Favorites" })
    }
}
