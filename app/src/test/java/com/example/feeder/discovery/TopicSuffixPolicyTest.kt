package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class TopicSuffixPolicyTest {

    private val forbiddenNonsense = listOf(
        "neural network gameplay",
        "wine making gameplay",
        "ancient rome gameplay",
        "badminton gameplay",
        "cuttlefish tutorial",
        "esp32 highlights",
    )

    @Test
    fun `every fallback category has its own curated suffix list`() {
        val categories = FallbackQueryPolicy.TOPIC_POOL.map { it.second }.toSet()
        assertTrue(categories.size >= 25)
        for (category in categories) {
            val suffixes = TopicSuffixPolicy.CATEGORY_SUFFIXES[category]
            assertTrue("missing suffix list for $category", !suffixes.isNullOrEmpty())
            assertTrue("duplicate suffixes for $category", suffixes!!.distinct().size == suffixes.size)
        }
    }

    @Test
    fun `category specific suffixes reject cross-domain nonsense`() {
        assertFalse(TopicSuffixPolicy.isSuffixAllowed("Science", "neural network", "gameplay"))
        assertFalse(TopicSuffixPolicy.isSuffixAllowed("Culture & Traditions", "wine making", "gameplay"))
        assertFalse(TopicSuffixPolicy.isSuffixAllowed("History", "ancient rome", "gameplay"))
        assertFalse(TopicSuffixPolicy.isSuffixAllowed("Sports & Movement", "badminton", "gameplay"))
        assertFalse(TopicSuffixPolicy.isSuffixAllowed("Nature & Wildlife", "cuttlefish", "tutorial"))
        assertFalse(TopicSuffixPolicy.isSuffixAllowed("Tech", "esp32", "highlights"))

        assertTrue(TopicSuffixPolicy.isSuffixAllowed("Gaming", "arcade", "speedrun"))
        assertTrue(TopicSuffixPolicy.isSuffixAllowed("History", "medieval history", "documentary"))
        assertTrue(TopicSuffixPolicy.isSuffixAllowed("Engineering", "soldering iron", "build"))
        assertTrue(TopicSuffixPolicy.isSuffixAllowed("Nature & Wildlife", "deep sea", "footage"))
        assertTrue(TopicSuffixPolicy.isSuffixAllowed("Food & Cooking", "sourdough", "recipe"))
    }

    @Test
    fun `unknown open topics get safe universal suffixes and never gameplay or tutorial`() {
        val suffixes = TopicSuffixPolicy.suffixesFor("", "My Custom Thing")
        assertEquals(TopicSuffixPolicy.UNIVERSAL_SUFFIXES, suffixes)
        assertFalse("gameplay" in suffixes)
        assertFalse("tutorial" in suffixes)
        assertTrue("explained" in suffixes)
        assertTrue("documentary" in suffixes)
        assertTrue("behind the scenes" in suffixes)

        val menu = QueryMixPolicy.mix(
            menu = listOf(QueryMixPolicy.MenuSeed("Custom Thing", 1.0, "Unknown-ish")),
            comfort = 1.0,
            formatMix = 0.5,
            count = 100,
            random = Random(2),
        )
        val texts = menu.queries.map { it.text.lowercase() }
        assertTrue(texts.any { it == "custom thing" })
        assertTrue(texts.none { it.contains("gameplay") })
        assertTrue(texts.none { it.contains("tutorial") })
        assertTrue(texts.any { it.startsWith("custom thing ") })
        for (query in texts.filter { it.startsWith("custom thing ") }) {
            val suffix = query.removePrefix("custom thing ")
            assertTrue(
                "unexpected open-topic suffix: $query",
                suffix in TopicSuffixPolicy.UNIVERSAL_SUFFIXES,
            )
        }
    }

    @Test
    fun `expanded fallback pool never contains nonsense combos`() {
        val pool = FallbackQueryPolicy.expandedPool(0.5, 0.5)
        val lower = pool.map { it.lowercase() }
        for (bad in forbiddenNonsense) {
            assertFalse("nonsense combo present: $bad", lower.any { it == bad || it.endsWith(" $bad") })
        }
        // Spot check category coherence across the whole generated pool.
        for (query in lower) {
            if (TopicSuffixPolicy.isWeirdQuery(query)) continue
            val audit = TopicSuffixPolicy.audit(query)
            assertTrue("incoherent fallback query: $query -> $audit", audit.coherent)
        }
    }

    @Test
    fun `hundreds of sampled mix draws contain zero nonsense combos`() {
        var sampled = 0
        for (seed in 0 until 120) {
            val mix = QueryMixPolicy.mix(
                menu = listOf(
                    QueryMixPolicy.MenuSeed("Minecraft", 1.0, "Gaming"),
                    QueryMixPolicy.MenuSeed("Sourdough", 1.0, "Cooking"),
                    QueryMixPolicy.MenuSeed("Badminton", 1.0, "Sports"),
                ),
                comfort = 0.4,
                formatMix = 0.5,
                count = 60,
                random = Random(seed),
            )
            for (query in mix.queries) {
                val lower = query.text.lowercase()
                sampled++
                for (bad in forbiddenNonsense) {
                    assertFalse("seed=$seed query=$lower", lower == bad || lower.endsWith(" $bad"))
                }
                if (query.reason == QueryMixPolicy.REASON_FALLBACK) {
                    val audit = TopicSuffixPolicy.audit(query.text)
                    assertTrue("incoherent free query: $lower -> $audit", audit.coherent)
                }
            }
        }
        assertTrue("sampled=$sampled", sampled >= 5000)
    }

    @Test
    fun `weird modifier blend lands in target share and stays coherent`() {
        val pool = FallbackQueryPolicy.expandedPool(0.5, 0.5)
        val weird = pool.filter { TopicSuffixPolicy.isWeirdQuery(it) }
        val share = weird.size.toDouble() / pool.size.toDouble()
        assertTrue("weird share=$share (${weird.size}/${pool.size})", share in 0.15..0.25)
        assertTrue(weird.any { it.contains("obscure", ignoreCase = true) })
        assertTrue(weird.any { it.contains("cursed", ignoreCase = true) })
        assertTrue(weird.any { it.contains("bizarre", ignoreCase = true) })
        assertTrue(pool.any { it == "obscure medieval history documentary" })
        assertTrue(pool.any { it == "cursed soldering iron build" })
        assertTrue(pool.any { it == "forgotten arcade speedrun" })
        assertTrue(pool.any { it == "bizarre deep sea footage" })
        for (query in weird) {
            val audit = TopicSuffixPolicy.audit(query)
            assertTrue("incoherent weird query: $query -> $audit", audit.coherent)
        }
        assertTrue(pool.none { it.contains("animation", ignoreCase = true) })
        assertTrue(pool.none { it.contains("pottery", ignoreCase = true) })
    }

    @Test
    fun `weird quota appears in fresh fallback draws without breaking cooldown`() {
        val all = FallbackQueryPolicy.expandedPool(0.5, 0.5)
        val recent = all.take(150)
        val pool = FallbackQueryPolicy.pool(0.5, Random(4), recent = recent)
        val recentLower = recent.mapTo(HashSet()) { it.lowercase() }
        assertTrue(pool.none { it.lowercase() in recentLower })
        assertEquals(all.size - recent.size, pool.size)

        var weird = 0
        var total = 0
        for (seed in 0 until 20) {
            val mix = QueryMixPolicy.mix(
                menu = emptyList(),
                comfort = 0.0,
                formatMix = 0.5,
                count = 100,
                random = Random(seed),
            )
            total += mix.queries.size
            weird += mix.queries.count { TopicSuffixPolicy.isWeirdQuery(it.text) }
        }
        val share = weird.toDouble() / total.toDouble()
        assertTrue("weird share in mixes=$share ($weird/$total)", share in 0.14..0.26)
    }

    @Test
    fun `menu category guard blocks nonsensical menu combos`() {
        val menu = listOf(
            QueryMixPolicy.MenuSeed("Badminton", 1.0, "Sports"),
            QueryMixPolicy.MenuSeed("Sourdough", 1.0, "Cooking"),
            QueryMixPolicy.MenuSeed("Octopus", 1.0, "Animals"),
        )
        val mix = QueryMixPolicy.mix(
            menu = menu,
            comfort = 1.0,
            formatMix = 0.5,
            count = 100,
            random = Random(3),
        )
        val lower = mix.queries.map { it.text.lowercase() }
        assertTrue(lower.none { it.contains("gameplay") })
        assertTrue(lower.none { it.contains("tutorial") })
        // Each item gets a bounded rotating window of clean domain suffixes.
        for ((topic, category) in listOf(
            "sourdough" to "Cooking",
            "badminton" to "Sports",
            "octopus" to "Animals",
        )) {
            val combos = lower.filter { it.startsWith("$topic ") }
            assertTrue("missing combos for $topic", combos.isNotEmpty())
            val allowed = (
                TopicSuffixPolicy.suffixesFor(category, topic) +
                    TopicSuffixPolicy.UNIVERSAL_SUFFIXES
                ).map { it.lowercase() }.toSet() + category.lowercase()
            for (query in combos) {
                val suffix = query.removePrefix("$topic ")
                assertTrue("bad suffix $suffix for $topic", suffix in allowed)
            }
        }
    }

    @Test
    fun `audit identifies nonsense suffix mismatches`() {
        assertFalse(TopicSuffixPolicy.audit("cuttlefish tutorial").coherent)
        assertFalse(TopicSuffixPolicy.audit("esp32 highlights").coherent)
        assertFalse(TopicSuffixPolicy.audit("neural network gameplay").coherent)
        assertFalse(TopicSuffixPolicy.audit("cleaning tips restoration").coherent)
        assertFalse(TopicSuffixPolicy.audit("sari draping tour").coherent)
        assertTrue(TopicSuffixPolicy.audit("cuttlefish footage").coherent)
        assertTrue(TopicSuffixPolicy.audit("esp32 teardown").coherent)
        // Borderline pairs deliberately retained: restoring a Formula 1 car is
        // physical-object restoration, and fail geology experiment is a
        // coherent weird experiment modifier.
        assertTrue(TopicSuffixPolicy.audit("formula 1 restoration").coherent)
        assertTrue(TopicSuffixPolicy.audit("fail geology experiment").coherent)
        val weirdAudit = TopicSuffixPolicy.audit("cursed soldering iron build")
        assertTrue(weirdAudit.weird)
        assertTrue(weirdAudit.coherent)
        assertEquals("Engineering", weirdAudit.category)
    }

    @Test
    fun `intra-category sub-topic bleed is rejected and never generated`() {
        val bad = listOf(
            "cleaning tips gardening",
            "tea ceremony cooking",
            "crochet restoration",
            "cleaning tips restoration",
            "sari draping tour",
        )
        for (query in bad) {
            val audit = TopicSuffixPolicy.audit(query)
            assertFalse("expected incoherent audit for $query -> $audit", audit.coherent)
        }
        assertFalse(TopicSuffixPolicy.isSuffixAllowed("Home & Garden", "cleaning tips", "gardening"))
        assertFalse(TopicSuffixPolicy.isSuffixAllowed("Home & Garden", "cleaning tips", "restoration"))
        assertFalse(TopicSuffixPolicy.isSuffixAllowed("Culture & Traditions", "sari draping", "tour"))
        assertFalse(TopicSuffixPolicy.isSuffixAllowed("Food & Cooking", "tea ceremony", "cooking"))
        assertFalse(TopicSuffixPolicy.isSuffixAllowed("Textiles & Fiber", "crochet", "restoration"))
        val pool = FallbackQueryPolicy.expandedPool(0.5, 0.5).map { it.lowercase() }
        for (query in bad) {
            assertFalse("bleed combo present in pool: $query", query in pool)
        }
        for (seed in 0 until 30) {
            val mix = QueryMixPolicy.mix(
                menu = listOf(
                    QueryMixPolicy.MenuSeed("cleaning tips", 1.0, "Home & Garden"),
                    QueryMixPolicy.MenuSeed("sari draping", 1.0, "Culture & Traditions"),
                ),
                comfort = 0.3,
                formatMix = 0.5,
                count = 80,
                random = Random(seed),
            )
            for (query in mix.queries) {
                val lower = query.text.lowercase()
                assertFalse("seed=$seed generated cleaning tips restoration", lower == "cleaning tips restoration")
                assertFalse("seed=$seed generated sari draping tour", lower == "sari draping tour")
            }
        }
        // All 30 categories still have coherent positive suffix examples.
        assertTrue(TopicSuffixPolicy.isSuffixAllowed("Home & Garden", "cleaning tips", "process"))
        assertTrue(TopicSuffixPolicy.isSuffixAllowed("Food & Cooking", "tea ceremony", "technique"))
        assertTrue(TopicSuffixPolicy.isSuffixAllowed("Textiles & Fiber", "sewing machine", "restoration"))
        assertTrue(TopicSuffixPolicy.isSuffixAllowed("Culture & Traditions", "sari draping", "technique"))
    }

    @Test
    fun `clean and niche seed topics are never classified as weird`() {
        val seeds = FallbackQueryPolicy.TOPIC_POOL.map { it.first }
        assertTrue("expected many seed topics", seeds.size >= 500)
        for (seed in seeds) {
            val audit = TopicSuffixPolicy.audit(seed)
            assertFalse("clean seed flagged weird: $seed -> $audit", audit.weird)
            assertFalse("clean seed flagged incoherent: $seed -> $audit", !audit.coherent && audit.suffix.isNotEmpty())
        }
        // Modifier-like clean seeds and their suffixed forms stay clean.
        for (query in listOf(
            "retro gaming",
            "retro tech",
            "vintage computing",
            "vintage computing teardown",
            "cursed objects",
            "underground tunnels",
            "underground tunnels documentary",
            "miniature worlds",
            "miniature worlds timelapse",
            "lost media",
            "lost media analysis",
        )) {
            val audit = TopicSuffixPolicy.audit(query)
            assertFalse("false weird classification: $query -> $audit", audit.weird)
            assertTrue("expected coherent clean query: $query -> $audit", audit.coherent)
        }
        // Genuine weird modifier + topic is still weird and coherent.
        val realWeird = TopicSuffixPolicy.audit("cursed soldering iron build")
        assertTrue(realWeird.weird)
        assertTrue(realWeird.coherent)
    }

    @Test
    fun `every sampled 100-query draw stays within weird share bounds`() {
        for (seed in 0 until 80) {
            val mix = QueryMixPolicy.mix(
                menu = emptyList(),
                comfort = 0.0,
                formatMix = 0.5,
                count = 100,
                random = Random(seed),
            )
            assertEquals(100, mix.queries.size)
            val weird = mix.queries.count { TopicSuffixPolicy.isWeirdQuery(it.text) }
            val share = weird.toDouble() / mix.queries.size.toDouble()
            assertTrue(
                "seed=$seed weird=$weird/100 share=$share",
                weird in 15..25,
            )
            assertTrue(
                "seed=$seed share=$share",
                share in 0.15..0.25,
            )
            for (query in mix.queries) {
                assertTrue(
                    "seed=$seed incoherent query: ${query.text} -> ${TopicSuffixPolicy.audit(query.text)}",
                    TopicSuffixPolicy.audit(query.text).coherent,
                )
            }
        }
    }
}
