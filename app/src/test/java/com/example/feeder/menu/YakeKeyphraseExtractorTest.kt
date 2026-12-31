package com.example.feeder.menu

import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent
import java.io.File
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YakeKeyphraseExtractorTest {

    private fun extractor(
        maxNgramSize: Int = 3,
        topN: Int = 50,
        dedupThreshold: Double = 0.85,
        languageCode: String = "en",
        shortTextPositionDampening: Boolean = true,
        shortTextPositionWeight: Double = 0.25,
        windowSize: Int = 5,
    ): YakeKeyphraseExtractor = YakeKeyphraseExtractor(
        YakeKeyphraseConfig(
            maxNgramSize = maxNgramSize,
            topN = topN,
            windowSize = windowSize,
            dedupThreshold = dedupThreshold,
            languageCode = languageCode,
            shortTextPositionDampening = shortTextPositionDampening,
            shortTextPositionWeight = shortTextPositionWeight,
        ),
    )

    @Test
    fun `proper noun casing and repeated topic beat bland lowercase filler`() {
        val text = "Today I tried playing a quiet game. " +
            "Later I tried playing Elden Ring again. " +
            "Elden Ring stays difficult and Elden Ring remains memorable."
        val results = extractor().extract(text)
        val proper = results.first { it.normalizedPhrase == "elden ring" }
        val filler = results.first { it.normalizedPhrase == "tried playing" }

        assertTrue("expected strong proper-noun casing, got ${proper.features.wCase}", proper.features.wCase > 0.8)
        assertTrue(
            "expected proper casing to beat lowercase filler: ${proper.features} vs ${filler.features}",
            proper.features.wCase > filler.features.wCase,
        )
        assertTrue(proper.features.wFreq > filler.features.wFreq)
        assertTrue(proper.score < filler.score)
        assertTrue(proper.relevance > filler.relevance)
        assertTrue(
            "expected Elden Ring ranked above tried playing",
            results.indexOf(proper) < results.indexOf(filler),
        )
        assertEquals("elden ring", results.first { it.normalizedPhrase == "elden ring" }.normalizedPhrase)
    }

    @Test
    fun `frequent topic with consistent neighbors beats stopword-like diverse word`() {
        val text = "Fast voxel engine renders. Fast voxel engine renders. Fast voxel engine renders. " +
            "Alpha one beta gamma. Delta alpha epsilon zeta. Eta theta alpha iota."
        val results = extractor().extract(text)
        val topic = results.first { it.normalizedPhrase == "voxel engine" }
        val noisy = results.first { it.normalizedPhrase == "alpha" }

        assertEquals(topic.frequency, noisy.frequency)
        assertEquals(topic.features.wDifSentence, noisy.features.wDifSentence, 1e-9)
        assertTrue(
            "diverse-context word should have higher WRel: ${noisy.features} vs ${topic.features}",
            noisy.features.wRel > topic.features.wRel,
        )
        assertTrue(topic.score < noisy.score)
        assertTrue(topic.relevance > noisy.relevance)
        assertTrue(results.indexOf(topic) < results.indexOf(noisy))
    }

    @Test
    fun `lower score maps strictly to higher relevance and top rank`() {
        val text = "Elden Ring boss guide. Elden Ring Malenia fight. " +
            "Dark Souls lore analysis. Hollow Knight secrets explained."
        val results = extractor().extract(text)
        assertTrue(results.size >= 4)
        for (index in 0 until results.size - 1) {
            val current = results[index]
            val next = results[index + 1]
            assertTrue(current.score <= next.score + 1e-12)
            assertTrue(current.relevance >= next.relevance - 1e-12)
            if (current.score < next.score - 1e-12) {
                assertTrue(current.relevance > next.relevance)
            }
        }
        val best = results.first()
        val worst = results.last()
        assertTrue(best.score <= worst.score)
        assertTrue(best.relevance >= worst.relevance)
        for (result in results) {
            assertEquals(
                YakeKeyphraseExtractor.relevanceFromScore(result.score),
                result.relevance,
                1e-12,
            )
            assertTrue(result.relevance > 0.0 && result.relevance <= 1.0)
            assertTrue(result.score.isFinite() && result.score > 0.0)
        }
        val low = YakeKeyphraseExtractor.relevanceFromScore(0.2)
        val mid = YakeKeyphraseExtractor.relevanceFromScore(0.5)
        val high = YakeKeyphraseExtractor.relevanceFromScore(2.0)
        assertTrue(low > mid && mid > high)
    }

    @Test
    fun `interior stopwords are preserved while edge stopwords are rejected`() {
        val fourGram = extractor(maxNgramSize = 4)
        val shadow = fourGram.extract("Shadow of the Erdtree is a great game.")
        assertTrue(
            "expected full phrase preserved, got ${shadow.map { it.normalizedPhrase }}",
            shadow.any { it.normalizedPhrase == "shadow of the erdtree" },
        )
        val edgeStops = setOf("the", "of", "is", "a", "an", "and", "to", "in")
        assertTrue(
            shadow.none { phrase ->
                val words = phrase.normalizedPhrase.split(' ')
                words.first() in edgeStops || words.last() in edgeStops
            },
        )
        assertTrue(shadow.none { it.normalizedPhrase == "the erdtree" || it.normalizedPhrase == "of shadow" })

        val edgeInput = fourGram.extract("the erdtree of shadow")
        assertTrue(edgeInput.none { it.normalizedPhrase == "the erdtree" || it.normalizedPhrase == "of shadow" })
        assertTrue(edgeInput.none { it.normalizedPhrase.startsWith("the ") || it.normalizedPhrase.startsWith("of ") })
        assertTrue(edgeInput.any { it.normalizedPhrase == "erdtree of shadow" })

        val rain = extractor().extract("Risk of Rain is a classic roguelike.")
        assertTrue(rain.any { it.normalizedPhrase == "risk of rain" })
    }

    @Test
    fun `levenshtein deduplication collapses near duplicates but keeps distinct phrases`() {
        val text = "Voxel engine demo. Voxel engines demo. Voxel art showcase."
        val deduped = extractor(dedupThreshold = 0.85).extract(text)
        val variants = deduped.filter {
            it.normalizedPhrase == "voxel engine" || it.normalizedPhrase == "voxel engines"
        }
        assertEquals("expected one engine variant, got $variants", 1, variants.size)
        assertTrue(
            "expected distinct voxel art phrase preserved, got ${deduped.map { it.normalizedPhrase }}",
            deduped.any { it.normalizedPhrase == "voxel art" },
        )

        val undeduped = extractor(dedupThreshold = 1.0).extract(text)
        assertTrue(undeduped.any { it.normalizedPhrase == "voxel engine" })
        assertTrue(undeduped.any { it.normalizedPhrase == "voxel engines" })
        assertTrue(
            YakeKeyphraseExtractor.normalizedLevenshteinSimilarity("voxel engine", "voxel engines") > 0.9,
        )
        assertTrue(
            YakeKeyphraseExtractor.normalizedLevenshteinSimilarity("voxel engine", "voxel art") < 0.7,
        )
    }

    @Test
    fun `short single line title dampens position advantage but multi sentence text stays faithful`() {
        val title = "Today I tried playing Elden Ring in a new hardcore world"
        val dampened = extractor(shortTextPositionDampening = true, shortTextPositionWeight = 0.2).extract(title)
        val raw = extractor(shortTextPositionDampening = false).extract(title)

        val openerDampened = dampened.first { it.normalizedPhrase == "today i tried" }
        val openerRaw = raw.first { it.normalizedPhrase == "today i tried" }
        val lateDampened = dampened.first { it.normalizedPhrase == "hardcore world" }
        val lateRaw = raw.first { it.normalizedPhrase == "hardcore world" }

        assertTrue(lateDampened.features.rawPosition > openerDampened.features.rawPosition)
        val dampenedGap = lateDampened.features.wPos - openerDampened.features.wPos
        val rawGap = lateRaw.features.wPos - openerRaw.features.wPos
        assertTrue("expected positive dampened wPos gap, got $dampenedGap", dampenedGap > 0.0)
        assertTrue("expected dampening to shrink position gap: $dampenedGap vs $rawGap", dampenedGap < rawGap)

        val topic = dampened.first { it.normalizedPhrase == "elden ring" }
        val topicIndex = dampened.indexOf(topic)
        val openerIndex = dampened.indexOf(openerDampened)
        assertTrue("expected Elden Ring keyphrase", topicIndex >= 0)
        assertTrue("distinctive multi-word topic should not be beaten by bland opener", topicIndex < openerIndex)
        assertTrue(dampened.first().normalizedPhrase != "today i tried")

        val multi = "Zephyr quasar zephyr quasar zephyr quasar. Nimbus vortex nimbus vortex nimbus vortex."
        val multiResults = extractor(topN = 50).extract(multi)
        val early = multiResults.first { it.normalizedPhrase == "zephyr" }
        val late = multiResults.first { it.normalizedPhrase == "nimbus" }
        assertTrue(early.features.rawPosition < late.features.rawPosition)
        assertTrue(early.features.wPos < late.features.wPos)
        assertTrue(early.score < late.score)
        assertTrue(early.relevance > late.relevance)
    }

    @Test
    fun `multilingual stopwords and unicode diacritics are preserved`() {
        val skResults = extractor(maxNgramSize = 4, languageCode = "sk").extract(
            "Programovanie digitálnych technológií je veľmi zaujímavé pre všetkých",
        )
        assertTrue(skResults.isNotEmpty())
        assertTrue(skResults.all { it.language == "sk" })
        assertTrue(
            skResults.any { it.normalizedPhrase == "programovanie digitálnych technológií" },
        )
        val skEdges = setOf("je", "pre", "všetkých", "veľmi")
        assertTrue(
            skResults.none { result ->
                val words = result.normalizedPhrase.split(' ')
                words.first() in skEdges || words.last() in skEdges
            },
        )

        val csResults = extractor(maxNgramSize = 4, languageCode = "cs").extract(
            "Československá hudba je velmi oblíbená mezi všemi posluchači",
        )
        assertTrue(csResults.any { it.normalizedPhrase.contains("československá hudba") })
        assertTrue(csResults.none { it.normalizedPhrase.startsWith("je ") || it.normalizedPhrase.endsWith(" je") })
        assertTrue(csResults.none { it.normalizedPhrase.contains("ceskoslovenska") })

        val deResults = extractor(languageCode = "de").extract("Die Kunst der Programmierung")
        assertTrue(deResults.any { it.normalizedPhrase == "kunst der programmierung" })
        assertTrue(
            deResults.none { it.normalizedPhrase.startsWith("die ") || it.normalizedPhrase.endsWith(" der") },
        )

        val esResults = extractor(languageCode = "es").extract("La música de España es muy especial")
        assertTrue(esResults.any { it.normalizedPhrase == "música de españa" })
        assertTrue(
            esResults.none { result ->
                val words = result.normalizedPhrase.split(' ')
                words.first() in setOf("la", "de", "es", "muy") ||
                    words.last() in setOf("la", "de", "es", "muy")
            },
        )

        val frResults = extractor(languageCode = "fr").extract("La musique de Paris est très spéciale")
        assertTrue(frResults.any { it.normalizedPhrase == "musique de paris" })
        assertTrue(
            frResults.none { result ->
                val words = result.normalizedPhrase.split(' ')
                words.first() in setOf("la", "de", "est", "très") ||
                    words.last() in setOf("la", "de", "est", "très")
            },
        )

        val plResults = extractor(languageCode = "pl").extract(
            "Najlepsze momenty polskiej muzyki są dla wszystkich",
        )
        assertTrue(plResults.any { it.normalizedPhrase == "polskiej muzyki" })
        assertTrue(
            plResults.none { result ->
                val words = result.normalizedPhrase.split(' ')
                words.first() in setOf("najlepsze", "momenty", "są", "dla", "wszystkich") ||
                    words.last() in setOf("najlepsze", "momenty", "są", "dla", "wszystkich")
            },
        )

        val mixed = extractor(languageCode = "es").extract("Minecraft y música de España")
        assertTrue(mixed.any { it.normalizedPhrase.contains("minecraft") })
        assertTrue(mixed.any { it.normalizedPhrase.contains("música") })

        val ru = extractor(languageCode = "ru").extract("Привет мир программирование технологий")
        assertTrue(ru.isNotEmpty())
        assertTrue(ru.all { it.phrase.isNotBlank() && it.normalizedPhrase.isNotBlank() })
        assertTrue(ru.any { it.normalizedPhrase.any { ch -> Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.CYRILLIC } })

        val ja = extractor(languageCode = "ja").extract("東京の音楽制作")
        assertTrue(ja.isNotEmpty())
        assertTrue(ja.all { it.phrase.isNotBlank() && it.ngramSize in 1..3 })
        assertTrue(ja.none { it.normalizedPhrase.contains("http") || it.normalizedPhrase.contains("www") })

        val zh = extractor(languageCode = "zh").extract("人工智能音乐")
        assertTrue(zh.isNotEmpty())
        assertTrue(zh.all { it.phrase.isNotBlank() && it.normalizedPhrase.isNotBlank() })

        val autoCjk = YakeKeyphraseExtractor(YakeKeyphraseConfig(topN = 20)).extract("東京の音楽制作")
        assertTrue(autoCjk.isNotEmpty())
        assertTrue(autoCjk.all { it.phrase.isNotBlank() && it.phrase.any { ch -> ch.isLetter() } })
        assertTrue(autoCjk.all { it.language.isNotBlank() })
    }

    @Test
    fun `identifiers hashtags boilerplate and degenerate inputs are handled cleanly`() {
        val extractor = extractor(topN = 50)
        val identifierResults = extractor.extract(
            "C++ and C# power Unity 6.5 with v2.1 on GC-1042 and ps5",
        )
        val normalized = identifierResults.map { it.normalizedPhrase }.toSet()
        assertTrue("expected C++, got $normalized", "c++" in normalized)
        assertTrue("expected C#, got $normalized", "c#" in normalized)
        assertTrue("expected Unity, got $normalized", "unity" in normalized)
        assertTrue("expected v2.1, got $normalized", "v2.1" in normalized)
        assertTrue("expected GC-1042, got $normalized", "gc-1042" in normalized)
        assertTrue("expected ps5, got $normalized", "ps5" in normalized)
        assertTrue("6.5 must not be an edge token", identifierResults.none { it.normalizedPhrase == "6.5" })
        assertTrue(
            identifierResults.none { phrase ->
                val words = phrase.normalizedPhrase.split(' ')
                words.first() in setOf("and", "with", "on") || words.last() in setOf("and", "with", "on")
            },
        )

        val hashtags = extractor.extract("#Minecraft #EldenRing #IndieGames")
        assertTrue(hashtags.any { it.normalizedPhrase.contains("minecraft") })
        assertTrue(hashtags.none { it.phrase.contains("#") || it.normalizedPhrase.contains("#") })

        val cleaned = extractor.extract(
            "Aphex Twin - Selected Ambient Works 85-92 [4K] (Official Video) https://youtu.be/abc @aphextwin",
        )
        assertTrue(cleaned.any { it.normalizedPhrase.contains("aphex twin") })
        assertTrue(cleaned.none { it.normalizedPhrase.contains("official") || it.normalizedPhrase.contains("youtu") })

        assertTrue(extractor.extract("").isEmpty())
        assertTrue(extractor.extract("   \n\t  ").isEmpty())
        assertTrue(extractor.extract("https://example.com/watch?v=abc123").isEmpty())
        assertTrue(extractor.extract("www.example.org/path").isEmpty())
        assertTrue(extractor.extract("🔥🔥🔥 !!! ... 🎉🎉").isEmpty())
        assertTrue(extractor.extract("!!! ??? ---").isEmpty())

        val spam = extractor.extract("minecraft minecraft minecraft minecraft minecraft")
        assertTrue(spam.isNotEmpty())
        assertTrue(spam.size <= 50)
        assertTrue(spam.all { it.score.isFinite() && it.relevance in 0.0..1.0 })
        assertEquals(spam.map { it.normalizedPhrase }.distinct().size, spam.size)

        val single = extractor.extract("Minecraft")
        assertEquals(1, single.size)
        assertEquals("minecraft", single.first().normalizedPhrase)
        assertEquals(1, single.first().ngramSize)
        assertEquals("en", single.first().language)

        val deterministicText = "Elden Ring Malenia guide. Shadow of the Erdtree boss fight in Elden Ring."
        val first = extractor.extract(deterministicText)
        repeat(3) { assertEquals(first, extractor.extract(deterministicText)) }
        val batch = extractor.extractBatch(listOf(deterministicText, "Hades II update"))
        assertEquals(listOf(first, extractor.extract("Hades II update")), batch)
    }

    @Test
    fun `extractFromEat combines fields and container without leaking creator or duplicate tags`() {
        val event = StoredEatEvent(
            videoId = "test_1",
            platform = "YOUTUBE",
            pageUrl = "https://www.youtube.com/watch?v=test",
            title = "Hades II Early Access Gameplay",
            creator = "SecretCreatorHandle",
            timestamp = 1_760_000_000_000L,
            foodEmoji = "",
            evidence = EatEvidence(
                description = "New Hades II update adds a hidden region.",
                tags = listOf("hades ii", "roguelike", "hades ii", "gameplay"),
                language = "en",
            ),
        )
        val extractor = YakeKeyphraseExtractor(YakeKeyphraseConfig(topN = 20))
        val results = extractor.extractFromEat(event, container = "r/IndieGaming")
        assertTrue(results.any { it.normalizedPhrase.contains("hades") })
        assertTrue(results.none { it.normalizedPhrase.contains("secretcreatorhandle") })
        assertTrue(
            "explicit container should contribute cleanly, got $results",
            results.any { it.normalizedPhrase.contains("indiegaming") },
        )
        assertTrue(results.none { it.normalizedPhrase.contains("gameplay") })

        val batch = extractor.extractFromEatBatch(listOf(event))
        assertEquals(1, batch.size)
        assertEquals(extractor.extractFromEat(event), batch.first())
    }
}

