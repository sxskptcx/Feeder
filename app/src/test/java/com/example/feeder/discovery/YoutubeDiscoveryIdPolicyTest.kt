package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class YoutubeDiscoveryIdPolicyTest {

    @Test
    fun `extracts watch shorts embed live and short links with query parameters`() {
        val html = """
            <a href="https://www.youtube.com/watch?app=desktop&v=AAAAAAAAAAA&list=PL1">watch</a>
            <a href="https://www.youtube.com/shorts/BBBBBBBBBBB?t=3">short</a>
            <a href="https://www.youtube.com/embed/CCCCCCCCCCC?rel=0">embed</a>
            <a href="https://www.youtube.com/live/DDDDDDDDDDD?feature=share">live</a>
            <a href="https://youtu.be/EEEEEEEEEEE?si=share">short link</a>
        """.trimIndent()
        assertEquals(
            listOf("AAAAAAAAAAA", "EEEEEEEEEEE", "BBBBBBBBBBB", "CCCCCCCCCCC", "DDDDDDDDDDD"),
            extractYouTubeVideoIds(html, limit = 10),
        )
    }

    @Test
    fun `does not truncate long ids or accept unrelated v substrings`() {
        val html = """
            <a href="https://www.youtube.com/watch?v=AAAAAAAAAAAA">too long</a>
            <a href="https://www.youtube.com/watch?rv=BBBBBBBBBBB">not v</a>
            {"videoId":"CCCCCCCCCCCC"}
        """.trimIndent()
        assertFalse(extractYouTubeVideoIds(html).isNotEmpty())
    }
}
