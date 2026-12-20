package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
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
}
