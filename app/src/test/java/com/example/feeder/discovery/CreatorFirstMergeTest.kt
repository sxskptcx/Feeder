package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.TimeRange
import org.junit.Assert.assertEquals
import org.junit.Test

class CreatorFirstMergeTest {
    private fun item(url: String, label: String, query: String) = FeedItem(
        id = 0L,
        pageUrl = url,
        source = "YOUTUBE",
        title = "t",
        creator = "",
        durationSec = 0,
        sourceLabel = label,
        discoveryQuery = query,
    )

    @Test
    fun `creator provenance survives dedupe against generic query items`() {
        val creator = item("https://www.youtube.com/watch?v=abc12345678", "@FiFqoYT · Clash Royale", "@FiFqoYT")
        val generic = item("https://www.youtube.com/watch?v=abc12345678", "", "clash royale gameplay")
        val merged = creatorFirstRawItems(listOf(creator), listOf(generic))
        assertEquals(2, merged.size)
        assertEquals("@FiFqoYT · Clash Royale", merged.first().sourceLabel)
        val seen = HashSet<String>()
        val kept = merged.filter { seen.add(it.pageUrl) }
        assertEquals(1, kept.size)
        assertEquals("@FiFqoYT · Clash Royale", kept.single().sourceLabel)
    }

    @Test
    fun `youtube medium long mapping is live-probe verified`() {
        val year = SourceFetchPlanPolicy.youtubeUploadDateToken(TimeRange.YEAR)
        assertEquals("EgIIBQ==", year)
        assertEquals("EgYIBRABGAM=", SourceFetchPlanPolicy.youtubeSearchFilterParams(year, "medium"))
        assertEquals("EgYIBRABGAI=", SourceFetchPlanPolicy.youtubeSearchFilterParams(year, "long"))
        // Keep the live-probe note honest: sort tokens are not wired.
        var root = java.io.File("").absoluteFile
        while (!java.io.File(root, "settings.gradle.kts").exists()) {
            root = root.parentFile ?: break
        }
        val source = java.io.File(root, "app/src/main/java/com/example/feeder/discovery/PlatformFetchers.kt")
        org.junit.Assert.assertTrue("source must exist at ${source.path}", source.exists())
        val text = source.readText()
        assertEquals(false, text.contains("youtubeSortToken"))
    }
}
