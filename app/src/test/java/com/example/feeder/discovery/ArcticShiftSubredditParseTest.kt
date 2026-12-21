package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArcticShiftSubredditParseTest {

    @Test
    fun `arctic shift subreddit parser accepts is_video and v redd it posts including nsfw`() {
        val body = """
            {"data":[
              {"id":"a1","subreddit":"Minecraft","permalink":"/r/Minecraft/comments/a1/parkour/",
               "title":"Parkour run","author":"bob","score":120,"over_18":false,
               "is_video":true,"created_utc":1797500000,
               "media":{"reddit_video":{"duration":18,"hls_url":"https://v.redd.it/a1/HLSPlaylist.m3u8","fallback_url":"https://v.redd.it/a1/CMAF_720.mp4"}}},
              {"id":"a2","subreddit":"Minecraft","permalink":"/r/Minecraft/comments/a2/crosspost/",
               "title":"Crosspost clip","author":"amy","score":45,"over_18":false,
               "is_video":false,"url":"https://v.redd.it/a2","created_utc":1797490000,"media":null},
              {"id":"a3","subreddit":"Minecraft","permalink":"/r/Minecraft/comments/a3/nsfw/",
               "title":"NSFW clip","author":"eve","score":99,"over_18":true,
               "is_video":true,"created_utc":1797480000,
               "media":{"reddit_video":{"duration":10,"fallback_url":"https://v.redd.it/a3/CMAF_720.mp4"}}},
              {"id":"a4","subreddit":"Minecraft","permalink":"/r/Minecraft/comments/a4/photo/",
               "title":"A screenshot","author":"cat","score":30,"over_18":false,
               "is_video":false,"url":"https://i.redd.it/a4.jpg","created_utc":1797470000,"media":null}
            ]}
        """.trimIndent()
        val items = parseArcticShiftPosts(body)
        assertEquals(3, items.size)
        assertEquals(
            listOf(
                "https://www.reddit.com/r/Minecraft/comments/a1/parkour/",
                "https://www.reddit.com/r/Minecraft/comments/a2/crosspost/",
                "https://www.reddit.com/r/Minecraft/comments/a3/nsfw/",
            ),
            items.map { it.pageUrl },
        )
        assertEquals(18, items[0].durationSec)
        assertEquals("u/bob", items[0].creator)
        assertTrue(items.all { it.source == "REDDIT" })
        assertEquals(1797470000L, oldestArcticShiftCreatedUtc(body))
    }

    @Test
    fun `pagination helper returns null for error or empty payloads`() {
        assertEquals(null, oldestArcticShiftCreatedUtc("""{"data":null,"error":"Timeout"}"""))
        assertEquals(null, oldestArcticShiftCreatedUtc("""{"data":[]}"""))
        assertNotNull(oldestArcticShiftCreatedUtc("""{"data":[{"created_utc":5}]}"""))
    }
}
