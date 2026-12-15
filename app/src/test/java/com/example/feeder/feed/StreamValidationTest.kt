package com.example.feeder.feed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamValidationTest {

    @Test
    fun `accepts 200 and 206 media responses`() {
        assertTrue(StreamValidation.isPlayableProbeResponse(200, "video/mp4", "https://cdn/v.mp4"))
        assertTrue(StreamValidation.isPlayableProbeResponse(206, "video/mp4", "https://cdn/v.mp4"))
        assertTrue(
            StreamValidation.isPlayableProbeResponse(
                206,
                "application/x-mpegurl",
                "https://v.redd.it/x/HLSPlaylist.m3u8",
            ),
        )
        assertTrue(
            StreamValidation.isPlayableProbeResponse(
                200,
                "application/dash+xml",
                "https://cdn/x.mpd",
            ),
        )
    }

    @Test
    fun `rejects redirects and error statuses`() {
        assertFalse(StreamValidation.isPlayableProbeResponse(302, "video/mp4", "https://cdn/v.mp4"))
        assertFalse(StreamValidation.isPlayableProbeResponse(403, "video/mp4", "https://cdn/v.mp4"))
        assertFalse(StreamValidation.isPlayableProbeResponse(404, "video/mp4", "https://cdn/v.mp4"))
        assertFalse(StreamValidation.isPlayableProbeResponse(500, "video/mp4", "https://cdn/v.mp4"))
        assertFalse(StreamValidation.isPlayableProbeResponse(416, "video/mp4", "https://cdn/v.mp4"))
    }

    @Test
    fun `rejects HTML JSON and XML challenge pages`() {
        assertFalse(
            StreamValidation.isPlayableProbeResponse(
                200,
                "text/html; charset=UTF-8",
                "https://cdn/v.mp4",
            ),
        )
        assertFalse(
            StreamValidation.isPlayableProbeResponse(200, "application/json", "https://cdn/v.mp4"),
        )
        assertFalse(
            StreamValidation.isPlayableProbeResponse(200, "application/xml", "https://cdn/x.mpd"),
        )
        assertFalse(
            StreamValidation.isPlayableProbeResponse(200, "text/xml", "https://cdn/x.mpd"),
        )
    }

    @Test
    fun `text plain is accepted only for playlists`() {
        assertFalse(
            StreamValidation.isPlayableProbeResponse(
                200,
                "text/plain",
                "https://cdn/video.mp4",
            ),
        )
        assertTrue(
            StreamValidation.isPlayableProbeResponse(
                200,
                "text/plain",
                "https://v.redd.it/x/HLSPlaylist.m3u8",
            ),
        )
    }

    @Test
    fun `missing content type is accepted for 2xx responses`() {
        assertTrue(StreamValidation.isPlayableProbeResponse(206, null, "https://cdn/v.mp4"))
        assertTrue(StreamValidation.isPlayableProbeResponse(200, "", "https://cdn/v.mp4"))
    }

    @Test
    fun `safe url validation rejects control characters and non-http`() {
        assertTrue(StreamValidation.isSafeHttpUrl("https://cdn/v.mp4"))
        assertTrue(StreamValidation.isSafeHttpUrl("http://cdn/v.mp4"))
        assertFalse(StreamValidation.isSafeHttpUrl(""))
        assertFalse(StreamValidation.isSafeHttpUrl("ftp://cdn/v.mp4"))
        assertFalse(StreamValidation.isSafeHttpUrl("https://cdn/v.mp4\nInjected: 1"))
        assertFalse(StreamValidation.isSafeHttpUrl("https://cdn/v.mp4\u0000"))
    }

    @Test
    fun `hls url detection ignores query strings`() {
        assertTrue(StreamValidation.isHlsPlaylistUrl("https://x/HLSPlaylist.m3u8?token=1"))
        assertFalse(StreamValidation.isHlsPlaylistUrl("https://x/video.mp4"))
    }
}
