package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class RedditMenuPairingTest {

    private fun menuTopic(query: String, menuItem: String = query) =
        RedditDiscoveryPolicy.MenuTopic(
            query = query,
            menuItem = menuItem,
            category = "Nature_&_Wildlife",
            subcategory = "wildlife",
            weight = 0.8,
        )

    private fun menuSub(sub: String) =
        RedditDiscoveryPolicy.MenuSubreddit(
            targetSubreddit = sub,
            label = sub,
            weight = 0.9,
        )

    @Test
    fun `menu with r videos and nature generates paired plus standalone slots`() {
        val plan = RedditDiscoveryPolicy.planMenuPairing(
            menuSubreddits = listOf(menuSub("r/videos")),
            menuTopics = listOf(menuTopic("nature")),
            maxPaired = 2,
            maxStandaloneSubreddits = 1,
            maxStandaloneTopics = 1,
            random = Random(1),
        )
        assertTrue(plan.paired.isNotEmpty())
        for (paired in plan.paired) {
            assertEquals(RedditDiscoveryPolicy.SLOT_MENU_PAIRED, paired.slotKind)
            assertEquals("nature", paired.text)
            assertEquals("r/videos", paired.targetSubreddit)
            assertEquals(QueryMixPolicy.REASON_MENU, paired.reason)
        }
        assertEquals(1, plan.standaloneSubreddits.size)
        val subSlot = plan.standaloneSubreddits.single()
        assertEquals(RedditDiscoveryPolicy.SLOT_MENU_SUBREDDIT, subSlot.slotKind)
        assertEquals("r/videos", subSlot.targetSubreddit)
        assertEquals("r/videos", subSlot.text)
        assertEquals(1, plan.standaloneTopics.size)
        val topicSlot = plan.standaloneTopics.single()
        assertEquals(RedditDiscoveryPolicy.SLOT_MENU_TOPIC, topicSlot.slotKind)
        assertEquals("nature", topicSlot.text)
        assertTrue(plan.all.all { it.text.isNotBlank() })
        // Bounded mix: paired slots never flood.
        assertTrue(plan.paired.size <= 2)
    }

    @Test
    fun `menu pairing preserves full multi-word queries`() {
        val plan = RedditDiscoveryPolicy.planMenuPairing(
            menuSubreddits = listOf(menuSub("r/videos"), menuSub("r/documentaries")),
            menuTopics = listOf(
                menuTopic("nature documentary"),
                menuTopic("wildlife encounter behind the scenes"),
            ),
            maxPaired = 2,
            maxStandaloneSubreddits = 1,
            maxStandaloneTopics = 1,
            random = Random(3),
        )
        val allTexts = plan.all.map { it.text }
        assertTrue(allTexts.any { it == "nature documentary" || it == "wildlife encounter behind the scenes" })
        assertFalse(allTexts.any { it.endsWith("documentary", ignoreCase = true) && it != "nature documentary" })
        for (paired in plan.paired) {
            assertTrue(
                paired.text == "nature documentary" ||
                    paired.text == "wildlife encounter behind the scenes",
            )
        }
        // Plan policy also preserves multi-word paired/standalone topic text.
        val mix = QueryMixPolicy.mix(
            menu = listOf(QueryMixPolicy.MenuSeed("nature documentary", 0.9, "Nature_&_Wildlife")),
            comfort = 0.2,
            formatMix = 0.5,
            count = 100,
            random = Random(5),
        ).queries
        val fetchPlan = SourceFetchPlanPolicy.plan(
            source = "REDDIT",
            quota = 30,
            queries = mix,
            random = Random(7),
            menuSubreddits = listOf(menuSub("r/videos")),
            menuTopics = listOf(menuTopic("nature documentary")),
        )
        val paired = fetchPlan.queries.filter {
            it.slotKind == RedditDiscoveryPolicy.SLOT_MENU_PAIRED
        }
        assertTrue(paired.isNotEmpty())
        assertTrue(paired.all { it.text == "nature documentary" })
        assertTrue(paired.all { it.targetSubreddit == "r/videos" })
    }

    @Test
    fun `reddit plan contains paired standalone subreddit standalone topic and random slot kinds`() {
        val mix = QueryMixPolicy.mix(
            menu = listOf(
                QueryMixPolicy.MenuSeed("nature", 0.8, "Nature_&_Wildlife"),
            ),
            comfort = 0.2,
            formatMix = 0.5,
            count = 100,
            random = Random(3),
        ).queries
        val plan = SourceFetchPlanPolicy.plan(
            source = "REDDIT",
            quota = 30,
            queries = mix,
            random = Random(9),
            menuSubreddits = listOf(menuSub("r/videos")),
            menuTopics = listOf(menuTopic("nature")),
        )
        val kinds = plan.queries.map { it.slotKind }.toSet()
        assertTrue("expected MENU_PAIRED in $kinds", RedditDiscoveryPolicy.SLOT_MENU_PAIRED in kinds)
        assertTrue("expected MENU_SUBREDDIT in $kinds", RedditDiscoveryPolicy.SLOT_MENU_SUBREDDIT in kinds)
        assertTrue("expected MENU_TOPIC in $kinds", RedditDiscoveryPolicy.SLOT_MENU_TOPIC in kinds)
        assertTrue("expected RANDOM in $kinds", RedditDiscoveryPolicy.SLOT_RANDOM in kinds)
        // Unique query keys (slot kind + target + text) and bounded plan size.
        val keys = plan.queries.map {
            "${it.slotKind}|${it.targetSubreddit}|${RedditDiscoveryPolicy.queryKey(it.text)}"
        }
        assertEquals(keys.size, keys.distinct().size)
        assertTrue(plan.queries.size <= 8)
        val paired = plan.queries.first { it.slotKind == RedditDiscoveryPolicy.SLOT_MENU_PAIRED }
        assertEquals("r/videos", paired.targetSubreddit)
        assertEquals("nature", paired.text)
    }

    @Test
    fun `query token matching is stem and prefix aware and strict`() {
        assertTrue(RedditDiscoveryPolicy.matchesQuery("nature", "Nature's most amazing wildlife"))
        assertTrue(RedditDiscoveryPolicy.matchesQuery("nature", "A natural phenomenon"))
        assertTrue(RedditDiscoveryPolicy.matchesQuery("nature", "naturally occurring patterns"))
        assertTrue(RedditDiscoveryPolicy.matchesQuery("nature", "naturist beach"))
        assertFalse(RedditDiscoveryPolicy.matchesQuery("nature", "Cooking recipe tutorial"))
        assertFalse(RedditDiscoveryPolicy.matchesQuery("nature", "computer setup guide"))
        assertFalse(RedditDiscoveryPolicy.matchesQuery("", "anything"))
        assertTrue(
            RedditDiscoveryPolicy.matchesQuery(
                "nature documentary",
                "Nature documentary: the hidden forest",
            ),
        )
        assertFalse(
            RedditDiscoveryPolicy.matchesQuery(
                "nature documentary",
                "A nature film about forests",
            ),
        )
        assertTrue(
            RedditDiscoveryPolicy.matchesQuery(
                "before and after",
                "Kitchen renovation before and after",
            ),
        )
        assertFalse(
            RedditDiscoveryPolicy.matchesQuery(
                "before and after",
                "Kitchen renovation after",
            ),
        )
    }

    @Test
    fun `scoped search parser strictly rejects other subreddits and verifies title snippet relevance`() {
        val html = """
            <html><body>
            <div class="result">
              <h3><a href="https://www.reddit.com/r/videos/comments/abc123/nature_documentary/">Nature documentary: hidden forest</a></h3>
              <p>Wildlife encounters filmed over a year.</p>
            </div>
            <div class="result">
              <h3><a href="https://www.reddit.com/r/recipes/comments/def456/nature_of_cooking/">The nature of cooking</a></h3>
              <p>Chef recipe tutorial.</p>
            </div>
            <div class="result">
              <h3><a href="https://www.reddit.com/r/Videos/comments/ghi789/cooking_tips/">Cooking tips and tricks</a></h3>
              <p>Kitchen tutorial.</p>
            </div>
            </body></html>
        """.trimIndent()
        val hits = parseRedditSearchHits(html, subreddit = "videos", limit = 10)
        assertEquals(2, hits.size)
        assertTrue(hits.all { it.subreddit.equals("videos", ignoreCase = true) })
        assertFalse(hits.any { it.subreddit.equals("recipes", ignoreCase = true) })
        assertTrue(hits.any { it.postId == "abc123" })
        assertTrue(hits.any { it.postId == "ghi789" })
        val relevant = hits.filter { hit ->
            val match = RedditDiscoveryPolicy.matchQuery(
                "nature documentary",
                listOf(hit.title, hit.snippet).joinToString(" "),
            )
            match.matched
        }
        assertEquals(1, relevant.size)
        assertEquals("abc123", relevant.single().postId)
        assertTrue(relevant.single().pageUrl.contains("/r/videos/comments/abc123/"))
    }

    @Test
    fun `new embedv2 candidates include external link posts and post parser extracts external video url`() {
        val feedHtml = """
            <div data-postdata="{&quot;id&quot;:&quot;t3_ext1&quot;,&quot;nsfw&quot;:false,&quot;url&quot;:&quot;https://www.reddit.com/r/videos/comments/ext1/nature_film/&quot;,&quot;created_timestamp&quot;:1797882340662,&quot;type&quot;:&quot;multi_media&quot;,&quot;promoted&quot;:false}">
              <a data-testid="post-title">Nature documentary clip</a>
              <a data-testid="user-name">SomeUser</a>
              <faceplate-img src="https://external-preview.redd.it/thumb.jpg"></faceplate-img>
            </div>
            <div data-postdata="{&quot;id&quot;:&quot;t3_nat2&quot;,&quot;nsfw&quot;:false,&quot;url&quot;:&quot;https://www.reddit.com/r/videos/comments/nat2/wildlife/&quot;,&quot;created_timestamp&quot;:1797882340662,&quot;type&quot;:&quot;multi_media&quot;,&quot;promoted&quot;:false}">
              <a data-testid="post-title">Unrelated clip</a>
              <a data-testid="user-name">Other</a>
              <faceplate-img src="https://external-preview.redd.it/thumb2.jpg"></faceplate-img>
            </div>
        """.trimIndent()
        // Playable-only parser still rejects new-markup posts with no player.
        assertTrue(parseRedditEmbedFeed(feedHtml, "videos").isEmpty())
        val candidates = parseRedditEmbedFeedCandidates(feedHtml, "videos")
        assertEquals(2, candidates.size)
        assertTrue(candidates.any { it.title == "Nature documentary clip" })
        assertEquals(
            "https://external-preview.redd.it/thumb.jpg",
            candidates.first { it.title == "Nature documentary clip" }.thumbnailUrl,
        )

        val externalPostHtml = """
            <html><body>
            <h1 class="title">Nature documentary clip</h1>
            <a href="https://www.reddit.com/user/SomeUser/">SomeUser</a>
            <shreddit-screenview-data data="{&quot;post&quot;:{&quot;id&quot;:&quot;t3_ext1&quot;,&quot;url&quot;:&quot;https://www.youtube.com/watch?v=nij2SeF120M&quot;,&quot;type&quot;:&quot;link&quot;}}"></shreddit-screenview-data>
            </body></html>
        """.trimIndent()
        val post = parseRedditEmbedPost(externalPostHtml)
        assertNotNull(post)
        post!!
        assertEquals("", post.streamUrl)
        assertEquals("https://www.youtube.com/watch?v=nij2SeF120M", post.externalUrl)
        assertEquals("SomeUser", post.author)
        assertEquals("Nature documentary clip", post.title)
        assertEquals(
            "https://www.youtube.com/watch?v=nij2SeF120M",
            extractRedditExternalVideoUrl(externalPostHtml),
        )
    }

    @Test
    fun `circuit breaker opens once under concurrent failures and reinopens after cooldown`() {
        var now = 1_000L
        val breaker = EndpointCircuitBreaker(
            failureThreshold = 2,
            cooldownMs = 5_000L,
            clockMs = { now },
        )
        val threads = 12
        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val transitions = AtomicInteger(0)
        repeat(threads) {
            pool.submit {
                ready.countDown()
                start.await()
                if (breaker.recordFailure("http_500")) transitions.incrementAndGet()
            }
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        start.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        assertEquals(1, transitions.get())
        assertTrue(breaker.isOpen())

        // While open, no further substring transition logs.
        assertFalse(breaker.recordFailure("http_500"))
        assertFalse(breaker.recordFailure("http_500"))

        // After cooldown expiry, the next failing transition opens once again.
        now += 5_001L
        assertFalse(breaker.isOpen())
        assertTrue(breaker.recordFailure("http_500"))
        assertFalse(breaker.recordFailure("http_500"))
    }

    @Test
    fun `http status failures map to HTTP_500 not NETWORK_ERROR and limitTrimmed is always emitted`() {
        val http500 = HttpStatusException(500, "https://arctic-shift.photon-reddit.com/api/posts/search")
        assertEquals(EndpointBudgetPolicy.Outcome.HTTP_ERROR, EndpointBudgetPolicy.classifyError(http500))
        assertEquals("HTTP_500", EndpointBudgetPolicy.outcomeLabel(http500))
        assertTrue(EndpointBudgetPolicy.Outcome.HTTP_ERROR != EndpointBudgetPolicy.Outcome.NETWORK_ERROR)

        val timeout = SocketTimeoutException("read timed out")
        assertEquals(EndpointBudgetPolicy.Outcome.NETWORK_ERROR, EndpointBudgetPolicy.classifyError(timeout))
        assertEquals("NETWORK_ERROR", EndpointBudgetPolicy.outcomeLabel(timeout))
        val io = IOException("connection reset")
        assertEquals(EndpointBudgetPolicy.Outcome.NETWORK_ERROR, EndpointBudgetPolicy.classifyError(io))
        assertEquals("NETWORK_ERROR", EndpointBudgetPolicy.outcomeLabel(io))

        val summary = RedditDiscoveryPolicy.discoveredSummaryLine(
            finalCount = 30,
            asked = 90,
            slots = 36,
            arctic = 0,
            embed = 30,
            embedOutcome = "SUCCESS",
            backup = 0,
            pullpush = "-",
            yahoo = "-",
            preDedupe = 32,
            urlDupDropped = 0,
            raw = 32,
            timeKept = 32,
            nsfwDropped = 0,
            uniqueSubDropped = 0,
            excludedSubDropped = 0,
            limitTrimmed = 2,
            subReuseFallback = false,
            arcticCircuit = "OPEN",
            hideNsfw = true,
            queries = listOf("nature documentary", "wildlife encounter"),
        )
        assertTrue(summary.contains("limitTrimmed=2"))
        assertTrue(summary.contains("queries=nature documentary | wildlife encounter"))
        val defaulted = RedditDiscoveryPolicy.discoveredSummaryLine(
            finalCount = 0,
            asked = 0,
            slots = 0,
            arctic = 0,
            embed = 0,
            embedOutcome = "EMPTY",
            backup = 0,
            pullpush = "-",
            yahoo = "-",
            preDedupe = 0,
            urlDupDropped = 0,
            raw = 0,
            timeKept = 0,
            nsfwDropped = 0,
            uniqueSubDropped = 0,
            excludedSubDropped = 0,
            limitTrimmed = 0,
            subReuseFallback = false,
            arcticCircuit = "CLOSED",
            hideNsfw = false,
            queries = emptyList(),
        )
        assertTrue(defaulted.contains("limitTrimmed=0"))
    }

    @Test
    fun `menu paired items are exempt from random cap while random items stay one per subreddit`() {
        fun reddit(sub: String, id: String, query: String) = com.example.feeder.storage.FeedItem(
            id = id.hashCode().toLong(),
            pageUrl = "https://www.reddit.com/r/$sub/comments/$id/clip/",
            source = "REDDIT",
            title = "Clip $id",
            creator = "u/test",
            durationSec = 10,
            discoveryQuery = query,
        )
        val pairedItems = (1..4).map { reddit("videos", "p$it", "nature") }
        val randomItems = listOf(
            reddit("space", "r1", ""), reddit("space", "r2", ""),
            reddit("science", "r3", ""),
        )
        val selection = RedditDiscoveryPolicy.enforceUniqueResultSubreddits(
            items = pairedItems + randomItems,
            limit = 6,
            randomMode = true,
            menuItemUrls = pairedItems.mapTo(HashSet()) { it.pageUrl },
            allowSubReuseFallback = true,
        )
        assertEquals(4, selection.items.count { it.pageUrl.contains("/r/videos/") })
        assertEquals(1, selection.items.count { it.pageUrl.contains("/r/space/") })
        assertEquals(1, selection.items.count { it.pageUrl.contains("/r/science/") })
        // Random slots have no user-facing query stamped.
        assertTrue(selection.items.filter { it.pageUrl.contains("/r/space/") || it.pageUrl.contains("/r/science/") }
            .all { it.discoveryQuery.isBlank() })
        assertEquals(1, selection.duplicateSubredditDropped)
        assertNotNull(selection.items.firstOrNull { it.pageUrl.contains("/r/videos/") })
    }
}
