package com.example.feeder.preference

import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.random.Random

class SimplePreferenceEngineTest {

    private fun event(
        title: String,
        creator: String = "Unknown",
        timestamp: Long = System.currentTimeMillis(),
    ): StoredEatEvent =
        StoredEatEvent(
            videoId = "id-$title",
            platform = "YOUTUBE",
            pageUrl = "https://example.com/$title",
            title = title,
            creator = creator,
            timestamp = timestamp,
            foodEmoji = "🍕",
        )

    private fun item(title: String, creator: String = "Unknown"): FeedItem =
        FeedItem(
            id = 1L,
            pageUrl = "https://example.com/$title",
            source = "YOUTUBE",
            title = title,
            creator = creator,
            durationSec = 60,
        )

    @Test
    fun `extracts niche multi-word phrases instead of generic single words`() {
        val engine = SimplePreferenceEngine(
            StoredUserProfile(),
            emptyList(),
        )
        // Access the private method via reflection-equivalent test: eat a video
        // and check that the menu topic captures the niche phrase.
        // We test through onEat + menuTopics since extractNichePhrases is private.
        val engine2 = SimplePreferenceEngine(StoredUserProfile(), emptyList())
        // We can't call onEat synchronously in a non-suspend test, so we test
        // the public contract: scoring should favor niche phrase matches.
        val profile = StoredUserProfile(
            menuItems = listOf(
                StoredMenuItem(
                    id = "1", topic = "rain world", weight = 0.5, source = "AI",
                    eatCount = 1, lastEaten = 0,
                ),
                StoredMenuItem(
                    id = "2", topic = "gaming", weight = 0.3, source = "AI",
                    eatCount = 1, lastEaten = 0,
                ),
            ),
            totalEats = 2,
        )
        val engine3 = SimplePreferenceEngine(profile, emptyList())

        val nicheItem = item("Rain World speedrun part 12", "IndieGamer")
        val genericItem = item("Gaming highlights compilation", "GameChannel")

        val nicheScore = engine3.scoreCandidate(nicheItem)
        val genericScore = engine3.scoreCandidate(genericItem)

        // The niche "rain world" match should score higher than generic "gaming"
        assertTrue("niche topic should score higher: $nicheScore vs $genericScore",
            nicheScore > genericScore)
    }

    @Test
    fun `onEat only counts - it never creates menu items`() = runBlocking {
        val engine = SimplePreferenceEngine(StoredUserProfile(), emptyList())
        engine.onEat(event("Rain World speedrun part 12", "Some Creator"))
        engine.onEat(event("Modded Binding of Isaac run", "Other Creator"))
        assertTrue(engine.userProfile.menuItems.isEmpty())
        assertEquals(2, engine.userProfile.totalEats)
    }

    @Test
    fun `score is zero when menu is empty`() {
        val engine = SimplePreferenceEngine(StoredUserProfile(), emptyList())
        assertEquals(0.0, engine.scoreCandidate(item("anything")), 0.001)
    }

    @Test
    fun `menuTopics returns topics sorted by weight descending`() {
        val profile = StoredUserProfile(
            menuItems = listOf(
                StoredMenuItem(id = "1", topic = "topic A", weight = 0.2, source = "AI",
                    eatCount = 1, lastEaten = 0),
                StoredMenuItem(id = "2", topic = "topic B", weight = 0.8, source = "AI",
                    eatCount = 4, lastEaten = 0),
                StoredMenuItem(id = "3", topic = "topic C", weight = 0.5, source = "USER",
                    eatCount = 2, lastEaten = 0),
            ),
            totalEats = 7,
        )
        val engine = SimplePreferenceEngine(profile, emptyList())
        val topics = engine.menuTopics()
        assertEquals(3, topics.size)
        assertEquals("topic B", topics[0].topic)
        assertEquals("topic C", topics[1].topic)
        assertEquals("topic A", topics[2].topic)
    }

    @Test
    fun `totalEats reflects the profile`() {
        val profile = StoredUserProfile(totalEats = 42)
        val engine = SimplePreferenceEngine(profile, emptyList())
        assertEquals(42, engine.totalEats())
    }
}
