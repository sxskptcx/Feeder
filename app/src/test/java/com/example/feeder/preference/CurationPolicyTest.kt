package com.example.feeder.preference

import com.example.feeder.ai.CandidateVectorSource
import com.example.feeder.ai.SemanticIndex
import com.example.feeder.ai.SemanticInterest
import com.example.feeder.ai.SemanticProfilePolicy
import com.example.feeder.menu.MenuPolicy
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class CurationPolicyTest {

    private fun item(
        id: Long = 1,
        source: String = "YOUTUBE",
        title: String = "video $id",
        creator: String = "creator",
        durationSec: Int = 300,
        viewCount: Long = 50_000,
    ): FeedItem = FeedItem(
        id = id,
        pageUrl = "https://example.com/$source/$id",
        source = source,
        title = title,
        creator = creator,
        durationSec = durationSec,
        viewCount = viewCount,
    )

    private fun menuTopic(name: String, weight: Double = 0.5): StoredMenuItem =
        StoredMenuItem(
            id = name,
            topic = name,
            weight = weight,
            source = "AI",
            eatCount = 1,
            lastEaten = 0,
        )

    private fun context(
        items: List<StoredMenuItem> = emptyList(),
        comfort: Double = 0.6,
        format: Double = 0.4,
    ): CurationContext = CurationContext(items, comfort, format)

    // ------------------------------------------------------------------
    // Scoring
    // ------------------------------------------------------------------

    @Test
    fun `empty menu yields no topic match but a valid score`() {
        val breakdown = CurationPolicy.score(
            item(title = "rain world speedrun"),
            context(),
            Random(1),
        )
        assertEquals(0.0, breakdown.topicMatch, 0.0)
        assertTrue(breakdown.matchedTopics.isEmpty())
        assertTrue(breakdown.score in 0.0..1.0)
        assertTrue(breakdown.exploration in 0.0..1.0)
    }

    @Test
    fun `menu match is reported with the matched topic`() {
        val breakdown = CurationPolicy.score(
            item(title = "Rain World speedrun part 12"),
            context(listOf(menuTopic("rain world", 0.5))),
            Random(1),
        )
        assertTrue(breakdown.topicMatch > 0.0)
        assertEquals(listOf("rain world"), breakdown.matchedTopics)
        assertTrue(breakdown.reasons().any { it.contains("rain world") })
    }

    @Test
    fun `phrase matches outweigh single words of the same weight`() {
        val menu = listOf(menuTopic("rain world", 0.3), menuTopic("speedrun", 0.3))
        val phrase = CurationPolicy.score(item(title = "rain world tutorial"), context(menu), Random(2))
        val single = CurationPolicy.score(item(title = "speedrun tutorial"), context(menu), Random(2))
        assertTrue(phrase.topicMatch > single.topicMatch)
    }

    @Test
    fun `token boundaries avoid false menu matches`() {
        val breakdown = CurationPolicy.score(
            item(title = "concatenate strings", creator = "category theory"),
            context(listOf(menuTopic("cat", 1.0))),
            Random(1),
        )
        assertEquals(0.0, breakdown.topicMatch, 0.0)
    }

    @Test
    fun `comfort dial raises the topic weight`() {
        val candidate = item(title = "rain world speedrun")
        val menu = listOf(menuTopic("rain world", 0.5))
        val chef = CurationPolicy.score(candidate, context(menu, comfort = 0.0, format = 0.5), Random(7))
        val comfort = CurationPolicy.score(candidate, context(menu, comfort = 1.0, format = 0.5), Random(7))
        // Same seed => same exploration draw and format fit, only weights differ.
        assertTrue(comfort.score > chef.score)
    }

    @Test
    fun `chef dial gives gems more weight than comfort dial`() {
        val gem = item(viewCount = 500)
        val chef = CurationPolicy.score(gem, context(comfort = 0.0, format = 0.5), Random(7))
        val comfort = CurationPolicy.score(gem, context(comfort = 1.0, format = 0.5), Random(7))
        assertTrue(chef.score > comfort.score)
    }

    @Test
    fun `format dial prefers the matching duration`() {
        val short = item(id = 1, durationSec = 30)
        val long = item(id = 2, durationSec = 1800)
        val reels = context(format = 0.0)
        val docs = context(format = 1.0)

        assertEquals(1.0, CurationPolicy.score(short, reels, Random(3)).formatFit, 0.001)
        assertEquals(1.0, CurationPolicy.score(long, docs, Random(3)).formatFit, 0.001)
        assertTrue(
            CurationPolicy.score(short, reels, Random(3)).formatFit >
                CurationPolicy.score(long, reels, Random(3)).formatFit,
        )
        assertTrue(
            CurationPolicy.score(long, docs, Random(3)).formatFit >
                CurationPolicy.score(short, docs, Random(3)).formatFit,
        )
    }

    @Test
    fun `unknown and hostile durations are neutral and never short`() {
        assertEquals(CurationPolicy.NEUTRAL_FORMAT_FIT, CurationPolicy.formatFit(0, 0.5), 0.0)
        assertEquals(CurationPolicy.NEUTRAL_FORMAT_FIT, CurationPolicy.formatFit(-10, 0.5), 0.0)
        assertEquals(CurationPolicy.NEUTRAL_FORMAT_FIT, CurationPolicy.formatFit(Int.MIN_VALUE, 0.5), 0.0)
        assertFalse(CurationPolicy.isShortClip(item(durationSec = 0)))
        assertTrue(CurationPolicy.isShortClip(item(durationSec = 60)))
        assertFalse(CurationPolicy.isShortClip(item(durationSec = 61)))
        assertFalse(CurationPolicy.isShortClip(item(durationSec = -30)))
    }

    @Test
    fun `format target is monotonic bounded and hostile-safe`() {
        val values = listOf(0.0, 0.25, 0.5, 0.75, 1.0).map(CurationPolicy::formatTargetSec)
        assertEquals(CurationPolicy.SHORT_TARGET_SEC, values.first(), 1e-9)
        assertEquals(CurationPolicy.LONG_TARGET_SEC, values.last(), 1e-9)
        values.zipWithNext().forEach { (a, b) -> assertTrue("$a !< $b", b > a) }
        // NaN/Infinity fall back to the default dial instead of poisoning math.
        assertEquals(
            CurationPolicy.formatTargetSec(MenuPolicy.DEFAULT_FORMAT_MIX),
            CurationPolicy.formatTargetSec(Double.NaN),
            1e-9,
        )
        assertEquals(
            CurationPolicy.formatTargetSec(MenuPolicy.DEFAULT_FORMAT_MIX),
            CurationPolicy.formatTargetSec(Double.POSITIVE_INFINITY),
            1e-9,
        )
        // Out-of-range dials clamp.
        assertEquals(CurationPolicy.SHORT_TARGET_SEC, CurationPolicy.formatTargetSec(-3.0), 1e-9)
        assertEquals(CurationPolicy.LONG_TARGET_SEC, CurationPolicy.formatTargetSec(3.0), 1e-9)
    }

    @Test
    fun `gem closeness boundaries`() {
        assertEquals(0.0, CurationPolicy.gemCloseness(0), 0.0)
        assertEquals(0.0, CurationPolicy.gemCloseness(-5), 0.0)
        assertEquals(1.0, CurationPolicy.gemCloseness(1), 0.0)
        assertEquals(1.0, CurationPolicy.gemCloseness(1_000), 0.0)
        assertEquals(0.5, CurationPolicy.gemCloseness(3_000), 0.0)
        assertEquals(0.0, CurationPolicy.gemCloseness(5_000), 0.0)
        assertEquals(0.0, CurationPolicy.gemCloseness(Long.MAX_VALUE), 0.0)
    }

    @Test
    fun `hidden gem boosts a relevant item over a popular one`() {
        val menu = listOf(menuTopic("rain world", 0.6))
        val gem = item(id = 1, title = "rain world speedrun", viewCount = 420)
        val popular = item(id = 2, title = "rain world speedrun", viewCount = 2_000_000)
        val gemBreakdown = CurationPolicy.score(gem, context(menu), Random(5))
        val popularBreakdown = CurationPolicy.score(popular, context(menu), Random(5))
        assertTrue(gemBreakdown.hiddenGem > 0.0)
        assertEquals(0.0, popularBreakdown.hiddenGem, 0.0)
        assertTrue(gemBreakdown.score > popularBreakdown.score)
    }

    @Test
    fun `popularity dial prefers popular videos at the high end and niche at the low end`() {
        val niche = item(id = 1, title = "same title", viewCount = 800)
        val popular = item(id = 2, title = "same title", viewCount = 2_000_000)
        val nicheContext = CurationContext(popularityMix = 0.0)
        val popularContext = CurationContext(popularityMix = 1.0)

        val nicheScore = CurationPolicy.score(niche, nicheContext, Random(5)).score
        val popularInNiche = CurationPolicy.score(popular, nicheContext, Random(5)).score
        assertTrue(nicheScore > popularInNiche)

        val popularScore = CurationPolicy.score(popular, popularContext, Random(5)).score
        val nicheInPopular = CurationPolicy.score(niche, popularContext, Random(5)).score
        assertTrue(popularScore > nicheInPopular)
    }

    @Test
    fun `popularity fit is neutral for unknown counts and symmetric around the dial`() {
        assertEquals(
            CurationPolicy.NEUTRAL_POPULARITY_FIT,
            CurationPolicy.popularityFit(0, 1.0),
            0.0,
        )
        assertEquals(
            CurationPolicy.popularityFit(50_000, 0.0) + CurationPolicy.popularityFit(50_000, 1.0),
            1.0,
            1e-9,
        )
        assertEquals(
            0.5,
            CurationPolicy.popularityFit(50_000, 0.5),
            1e-9,
        )
    }

    @Test
    fun `context from profile sanitizes popularity dial`() {
        val sanitized = CurationContext.of(
            StoredUserProfile(popularityMix = Double.NaN),
        )
        assertEquals(
            MenuPolicy.DEFAULT_POPULARITY_MIX,
            sanitized.popularityMix,
            0.0,
        )
        val high = CurationContext.of(StoredUserProfile(popularityMix = 9.0))
        assertEquals(1.0, high.popularityMix, 0.0)
    }

    @Test
    fun `unknown view count is never called a hidden gem`() {
        val breakdown = CurationPolicy.score(
            item(title = "rain world speedrun", viewCount = 0),
            context(listOf(menuTopic("rain world", 0.6))),
            Random(5),
        )
        assertEquals(0.0, breakdown.hiddenGem, 0.0)
    }

    @Test
    fun `score stays bounded with hostile inputs`() {
        val hostile = item(
            title = "x".repeat(100_000),
            creator = "y".repeat(10_000),
            durationSec = Int.MAX_VALUE,
            viewCount = Long.MAX_VALUE,
        )
        val hostileContext = CurationContext(
            menuItems = listOf(
                StoredMenuItem(id = "1", topic = "x", weight = Double.NaN),
                StoredMenuItem(id = "2", topic = "", weight = -1.0),
                StoredMenuItem(id = "3", topic = "x".repeat(1_000), weight = 2.0),
            ),
            comfortMix = Double.NaN,
            formatMix = Double.POSITIVE_INFINITY,
        )
        val breakdown = CurationPolicy.score(hostile, hostileContext, Random(2))
        assertTrue(breakdown.score.isFinite() && breakdown.score in 0.0..1.0)
        assertTrue(breakdown.topicMatch.isFinite() && breakdown.topicMatch in 0.0..1.0)
        assertTrue(breakdown.formatFit.isFinite() && breakdown.formatFit in 0.0..1.0)
        assertTrue(breakdown.hiddenGem in 0.0..1.0)

        val negative = CurationPolicy.score(
            item(durationSec = -100, viewCount = -1),
            context(comfort = -2.0, format = 7.0),
            Random(2),
        )
        assertTrue(negative.score in 0.0..1.0)

        assertTrue(breakdown.reasons().isNotEmpty())
        assertTrue(breakdown.reasons().all { it.isNotBlank() })
        assertTrue(breakdown.compactLine().isNotBlank())
    }

    @Test
    fun `context from profile sanitizes dials`() {
        assertEquals(CurationContext(), CurationContext.of(null))
        val sanitized = CurationContext.of(
            StoredUserProfile(comfortMix = Double.NaN, formatMix = 9.0),
        )
        assertEquals(MenuPolicy.DEFAULT_COMFORT_MIX, sanitized.comfortMix, 0.0)
        assertEquals(1.0, sanitized.formatMix, 0.0)
    }

    @Test
    fun `percent handles non-finite and out of range values`() {
        assertEquals(0, CurationPolicy.percent(Double.NaN))
        assertEquals(0, CurationPolicy.percent(Double.POSITIVE_INFINITY))
        assertEquals(100, CurationPolicy.percent(2.0))
        assertEquals(0, CurationPolicy.percent(-1.0))
        assertEquals(50, CurationPolicy.percent(0.5))
    }

    // ------------------------------------------------------------------
    // Ordering
    // ------------------------------------------------------------------

    @Test
    fun `curate returns every item exactly once`() {
        val items = (0 until 30).map {
            item(
                id = it.toLong(),
                source = listOf("YOUTUBE", "REDDIT", "X")[it % 3],
                durationSec = 15 + it * 30,
            )
        }
        val ordered = CurationPolicy.curate(items, context(), Random(11))
        assertEquals(items.size, ordered.size)
        assertEquals(items.map { it.pageUrl }.toSet(), ordered.map { it.item.pageUrl }.toSet())
    }

    @Test
    fun `curate is deterministic per seed and varies across seeds`() {
        val items = (0 until 20).map { item(id = it.toLong(), durationSec = 60 + it * 20) }
        fun order(seed: Int) = CurationPolicy.curate(items, context(), Random(seed))
            .map { it.item.pageUrl }

        assertEquals(order(42), order(42))
        val variants = (0 until 5).map(::order)
        assertTrue("every seed produced the same order", variants.any { it != order(42) })
    }

    @Test
    fun `curate breaks short runs with a longer item`() {
        val shorts = (0 until 4).map { item(id = it.toLong(), durationSec = 30) }
        val long = item(id = 99, durationSec = 1800)
        val ordered = CurationPolicy.curate(shorts + long, context(format = 0.0), Random(3))
        assertEquals(5, ordered.size)
        val longIndex = ordered.indexOfFirst { it.item.id == 99L }
        assertTrue("long item appeared at $longIndex, expected within the first 4", longIndex in 0..3)
    }

    @Test
    fun `curate keeps source runs bounded while alternatives exist`() {
        val items = buildList {
            repeat(4) { add(item(id = it.toLong(), source = "YOUTUBE")) }
            repeat(2) { add(item(id = 10L + it, source = "X")) }
            repeat(2) { add(item(id = 20L + it, source = "REDDIT")) }
        }
        repeat(20) { seed ->
            val ordered = CurationPolicy.curate(items, context(), Random(seed))
            var run = 1
            for (i in 1 until ordered.size) {
                if (ordered[i].item.source == ordered[i - 1].item.source) {
                    run++
                    if (run >= 3) {
                        val source = ordered[i].item.source
                        assertTrue(
                            "seed=$seed ran 3x $source while alternatives remained",
                            ordered.drop(i).all { it.item.source == source },
                        )
                    }
                } else {
                    run = 1
                }
            }
        }
    }

    @Test
    fun `strong menu match is served first`() {
        val matched = item(id = 1, title = "rain world speedrun")
        val unmatched = item(id = 2, title = "totally unrelated")
        val ordered = CurationPolicy.curate(
            listOf(unmatched, matched),
            context(listOf(menuTopic("rain world", 1.0)), comfort = 1.0),
            Random(3),
        )
        assertEquals(matched.pageUrl, ordered.first().item.pageUrl)
    }

    @Test
    fun `format dial changes the order of the same pool`() {
        val pool = (0 until 10).map { item(id = it.toLong(), durationSec = 30) } +
            (10 until 20).map { item(id = it.toLong(), durationSec = 1800) }
        // Luck draws are identical across the two runs (same seed, same input
        // order), so only the format component can change the ranking.
        val reelsTop = CurationPolicy.curate(pool, context(format = 0.0), Random(1)).take(10)
        val docsTop = CurationPolicy.curate(pool, context(format = 1.0), Random(1)).take(10)
        assertTrue(
            reelsTop.count { it.item.durationSec == 30 } >
                docsTop.count { it.item.durationSec == 30 },
        )
        assertTrue(
            docsTop.count { it.item.durationSec == 1800 } >
                reelsTop.count { it.item.durationSec == 1800 },
        )
    }

    @Test
    fun `curate handles empty and single inputs`() {
        assertTrue(CurationPolicy.curate(emptyList(), context()).isEmpty())
        val single = item()
        val ordered = CurationPolicy.curate(listOf(single), context())
        assertEquals(1, ordered.size)
        assertEquals(single.pageUrl, ordered.first().item.pageUrl)
    }

    @Test
    fun `explanation is never blank for any breakdown`() {
        val samples = listOf(
            item(durationSec = 0, viewCount = 0),
            item(durationSec = 30, viewCount = 500),
            item(durationSec = 1800, viewCount = 5_000_000, title = "rain world"),
        )
        val ctx = context(listOf(menuTopic("rain world", 0.8)), comfort = 0.0, format = 1.0)
        samples.forEach { sample ->
            val breakdown = CurationPolicy.score(sample, ctx, Random(9))
            assertTrue(breakdown.reasons().isNotEmpty())
            assertTrue(breakdown.reasons().all { it.isNotBlank() })
            assertTrue(breakdown.compactLine().isNotBlank())
            assertTrue(breakdown.matchPercent() in 0..100)
            assertTrue(breakdown.scorePercent() in 0..100)
        }
    }

    @Test
    fun `format weight grows as the dial leaves the middle`() {
        val short = item(id = 1, durationSec = 30)
        val long = item(id = 2, durationSec = 1800)
        // At either extreme the format gap is larger than the whole
        // exploration range, so the preferred duration wins for every seed.
        repeat(50) { seed ->
            val longCtx = context(format = 1.0)
            assertTrue(
                "seed=$seed",
                CurationPolicy.score(long, longCtx, Random(seed)).score >
                    CurationPolicy.score(short, longCtx, Random(seed)).score,
            )
            val shortCtx = context(format = 0.0)
            assertTrue(
                "seed=$seed",
                CurationPolicy.score(short, shortCtx, Random(seed)).score >
                    CurationPolicy.score(long, shortCtx, Random(seed)).score,
            )
        }
    }

    @Test
    fun `pacing caps adapt to the format dial`() {
        assertEquals(3, CurationPolicy.maxShortRun(0.0))
        assertEquals(2, CurationPolicy.maxShortRun(0.5))
        assertEquals(1, CurationPolicy.maxShortRun(0.85))
        assertEquals(1, CurationPolicy.maxShortRun(1.0))
        assertEquals(1, CurationPolicy.maxLongRun(0.0))
        assertEquals(2, CurationPolicy.maxLongRun(0.5))
        assertEquals(3, CurationPolicy.maxLongRun(1.0))
        // Hostile values fall back to the default dial.
        assertEquals(
            CurationPolicy.maxShortRun(MenuPolicy.DEFAULT_FORMAT_MIX),
            CurationPolicy.maxShortRun(Double.NaN),
        )
        assertEquals(
            CurationPolicy.maxLongRun(MenuPolicy.DEFAULT_FORMAT_MIX),
            CurationPolicy.maxLongRun(Double.POSITIVE_INFINITY),
        )
    }

    @Test
    fun `long-form dial never serves two short clips in a row while long remain`() {
        val shorts = (0 until 6).map { item(id = it.toLong(), durationSec = 20) }
        val longs = (0 until 6).map { item(id = 100L + it, durationSec = 900) }
        val ordered = CurationPolicy.curate(shorts + longs, context(format = 1.0), Random(8))
        var run = 0
        ordered.forEachIndexed { index, scored ->
            run = if (CurationPolicy.isShortClip(scored.item)) run + 1 else 0
            if (run >= 2) {
                assertTrue(
                    "two shorts in a row at $index while long items remained",
                    ordered.drop(index).none { !CurationPolicy.isShortClip(it.item) },
                )
            }
        }
    }

    @Test
    fun `short-form dial alternates long videos while short remain`() {
        val shorts = (0 until 6).map { item(id = it.toLong(), durationSec = 20) }
        val longs = (0 until 6).map { item(id = 100L + it, durationSec = 900) }
        val ordered = CurationPolicy.curate(shorts + longs, context(format = 0.0), Random(8))
        var run = 0
        ordered.forEachIndexed { index, scored ->
            run = if (!CurationPolicy.isShortClip(scored.item)) run + 1 else 0
            if (run >= 2) {
                assertTrue(
                    "two long videos in a row at $index while shorts remained",
                    ordered.drop(index).none { CurationPolicy.isShortClip(it.item) },
                )
            }
        }
    }

    // ------------------------------------------------------------------
    // Semantic TopicMatch (Phase 3.0c)
    // ------------------------------------------------------------------

    private fun interest(label: String, vector: FloatArray, weight: Double = 1.0) =
        SemanticInterest(
            key = "topic:$label",
            label = label,
            kind = SemanticProfilePolicy.KIND_TOPIC,
            weight = weight,
            vector = vector,
        )

    private fun semanticContext(
        pageUrl: String,
        vector: FloatArray?,
        interests: List<SemanticInterest>,
    ): CurationContext = CurationContext(
        semanticIndex = SemanticIndex.of(interests),
        semanticVectors = CandidateVectorSource { if (it == pageUrl) vector else null },
    )

    @Test
    fun `semantic match raises TopicMatch above the lexical score`() {
        val candidate = item(title = "graphics programming with vulkan")
        val ctx = semanticContext(
            candidate.pageUrl,
            floatArrayOf(1f, 0f, 0f),
            listOf(interest("graphics programming", floatArrayOf(1f, 0f, 0f))),
        )
        val breakdown = CurationPolicy.score(candidate, ctx, Random(1))
        assertEquals(0.0, breakdown.lexicalMatch, 0.0)
        assertEquals(1.0, breakdown.semanticMatch, 1e-6)
        assertEquals(1.0, breakdown.topicMatch, 1e-6)
        assertEquals(listOf("graphics programming"), breakdown.semanticTopics)
        assertTrue(breakdown.reasons().any { it.contains("semantic") })
        assertTrue(breakdown.compactLine().contains("semantic"))
    }

    @Test
    fun `lexical match wins when it is stronger than the semantic one`() {
        val candidate = item(title = "rain world speedrun")
        val ctx = CurationContext(
            menuItems = listOf(menuTopic("rain world", 1.0)),
            semanticIndex = SemanticIndex.of(
                listOf(interest("cooking", floatArrayOf(0.5f, 1f, 0f))),
            ),
            semanticVectors = CandidateVectorSource { floatArrayOf(1f, 0f, 0f) },
        )
        val breakdown = CurationPolicy.score(candidate, ctx, Random(1))
        assertTrue(breakdown.lexicalMatch > breakdown.semanticMatch)
        assertEquals(breakdown.lexicalMatch, breakdown.topicMatch, 1e-9)
        assertEquals(listOf("rain world"), breakdown.matchedTopics)
        assertEquals(listOf("cooking"), breakdown.semanticTopics)
    }

    @Test
    fun `semantic never lowers the lexical score`() {
        val candidate = item(title = "rain world speedrun")
        val menu = listOf(menuTopic("rain world", 0.4))
        val lexicalOnly = CurationPolicy.score(candidate, CurationContext(menu), Random(5))
        val withUnrelated = CurationPolicy.score(
            candidate,
            CurationContext(
                menuItems = menu,
                semanticIndex = SemanticIndex.of(
                    listOf(interest("cooking", floatArrayOf(0f, 1f, 0f))),
                ),
                semanticVectors = CandidateVectorSource { floatArrayOf(1f, 0f, 0f) },
            ),
            Random(5),
        )
        assertEquals(lexicalOnly.topicMatch, withUnrelated.topicMatch, 1e-9)
        assertEquals(0.0, withUnrelated.semanticMatch, 0.0)
    }

    @Test
    fun `missing candidate vector falls back to lexical scoring`() {
        val candidate = item(title = "rain world speedrun")
        val ctx = CurationContext(
            menuItems = listOf(menuTopic("rain world", 0.4)),
            semanticIndex = SemanticIndex.of(
                listOf(interest("rain world", floatArrayOf(1f, 0f, 0f))),
            ),
            semanticVectors = CandidateVectorSource { null },
        )
        val breakdown = CurationPolicy.score(candidate, ctx, Random(5))
        assertEquals(0.0, breakdown.semanticMatch, 0.0)
        assertTrue(breakdown.topicMatch > 0.0)
    }

    @Test
    fun `hostile semantic vector never poisons the score`() {
        val candidate = item(title = "anything")
        val ctx = semanticContext(
            candidate.pageUrl,
            floatArrayOf(Float.NaN),
            listOf(interest("x", floatArrayOf(1f, 0f, 0f))),
        )
        val breakdown = CurationPolicy.score(candidate, ctx, Random(2))
        assertTrue(breakdown.semanticMatch.isFinite() && breakdown.semanticMatch in 0.0..1.0)
        assertTrue(breakdown.topicMatch.isFinite() && breakdown.topicMatch in 0.0..1.0)
        assertTrue(breakdown.score.isFinite())
    }

    @Test
    fun `semantic match orders the pool`() {
        val liked = item(id = 1, title = "vulkan tutorial")
        val other = item(id = 2, title = "random clip")
        val ctx = CurationContext(
            semanticIndex = SemanticIndex.of(
                listOf(interest("graphics", floatArrayOf(1f, 0f, 0f))),
            ),
            semanticVectors = CandidateVectorSource {
                if (it == liked.pageUrl) floatArrayOf(1f, 0f, 0f) else floatArrayOf(0f, 1f, 0f)
            },
        )
        repeat(20) { seed ->
            assertEquals(
                "seed=$seed",
                liked.pageUrl,
                CurationPolicy.curate(listOf(other, liked), ctx, Random(seed)).first().item.pageUrl,
            )
        }
    }
}
