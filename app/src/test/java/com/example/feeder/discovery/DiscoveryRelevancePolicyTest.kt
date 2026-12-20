package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.StoredMenuItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryRelevancePolicyTest {

    private fun item(
        title: String,
        creator: String = "creator",
        description: String = "",
        source: String = "YOUTUBE",
    ) = FeedItem(
        id = 1L,
        pageUrl = "https://example.com/1",
        source = source,
        title = title,
        creator = creator,
        durationSec = 30,
        description = description,
    )

    @Test
    fun menuTopicTokensIgnoreGenericStopWords() {
        assertEquals(
            listOf("minecraft", "speedrun"),
            DiscoveryRelevancePolicy.topicTokens("Minecraft Best Speedrun"),
        )
        assertTrue(DiscoveryRelevancePolicy.topicTokens("best top video").isEmpty())
    }

    @Test
    fun titleCreatorOrDescriptionMustMentionTopic() {
        val topic = "Minecraft"
        assertTrue(
            DiscoveryRelevancePolicy.matchesMenuTopic(
                item("How to build a redstone door in Minecraft"),
                topic,
            ),
        )
        assertTrue(
            DiscoveryRelevancePolicy.matchesMenuTopic(
                item("Random clip", creator = "@MinecraftPlayer"),
                topic,
            ),
        )
        assertTrue(
            DiscoveryRelevancePolicy.matchesMenuTopic(
                item("Random clip", description = "minecraft survival episode"),
                topic,
            ),
        )
        assertFalse(
            DiscoveryRelevancePolicy.matchesMenuTopic(
                item("Celebrity cooking fail"),
                topic,
            ),
        )
    }

    @Test
    fun provenanceQueryCannotSelfValidateOffTopicItem() {
        val offTopic = item("Celebrity cooking fail").copy(discoveryQuery = "Minecraft tutorial")
        assertFalse(DiscoveryRelevancePolicy.matchesMenuTopic(offTopic, "Minecraft"))
    }

    @Test
    fun urlOnlySurfacesWithPlaceholderMetadataPassTheGate() {
        val ig = item("Instagram reel", creator = "Instagram", source = "INSTAGRAM")
        val tt = item("TikTok by @nasa", creator = "@nasa", source = "TIKTOK")
        assertFalse(DiscoveryRelevancePolicy.hasSubstantiveMetadata(ig))
        assertFalse(DiscoveryRelevancePolicy.hasSubstantiveMetadata(tt))
        assertTrue(DiscoveryRelevancePolicy.matchesMenuTopic(ig, "Minecraft"))
        assertTrue(DiscoveryRelevancePolicy.matchesMenuTopic(tt, "Minecraft"))
    }

    @Test
    fun menuMatchQualityRanksPlatformsByActualMenuMatches() {
        val menu = listOf(
            StoredMenuItem(id = "m", topic = "Minecraft", weight = 0.8, source = "USER"),
        )
        val matching = listOf(
            item("Minecraft survival episode 1"),
            item("Building a Minecraft castle"),
            item("Redstone in Minecraft"),
        )
        val offTopic = listOf(
            item("Celebrity cooking fail"),
            item("Random street interview"),
            item("Fine dining review"),
        )
        val ytQuality = DiscoveryRelevancePolicy.menuMatchQuality(matching, menu)
        val rdQuality = DiscoveryRelevancePolicy.menuMatchQuality(offTopic, menu)
        assertTrue(ytQuality > rdQuality)
        assertTrue(ytQuality > 0.5)
        assertEquals(0.0, rdQuality, 0.0)
        // Empty menu / empty batch never divide by zero or invent a match.
        assertEquals(0.0, DiscoveryRelevancePolicy.menuMatchQuality(matching, emptyList()), 0.0)
        assertEquals(0.0, DiscoveryRelevancePolicy.menuMatchQuality(emptyList(), menu), 0.0)
    }
}
