package com.example.feeder.discovery.engine

import com.example.feeder.storage.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TikTokEngineTest {

    private val yahooHtml = """
        <li id="resitem-1"><a href="https://rd.search.yahoo.com/x" data-referenceurl="https://www.tiktok.com/@naturek1dd/video/7708447297608142113">
        <div class="tile-title webkit-clamp2">Nature Relaxing Videos: TikTok Nature Relaxation</div>
        <div class="tile-desc">Calming forest rivers and wildlife</div>
        <img src="https://img.example/t.jpg" alt="Nature"></a></li>
        <li id="resitem-2"><a href="https://rd.search.yahoo.com/y" data-referenceurl="https://www.tiktok.com/@randomguy/video/1234567890123456789">
        <div class="tile-title">Cooking pasta recipe</div></a></li>
    """.trimIndent()

    private val bingHtml = """
        {&quot;murl&quot;:&quot;https://www.tiktok.com/@fifqo.clips/video/7712345678901234567&quot;,
         &quot;title&quot;:&quot;Fifqo Farma epic moment&quot;,&quot;description&quot;:&quot;Fifqo farma video&quot;}
    """.trimIndent()

    @Test
    fun `yahoo parser extracts real titles creators and canonical urls`() {
        val parsed = TikTokEngine.parseYahooTikTok(yahooHtml, "nature", "nature", maxItems = 8)
        assertEquals(2, parsed.size)
        val first = parsed.first()
        assertEquals("https://www.tiktok.com/@naturek1dd/video/7708447297608142113", first.pageUrl)
        assertEquals("Nature Relaxing Videos: TikTok Nature Relaxation", first.title)
        assertEquals("@naturek1dd", first.creator)
        assertTrue(first.description.contains("Calming"))
    }

    @Test
    fun `bing and tag parsers extract canonical urls`() {
        val bing = TikTokEngine.parseBingTikTok(bingHtml, "fifqo", "fifqo", maxItems = 5)
        assertEquals(1, bing.size)
        assertEquals("https://www.tiktok.com/@fifqo.clips/video/7712345678901234567", bing.single().pageUrl)
        assertEquals("Fifqo Farma epic moment", bing.single().title)
        assertEquals("@fifqo.clips", bing.single().creator)

        val tagHtml = """<a href="https://www.tiktok.com/@niusinko/video/7570386480686845206?referer=x">x</a>"""
        val tag = TikTokEngine.parseTagEmbed(tagHtml, "fifqo", "fifqo", maxItems = 5)
        assertEquals("https://www.tiktok.com/@niusinko/video/7570386480686845206", tag.single().pageUrl)
        assertEquals("TikTok #fifqo", tag.single().title)
    }

    @Test
    fun `relevance gate keeps only topic relevant tiktok metadata`() {
        val engine = TikTokEngine()
        val relevant = FeedItem(0, "https://www.tiktok.com/@a/video/1", "TIKTOK",
            "Nature Relaxing Videos: TikTok Nature Relaxation", "@a", 0)
        val unrelated = FeedItem(0, "https://www.tiktok.com/@b/video/2", "TIKTOK",
            "Cooking pasta recipe", "@b", 0)
        val descriptionOnly = FeedItem(0, "https://www.tiktok.com/@c/video/3", "TIKTOK",
            "TikTok video", "@c", 0, description = "forest nature escape")
        val fifqo = FeedItem(0, "https://www.tiktok.com/@f/video/4", "TIKTOK",
            "Fifqo Farma epic moment", "@f", 0)
        val noBoundary = FeedItem(0, "https://www.tiktok.com/@f/video/5", "TIKTOK",
            "fifqomania dance", "@f", 0)
        assertTrue(engine.isRelevant(relevant, "nature"))
        assertFalse(engine.isRelevant(unrelated, "nature"))
        assertTrue(engine.isRelevant(descriptionOnly, "nature"))
        assertTrue(engine.isRelevant(fifqo, "fifqo"))
        assertFalse(engine.isRelevant(noBoundary, "fifqo"))
    }

    @Test
    fun `tag fallback relevance requires exact single token topic and rejects generic combo`() {
        val engine = TikTokEngine()
        val tagItem = FeedItem(0, "https://www.tiktok.com/@a/video/1", "TIKTOK",
            "TikTok #fifqo", "@a", 0)
        assertTrue(engine.isRelevant(tagItem, "fifqo"))
        assertFalse(engine.isRelevant(tagItem, "nature"))
        assertFalse(engine.isRelevant(tagItem, "fifqo farma"))
    }

    @Test
    fun `canonical tiktok url strips query and differentiates videos`() {
        assertEquals(
            "https://www.tiktok.com/@user.name/video/123456789",
            TikTokEngine.canonicalTikTokUrl("https://www.tiktok.com/@user.name/video/123456789?referer_url=x&embed_source=y"),
        )
        assertEquals(
            "https://www.tiktok.com/@other/video/987654321",
            TikTokEngine.canonicalTikTokUrl("tiktok.com/@other/video/987654321"),
        )
        assertEquals(null, TikTokEngine.canonicalTikTokUrl("https://tiktok.com/tag/nature"))
    }

    @Test
    fun `metadata-less tiktok urls are dropped instead of query-placeholder cards`() {
        val html = """<li><a data-referenceurl="https://www.tiktok.com/@random/video/1234567890123456789">x</a></li>"""
        val parsed = TikTokEngine.parseYahooTikTok(html, "nature", "nature", maxItems = 8)
        assertTrue(parsed.isEmpty())
        val bing = TikTokEngine.parseBingTikTok(
            """{"url":"https://www.tiktok.com/@random/video/1234567890123456789"}""",
            "nature", "nature", maxItems = 8,
        )
        assertTrue(bing.isEmpty())
    }

    @Test
    fun `alternate markup and json-ld metadata fallback still extracts real titles`() {
        val yahooAlt = """
            <div class="result">
              <a href="https://video.search.yahoo.com/rv?u=https%3A%2F%2Fwww.tiktok.com%2F%40ko.sice%2Fvideo%2F7111222333444555666">x</a>
              <a data-url="https://www.tiktok.com/@altcreator/video/7000111222333444555">watch</a>
              <script type="application/ld+json">{"@type":"VideoObject","name":"Ko\u0161ice street walk","description":"Old town"}</script>
            </div>
        """.trimIndent()
        val parsed = TikTokEngine.parseYahooTikTok(yahooAlt, "košice", "košice", maxItems = 5)
        assertEquals(1, parsed.size)
        assertEquals("https://www.tiktok.com/@altcreator/video/7000111222333444555", parsed.single().pageUrl)
        assertEquals("Košice street walk", parsed.single().title)
        assertEquals("@altcreator", parsed.single().creator)
        assertEquals("Old town", parsed.single().description)

        val bingAlt = """
            <div class="b_result">
              <h2>Priroda planinski video</h2>
              <a href="https://www.tiktok.com/@priroda.clips/video/7999888777666555444">watch</a>
            </div>
        """.trimIndent()
        val bing = TikTokEngine.parseBingTikTok(bingAlt, "priroda", "priroda", maxItems = 5)
        assertEquals(1, bing.size)
        assertEquals("Priroda planinski video", bing.single().title)
        assertEquals("https://www.tiktok.com/@priroda.clips/video/7999888777666555444", bing.single().pageUrl)
    }

    @Test
    fun `fabricated legacy placeholder titles stay rejected and metadata-less urls drop`() {
        val engine = TikTokEngine()
        val legacy = FeedItem(
            0, "https://www.tiktok.com/@a/video/1", "TIKTOK",
            "TikTok: nature", "@a", 0,
        )
        assertFalse(engine.isRelevant(legacy, "nature"))
        val jsonOnly = """{"url":"https://www.tiktok.com/@x/video/1234567890123456789","caption":""}"""
        assertTrue(TikTokEngine.parseYahooTikTok(jsonOnly, "nature", "nature", 8).isEmpty())
        assertTrue(TikTokEngine.parseBingTikTok(jsonOnly, "nature", "nature", 8).isEmpty())
        val placeholderJson = """{"url":"https://www.tiktok.com/@x/video/1234567890123456789","title":"TikTok: nature"}"""
        assertTrue(TikTokEngine.parseYahooTikTok(placeholderJson, "nature", "nature", 8).isEmpty())
    }

    @Test
    fun `tag embed slug guard allows only single alphanumeric token labels`() {
        assertEquals("fifqo", TikTokEngine.tagEmbedSlug("FiFqo"))
        assertEquals("nature", TikTokEngine.tagEmbedSlug(" nature "))
        assertEquals("košice", TikTokEngine.tagEmbedSlug("košice"))
        assertEquals(null, TikTokEngine.tagEmbedSlug("fifqo farma"))
        assertEquals(null, TikTokEngine.tagEmbedSlug("nature!"))
        assertEquals(null, TikTokEngine.tagEmbedSlug(""))
    }

    @Test
    fun `non english topics match unicode metadata with word boundaries`() {
        val engine = TikTokEngine()
        val kosice = FeedItem(
            0, "https://www.tiktok.com/@a/video/1", "TIKTOK",
            "Košice street walk", "@a", 0,
        )
        val priroda = FeedItem(
            0, "https://www.tiktok.com/@b/video/2", "TIKTOK",
            "Priroda planine", "@b", 0,
        )
        val partial = FeedItem(
            0, "https://www.tiktok.com/@c/video/3", "TIKTOK",
            "prirodnastvar", "@c", 0,
        )
        assertTrue(engine.isRelevant(kosice, "košice"))
        assertTrue(engine.isRelevant(priroda, "priroda"))
        assertFalse(engine.isRelevant(partial, "priroda"))
        assertFalse(engine.isRelevant(kosice, "priroda"))
    }

}