/**
 * Read-only smoke test over the fixed 30-eat Cook fixture (`app/src/test/resources/benchmarks/cook_before.json`).
 * Prints top keyphrases per eat plus total batch latency and asserts no crashes/junk and
 * latency well under 200 ms for the 30-eat batch.
 */
class YakeKeyphraseExtractorFixtureTest {

    @Test
    fun `extracts top keyphrases for all 30 cook fixture eats without junk under 200ms`() {
        val events = loadFixtureEvents()
        assertEquals(30, events.size)
        val extractor = YakeKeyphraseExtractor(YakeKeyphraseConfig(topN = 5))

        // Warm up class loading/JIT so the measured batch reflects extraction work.
        extractor.extractFromEat(events.first())
        val started = System.nanoTime()
        val results = extractor.extractFromEatBatch(events)
        val totalMs = ((System.nanoTime() - started).coerceAtLeast(0L) / 1_000_000L)

        assertEquals(30, results.size)

        val table = StringBuilder()
        table.appendLine("YakeKeyphraseExtractorFixtureTest: 30-eat Cook fixture top keyphrases")
        for ((event, keyphrases) in events.zip(results)) {
            val rendered = keyphrases.joinToString("; ") { kp ->
                String.format(
                    Locale.US,
                    "%s[%d %.3f %.2f]",
                    kp.phrase,
                    kp.ngramSize,
                    kp.score,
                    kp.relevance,
                )
            }.ifEmpty { "<empty>" }
            table.appendLine("  ${event.videoId}: \"${event.title}\" -> $rendered")
        }
        table.appendLine(
            String.format(
                Locale.US,
                "YakeKeyphraseExtractorFixtureTest: 30 eats extracted in %dms (budget 200ms), " +
                    "keyphrases=%d",
                totalMs,
                results.sumOf { it.size },
            ),
        )
        print(table)

        assertTrue("expected 30-eat batch well under 200ms, got ${totalMs}ms", totalMs < 200L)

        for ((event, keyphrases) in events.zip(results)) {
            assertTrue("expected non-empty keyphrases for ${event.videoId}", keyphrases.isNotEmpty())
            assertTrue("topN exceeded for ${event.videoId}", keyphrases.size <= 5)
            for (kp in keyphrases) {
                assertTrue("blank phrase for ${event.videoId}", kp.phrase.isNotBlank())
                assertTrue("blank normalized phrase for ${event.videoId}", kp.normalizedPhrase.isNotBlank())
                assertTrue("bad ngram size for ${event.videoId}: $kp", kp.ngramSize in 1..3)
                assertTrue("bad frequency for ${event.videoId}: $kp", kp.frequency >= 1)
                assertTrue("bad first sentence for ${event.videoId}: $kp", kp.firstSentenceIndex >= 0)
                assertTrue("bad score for ${event.videoId}: $kp", kp.score.isFinite() && kp.score > 0.0)
                assertTrue("bad relevance for ${event.videoId}: $kp", kp.relevance in 0.0..1.0)
                assertTrue("blank language for ${event.videoId}: $kp", kp.language.isNotBlank())

                val words = kp.normalizedPhrase.split(' ').filter { it.isNotEmpty() }
                assertEquals("word count mismatch for ${event.videoId}: $kp", kp.ngramSize, words.size)
                assertTrue("blank token for ${event.videoId}: $kp", words.none { it.isBlank() })
                assertTrue(
                    "punctuation-only token for ${event.videoId}: $kp",
                    words.none { token -> token.all { !it.isLetterOrDigit() } },
                )
                assertTrue(
                    "url fragment leaked for ${event.videoId}: $kp",
                    words.none { token ->
                        token.contains("http") || token.contains("www") || token.contains(".com") ||
                            token.contains(".org") || token.contains("youtu")
                    },
                )
                assertFalse("year/number junk for ${event.videoId}: $kp", NUMBER_REGEX.matches(kp.normalizedPhrase))
                assertTrue(
                    "edge stopword for ${event.videoId}: $kp",
                    words.first() !in EDGE_STOPWORDS && words.last() !in EDGE_STOPWORDS,
                )
                assertTrue(
                    "boilerplate phrase for ${event.videoId}: $kp",
                    kp.normalizedPhrase !in JUNK_PHRASES,
                )
            }
        }
        // The creator field is not fed into extraction; a handle that appears
        // only as creator must never surface as a keyphrase.
        assertTrue(
            "creator handle leaked for eat_01: ${results[0]}",
            results[0].none { it.normalizedPhrase.contains("ph1lza") },
        )

        fun topContains(videoId: String, needle: String) {
            val keyphrases = events.indexOfFirst { it.videoId == videoId }.let { results[it] }
            assertTrue(
                "expected $videoId top keyphrases to contain '$needle', got $keyphrases",
                keyphrases.any { it.normalizedPhrase.contains(needle) },
            )
        }
        topContains("eat_01", "minecraft")
        topContains("eat_02", "minecraft")
        topContains("eat_03", "minecraft")
        topContains("eat_04", "minecraft")
        topContains("eat_05", "elden")
        topContains("eat_06", "elden")
        topContains("eat_07", "hades")
        topContains("eat_08", "hades")
        topContains("eat_09", "stardew")
        topContains("eat_11", "signalis")
        topContains("eat_12", "signalis")
        topContains("eat_13", "outer")
        topContains("eat_14", "outer")
        topContains("eat_15", "elysium")
        topContains("eat_16", "tunic")
        topContains("eat_18", "celeste")
        topContains("eat_21", "aphex")
        topContains("eat_23", "nala")
        topContains("eat_24", "midori")
        topContains("eat_25", "gizzard")
        topContains("eat_26", "eno")
        topContains("eat_28", "fortnite")
        topContains("eat_29", "fortnite")
        topContains("eat_30", "gacha")
    }

