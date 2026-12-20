package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InstagramBacklogPolicyTest {

    @Test
    fun mergeKeepsFreshFirstDedupesByCanonicalReelAndTvUrlAndDropsPhotos() {
        val existing = listOf(
            "https://www.instagram.com/reel/OldOne12345/",
            "https://www.instagram.com/p/PhotoOnly123/",
            "https://www.instagram.com/tv/TvPost12345/",
        )
        val incoming = listOf(
            "https://www.instagram.com/reel/NewOne12345",
            "https://www.instagram.com/reel/OldOne12345/",
            "https://www.instagram.com/p/AnotherPhoto/",
            "not a url",
        )
        val merged = InstagramBacklogPolicy.merge(existing, incoming, cap = 10)
        assertEquals(
            listOf(
                "https://www.instagram.com/reel/NewOne12345/",
                "https://www.instagram.com/reel/OldOne12345/",
                "https://www.instagram.com/p/AnotherPhoto/",
                "https://www.instagram.com/p/PhotoOnly123/",
                "https://www.instagram.com/tv/TvPost12345/",
            ),
            merged,
        )
    }

    @Test
    fun capIsEnforcedAndZeroCapEmpties() {
        val urls = (1..10).map { "https://www.instagram.com/reel/Code$it/" }
        assertEquals(4, InstagramBacklogPolicy.merge(emptyList(), urls, cap = 4).size)
        assertEquals(emptyList<String>(), InstagramBacklogPolicy.merge(urls, urls, cap = 0))
        assertEquals(
            "https://www.instagram.com/p/abc/",
            InstagramBacklogPolicy.canonical("https://www.instagram.com/p/abc/"),
        )
        assertNull(InstagramBacklogPolicy.canonical("https://example.com/not-instagram"))
    }
}
