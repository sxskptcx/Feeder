package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
        assertTrue(texts.any { it.contains("explained") || it.contains("documentary") })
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
        assertTrue(lower.any { it.startsWith("sourdough ") && it.contains("recipe") })
        assertTrue(lower.any { it.startsWith("badminton ") && it.contains("highlights") })
        assertTrue(lower.any { it.startsWith("octopus ") && it.contains("behavior") })
    }

    @Test
    fun `audit identifies nonsense suffix mismatches`() {
        assertFalse(TopicSuffixPolicy.audit("cuttlefish tutorial").coherent)
        assertFalse(TopicSuffixPolicy.audit("esp32 highlights").coherent)
        assertFalse(TopicSuffixPolicy.audit("neural network gameplay").coherent)
        assertTrue(TopicSuffixPolicy.audit("cuttlefish footage").coherent)
        assertTrue(TopicSuffixPolicy.audit("esp32 teardown").coherent)
        val weirdAudit = TopicSuffixPolicy.audit("cursed soldering iron build")
        assertTrue(weirdAudit.weird)
        assertTrue(weirdAudit.coherent)
        assertEquals("Engineering", weirdAudit.category)
    }
}