    private fun loadFixtureEvents(): List<StoredEatEvent> {
        val root = Json.parseToJsonElement(fixtureFile().readText()).jsonObject
        val eats = root.getValue("fixture").jsonObject.getValue("eats").jsonArray
        return eats.map { element ->
            val obj = element.jsonObject
            val evidence = obj["evidence"]?.jsonObject?.let { ev ->
                EatEvidence(
                    description = ev["description"]?.jsonPrimitive?.content.orEmpty(),
                    tags = ev["tags"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
                    categories = ev["categories"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
                    durationSec = ev["durationSec"]?.jsonPrimitive?.intOrNull ?: 0,
                    language = ev["language"]?.jsonPrimitive?.content.orEmpty(),
                    enrichmentSource = ev["enrichmentSource"]?.jsonPrimitive?.content.orEmpty(),
                )
            }
            StoredEatEvent(
                videoId = obj.getValue("videoId").jsonPrimitive.content,
                platform = obj.getValue("platform").jsonPrimitive.content,
                pageUrl = obj.getValue("pageUrl").jsonPrimitive.content,
                title = obj.getValue("title").jsonPrimitive.content,
                creator = obj.getValue("creator").jsonPrimitive.content,
                timestamp = obj.getValue("timestamp").jsonPrimitive.content.toLong(),
                foodEmoji = obj["foodEmoji"]?.jsonPrimitive?.content.orEmpty(),
                evidence = evidence,
            )
        }
    }

    companion object {
        private val NUMBER_REGEX = Regex("^[0-9]+(?:[.,:/-][0-9]+)*$")
        private val EDGE_STOPWORDS: Set<String> = setOf(
            "the", "and", "or", "but", "if", "then", "else", "of", "to", "in", "on",
            "at", "by", "for", "with", "from", "as", "is", "are", "was", "were", "be",
            "a", "an", "this", "that", "these", "those", "how", "why", "what", "when",
            "where", "who", "which", "i", "me", "my", "we", "our", "you", "your", "it",
            "its", "he", "she", "they", "them", "their", "his", "her", "not", "no", "so",
            "into", "over", "after", "before", "more", "most", "very", "just", "also",
            "official", "video", "gameplay", "tutorial", "guide", "review", "highlights",
            "explained", "storytime", "episode", "full", "album", "audio", "lyrics",
        )
        private val JUNK_PHRASES: Set<String> = setOf(
            "official video", "gameplay", "tutorial", "full album", "album", "review",
            "trailer", "story", "update", "highlights", "storytime", "official audio",
            "music video", "full episode", "part 2", "episode 1", "bencheat 01",
        )

        private fun repoRoot(): File {
            var root = File("").absoluteFile
            while (!File(root, "settings.gradle.kts").exists()) {
                val parent = root.parentFile ?: break
                root = parent
            }
            return root
        }

        private fun fixtureFile(): File =
            File(repoRoot(), "app/src/test/resources/benchmarks/cook_before.json")
    }
}
