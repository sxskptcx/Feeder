package com.example.feeder.feed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloaderPolicyTest {

    @Test
    fun `youtube links also use cobalt`() {
        assertEquals(
            "https://cobalt.tools/?u=https%3A%2F%2Fwww.youtube.com%2Fwatch%3Fv%3Daqz-KE-bpKQ",
            DownloaderPolicy.downloaderUrl(
                "https://www.youtube.com/watch?v=aqz-KE-bpKQ",
                "YOUTUBE",
            ),
        )
        assertEquals(
            "https://cobalt.tools/?u=https%3A%2F%2Fyoutu.be%2Faqz-KE-bpKQ",
            DownloaderPolicy.downloaderUrl("https://youtu.be/aqz-KE-bpKQ", "youtube"),
        )
    }

    @Test
    fun `savefrom is never used`() {
        val url = DownloaderPolicy.downloaderUrl(
            "https://www.youtube.com/@somechannel",
            "YOUTUBE",
        )
        assertTrue(url.startsWith("https://cobalt.tools/?u="))
        assertTrue(!url.contains("savefrom") && !url.contains("ssyoutube"))
    }

    @Test
    fun `other platforms use cobalt with the encoded link`() {
        val pageUrl = "https://x.com/SpaceX/status/2104595426099728734"
        val url = DownloaderPolicy.downloaderUrl(pageUrl, "X")
        assertTrue(url.startsWith("https://cobalt.tools/?u="))
        assertEquals(
            "https://cobalt.tools/?u=https%3A%2F%2Fx.com%2FSpaceX%2Fstatus%2F2104595426099728734",
            url,
        )
    }

    @Test
    fun `every supported platform gets a downloader`() {
        val link = "https://example.com/video"
        for (source in listOf("REDDIT", "INSTAGRAM", "TIKTOK", "X", "UNKNOWN")) {
            val url = DownloaderPolicy.downloaderUrl(link, source)
            assertTrue("$source -> $url", url.startsWith("https://cobalt.tools/?u="))
        }
    }

    @Test
    fun `blank link opens the downloader home page`() {
        assertEquals(DownloaderPolicy.COBALT_BASE, DownloaderPolicy.downloaderUrl("   ", "X"))
    }

    @Test
    fun `query encoding never emits a plus for spaces`() {
        assertEquals(
            "a%20b%2Bc%2F%C3%BC",
            DownloaderPolicy.encode("a b+c/ü"),
        )
    }
}
