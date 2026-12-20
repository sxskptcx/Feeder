package com.example.feeder.menu

import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuPolicyTest {

    private fun item(
        id: String,
        topic: String = "topic-$id",
        weight: Double = 0.5,
        source: String = "AI",
        category: String = "",
        portion: Int = 3,
    ) = StoredMenuItem(
        id = id,
        topic = topic,
        weight = weight,
        source = source,
        eatCount = 1,
        lastEaten = 100L,
        category = category,
        portion = portion,
    )

    // ------------------------------------------------------------------
    // Portion
    // ------------------------------------------------------------------

    @Test
    fun `portionInfo maps levels and clamps invalid values`() {
        assertEquals("Bite", MenuPolicy.portionInfo(1).label)
        assertEquals("Small", MenuPolicy.portionInfo(2).label)
        assertEquals("Medium", MenuPolicy.portionInfo(3).label)
        assertEquals("Long", MenuPolicy.portionInfo(4).label)
        assertEquals("Feast", MenuPolicy.portionInfo(5).label)

        // Corrupt/out-of-range levels clamp to the nearest valid level.
        assertEquals(1, MenuPolicy.portionInfo(-10).level)
        assertEquals(1, MenuPolicy.portionInfo(0).level)
        assertEquals(5, MenuPolicy.portionInfo(99).level)
        assertTrue(MenuPolicy.portionInfo(5).durationLabel.contains("60"))
        assertTrue(MenuPolicy.portionInfo(1).durationLabel.contains("1"))
    }

    @Test
    fun `nextPortion increases then wraps to Bite and clamps corrupt values`() {
        assertEquals(2, MenuPolicy.nextPortion(1))
        assertEquals(3, MenuPolicy.nextPortion(2))
        assertEquals(4, MenuPolicy.nextPortion(3))
        assertEquals(5, MenuPolicy.nextPortion(4))
        assertEquals(1, MenuPolicy.nextPortion(5))
        assertEquals(2, MenuPolicy.nextPortion(0))
        assertEquals(1, MenuPolicy.nextPortion(42))
    }

    @Test
    fun `incrementPortion updates only target and wraps at max`() {
        val profile = StoredUserProfile(
            menuItems = listOf(
                item("a", portion = 5),
                item("b", portion = 2),
            ),
        )
        val updated = MenuPolicy.incrementPortion(profile, "a")
        assertEquals(1, updated.menuItems.first { it.id == "a" }.portion)
        assertEquals(2, updated.menuItems.first { it.id == "b" }.portion)
        // Unknown IDs are a safe no-op.
        assertEquals(updated, MenuPolicy.incrementPortion(updated, "missing"))
    }

    // ------------------------------------------------------------------
    // Topic validation / add / remove
    // ------------------------------------------------------------------

    @Test
    fun `normalizeTopic trims and collapses whitespace`() {
        assertEquals("rain world", MenuPolicy.normalizeTopic("  rain   world \t"))
        assertEquals("", MenuPolicy.normalizeTopic("   \n "))
    }

    @Test
    fun `validateNewTopic handles blank too long duplicate and valid input`() {
        val existing = listOf(item("1", topic = "Binding of Isaac"))

        assertTrue(MenuPolicy.validateNewTopic("   ", existing) is MenuPolicy.TopicValidation.Blank)
        assertTrue(
            MenuPolicy.validateNewTopic("x".repeat(MenuPolicy.MAX_TOPIC_LENGTH + 1), existing)
                is MenuPolicy.TopicValidation.TooLong,
        )
        assertTrue(
            MenuPolicy.validateNewTopic("  binding   OF isaac ", existing)
                is MenuPolicy.TopicValidation.Duplicate,
        )

        val valid = MenuPolicy.validateNewTopic("  Vulkan   graphics ", existing)
        assertTrue(valid is MenuPolicy.TopicValidation.Valid)
        assertEquals("Vulkan graphics", (valid as MenuPolicy.TopicValidation.Valid).topic)

        val maxLength = MenuPolicy.validateNewTopic("x".repeat(MenuPolicy.MAX_TOPIC_LENGTH), existing)
        assertTrue(maxLength is MenuPolicy.TopicValidation.Valid)
    }

    @Test
    fun `addUserMenuItem creates a USER item with safe defaults`() {
        val profile = StoredUserProfile(menuItems = listOf(item("1", topic = "SpaceX")))
        val updated = MenuPolicy.addUserMenuItem(profile, "  Baobab   gardening ")
        assertNotNull(updated)
        val added = updated!!.menuItems.last()
        assertEquals("Baobab gardening", added.topic)
        assertEquals("USER", added.source)
        assertEquals(MenuPolicy.DEFAULT_USER_WEIGHT, added.weight, 0.0001)
        assertEquals(MenuPolicy.DEFAULT_PORTION, added.portion)
        assertEquals("", added.category)
        assertEquals(0, added.eatCount)
        assertTrue(added.id.isNotBlank())
        // Existing items are untouched and order is preserved.
        assertEquals("SpaceX", updated.menuItems.first().topic)

        assertNull(MenuPolicy.addUserMenuItem(updated, "baobab GARDENING"))
        assertNull(MenuPolicy.addUserMenuItem(updated, "   "))
        assertNull(
            MenuPolicy.addUserMenuItem(
                updated,
                "y".repeat(MenuPolicy.MAX_TOPIC_LENGTH + 1),
            ),
        )
    }

    @Test
    fun `removeMenuItem removes by id and restoreMenuItem puts it back in place`() {
        val a = item("a")
        val b = item("b")
        val c = item("c")
        val profile = StoredUserProfile(menuItems = listOf(a, b, c))

        val removed = MenuPolicy.removeMenuItem(profile, "b")
        assertEquals(listOf("a", "c"), removed.menuItems.map { it.id })
        assertEquals(profile, MenuPolicy.removeMenuItem(profile, "missing"))

        val restored = MenuPolicy.restoreMenuItem(removed, b, 1)
        assertEquals(listOf("a", "b", "c"), restored.menuItems.map { it.id })
        // Restoring an already-present item is a no-op.
        assertEquals(restored, MenuPolicy.restoreMenuItem(restored, b, 0))
        // Out-of-range restore indexes clamp safely.
        val clamped = MenuPolicy.restoreMenuItem(removed, b, 999)
        assertEquals(listOf("a", "c", "b"), clamped.menuItems.map { it.id })
    }

    // ------------------------------------------------------------------
    // Sliders / global dials
    // ------------------------------------------------------------------

    @Test
    fun `setWeight clamps values ignores NaN and unknown ids`() {
        val profile = StoredUserProfile(menuItems = listOf(item("a", weight = 0.5)))
        assertEquals(0.8, MenuPolicy.setWeight(profile, "a", 0.8).menuItems.single().weight, 0.0001)
        assertEquals(1.0, MenuPolicy.setWeight(profile, "a", 5.0).menuItems.single().weight, 0.0001)
        assertEquals(0.0, MenuPolicy.setWeight(profile, "a", -3.0).menuItems.single().weight, 0.0001)
        assertEquals(0.0, MenuPolicy.setWeight(profile, "a", Double.NaN).menuItems.single().weight, 0.0001)
        assertEquals(profile, MenuPolicy.setWeight(profile, "missing", 0.4))
    }

    @Test
    fun `comfort and format dials clamp and handle NaN`() {
        val profile = StoredUserProfile()
        assertEquals(0.0, MenuPolicy.setComfortMix(profile, -1.0).comfortMix, 0.0001)
        assertEquals(1.0, MenuPolicy.setComfortMix(profile, 10.0).comfortMix, 0.0001)
        assertEquals(
            MenuPolicy.DEFAULT_COMFORT_MIX,
            MenuPolicy.setComfortMix(profile, Double.NaN).comfortMix,
            0.0001,
        )

        assertEquals(0.0, MenuPolicy.setFormatMix(profile, -0.2).formatMix, 0.0001)
        assertEquals(1.0, MenuPolicy.setFormatMix(profile, 2.0).formatMix, 0.0001)
        assertEquals(
            MenuPolicy.DEFAULT_FORMAT_MIX,
            MenuPolicy.setFormatMix(profile, Double.NEGATIVE_INFINITY).formatMix,
            0.0001,
        )

        assertEquals(0.0, MenuPolicy.setPopularityMix(profile, -0.2).popularityMix, 0.0001)
        assertEquals(1.0, MenuPolicy.setPopularityMix(profile, 2.0).popularityMix, 0.0001)
        assertEquals(
            MenuPolicy.DEFAULT_POPULARITY_MIX,
            MenuPolicy.setPopularityMix(profile, Double.NaN).popularityMix,
            0.0001,
        )
    }

    @Test
    fun `dial descriptions handle extremes and corrupt values`() {
        assertTrue(MenuPolicy.comfortMixLabel(0.0).contains("Chef's speciality"))
        assertTrue(MenuPolicy.comfortMixLabel(1.0).contains("Comfort food"))
        assertTrue(MenuPolicy.comfortMixLabel(Double.NaN).isNotBlank())

        assertTrue(MenuPolicy.formatMixLabel(0.0).contains("short reels"))
        assertTrue(MenuPolicy.formatMixLabel(1.0).contains("long documentaries"))
        assertTrue(MenuPolicy.formatMixLabel(Double.NaN).isNotBlank())

        assertTrue(MenuPolicy.popularityMixLabel(0.0).contains("niche", ignoreCase = true))
        assertTrue(MenuPolicy.popularityMixLabel(1.0).contains("popular", ignoreCase = true))
        assertTrue(MenuPolicy.popularityMixLabel(Double.NaN).isNotBlank())
    }

    // ------------------------------------------------------------------
    // Category grouping
    // ------------------------------------------------------------------

    @Test
    fun `groupByCategory sorts alphabetically puts uncategorized last and preserves item order`() {
        val profile = StoredUserProfile(
            menuItems = listOf(
                item("1", topic = "Vulkan", category = "Tech"),
                item("2", topic = "Loose topic", category = ""),
                item("3", topic = "Baobab", category = "Nature"),
                item("4", topic = "SpaceX", category = " tech "),
                item("5", topic = "Uncat 2", category = "   "),
            ),
        )
        val groups = MenuPolicy.groupByCategory(profile.menuItems)

        // Case-insensitive merge keeps the first display spelling.
        assertEquals(listOf("Nature", "Tech", "Uncategorized"), groups.map { it.name })
        val tech = groups.first { it.name == "Tech" }
        assertEquals(listOf("1", "4"), tech.items.map { it.id })
        assertFalse(tech.isUncategorized)

        val uncategorized = groups.last()
        assertTrue(uncategorized.isUncategorized)
        assertEquals(listOf("2", "5"), uncategorized.items.map { it.id })
    }

    @Test
    fun `groupByCategory handles empty input duplicate category names and long names`() {
        assertTrue(MenuPolicy.groupByCategory(emptyList()).isEmpty())

        val longCategory = "A".repeat(120)
        val items = listOf(
            item("1", category = longCategory),
            item("2", category = longCategory),
        )
        val groups = MenuPolicy.groupByCategory(items)
        assertEquals(1, groups.size)
        assertEquals(longCategory, groups.single().name)
        assertEquals(2, groups.single().items.size)
    }

    // ------------------------------------------------------------------
    // Sanitizing persisted profiles
    // ------------------------------------------------------------------

    @Test
    fun `sanitizeProfile repairs corrupt values and unique ids`() {
        val longTopic = "Niche topic " + "z".repeat(120)
        val corrupt = StoredUserProfile(
            menuItems = listOf(
                StoredMenuItem(
                    id = "dup",
                    topic = "  spaced   topic ",
                    weight = Double.NaN,
                    source = "user",
                    eatCount = -5,
                    lastEaten = -1,
                    category = "  Gaming  ",
                    portion = 0,
                ),
                StoredMenuItem(
                    id = "dup",
                    topic = "   ",
                    weight = 9.0,
                    source = "bogus",
                    category = "",
                    portion = 99,
                ),
                StoredMenuItem(
                    id = "   ",
                    topic = longTopic,
                    weight = -2.0,
                    source = "AI",
                    category = "  C  ",
                    portion = -4,
                ),
            ),
            totalEats = -1,
            comfortMix = Double.NaN,
            formatMix = 2.0,
        )

        val safe = MenuPolicy.sanitizeProfile(corrupt)
        assertEquals(3, safe.menuItems.size)
        assertEquals(3, safe.menuItems.map { it.id }.toSet().size)
        assertTrue(safe.menuItems.all { it.id.isNotBlank() })
        assertNotEquals(safe.menuItems[0].id, safe.menuItems[1].id)

        val first = safe.menuItems[0]
        assertEquals("dup", first.id)
        assertEquals("spaced topic", first.topic)
        assertEquals(0.0, first.weight, 0.0001)
        assertEquals("USER", first.source)
        assertEquals(0, first.eatCount)
        assertEquals(0L, first.lastEaten)
        assertEquals("Gaming", first.category)
        assertEquals(1, first.portion)

        val second = safe.menuItems[1]
        assertEquals("Untitled", second.topic)
        assertEquals(1.0, second.weight, 0.0001)
        assertEquals("AI", second.source)
        assertEquals(5, second.portion)

        val third = safe.menuItems[2]
        assertEquals(longTopic, third.topic)
        assertEquals(0.0, third.weight, 0.0001)
        assertEquals("C", third.category)
        assertEquals(1, third.portion)

        assertEquals(0, safe.totalEats)
        assertEquals(MenuPolicy.DEFAULT_COMFORT_MIX, safe.comfortMix, 0.0001)
        assertEquals(1.0, safe.formatMix, 0.0001)
        assertEquals(
            MenuPolicy.DEFAULT_POPULARITY_MIX,
            safe.popularityMix,
            0.0001,
        )
    }

    @Test
    fun `sanitizeProfile preserves valid profiles`() {
        val original = StoredUserProfile(
            menuItems = listOf(
                item("1", topic = "Rain World", weight = 0.75, source = "AI", category = "Gaming", portion = 4)
                    .copy(categorySource = MenuPolicy.CATEGORY_SOURCE_USER),
                item("2", topic = "Vulkan", weight = 0.25, source = "USER", category = "Tech", portion = 2)
                    .copy(categorySource = MenuPolicy.CATEGORY_SOURCE_USER),
            ),
            totalEats = 12,
            comfortMix = 0.8,
            formatMix = 0.2,
            popularityMix = 0.9,
        )
        val safe = MenuPolicy.sanitizeProfile(original)
        assertEquals(original.menuItems, safe.menuItems)
        assertEquals(12, safe.totalEats)
        assertEquals(0.8, safe.comfortMix, 0.0001)
        assertEquals(0.2, safe.formatMix, 0.0001)
        assertEquals(0.9, safe.popularityMix, 0.0001)
    }

    @Test
    fun `legacy non-blank category is protected as a user category`() {
        val safe = MenuPolicy.sanitizeProfile(
            StoredUserProfile(menuItems = listOf(item("1", topic = "Rain World", category = "Gaming"))),
        )
        assertEquals(MenuPolicy.CATEGORY_SOURCE_USER, safe.menuItems.first().categorySource)
        val ai = MenuPolicy.sanitizeProfile(
            StoredUserProfile(
                menuItems = listOf(
                    item("1", topic = "Rain World", category = "Gaming")
                        .copy(categorySource = MenuPolicy.CATEGORY_SOURCE_AI),
                ),
            ),
        )
        assertEquals(MenuPolicy.CATEGORY_SOURCE_AI, ai.menuItems.first().categorySource)
        val blank = MenuPolicy.sanitizeProfile(
            StoredUserProfile(menuItems = listOf(item("1", topic = "Rain World"))),
        )
        assertEquals("", blank.menuItems.first().categorySource)
    }

    @Test
    fun `setCategory normalizes bounds and keeps provenance`() {
        val profile = StoredUserProfile(
            menuItems = listOf(item("1", topic = "Rain World"), item("2", topic = "Vulkan")),
        )
        val ai = MenuPolicy.setCategory(profile, "1", "  Game   Dev ", MenuPolicy.CATEGORY_SOURCE_AI)
        assertEquals("Game Dev", ai.menuItems[0].category)
        assertEquals(MenuPolicy.CATEGORY_SOURCE_AI, ai.menuItems[0].categorySource)
        val user = MenuPolicy.setCategory(ai, "1", "Indie", MenuPolicy.CATEGORY_SOURCE_USER)
        assertEquals("Indie", user.menuItems[0].category)
        assertEquals(MenuPolicy.CATEGORY_SOURCE_USER, user.menuItems[0].categorySource)
        val cleared = MenuPolicy.setCategory(user, "1", "  ")
        assertEquals("", cleared.menuItems[0].category)
        assertEquals("", cleared.menuItems[0].categorySource)
        assertEquals(user, MenuPolicy.setCategory(user, "missing", "X"))
        val long = MenuPolicy.setCategory(profile, "2", "x".repeat(100))
        assertEquals(MenuPolicy.MAX_CATEGORY_LENGTH, long.menuItems[1].category.length)
    }

    @Test
    fun `legacy AUTO becomes AI and the lock survives sanitize`() {
        val safe = MenuPolicy.sanitizeProfile(
            StoredUserProfile(
                menuItems = listOf(
                    item("1", topic = "rain world").copy(source = "AUTO", locked = true),
                    item("2", topic = "vulkan").copy(source = "auto", locked = false),
                ),
            ),
        )
        assertEquals(listOf("AI", "AI"), safe.menuItems.map { it.source })
        assertEquals(listOf(true, false), safe.menuItems.map { it.locked })
    }

    @Test
    fun `setLocked toggles exactly one item`() {
        val profile = StoredUserProfile(
            menuItems = listOf(item("1", topic = "a"), item("2", topic = "b")),
        )
        val locked = MenuPolicy.setLocked(profile, "1", true)
        assertEquals(listOf(true, false), locked.menuItems.map { it.locked })
        val unlocked = MenuPolicy.setLocked(locked, "1", false)
        assertEquals(listOf(false, false), unlocked.menuItems.map { it.locked })
        assertEquals(profile.menuItems.map { it.copy(lastEaten = it.lastEaten) },
            MenuPolicy.setLocked(profile, "missing", true).menuItems)
    }

    @Test
    fun `categoryNames are distinct sorted and blank-free`() {
        val items = listOf(
            item("1", topic = "a", category = "Music"),
            item("2", topic = "b", category = "gaming"),
            item("3", topic = "c", category = "Gaming"),
            item("4", topic = "d", category = ""),
        )
        assertEquals(listOf("gaming", "Music"), MenuPolicy.categoryNames(items))
    }

    @Test
    fun `sanitizeProfile cleans aliases and keeps AI and USER sources only`() {
        val raw = StoredMenuItem(
            id = "1",
            topic = "  Minecraft ",
            source = "AUTO",
            aliases = listOf("  Minecraft ", "MC", "mc", "Block Game", ""),
        )
        val safe = MenuPolicy.sanitizeProfile(
            StoredUserProfile(menuItems = listOf(raw)),
        )
        val item = safe.menuItems.single()
        assertEquals("AI", item.source)
        assertEquals("Minecraft", item.topic)
        assertEquals(listOf("MC", "Block Game"), item.aliases)
    }

    @Test
    fun `tierForSupport maps support to Core Regular Occasional`() {
        assertEquals(MenuPolicy.MenuTier.CORE, MenuPolicy.tierForSupport(5))
        assertEquals(MenuPolicy.MenuTier.CORE, MenuPolicy.tierForSupport(3))
        assertEquals(MenuPolicy.MenuTier.REGULAR, MenuPolicy.tierForSupport(2))
        assertEquals(MenuPolicy.MenuTier.OCCASIONAL, MenuPolicy.tierForSupport(1))
        assertEquals(MenuPolicy.MenuTier.OCCASIONAL, MenuPolicy.tierForSupport(0))

        val items = listOf(
            item("regular").copy(support = 2),
            item("core").copy(support = 3),
            item("occasion").copy(support = 1),
        )
        val groups = MenuPolicy.groupByTier(items)
        assertEquals(
            listOf(
                MenuPolicy.MenuTier.CORE,
                MenuPolicy.MenuTier.REGULAR,
                MenuPolicy.MenuTier.OCCASIONAL,
            ),
            groups.map { it.tier },
        )
        assertEquals(listOf("core"), groups[0].items.map { it.id })
        assertEquals(listOf("regular"), groups[1].items.map { it.id })
        assertEquals(listOf("occasion"), groups[2].items.map { it.id })
    }

    @Test
    fun `splitOverflow keeps 40 AI visible and collapses the rest while protecting USER and locked`() {
        val user = item("user", source = "USER", topic = "Mine").copy(support = 0)
        val locked = item("locked", topic = "Kotlin").copy(support = 0, locked = true)
        val ai = (1..45).map { index ->
            item("ai$index", topic = "topic $index").copy(support = 1)
        }
        val split = MenuPolicy.splitOverflow(listOf(user, locked) + ai)
        assertEquals(42, split.visible.size)
        assertEquals(5, split.overflow.size)
        assertTrue(split.visible.any { it.id == "user" })
        assertTrue(split.visible.any { it.id == "locked" })
        assertTrue(split.overflow.all { !MenuPolicy.isProtected(it) })
    }

    @Test
    fun `overflow ranks by support before collapsing`() {
        val ai = (1..44).map { index ->
            item("ai$index", topic = "topic $index").copy(support = 1)
        }
        val hot = item("hot", topic = "zzz hottest").copy(support = 9)
        val split = MenuPolicy.splitOverflow(ai + hot)
        assertEquals(40, split.visible.size)
        assertEquals(5, split.overflow.size)
        assertTrue(split.visible.any { it.id == "hot" })
    }
}
