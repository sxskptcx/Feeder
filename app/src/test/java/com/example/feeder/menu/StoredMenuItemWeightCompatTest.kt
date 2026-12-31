package com.example.feeder.menu

import com.example.feeder.storage.SourcePlatform
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class StoredMenuItemWeightCompatTest {
    @Test
    fun `legacy rows without weight decode as 1_0 and sanitize preserves existing weight`() {
        val json = Json { ignoreUnknownKeys = true }
        val legacy = """{"menuItems":[{"id":"a","topic":"nature","source":"USER"}]}"""
        val decoded = json.decodeFromString<StoredUserProfile>(legacy)
        assertEquals(1.0, decoded.menuItems.single().weight, 0.0)
        val sanitized = MenuPolicy.sanitizeProfile(decoded)
        assertEquals("existing user weight must not be silently rewritten", 1.0, sanitized.menuItems.single().weight, 0.0)
    }

    @Test
    fun `new user menu items use default 0_5 weight`() {
        assertEquals(0.5, MenuPolicy.DEFAULT_USER_WEIGHT, 0.0)
        val item = StoredMenuItem(id = "b", topic = "nature", weight = MenuPolicy.DEFAULT_USER_WEIGHT)
        assertEquals(0.5, item.weight, 0.0)
        val added = MenuPolicy.addCreatorMenuItem(
            StoredUserProfile(),
            SourcePlatform.REDDIT,
            "r/videos",
        )
        assertEquals(MenuPolicy.DEFAULT_USER_WEIGHT, added.item!!.weight, 0.0)
    }
}
