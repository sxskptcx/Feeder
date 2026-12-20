package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XResolverPolicyTest {

    @Test
    fun chainOrderAndCapabilitiesMatchTheContract() {
        assertEquals(
            listOf(
                XResolverPolicy.Stage.FX_TWITTER,
                XResolverPolicy.Stage.VX_TWITTER,
                XResolverPolicy.Stage.X_SYNDICATION,
                XResolverPolicy.Stage.X_OEMBED,
            ),
            XResolverPolicy.stageOrder(),
        )
        assertTrue(XResolverPolicy.isResolveCapable(XResolverPolicy.Stage.FX_TWITTER))
        assertTrue(XResolverPolicy.isResolveCapable(XResolverPolicy.Stage.VX_TWITTER))
        assertTrue(XResolverPolicy.isResolveCapable(XResolverPolicy.Stage.X_SYNDICATION))
        assertFalse(XResolverPolicy.isResolveCapable(XResolverPolicy.Stage.X_OEMBED))
        assertTrue(XResolverPolicy.isDisplayOnly(XResolverPolicy.Stage.X_OEMBED))
        assertFalse(XResolverPolicy.isDisplayOnly(XResolverPolicy.Stage.FX_TWITTER))
    }

    @Test
    fun syndicationUrlUsesStatusIdAndDeterministicToken() {
        val url = "https://x.com/SpaceX/status/2104595426099728734"
        assertEquals("2104595426099728734", XResolverPolicy.tweetId(url))
        val token = XResolverPolicy.syndicationToken("2104595426099728734")
        assertEquals("53ns4v1b2k9", token)
        assertTrue(token.isNotEmpty())
        assertFalse(token.contains('.'))
        assertFalse(token.contains('0'))
        assertEquals(token, XResolverPolicy.syndicationToken("2104595426099728734"))
        val syndication = XResolverPolicy.syndicationUrl(url)
        assertNotNull(syndication)
        assertTrue(syndication!!.startsWith("https://cdn.syndication.twimg.com/tweet-result?"))
        assertTrue(syndication.contains("id=2104595426099728734"))
        assertTrue(syndication.contains("lang=en"))
        assertTrue(syndication.contains("token=$token"))
        assertNull(XResolverPolicy.syndicationUrl("https://x.com/SpaceX"))
        assertNull(XResolverPolicy.tweetId("https://example.com/status/12345"))
        assertEquals("", XResolverPolicy.syndicationToken("not-a-number"))
        assertTrue(XResolverPolicy.syndicationToken("0").isEmpty())
    }

    @Test
    fun oEmbedUrlIsMetadataAndDisplayValidationOnly() {
        val tweet = "https://x.com/NASA/status/1234567890123456789"
        val url = XResolverPolicy.oEmbedUrl(tweet)
        assertTrue(url.startsWith("https://publish.x.com/oembed?url="))
        assertTrue(url.contains("x.com"))
        // The response fixture validates metadata but cannot produce media or metrics.
        val body = """
            {"title":"NASA on X","author_name":"NASA",
             "html":"<blockquote class=\"twitter-tweet\"><a href=\"https://x.com/NASA/status/1234567890123456789\">tweet</a></blockquote>",
             "provider_name":"X","type":"rich"}
        """.trimIndent()
        val metadata = parseOEmbedMetadata(body, "X", tweet)
        assertNotNull(metadata)
        assertEquals("NASA on X", metadata!!.title)
        assertEquals("NASA", metadata.creator)
        assertEquals(0L, metadata.viewCount)
        assertEquals(0L, metadata.likeCount)
        assertEquals(tweet, metadata.pageUrl)
        // oEmbed is not a media resolver stage.
        assertFalse(XResolverPolicy.isResolveCapable(XResolverPolicy.Stage.X_OEMBED))
    }
}
