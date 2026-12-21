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
        subcategory: String = "",
    ) = MenuRebuildItem(topic, category, portion, weight, "why", subcategory)

    private fun blacklist(vararg topics: String): List<String> = topics.toList()

    private fun profile(vararg items: StoredMenuItem): StoredUserProfile =
        StoredUserProfile(menuItems = items.toList())

    @Test
    fun `merges AI proposal while keeping USER locked and untouched AI items`() {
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
            blacklist(),
            nowMs = 100,
        )
        assertEquals(
            setOf("my own", "kept ai", "old ai", "new ai"),
            plan.profile.menuItems.map { it.topic }.toSet(),
        )
        assertEquals(4, plan.profile.menuItems.size)
        assertEquals(1, plan.keptUser)
        assertEquals(1, plan.keptLocked)
        assertEquals(1, plan.added)
        assertEquals(0, plan.removed)
        assertFalse(plan.changes.any { it.contains("Removed \"old ai\"") })
        assertTrue(plan.changes.any { it.contains("Added \"new ai\"") })
        assertEquals(100, plan.profile.lastUpdated)
    }

    @Test
    fun `blacklisted topics are never re-added`() {
        val plan = MenuRebuildPolicy.plan(
            StoredUserProfile(),
            output(rebuild("rain world"), rebuild("vulkan")),
            blacklist("rain world"),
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
            blacklist(),
        )
        assertEquals(listOf("Rain World"), plan.profile.menuItems.map { it.topic })
        assertEquals(2, plan.skipped.size)
    }

    @Test
    fun `an empty proposal keeps the current menu`() {
        val current = StoredUserProfile(menuItems = listOf(item("1", "old ai")))
        val plan = MenuRebuildPolicy.plan(current, output(), blacklist())
        assertFalse(plan.changed)
        assertEquals(current.menuItems, plan.profile.menuItems)
        assertTrue(plan.skipped.isNotEmpty())
    }

    @Test
    fun `all proposal items filtered keeps the current menu`() {
        val current = StoredUserProfile(menuItems = listOf(item("1", "old ai")))
        val plan = MenuRebuildPolicy.plan(current, output(rebuild("group")), blacklist())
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
            blacklist(),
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
            blacklist(),
        ).profile.menuItems.single().id
        val second = MenuRebuildPolicy.plan(
            StoredUserProfile(),
            output(rebuild("Rain   World")),
            blacklist(),
        ).profile.menuItems.single().id
        assertEquals(first, second)
        assertTrue(first.startsWith("ai_"))
    }

    @Test
    fun `a kept item is not duplicated by the proposal`() {
        val current = StoredUserProfile(menuItems = listOf(item("1", "rain world", source = "USER")))
        val plan = MenuRebuildPolicy.plan(current, output(rebuild("rain world")), blacklist())
        assertEquals(1, plan.profile.menuItems.size)
        assertTrue(plan.skipped.any { it.contains("already have") })
    }

    @Test
    fun `totalEats is adopted when the cook knows it`() {
        val plan = MenuRebuildPolicy.plan(
            StoredUserProfile(totalEats = 3),
            output(rebuild("rain world")),
            blacklist(),
            totalEats = 42,
        )
        assertEquals(42, plan.profile.totalEats)
        val untouched = MenuRebuildPolicy.plan(
            StoredUserProfile(totalEats = 3),
            output(rebuild("rain world")),
            blacklist(),
        )
        assertEquals(3, untouched.profile.totalEats)
    }

    @Test
    fun `support carries over and grows for the same interest`() {
        val current = StoredUserProfile(
            menuItems = listOf(
                item("1", "minecraft").copy(support = 3, category = "Gaming"),
            ),
        )
        val plan = MenuRebuildPolicy.plan(
            current,
            output(MenuRebuildItem("Minecraft", "Gaming", 3, 0.8)),
            blacklist(),
        )
        assertEquals(4, plan.profile.menuItems.first().support)
    }

    @Test
    fun `a topic repeating its subcategory becomes the leaf`() {
        val plan = MenuRebuildPolicy.plan(
            StoredUserProfile(),
            output(MenuRebuildItem("Minecraft parkour", "Gaming", 3, 0.8, "", "Minecraft")),
            blacklist(),
        )
        val item = plan.profile.menuItems.single()
        assertEquals("parkour", item.topic)
        assertEquals("Minecraft", item.subcategory)
    }

    @Test
    fun `same leaf under different subcategories is not merged`() {
        val plan = MenuRebuildPolicy.plan(
            StoredUserProfile(),
            output(
                MenuRebuildItem("parkour", "Gaming", 3, 0.8, "", "Minecraft"),
                MenuRebuildItem("parkour", "Gaming", 3, 0.8, "", "Fortnite"),
            ),
            blacklist(),
        )
        assertEquals(2, plan.profile.menuItems.size)
    }

    @Test
    fun `unlocked AI duplicate with drifted subcategory merges instead of duplicating`() {
        val current = StoredUserProfile(
            menuItems = listOf(
                item("a1", "queen sacrifice", category = "Gaming").copy(
                    subcategory = "Chess",
                    support = 1,
                ),
            ),
        )
        val plan = MenuRebuildPolicy.plan(
            current,
            output(rebuild("queen sacrifice", "Gaming", subcategory = "chess tactics")),
            blacklist(),
        )
        assertEquals(1, plan.profile.menuItems.size)
        assertEquals(2, plan.profile.menuItems.single().support)
        assertEquals(0, plan.added)
        assertEquals(1, plan.updated)
        assertEquals(0, plan.removed)
        assertTrue(plan.changes.any { it.contains("Updated \"queen sacrifice\"") })
    }

    @Test
    fun `vector merge catches reworded subcategory with identical topic`() {
        val current = StoredUserProfile(
            menuItems = listOf(
                item("a1", "pc portability", category = "Gaming").copy(
                    subcategory = "Forza Horizon",
                    support = 1,
                ),
            ),
        )
        val vectors = mapOf(
            "Forza Horizon pc portability" to floatArrayOf(0.6f, 0.8f),
            "racing game portability pc portability" to floatArrayOf(0.6f, 0.8f),
        )
        val plan = MenuRebuildPolicy.plan(
            current,
            output(rebuild("pc portability", "Gaming", subcategory = "racing game portability")),
            blacklist(),
            vectors = vectors,
        )
        assertEquals(1, plan.profile.menuItems.size)
        assertEquals(2, plan.profile.menuItems.single().support)
        assertEquals(0, plan.added)
        assertEquals(1, plan.updated)
    }

    @Test
    fun `reworded same interest keeps stronger label alias and summed support`() {
        val current = StoredUserProfile(
            menuItems = listOf(
                item("1", "Minecraft speedrun", category = "Gaming").copy(support = 2),
            ),
        )
        val plan = MenuRebuildPolicy.plan(
            current,
            output(rebuild("Minecraft", "Gaming")),
            blacklist(),
        )
        val merged = plan.profile.menuItems.single()
        assertEquals("Minecraft speedrun", merged.topic)
        assertEquals(3, merged.support)
        assertEquals(listOf("Minecraft"), merged.aliases)
        assertTrue(plan.changes.any { it.contains("Updated") })
    }

    @Test
    fun `duplicate proposals merge support and preserve weaker label as alias`() {
        val plan = MenuRebuildPolicy.plan(
            StoredUserProfile(),
            output(rebuild("Minecraft"), rebuild("Minecraft speedrun", "Gaming")),
            blacklist(),
        )
        val merged = plan.profile.menuItems.single()
        assertEquals("Minecraft speedrun", merged.topic)
        assertEquals(2, merged.support)
        assertEquals(listOf("Minecraft"), merged.aliases)
    }

    @Test
    fun `cosine at or above threshold merges same interest with vectors`() {
        val vectors = mapOf(
            "minecraft" to floatArrayOf(1f, 0f),
            "block game" to floatArrayOf(0.95f, 0.312f),
        )
        val current = StoredUserProfile(
            menuItems = listOf(
                item("1", "Minecraft", category = "Gaming").copy(support = 2),
            ),
        )
        val plan = MenuRebuildPolicy.plan(
            current,
            output(rebuild("Block game", "Gaming")),
            blacklist(),
            vectors = vectors,
        )
        val merged = plan.profile.menuItems.single()
        assertEquals("Minecraft", merged.topic)
        assertEquals(3, merged.support)
        assertEquals(listOf("Block game"), merged.aliases)
    }

    @Test
    fun `cosine below threshold does not merge unrelated topics`() {
        val vectors = mapOf(
            "minecraft" to floatArrayOf(1f, 0f),
            "violin" to floatArrayOf(0f, 1f),
        )
        val plan = MenuRebuildPolicy.plan(
            StoredUserProfile(),
            output(rebuild("Minecraft"), rebuild("violin")),
            blacklist(),
            vectors = vectors,
        )
        assertEquals(2, plan.profile.menuItems.size)
    }

    @Test
    fun `generic subcategories are skipped with reasons`() {
        val plan = MenuRebuildPolicy.plan(
            StoredUserProfile(),
            output(
                rebuild("speedrun", "Gaming", subcategory = "Gameplay"),
                rebuild("funny moments", "Gaming", subcategory = "Compilation"),
                rebuild("coroutines", "Tech", subcategory = "Programming"),
                rebuild("redstone", "Gaming", subcategory = "Minecraft"),
            ),
            blacklist(),
        )
        assertEquals(listOf("redstone"), plan.profile.menuItems.map { it.topic })
        assertEquals(3, plan.skipped.size)
        assertTrue(plan.skipped.all { it.contains("generic subcategory") })
        assertTrue(MenuRebuildPolicy.isGenericSubcategory("gameplay"))
        assertFalse(MenuRebuildPolicy.isGenericSubcategory("Minecraft"))
    }

    @Test
    fun `hierarchy normalization drops redundant layers and rejects duplicates`() {
        val plan = MenuRebuildPolicy.plan(
            StoredUserProfile(),
            output(
                rebuild("Gaming", "Gaming", subcategory = "Gaming"),
                rebuild("cold opens", "Big Bang Theory", subcategory = "Big Bang Theory"),
                rebuild("Minecraft parkour", "Gaming", subcategory = "Minecraft"),
            ),
            blacklist(),
        )
        val byTopic = plan.profile.menuItems.associateBy { it.topic }
        val gaming = byTopic.getValue("Gaming")
        assertEquals("", gaming.category)
        assertEquals("", gaming.subcategory)
        val coldOpens = byTopic.getValue("cold opens")
        assertEquals("Big Bang Theory", coldOpens.category)
        assertEquals("", coldOpens.subcategory)
        val parkour = byTopic.getValue("parkour")
        assertEquals("Minecraft", parkour.subcategory)
    }

    @Test
    fun `USER and locked AI items are kept exactly through a full rebuild`() {
        val user = item("u", "Minecraft", source = "USER").copy(
            support = 5,
            aliases = listOf("MC"),
        )
        val locked = item("l", "Kotlin", locked = true).copy(
            support = 4,
            aliases = listOf("Kotlin language"),
        )
        val current = StoredUserProfile(
            menuItems = listOf(user, locked, item("old", "Old AI").copy(support = 1)),
        )
        val plan = MenuRebuildPolicy.plan(
            current,
            output(
                rebuild("Minecraft", "Gaming"),
                rebuild("Kotlin", "Dev"),
                rebuild("Rust", "Dev"),
            ),
            blacklist(),
        )
        val byId = plan.profile.menuItems.associateBy { it.id }
        assertEquals("Minecraft", byId.getValue("u").topic)
        assertEquals("USER", byId.getValue("u").source)
        assertEquals(5, byId.getValue("u").support)
        assertEquals(listOf("MC"), byId.getValue("u").aliases)
        assertEquals("Kotlin", byId.getValue("l").topic)
        assertTrue(byId.getValue("l").locked)
        assertEquals(4, byId.getValue("l").support)
        assertEquals(listOf("Kotlin language"), byId.getValue("l").aliases)
        assertTrue(plan.skipped.any { it.contains("already have") })
    }

    @Test
    fun `45 item proposal keeps all items with 40 visible and 5 under More`() {
        val current = StoredUserProfile(
            menuItems = listOf(
                item("old", "Topic 45", category = "Gaming").copy(support = 10),
            ),
        )
        val items = (1..45).map { index ->
            MenuRebuildItem("Topic $index", "Gaming", 3, 0.5)
        }.toTypedArray()
        val plan = MenuRebuildPolicy.plan(
            current,
            output(*items),
            blacklist(),
        )
        assertEquals(45, plan.profile.menuItems.size)
        val split = com.example.feeder.menu.MenuPolicy.splitOverflow(plan.profile.menuItems)
        assertEquals(40, split.visible.size)
        assertEquals(5, split.overflow.size)
        val hot = plan.profile.menuItems.first { it.topic == "Topic 45" }
        assertEquals(11, hot.support)
        assertTrue(split.visible.any { it.topic == "Topic 45" })
    }

    @Test
    fun `incremental and full plans merge matches and keep untouched AI items`() {
        val current = StoredUserProfile(
            menuItems = listOf(
                item("1", "Minecraft", category = "Gaming").copy(support = 1),
                item("2", "Kotlin", category = "Dev").copy(support = 2),
                item("u", "My Own", source = "USER").copy(support = 5),
                item("l", "Locked AI", locked = true).copy(support = 4),
            ),
        )
        val proposal = output(rebuild("Minecraft", "Gaming"), rebuild("Rust", "Dev"))
        val incremental = MenuRebuildPolicy.planIncremental(current, proposal, blacklist())
        val topics = incremental.profile.menuItems.map { it.topic }.toSet()
        assertEquals(setOf("Minecraft", "Kotlin", "Rust", "My Own", "Locked AI"), topics)
        assertEquals(0, incremental.removed)
        assertEquals(1, incremental.added)
        assertEquals(
            2,
            incremental.profile.menuItems.first { it.topic == "Minecraft" }.support,
        )
        assertEquals(2, incremental.profile.menuItems.first { it.topic == "Kotlin" }.support)

        val full = MenuRebuildPolicy.plan(current, proposal, blacklist())
        assertTrue(full.profile.menuItems.any { it.topic == "Kotlin" })
        assertTrue(full.profile.menuItems.any { it.topic == "Minecraft" })
        assertEquals(0, full.removed)
        assertEquals(1, full.added)
        assertEquals(1, full.updated)
    }

    @Test
    fun `proposal using an existing alias matches instead of duplicating`() {
        val current = StoredUserProfile(
            menuItems = listOf(
                item("1", "Minecraft", category = "Gaming").copy(
                    support = 3,
                    aliases = listOf("Block game"),
                ),
            ),
        )
        val plan = MenuRebuildPolicy.planIncremental(
            current,
            output(rebuild("Block game", "Gaming")),
            blacklist(),
        )
        val merged = plan.profile.menuItems.single()
        assertEquals("Minecraft", merged.topic)
        assertEquals(4, merged.support)
        assertEquals(listOf("Block game"), merged.aliases)
    }

    private fun cluster(
        title: String,
        vector: FloatArray = floatArrayOf(1f, 0f),
        size: Int = 2,
        tags: List<String> = emptyList(),
    ) = CookDigest.Cluster(
        size = size,
        centroid = vector,
        titles = listOf(title),
        creators = emptyList(),
        tags = tags,
        languages = emptyList(),
        platforms = listOf("YOUTUBE"),
        averageDurationSec = 120,
    )

    @Test
    fun `polish is skipped for small clean menus and runs for large or messy ones`() {
        val clean = output(
            rebuild("speedrun", "Gaming", subcategory = "Minecraft"),
        )
        assertFalse(MenuRebuildPolicy.needsPolish(clean))

        val large = output(
            rebuild("speedrun", "Gaming", subcategory = "Minecraft"),
            rebuild("coroutines", "Tech", subcategory = "Kotlin"),
            rebuild("cold opens", "TV", subcategory = "Big Bang Theory"),
            rebuild("redstone", "Gaming", subcategory = "Minecraft"),
        )
        assertTrue(MenuRebuildPolicy.needsPolish(large))

        val messy = output(
            rebuild("speedrun", "Gaming", subcategory = "Gameplay"),
        )
        assertTrue(MenuRebuildPolicy.needsPolish(messy))
        assertTrue(MenuRebuildPolicy.needsPolish(output(rebuild("Minecraft parkour", "Gaming", subcategory = "Minecraft"))))
    }

    @Test
    fun `incremental matching increments support without an LLM and leaves unmatched clusters`() {
        val current = StoredUserProfile(
            menuItems = listOf(
                item("1", "Minecraft speedrun", category = "Gaming").copy(support = 2, aliases = listOf("MC speedrun")),
                item("u", "Kotlin", source = "USER").copy(support = 5),
                item("l", "Locked AI", locked = true).copy(support = 4),
            ),
        )
        val clusters = listOf(
            cluster("Minecraft Speedrun World Record", size = 3),
            cluster("Kotlin coroutines tutorial", size = 2),
            cluster("Locked AI deep dive", size = 1),
            cluster("Jazz piano history", vector = floatArrayOf(0f, 1f), size = 4),
        )
        val result = MenuRebuildPolicy.matchClusters(
            current,
            clusters,
            nowMs = 100,
            totalEats = 10,
        )
        val byId = result.plan.profile.menuItems.associateBy { it.id }
        assertEquals(5, byId.getValue("1").support)
        assertEquals(5, byId.getValue("u").support)
        assertEquals(4, byId.getValue("l").support)
        assertEquals(mapOf("1" to 3), result.supportDeltas)
        assertEquals(listOf("Minecraft speedrun", "Kotlin", "Locked AI"), result.matchedLabels)
        assertEquals(listOf("Jazz piano history"), result.unmatchedClusters.map { it.titles.single() })
        assertEquals(10, result.plan.profile.totalEats)
    }

    @Test
    fun `incremental matching uses cosine when text does not overlap`() {
        val current = StoredUserProfile(
            menuItems = listOf(item("1", "Block game", category = "Gaming").copy(support = 2)),
        )
        val result = MenuRebuildPolicy.matchClusters(
            current,
            listOf(cluster("Minecraft castle", vector = floatArrayOf(0.95f, 0.312f), size = 2)),
            itemVectors = mapOf("1" to floatArrayOf(1f, 0f)),
        )
        assertEquals(mapOf("1" to 2), result.supportDeltas)
        assertTrue(result.unmatchedClusters.isEmpty())
        assertEquals(4, result.plan.profile.menuItems.single().support)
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
        val undone = MenuRebuildPolicy.undo(editedAfterApply, previous, nowMs = 42)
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
        val undone = MenuRebuildPolicy.undo(current, hostilePrevious, nowMs = -5)
        assertEquals(0.9, undone.formatMix, 1e-9) // current dial kept and sanitized
        assertTrue(undone.comfortMix in 0.0..1.0)
        // Blank topics are renamed and duplicate ids repaired, never dropped.
        assertEquals(3, undone.menuItems.size)
        assertEquals(3, undone.menuItems.map { it.id }.toSet().size)
        assertEquals(0, undone.lastUpdated) // negative clock clamped
        val empty = MenuRebuildPolicy.undo(current, StoredUserProfile(), nowMs = 1)
        assertTrue(empty.menuItems.isEmpty())
    }

    @Test
    fun `support deltas apply on top of a rebuild without double counting`() {
        val current = StoredUserProfile(
            menuItems = listOf(
                item("1", "Minecraft", category = "Gaming").copy(support = 2),
            ),
        )
        val base = MenuRebuildPolicy.planIncremental(
            current,
            output(rebuild("Rust", "Dev")),
            blacklist(),
        )
        val combined = MenuRebuildPolicy.withSupportDeltas(base, mapOf("1" to 3), nowMs = 100)
        val byId = combined.profile.menuItems.associateBy { it.id }
        assertEquals(5, byId.getValue("1").support)
        assertTrue(byId.containsKey("rust") || byId.values.any { it.topic == "Rust" })
        assertTrue(combined.changed)
    }

    @Test
    fun `existing duplicate unlocked AI rows collapse while USER and locked stay separate`() {
        val current = StoredUserProfile(
            menuItems = listOf(
                item("a1", "queen sacrifice", category = "Gaming").copy(
                    subcategory = "Chess",
                    support = 1,
                ),
                item("a2", "queen sacrifice", category = "Gaming").copy(
                    subcategory = "chess tactics",
                    support = 1,
                ),
                item("u1", "Chess", source = "USER"),
                item("l1", "queen sacrifice", locked = true),
            ),
        )
        val plan = MenuRebuildPolicy.plan(
            current,
            output(rebuild("F1 realism", "Tech")),
            blacklist(),
        )
        val queens = plan.profile.menuItems.filter {
            it.topic == "queen sacrifice" && !it.locked
        }
        assertEquals(1, queens.size)
        assertEquals(2, queens.single().support)
        assertTrue(plan.profile.menuItems.any { it.id == "u1" && it.source == "USER" })
        assertTrue(plan.profile.menuItems.any { it.id == "l1" && it.locked })
        assertEquals(4, plan.profile.menuItems.size)
    }

    @Test
    fun `cooking with colliding USER plural or subtopic preserves USER item and still applies non-colliding items`() {
        val userMinecraft = item("u_mc", "Minecraft", source = "USER")
        val userCats = item("u_cat", "Cat", source = "USER")
        val current = profile(userMinecraft, userCats)
        val plan = MenuRebuildPolicy.plan(
            current = current,
            output = output(
                rebuild("minecraft", "Gaming"),
                rebuild("Cats", "Animals"),
                rebuild("Minecraft speedrun", "Gaming", subcategory = "Minecraft"),
                rebuild("Cooking", "Food"),
            ),
            blacklist = blacklist(),
        )
        assertTrue(plan.changed)
        assertEquals(2, plan.keptUser)
        assertEquals(3, plan.keptExisting)
        assertEquals(1, plan.added)
        val topics = plan.profile.menuItems.map { it.topic }
        assertTrue("Minecraft" in topics)
        assertTrue("Cat" in topics)
        assertTrue("Cooking" in topics)
        assertEquals(3, topics.size)
    }
}
