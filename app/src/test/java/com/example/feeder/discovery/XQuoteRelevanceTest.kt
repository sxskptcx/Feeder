package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XQuoteRelevanceTest {

    private fun xItem(
        title: String,
        description: String = title,
        creator: String = "@someone",
    ) = FeedItem(
        id = 1L,
        pageUrl = "https://x.com/someone/status/1234567890",
        source = "X",
        title = title,
        creator = creator,
        durationSec = 10,
        description = description,
    )

    @Test
    fun `fxtwitter v2 quote text is extracted into searchable metadata`() {
        val body = """
            {"code":200,"status":{"url":"https://x.com/a/status/1234567890123456789",
            "text":"","lang":"en","author":{"screen_name":"poster"},
            "media":{"videos":[{"url":"https://video.twimg.com/v.mp4","duration":12}]},
            "quote":{"text":"Nature documentary clip in the wild","author":{"screen_name":"naturegeek"}}}}
        """.trimIndent()
        val item = parseFxTwitterPost(body)
        assertNotNull(item)
        item!!
        assertEquals("Nature documentary clip in the wild", item.title)
        assertTrue(item.description.contains("Quoted @naturegeek: Nature documentary clip in the wild"))
        assertTrue(DiscoveryRelevancePolicy.hasSubstantiveMetadata(item))
        assertTrue(DiscoveryRelevancePolicy.matchesMenuTopic(item, "nature", requireMetadata = true))
        assertFalse(DiscoveryRelevancePolicy.matchesMenuTopic(item, "cooking", requireMetadata = true))
    }

    @Test
    fun `ultra short own caption with quoted topic passes strict x relevance`() {
        val body = """
            {"code":200,"status":{"url":"https://x.com/a/status/1234567890123456789",
            "text":"🔥🔥","lang":"en","author":{"screen_name":"poster"},
            "media":{"videos":[{"url":"https://video.twimg.com/v.mp4"}]},
            "quote":{"text":"Košice street walk at night","author":{"screen_name":"koticak"}}}}
        """.trimIndent()
        val item = parseFxTwitterPost(body)!!
        assertEquals("🔥🔥", item.title)
        assertTrue(item.description.contains("Košice street walk at night"))
        assertTrue(
            DiscoveryRelevancePolicy.matchesMenuTopic(item, "košice", requireMetadata = true),
        )
    }

    @Test
    fun `vxtwitter quote extraction shape populates description`() {
        val body = """
            {"tweetID":"1234567890123456789","tweetURL":"https://twitter.com/a/status/1234567890123456789",
             "text":"wow","user_screen_name":"poster","lang":"en","likes":4,"replies":1,
             "hasMedia":true,"mediaURLs":["https://video.twimg.com/v.mp4"],
             "media_extended":[{"type":"video","url":"https://video.twimg.com/v.mp4","duration_millis":9000}],
             "quote":{"text":"Priroda mountain sunrise","author_screen_name":"hiker"}}
        """.trimIndent()
        val item = parseVxTwitterPost(body)
        assertNotNull(item)
        item!!
        assertTrue(item.description.contains("Priroda mountain sunrise"))
        assertTrue(item.description.contains("@hiker"))
        assertTrue(DiscoveryRelevancePolicy.matchesMenuTopic(item, "priroda", requireMetadata = true))
    }

    @Test
    fun `captionless and off topic x media never flood strict relevance gate`() {
        val captionless = xItem("", "")
        val emojiOnly = xItem("🔥", "🔥")
        val offTopic = xItem("Cooking pasta recipe", "Cooking pasta recipe")
        val onTopic = xItem("Nature relaxing river", "Nature relaxing river")
        val quoted = xItem("", "Quoted @naturegeek: Nature documentary clip")

        assertFalse(DiscoveryRelevancePolicy.matchesMenuTopic(captionless, "nature", requireMetadata = true))
        assertFalse(DiscoveryRelevancePolicy.matchesMenuTopic(emojiOnly, "nature", requireMetadata = true))
        assertFalse(DiscoveryRelevancePolicy.matchesMenuTopic(offTopic, "nature", requireMetadata = true))
        assertTrue(DiscoveryRelevancePolicy.matchesMenuTopic(onTopic, "nature", requireMetadata = true))
        assertTrue(DiscoveryRelevancePolicy.matchesMenuTopic(quoted, "nature", requireMetadata = true))

        val batch = listOf(captionless, emojiOnly, offTopic, onTopic, quoted)
        val kept = batch.filter {
            DiscoveryRelevancePolicy.hasSubstantiveMetadata(it) &&
                DiscoveryRelevancePolicy.matchesMenuTopic(it, "nature", requireMetadata = true)
        }
        assertEquals(2, kept.size)
        assertEquals(listOf(onTopic, quoted), kept)
    }

    @Test
    fun `vx 429 circuit opens on burst does not extend and recovers after cooldown`() {
        val circuit = XResolverPolicy.VxThrottleCircuit()
        val t0 = 1_800_000_000_000L
        assertFalse(circuit.isBlocked(t0))
        val until = circuit.recordThrottle(t0)
        assertEquals(t0 + XResolverPolicy.VX_THROTTLE_COOLDOWN_MS, until)
        assertTrue(circuit.isBlocked(t0 + 1))
        assertFalse(circuit.isBlocked(until))
        // Burst 429s from in-flight hedges must not push the cooldown further.
        assertEquals(until, circuit.recordThrottle(t0 + 5_000L))
        assertTrue(circuit.isBlocked(t0 + 59_999L))
        assertFalse(circuit.isBlocked(t0 + 60_000L))
        assertEquals(0L, circuit.remainingMs(t0 + 60_000L))
        val reopened = circuit.recordThrottle(t0 + 61_000L)
        assertEquals(t0 + 61_000L + XResolverPolicy.VX_THROTTLE_COOLDOWN_MS, reopened)
    }

    @Test
    fun `x resolver tuning constants remain intact`() {
        assertEquals(450L, XResolverPolicy.HEDGE_DELAY_MS)
        assertEquals(60_000L, XResolverPolicy.VX_THROTTLE_COOLDOWN_MS)
        assertEquals(16, XDiscoveryPolicy.fxResolveBudget(1))
        assertEquals(64, XDiscoveryPolicy.fxResolveBudget(100))
    }
}
