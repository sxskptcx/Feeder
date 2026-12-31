package com.example.feeder.menu

import com.example.feeder.storage.MenuItemKind
import com.example.feeder.storage.ScopedTheme
import com.example.feeder.storage.SourcePlatform
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import com.example.feeder.storage.TimeRange
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuPolicyCreatorTest {

    private fun topic(id: String, name: String, category: String = "", source: String = "AI") =
        StoredMenuItem(id = id, topic = name, category = category, source = source)

    @Test
    fun `validates creator handles per platform`() {
        val yt = MenuPolicy.validateCreator(SourcePlatform.YOUTUBE, "@FiFqoYT", emptyList())
        assertTrue(yt is MenuPolicy.CreatorValidation.Valid)
        assertEquals("@FiFqoYT", (yt as MenuPolicy.CreatorValidation.Valid).handle)
        assertEquals(MenuItemKind.CREATOR, yt.kind)

        val ytUrl = MenuPolicy.validateCreator(
            SourcePlatform.YOUTUBE,
            "https://www.youtube.com/@FiFqoYT/videos",
            emptyList(),
        )
        assertEquals("@FiFqoYT", (ytUrl as MenuPolicy.CreatorValidation.Valid).handle)

        val ytId = MenuPolicy.validateCreator(
            SourcePlatform.YOUTUBE,
            "UCgfhZNT4T6YiT28c7DLEzAw",
            emptyList(),
        )
        assertEquals("UCgfhZNT4T6YiT28c7DLEzAw", (ytId as MenuPolicy.CreatorValidation.Valid).handle)

        val x = MenuPolicy.validateCreator(SourcePlatform.X, "https://x.com/FiFqo_YT", emptyList())
        assertEquals("@FiFqo_YT", (x as MenuPolicy.CreatorValidation.Valid).handle)

        val tiktok = MenuPolicy.validateCreator(SourcePlatform.TIKTOK, "fide_chess", emptyList())
        assertEquals("@fide_chess", (tiktok as MenuPolicy.CreatorValidation.Valid).handle)

        val ig = MenuPolicy.validateCreator(SourcePlatform.INSTAGRAM, "@fifqo", emptyList())
        assertEquals("@fifqo", (ig as MenuPolicy.CreatorValidation.Valid).handle)

        val reddit = MenuPolicy.validateCreator(SourcePlatform.REDDIT, "https://reddit.com/r/videos/", emptyList())
        assertEquals("r/videos", (reddit as MenuPolicy.CreatorValidation.Valid).handle)
        assertEquals(MenuItemKind.SUBREDDIT, reddit.kind)
    }

    @Test
    fun `rejects invalid nicknames spaces empty handles and reddit users`() {
        assertTrue(MenuPolicy.validateCreator(SourcePlatform.YOUTUBE, "Fi Fqo", emptyList())
            is MenuPolicy.CreatorValidation.Invalid)
        assertTrue(MenuPolicy.validateCreator(SourcePlatform.X, "", emptyList())
            is MenuPolicy.CreatorValidation.Invalid)
        assertTrue(MenuPolicy.validateCreator(SourcePlatform.TIKTOK, "@bad name", emptyList())
            is MenuPolicy.CreatorValidation.Invalid)
        assertTrue(MenuPolicy.validateCreator(SourcePlatform.INSTAGRAM, "@bad name", emptyList())
            is MenuPolicy.CreatorValidation.Invalid)
        val user = MenuPolicy.validateCreator(SourcePlatform.REDDIT, "u/spez", emptyList())
        assertTrue(user is MenuPolicy.CreatorValidation.Valid)
        assertEquals("u/spez", (user as MenuPolicy.CreatorValidation.Valid).handle)
        assertEquals(MenuItemKind.CREATOR, user.kind)
        assertEquals(SourcePlatform.REDDIT, user.platform)
        val shortSub = MenuPolicy.validateCreator(SourcePlatform.REDDIT, "r/a", emptyList())
        assertTrue(shortSub is MenuPolicy.CreatorValidation.Invalid)
        val xLong = MenuPolicy.validateCreator(SourcePlatform.X, "@this_name_is_too_long", emptyList())
        assertTrue(xLong is MenuPolicy.CreatorValidation.Invalid)
    }

    @Test
    fun `dedupes creator entries case insensitively regardless of prefix`() {
        val profile = StoredUserProfile(
            menuItems = listOf(
                MenuPolicy.addCreatorMenuItem(StoredUserProfile(), SourcePlatform.YOUTUBE, "@FiFqoYT").profile!!.menuItems.single(),
            ),
        )
        val dup = MenuPolicy.validateCreator(SourcePlatform.YOUTUBE, "https://youtube.com/@fifqoyt", profile.menuItems)
        assertTrue(dup is MenuPolicy.CreatorValidation.Invalid)
        assertTrue((dup as MenuPolicy.CreatorValidation.Invalid).message.contains("already"))

        val redditProfile = MenuPolicy.addCreatorMenuItem(StoredUserProfile(), SourcePlatform.REDDIT, "r/Videos").profile!!
        val redditDup = MenuPolicy.validateCreator(SourcePlatform.REDDIT, "videos", redditProfile.menuItems)
        assertTrue(redditDup is MenuPolicy.CreatorValidation.Invalid)
    }

    @Test
    fun `groups creators into platform specific categories ahead of AI topics`() {
        val profile = StoredUserProfile(
            menuItems = listOf(
                topic("m1", "Minecraft", category = "Gaming", source = "AI"),
                topic("t1", "Space", category = "Science", source = "USER"),
                MenuPolicy.addCreatorMenuItem(StoredUserProfile(), SourcePlatform.REDDIT, "r/videos").profile!!.menuItems.single(),
                MenuPolicy.addCreatorMenuItem(StoredUserProfile(), SourcePlatform.YOUTUBE, "@FiFqoYT").profile!!.menuItems.single(),
                MenuPolicy.addCreatorMenuItem(StoredUserProfile(), SourcePlatform.X, "@F1").profile!!.menuItems.single(),
            ),
        )
        val groups = MenuPolicy.groupByCategory(profile.menuItems)
        val names = groups.map { it.name }
        assertEquals(
            listOf("YouTube Creators", "X Creators", "Reddit Subreddits", "Science", "Gaming"),
            names,
        )
        assertTrue(groups.first { it.name == "YouTube Creators" }.items.single().topic == "@FiFqoYT")
        assertTrue(groups.first { it.name == "Reddit Subreddits" }.items.single().kind == MenuItemKind.SUBREDDIT)
        // Creator items are protected and appear before AI topics.
        assertTrue(groups.indexOfFirst { it.name == "Reddit Subreddits" } < groups.indexOfFirst { it.name == "Gaming" })
    }

    @Test
    fun `scoped themes add toggle remove and sanitize`() {
        val profile = MenuPolicy.addCreatorMenuItem(StoredUserProfile(), SourcePlatform.YOUTUBE, "@FiFqoYT").profile!!
        val id = profile.menuItems.single().id
        val added = MenuPolicy.addScopedTheme(profile, id, "  Clash   Royale ", onlyThisTheme = false)
        val item = added.menuItems.single()
        assertEquals(listOf(ScopedTheme("Clash Royale", false)), item.scopedThemes)

        // duplicate (case-insensitive) ignored
        val dup = MenuPolicy.addScopedTheme(added, id, "clash royale")
        assertEquals(1, dup.menuItems.single().scopedThemes.size)

        val only = MenuPolicy.setScopedThemeOnly(dup, id, "Clash Royale", true)
        assertTrue(only.menuItems.single().scopedThemes.single().onlyThisTheme)

        val removed = MenuPolicy.removeScopedTheme(only, id, "clash royale")
        assertTrue(removed.menuItems.single().scopedThemes.isEmpty())
    }

    @Test
    fun `legacy profile json loads with safe defaults and new fields round trip`() {
        val json = Json { ignoreUnknownKeys = true }
        val legacy = """
            {"id":"1","topic":"Minecraft","weight":0.5,"source":"USER"}
        """.trimIndent()
        val item = json.decodeFromString<StoredMenuItem>(legacy)
        assertEquals(MenuItemKind.TOPIC, item.kind)
        assertNull(item.platform)
        assertEquals("", item.targetHandle)
        assertTrue(item.scopedThemes.isEmpty())

        val legacyProfile = json.decodeFromString<StoredUserProfile>("""{"menuItems":[$legacy]}""")
        assertEquals(TimeRange.YEAR, legacyProfile.timeRange)
        assertEquals(MenuItemKind.TOPIC, legacyProfile.menuItems.single().kind)

        val creator = StoredMenuItem(
            id = "c1",
            topic = "@FiFqoYT",
            source = "USER",
            kind = MenuItemKind.CREATOR,
            platform = SourcePlatform.YOUTUBE,
            targetHandle = "@FiFqoYT",
            scopedThemes = listOf(ScopedTheme("Clash Royale", true)),
        )
        val encoded = json.encodeToString(creator)
        val decoded = json.decodeFromString<StoredMenuItem>(encoded)
        assertEquals(creator, decoded)
        assertEquals(true, decoded.scopedThemes.single().onlyThisTheme)
    }

    @Test
    fun `sanitizeProfile keeps valid creator metadata and repairs partial rows`() {
        val profile = StoredUserProfile(
            menuItems = listOf(
                StoredMenuItem(
                    id = "c1",
                    topic = "YouTube",
                    source = "USER",
                    kind = MenuItemKind.CREATOR,
                    platform = SourcePlatform.YOUTUBE,
                    targetHandle = "https://youtube.com/@FiFqoYT",
                    scopedThemes = listOf(ScopedTheme("  Clash Royale ", true), ScopedTheme("  ")),
                ),
                StoredMenuItem(
                    id = "c2",
                    topic = "broken",
                    source = "USER",
                    kind = MenuItemKind.CREATOR,
                    platform = null,
                    targetHandle = "r/videos",
                ),
            ),
            timeRange = TimeRange.MONTH,
        )
        val sanitized = MenuPolicy.sanitizeProfile(profile)
        val c1 = sanitized.menuItems.first { it.id == "c1" }
        assertEquals("@FiFqoYT", c1.targetHandle)
        assertEquals("YouTube Creators", c1.category)
        assertEquals(listOf(ScopedTheme("Clash Royale", true)), c1.scopedThemes)
        val c2 = sanitized.menuItems.first { it.id == "c2" }
        // Scope-preserving repair: a platformless creator row never becomes
        // an all-platform generic topic.
        assertEquals(MenuItemKind.CREATOR, c2.kind)
        assertEquals(null, c2.platform)
        assertEquals(TimeRange.MONTH, sanitized.timeRange)
    }

    @Test
    fun `creator items stay protected and survive legacy menu migration`() {
        val creator = StoredMenuItem(
            id = "c1",
            topic = "@FiFqoYT",
            source = "AI",
            kind = MenuItemKind.CREATOR,
            platform = SourcePlatform.YOUTUBE,
            targetHandle = "@FiFqoYT",
            scopedThemes = listOf(ScopedTheme("Clash Royale", false)),
        )
        assertTrue(MenuPolicy.isProtected(creator))
        val migrated = MenuPolicy.migrateLegacyMenu(
            MenuPolicy.sanitizeProfile(StoredUserProfile(menuItems = listOf(creator))),
        )
        val kept = migrated.menuItems.single()
        assertEquals("@FiFqoYT", kept.targetHandle)
        assertEquals(MenuItemKind.CREATOR, kept.kind)
        assertEquals(SourcePlatform.YOUTUBE, kept.platform)
        assertEquals(listOf(ScopedTheme("Clash Royale", false)), kept.scopedThemes)
        assertEquals("USER", kept.source)
        assertTrue(MenuPolicy.isProtected(kept))
        assertFalse(MenuPolicy.isProtected(topic("a", "Cooking")))
    }

    @Test
    fun `time range persists through MenuPolicy`() {
        val p = MenuPolicy.setTimeRange(StoredUserProfile(), TimeRange.DAY)
        assertEquals(TimeRange.DAY, p.timeRange)
        assertEquals(TimeRange.YEAR, MenuPolicy.sanitizeProfile(StoredUserProfile()).timeRange)
    }
}
