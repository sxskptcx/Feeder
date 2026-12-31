package com.example.feeder.feed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class YoutubePlayerPolicyTest {

    @Test
    fun `adaptive player selects 720p h264 and aac with metadata`() {
        val parsed = YoutubePlayerPolicy.parse(
            """
            {
              "playabilityStatus":{"status":"OK"},
              "videoDetails":{
                "title":"New Gods","author":"AUFTV","lengthSeconds":"212",
                "viewCount":"27608","shortDescription":"Highlights","audioLanguage":"en"
              },
              "microformat":{"playerMicroformatRenderer":{"publishDate":"2026-12-30"}},
              "streamingData":{"adaptiveFormats":[
                {"itag":137,"mimeType":"video/mp4; codecs=\"avc1.640028\"","width":1920,"height":1080,"url":"https://video.test/1080"},
                {"itag":136,"mimeType":"video/mp4; codecs=\"avc1.64001F\"","width":1280,"height":720,"bitrate":2200000,"url":"https://video.test/720"},
                {"itag":248,"mimeType":"video/webm; codecs=\"vp9\"","width":1280,"height":720,"url":"https://video.test/webm"},
                {"itag":140,"mimeType":"audio/mp4; codecs=\"mp4a.40.2\"","bitrate":130000,"url":"https://audio.test/aac"}
              ]}
            }
            """.trimIndent(),
        )
        assertEquals("https://video.test/720", parsed.videoUrl)
        assertEquals("https://audio.test/aac", parsed.audioUrl)
        assertEquals("New Gods", parsed.title)
        assertEquals("AUFTV", parsed.creator)
        assertEquals(212, parsed.durationSec)
        assertEquals(27_608L, parsed.viewCount)
        assertEquals("en", parsed.language)
        assertEquals("2026-12-30", parsed.publishedAtIso)
    }

    @Test
    fun `progressive mp4 does not require a separate audio leg`() {
        val parsed = YoutubePlayerPolicy.parse(
            """
            {"playabilityStatus":{"status":"OK"},"videoDetails":{"title":"Clip"},
             "streamingData":{"formats":[
               {"mimeType":"video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"","width":640,"height":360,"url":"https://video.test/progressive"}
             ]}}
            """.trimIndent(),
        )
        assertEquals("https://video.test/progressive", parsed.videoUrl)
        assertNull(parsed.audioUrl)
    }

    @Test
    fun `bot wall and cipher-only responses fail clearly instead of staging bad cards`() {
        val bot = assertIOException("""{"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"Sign in to confirm you’re not a bot"}}""")
        assertTrue(bot.message.orEmpty().contains("not a bot"))
        val cipher = assertIOException(
            """{"playabilityStatus":{"status":"OK"},"streamingData":{"adaptiveFormats":[
                {"mimeType":"video/mp4; codecs=\"avc1\"","width":1280,"height":720,"signatureCipher":"encrypted"}
            ]}}""",
        )
        assertTrue(cipher.message.orEmpty().contains("H.264"))
    }

    private fun assertIOException(body: String): IOException = try {
        YoutubePlayerPolicy.parse(body)
        fail("Expected IOException")
        throw AssertionError("unreachable")
    } catch (error: IOException) {
        error
    }
}
