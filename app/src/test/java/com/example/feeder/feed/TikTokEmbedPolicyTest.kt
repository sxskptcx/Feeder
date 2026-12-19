package com.example.feeder.feed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TikTokEmbedPolicyTest {

    @Test
    fun postIdOnlyFromTikTokVideoUrls() {
        assertEquals(
            "7418621174009105694",
            TikTokEmbedPolicy.postId("https://www.tiktok.com/@minecraft/video/7418621174009105694"),
        )
        assertEquals(
            "7418621174009105694",
            TikTokEmbedPolicy.postId(
                "https://www.tiktok.com/@minecraft/video/7418621174009105694?is_from_webapp=1",
            ),
        )
        assertNull(TikTokEmbedPolicy.postId("https://www.tiktok.com/@minecraft"))
        assertNull(
            TikTokEmbedPolicy.postId("https://www.reddit.com/r/TikTokCringe/comments/x/"),
        )
        assertNull(TikTokEmbedPolicy.postId("https://example.com/@a/video/7418621174009105694"))
        assertNull(TikTokEmbedPolicy.postId(""))
    }

    @Test
    fun playerUrlRequiresAPlausibleId() {
        val url = TikTokEmbedPolicy.playerUrl("7418621174009105694")
        assertTrue(url.startsWith("https://www.tiktok.com/player/v1/7418621174009105694"))
        assertTrue(url.contains("controls=0"))
        assertTrue(url.contains("rel=0"))
        assertEquals("", TikTokEmbedPolicy.playerUrl("123"))
        assertEquals("", TikTokEmbedPolicy.playerUrl(""))
        assertEquals("", TikTokEmbedPolicy.playerUrl("abc"))
    }

    @Test
    fun embedV2UrlSharesTheSameIdRules() {
        assertEquals(
            "https://www.tiktok.com/embed/v2/7418621174009105694",
            TikTokEmbedPolicy.embedV2Url("7418621174009105694"),
        )
        assertEquals("", TikTokEmbedPolicy.embedV2Url("123"))
        assertEquals("", TikTokEmbedPolicy.embedV2Url(""))
        assertTrue(
            !TikTokEmbedPolicy.embedV2Url("7418621174009105694<script>").contains("<"),
        )
    }

    @Test
    fun relayInstallsTheListenerAndSender() {
        val js = TikTokEmbedPolicy.relayJs()
        assertTrue(js.contains("FeederNative.onEvent"))
        assertTrue(js.contains("window.feederSend"))
        assertTrue(js.contains("x-tiktok-player"))
        // Idempotent: re-injection on every page finish must not stack listeners.
        assertTrue(js.contains("__feederRelay"))
    }

    @Test
    fun playerUrlStripsHostileInput() {
        // Hostile text can only contribute digits to the id: no markup survives.
        val hostile = TikTokEmbedPolicy.playerUrl(
            "7418621174009105694\"><script>alert(1)</script>",
        )
        assertTrue(!hostile.contains("<script>"))
        assertTrue(Regex("""player/v1/\d{15,22}\?""").containsMatchIn(hostile))
    }

    @Test
    fun sendJsWhitelistsTypeAndClampsSeconds() {
        assertEquals(
            "window.feederSend && window.feederSend(\"pause\", null);",
            TikTokEmbedPolicy.sendJs("pause"),
        )
        assertEquals(
            "window.feederSend && window.feederSend(\"seekTo\", 12.500);",
            TikTokEmbedPolicy.sendJs("seekTo", 12.5),
        )
        assertEquals(
            "window.feederSend && window.feederSend(\"seekTo\", 0.000);",
            TikTokEmbedPolicy.sendJs("seekTo", Double.NaN),
        )
        assertEquals(
            "window.feederSend && window.feederSend(\"seekTo\", 0.000);",
            TikTokEmbedPolicy.sendJs("seekTo", -5.0),
        )
        assertTrue(TikTokEmbedPolicy.sendJs("seekTo", 1e12).contains("604800.000"))
        // Quotes, parentheses and digits never reach the JS outside the string.
        val hostile = TikTokEmbedPolicy.sendJs("""a"b'c(1)""")
        assertTrue(!hostile.contains("\"b"))
        assertEquals("", TikTokEmbedPolicy.sendJs("123"))
        assertEquals("", TikTokEmbedPolicy.sendJs(""))
    }

    @Test
    fun parsesPlayerEventsDefensively() {
        assertEquals(
            "onPlayerReady",
            TikTokEmbedPolicy.parseEvent(
                """{"type":"onPlayerReady","value":null,"x-tiktok-player":true}""",
            )?.type,
        )
        assertEquals(
            1,
            TikTokEmbedPolicy.parseEvent(
                """{"type":"onStateChange","value":1,"x-tiktok-player":true}""",
            )?.state,
        )
        assertEquals(
            12_500L,
            TikTokEmbedPolicy.parseEvent(
                """{"type":"onCurrentTime","value":12.5,"x-tiktok-player":true}""",
            )?.positionMs,
        )
        val objectTime = TikTokEmbedPolicy.parseEvent(
            """{"type":"onCurrentTime","value":{"currentTime":3,"duration":30},"x-tiktok-player":true}""",
        )
        assertEquals(3_000L, objectTime?.positionMs)
        assertEquals(30_000L, objectTime?.durationMs)
        // Hostile values are repaired, never propagated.
        val hostile = TikTokEmbedPolicy.parseEvent(
            """{"type":"onCurrentTime","value":{"currentTime":-9,"duration":"x"},"x-tiktok-player":true}""",
        )
        assertEquals(0L, hostile?.positionMs)
        assertEquals(0L, hostile?.durationMs)
        // Error codes are carried for the tier's backoff decision.
        assertEquals(
            2005,
            TikTokEmbedPolicy.parseEvent(
                """{"type":"onPlayerError","value":{"errorCode":2005,"errorType":"TOO_MANY_REQUESTS"},"x-tiktok-player":true}""",
            )?.errorCode,
        )
        assertEquals(
            0,
            TikTokEmbedPolicy.parseEvent(
                """{"type":"onStateChange","value":1,"x-tiktok-player":true}""",
            )?.errorCode,
        )
        // Not a player message / not JSON / missing flag / oversized.
        assertNull(TikTokEmbedPolicy.parseEvent("""{"type":"onPlayerReady"}"""))
        assertNull(TikTokEmbedPolicy.parseEvent("not json"))
        assertNull(TikTokEmbedPolicy.parseEvent(""))
        assertNull(
            TikTokEmbedPolicy.parseEvent("x".repeat(TikTokEmbedPolicy.MAX_EVENT_CHARS + 1)),
        )
    }
}
