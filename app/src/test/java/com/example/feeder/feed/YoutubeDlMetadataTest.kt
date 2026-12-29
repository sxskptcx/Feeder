package com.example.feeder.feed

import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YoutubeDlMetadataTest {

    @Test
    fun `parses channel followers chapters filtering and cap`() {
        val chapters = buildString {
            append("[{\"title\":\"Intro\"},{\"title\":\"Sponsor\"},")
            append("{\"title\":\"What is Rust?\"},{\"title\":\"Borrow Checker\"},")
            append("{\"title\":\"borrow checker\"},{\"title\":\"Ownership\"},")
            append("{\"title\":\"Lifetimes\"},{\"title\":\"Cargo\"},")
            append("{\"title\":\"Async\"},{\"title\":\"Traits\"},")
            append("{\"title\":\"Macros\"},{\"title\":\"Thanks for watching\"},")
            append("{\"title\":\"Outro\"},{\"title\":\"Conclusion\"}]")
        }
        val json = """
            {
              "channel_follower_count": 3100000,
              "language": null,
              "chapters": $chapters,
              "automatic_captions": {
                "cs": [{"ext":"vtt","url":"https://example.com/cs?fmt=vtt"}],
                "en-orig": [
                  {"ext":"vtt","url":"https://example.com/en?fmt=vtt"},
                  {"ext":"json3","url":"https://example.com/en.json3"}
                ]
              }
            }
        """.trimIndent()
        val meta = YoutubeDlMetadataParser.parse(json)
        assertEquals(3_100_000L, meta.creatorSubscribers)
        assertEquals("en", meta.language)
        assertEquals(8, meta.chapters.size)
        assertEquals(
            listOf(
                "What is Rust?", "Borrow Checker", "Ownership", "Lifetimes",
                "Cargo", "Async", "Traits", "Macros",
            ),
            meta.chapters,
        )
        assertEquals("https://example.com/en.json3", meta.captionUrl)
        assertEquals("en", meta.captionLanguage)
        assertEquals("automatic_captions", meta.captionSource)
    }

    @Test
    fun `subtitle tracks win over automatic captions and non-json3 urls convert to json3`() {
        val json = """
            {
              "language": "en",
              "subtitles": {
                "en": [{"ext":"vtt","url":"https://example.com/uploaded?lang=en&fmt=vtt"}]
              },
              "automatic_captions": {
                "en-orig": [{"ext":"json3","url":"https://example.com/auto.json3"}]
              }
            }
        """.trimIndent()
        val meta = YoutubeDlMetadataParser.parse(json)
        assertTrue(meta.captionSource == "subtitles")
        assertEquals("https://example.com/uploaded?lang=en&fmt=json3", meta.captionUrl)
        assertEquals("en", meta.captionLanguage)
    }

    @Test
    fun `missing or null captions produce empty caption url`() {
        val meta = YoutubeDlMetadataParser.parse(
            """{"title":"No captions","channel_follower_count":null}""",
        )
        assertEquals(0L, meta.creatorSubscribers)
        assertEquals("", meta.captionUrl)
        assertTrue(meta.chapters.isEmpty())
        assertTrue(meta.language.isEmpty())
    }

    @Test
    fun `json3 parsing removes rolling duplicates music tags timestamps speaker artifacts and greetings`() {
        val json3 = """
            {
              "events": [
                {"tStartMs":0,"segs":[{"utf8":"[Music]"}]},
                {"tStartMs":100,"segs":[{"utf8":"Welcome back to the channel! Today we're looking at "}]},
                {"tStartMs":200,"segs":[{"utf8":"Borrow checker rules"}]},
                {"tStartMs":300,"segs":[{"utf8":"Borrow checker rules"}]},
                {"tStartMs":400,"segs":[{"utf8":"Borrow checker rules completely"}]},
                {"tStartMs":500,"segs":[{"utf8":"[Applause] 12:34 >> ownership and lifetimes"}]},
                {"tStartMs":600,"segs":[{"utf8":"- Cargo builds crates"}]}
              ]
            }
        """.trimIndent()
        val snippet = YoutubeDlMetadataParser.parseJson3Snippet(json3)
        assertFalse(snippet.contains("[Music]"))
        assertFalse(snippet.contains("[Applause]"))
        assertFalse(snippet.contains("12:34"))
        assertFalse(snippet.contains(">>"))
        assertFalse(snippet.contains("Welcome back", ignoreCase = true))
        assertEquals(1, Regex("Borrow checker rules").findAll(snippet).count())
        assertTrue(snippet.contains("completely"))
        assertTrue(snippet.contains("ownership and lifetimes"))
        assertTrue(snippet.contains("Cargo builds crates"))
        assertFalse(snippet.contains("  "))
    }

    @Test
    fun `caption fetch soft-fails on timeout missing or malformed json`() {
        assertEquals(
            "",
            CaptionSnippetPolicy.fetch(
                url = "https://example.com/captions",
                fetchRaw = { _, _ -> throw SocketTimeoutException("timeout") },
            ),
        )
        assertEquals(
            "",
            CaptionSnippetPolicy.fetch(
                url = "https://example.com/captions",
                fetchRaw = { _, _ -> null },
            ),
        )
        assertEquals(
            "",
            CaptionSnippetPolicy.fetch(
                url = "https://example.com/captions",
                fetchRaw = { _, _ -> "not json" },
            ),
        )
        val ok = CaptionSnippetPolicy.fetch(
            url = "https://example.com/captions",
            fetchRaw = { _, _ ->
                """{"events":[{"segs":[{"utf8":"Rust ownership explained"}]}]}"""
            },
        )
        assertEquals("Rust ownership explained", ok)
    }
}
