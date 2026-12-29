package com.example.feeder.storage

import com.example.feeder.menu.MenuPolicy
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Backward-compatible JSON persistence tests for StoredUserProfile.noveltyMix. */
class StoredUserProfileJsonTest {

    private val json = Json {
        ignoreUnknownKeys = true
        allowSpecialFloatingPointValues = true
    }

    @Test
    fun `legacy profile without noveltyMix decodes as balanced 05 with zero data loss`() {
        val legacy = """
            {
              "menuItems": [
                {
                  "id": "item-1",
                  "topic": "Minecraft",
                  "weight": 0.75,
                  "source": "USER",
                  "category": "Gaming",
                  "categorySource": "USER"
                }
              ],
              "totalEats": 7,
              "lastUpdated": 123456,
              "comfortMix": 0.8,
              "formatMix": 0.2,
              "popularityMix": 0.3,
              "timeRange": "MONTH",
              "unknownFutureField": "kept-ignored"
            }
        """.trimIndent()
        val decoded = json.decodeFromString<StoredUserProfile>(legacy)
        assertEquals(0.5, decoded.noveltyMix, 0.0)
        assertEquals(0.8, decoded.comfortMix, 0.0)
        assertEquals(0.2, decoded.formatMix, 0.0)
        assertEquals(0.3, decoded.popularityMix, 0.0)
        assertEquals(TimeRange.MONTH, decoded.timeRange)
        assertEquals(7, decoded.totalEats)
        assertEquals(1, decoded.menuItems.size)
        assertTrue(decoded.menuItems.single().topic == "Minecraft")
        assertTrue(decoded.menuItems.single().category == "Gaming")
        assertTrue(decoded.menuItems.single().weight == 0.75)
    }

    @Test
    fun `explicit noveltyMix values round trip`() {
        for (value in listOf(0.0, 0.25, 0.5, 1.0)) {
            val profile = StoredUserProfile(
                menuItems = listOf(
                    StoredMenuItem(
                        id = "dune",
                        topic = "Dune",
                        category = "Books & Words",
                        categorySource = "USER",
                    ),
                ),
                noveltyMix = value,
            )
            val encoded = json.encodeToString(profile)
            val decoded = json.decodeFromString<StoredUserProfile>(encoded)
            assertEquals(value, decoded.noveltyMix, 0.0)
            assertEquals(profile.menuItems, decoded.menuItems)
        }
    }

    @Test
    fun `out of range noveltyMix is sanitized safely on decode and write`() {
        val low = json.decodeFromString<StoredUserProfile>("""{"noveltyMix": -0.5}""")
        assertEquals(0.0, MenuPolicy.sanitizeProfile(low).noveltyMix, 0.0)
        val high = json.decodeFromString<StoredUserProfile>("""{"noveltyMix": 1.8}""")
        assertEquals(1.0, MenuPolicy.sanitizeProfile(high).noveltyMix, 0.0)
        assertEquals(0.0, MenuPolicy.sanitizeNoveltyMix(-0.5), 0.0)
        assertEquals(1.0, MenuPolicy.sanitizeNoveltyMix(1.8), 0.0)
        assertEquals(0.0, MenuPolicy.setNoveltyMix(StoredUserProfile(), -2.0).noveltyMix, 0.0)
        assertEquals(1.0, MenuPolicy.setNoveltyMix(StoredUserProfile(), 9.0).noveltyMix, 0.0)
    }

    @Test
    fun `nan and infinite noveltyMix values are sanitized before encoding`() {
        val nanJson = json.decodeFromString<StoredUserProfile>("""{"noveltyMix": NaN}""")
        assertEquals(0.5, MenuPolicy.sanitizeProfile(nanJson).noveltyMix, 0.0)

        for (raw in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            val sanitized = MenuPolicy.sanitizeProfile(StoredUserProfile(noveltyMix = raw))
            assertEquals(0.5, sanitized.noveltyMix, 0.0)
            val encoded = json.encodeToString(sanitized)
            assertFalse(encoded.contains("NaN", ignoreCase = true))
            assertFalse(encoded.contains("Infinity", ignoreCase = true))
            val roundTrip = json.decodeFromString<StoredUserProfile>(encoded)
            assertEquals(0.5, roundTrip.noveltyMix, 0.0)
        }
    }
}
