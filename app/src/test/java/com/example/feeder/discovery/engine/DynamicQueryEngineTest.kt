package com.example.feeder.discovery.engine

import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.MenuItemKind
import com.example.feeder.storage.StoredUserProfile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class DynamicQueryEngineTest {

    private fun item(id: String, label: String, platform: com.example.feeder.storage.SourcePlatform? = null) =
        DiscoveryMenuItem(
            id = id,
            label = label,
            topic = label,
            weight = 1.0,
            kind = MenuItemKind.TOPIC,
            platform = platform,
            targetHandle = "",
            scopedThemes = emptyList(),
            subredditQueries = emptyList(),
            searchInSubreddits = false,
        )

    @Test
    fun `menu topic validation is multilingual and proper noun safe`() {
        for (text in listOf("FiFqo", "fifqo", "Slovakia", "nature", "日本語", "café", "r/videos")) {
            assertTrue(text, DynamicQueryEngine.isAcceptableMenuTopic(text))
        }
        assertFalse(DynamicQueryEngine.isAcceptableMenuTopic(""))
        assertFalse(DynamicQueryEngine.isAcceptableMenuTopic("a"))
        assertFalse(DynamicQueryEngine.isAcceptableMenuTopic("http://x"))
    }

    @Test
    fun `classifier distinguishes common English topics from proper nouns and foreign names`() {
        assertEquals(TopicClass.COMMON, TopicClassifier.classify("nature", dictionaryCommon = true))
        assertEquals(TopicClass.COMMON, TopicClassifier.classify("coffee", dictionaryCommon = true))
        assertEquals(TopicClass.PROPER, TopicClassifier.classify("fifqo", dictionaryCommon = false))
        assertEquals(TopicClass.PROPER, TopicClassifier.classify("FiFqo", dictionaryCommon = null))
        assertEquals(TopicClass.PROPER, TopicClassifier.classify("Slovakia", dictionaryCommon = false))
        assertEquals(TopicClass.PROPER, TopicClassifier.classify("Slovakia", dictionaryCommon = null))
        assertEquals(TopicClass.PROPER, TopicClassifier.classify("košice", dictionaryCommon = null))
        // Unknown lowercase token without dictionary confirmation stays safe.
        assertEquals(TopicClass.PROPER, TopicClassifier.classify("fifqo", dictionaryCommon = null))
    }

    @Test
    fun `proper noun gets exact plus suggestions and memory but zero blind English facets`() {
        val candidates = DynamicQueryEngine.candidates(
            topic = "fifqo",
            platform = "TIKTOK",
            topicClass = TopicClass.PROPER,
            suggestions = listOf("fifqo farma", "fifqo discord", "fifqo youtube"),
            memoryTerms = listOf("minecraft", "reakcia"),
        )
        val texts = candidates.map { it.text }
        assertEquals("fifqo", texts.first())
        assertTrue(texts.containsAll(listOf("fifqo farma", "fifqo discord", "fifqo youtube", "fifqo minecraft", "fifqo reakcia")))
        assertTrue(candidates.none { it.origin == "facet" })
        assertFalse(texts.any { it.contains("documentary") || it.contains("highlights") })
    }

    @Test
    fun `common topic generates broad layered facets and suggestions`() {
        val candidates = DynamicQueryEngine.candidates(
            topic = "nature",
            platform = "YOUTUBE",
            topicClass = TopicClass.COMMON,
            suggestions = listOf("nature sounds", "nature 4k", "nature documentary"),
            memoryTerms = listOf("waterfall", "aurora"),
        )
        val texts = candidates.map { it.text }
        assertEquals("nature", texts.first())
        assertTrue(candidates.any { it.origin == "suggest" })
        assertTrue(candidates.any { it.origin == "memory" })
        assertTrue(candidates.any { it.origin == "facet" })
        assertTrue(candidates.size >= 15)
        assertTrue(texts.contains("nature documentary"))
    }

    @Test
    fun `slovakia proper noun gets no English modifier stapling`() {
        val candidates = DynamicQueryEngine.candidates(
            topic = "Slovakia",
            platform = "YOUTUBE",
            topicClass = TopicClassifier.classify("Slovakia", dictionaryCommon = false),
            suggestions = listOf("slovakia vlog", "slovakia hockey"),
        )
        val texts = candidates.map { it.text }
        assertTrue(texts.contains("Slovakia"))
        assertTrue(texts.contains("slovakia vlog"))
        // Suggestions are lowercased by the suggest layer; both are real searches.
        assertEquals("Slovakia", texts.first())
        assertTrue(candidates.none { it.origin == "facet" })
    }

    @Test
    fun `suggestion relevance filters concatenated junk but keeps real phrases`() {
        assertTrue(SuggestClient.suggestionRelevant("nature sounds", "nature"))
        assertTrue(SuggestClient.suggestionRelevant("fifqo farma", "fifqo"))
        assertTrue(SuggestClient.suggestionRelevant("fifqo", "fifqo").not())
        assertFalse(SuggestClient.suggestionRelevant("natureal", "nature"))
        assertFalse(SuggestClient.suggestionRelevant("naturella vlozky", "nature"))
        assertFalse(SuggestClient.suggestionRelevant("something else", "fifqo"))
    }

    @Test
    fun `cooccurrence mining extracts terms from titles descriptions hashtags creators`() {
        val items = listOf(
            FeedItem(0, "https://t/1", "YOUTUBE", "Fifqo hraje Minecraft s kamosmi", "Fifqo", 0,
                description = "dalsi diel #reakcia"),
            FeedItem(0, "https://t/2", "YOUTUBE", "Fifqo a Minecraft parkour", "Fifqo", 0),
        )
        val terms = DynamicQueryEngine.mineTerms("fifqo", items)
        assertTrue(terms.contains("minecraft"))
        assertTrue(terms.contains("reakcia"))
        assertFalse(terms.contains("fifqo"))
        assertTrue(terms.size <= 12)
    }

    @Test
    fun `query service gives single proper noun topic deep evolving queries across rounds`() = runBlocking {
        val kv = InMemoryEngineKeyValueStore()
        val memory = TopicMemoryStore(kv, clockMs = { 1000L })
        // Seed realistic suggestions + co-occurrence memory as if fetched before.
        memory.recordSuggestions(
            "fifqo",
            listOf(
                "fifqo farma", "fifqo discord", "fifqo kick", "fifqo 5 proti 5",
                "fifqo youtube", "fifqo merch", "fifqo deck", "fifqo riskuj",
                "fifqo minecraft", "fifqo gta", "fifqo reakcia", "fifqo vlog",
            ),
        )
        memory.setCommonWord("fifqo", false)
        memory.rememberItems(
            "fifqo",
            listOf(
                FeedItem(0, "https://t/1", "YOUTUBE", "Fifqo minecraft", "Fifqo", 0, description = "#parkour"),
                FeedItem(0, "https://t/2", "YOUTUBE", "Fifqo vyzva", "Fifqo", 0, description = "#vyzva"),
            ),
        )
        val rotation = QueryRotationStore(kv)
        val service = EngineQueryService(
            suggest = SuggestClient(fetch = { _, _, _ -> throw IllegalStateException("offline") }),
            memory = memory,
            rotation = rotation,
            clockMs = { 1000L },
        )
        val plan = PlatformPlan(
            source = "TIKTOK",
            targetQuota = 9,
            genericQuota = 9,
            explicitQuota = 0,
            genericItems = listOf(item("f", "fifqo")),
            explicitItems = emptyList(),
            queryBudget = 6,
        )
        val seen = LinkedHashSet<String>()
        val attempted = HashSet<String>()
        for (round in 1..3) {
            val qs = service.queriesFor(plan, round, count = 6, attempted = attempted, random = Random(round))
            assertEquals(6, qs.size)
            assertTrue(qs.all { it.menuItemLabel == "fifqo" })
            assertTrue(qs.none { q -> q.text.contains("documentary") || q.text.contains("highlights") })
            qs.forEach { q ->
                seen += q.text.lowercase()
                attempted += com.example.feeder.discovery.QueryHistoryCodec.normalizedKey(q.text)
            }
            service.markDispatched(qs, 1000L + round)
        }
        assertTrue("expected deep distinct query pool, got ${seen.size}: $seen", seen.size >= 15)
        assertEquals("fifqo", seen.first())
    }

    @Test
    fun `query service balances multi item menu equally and randomly without starvation`() = runBlocking {
        val kv = InMemoryEngineKeyValueStore()
        val memory = TopicMemoryStore(kv, clockMs = { 1L })
        memory.setCommonWord("nature", true)
        memory.setCommonWord("coffee", true)
        memory.setCommonWord("minecraft", true)
        val service = EngineQueryService(
            suggest = SuggestClient(fetch = { _, _, _ -> throw IllegalStateException("offline") }),
            memory = memory,
            rotation = QueryRotationStore(kv),
            clockMs = { 1L },
        )
        val items = listOf(item("1", "nature"), item("2", "coffee"), item("3", "minecraft"))
        val plan = PlatformPlan(
            source = "YOUTUBE",
            targetQuota = 10,
            genericQuota = 10,
            explicitQuota = 0,
            genericItems = items,
            explicitItems = emptyList(),
            queryBudget = 9,
        )
        val qs = service.queriesFor(plan, 1, count = 9, attempted = emptySet(), random = Random(5))
        assertEquals(9, qs.size)
        val counts = qs.groupingBy { it.menuItemId }.eachCount()
        assertEquals(setOf("1", "2", "3"), counts.keys)
        assertEquals(3, counts.values.max())
        assertEquals(3, counts.values.min())
        // Random order across rounds isn't identical every time.
        val orders = (1..8).map { round ->
            service.queriesFor(plan, round, count = 3, attempted = emptySet(), random = Random(round))
                .joinToString(",") { it.menuItemId }
        }.toSet()
        assertTrue(orders.size > 1)
    }

    @Test
    fun `topic memory is bounded and serializable`() {
        val kv = InMemoryEngineKeyValueStore()
        val memory = TopicMemoryStore(kv, clockMs = { 5L }, maxTopics = 3, maxSuggestions = 4, maxTerms = 4)
        for (i in 1..10) memory.recordSuggestions("topic$i", listOf("topic$i one", "topic$i two", "topic$i three"))
        val json = kv.getString("topic_memory_v2") ?: ""
        assertTrue(json.contains("topic10"))
        assertFalse(json.contains("topic1\"") || json.contains("topic2\"") || json.contains("topic3\""))
        assertNotNull(memory.snapshot("topic10").suggestions)
    }

    @Test
    fun `funnel telemetry serializes queried raw filtered deduped staged`() {
        val b = FunnelBuilder("TIKTOK", 2)
        b.addQueries(listOf("nature", "nature clips"))
        b.raw(20)
        b.filtered("relevance", 5)
        b.filtered("language", 2)
        b.deduped(3)
        b.staged(10)
        val funnel = b.build()
        assertEquals(2, funnel.queried)
        assertEquals(20, funnel.raw)
        assertEquals(7, funnel.filteredTotal)
        assertEquals(3, funnel.deduped)
        assertEquals(10, funnel.staged)
        val json = funnel.toJson()
        assertTrue(json.contains("\"queried\":2"))
        assertTrue(json.contains("\"filtered_by_reason\""))
        assertTrue(json.contains("\"deduped\":3"))
        assertTrue(funnel.toLogLine().startsWith("ENGINE_FUNNEL "))
    }

    @Test
    fun `suggestion precision rejects drift phrases but keeps proper noun expansions`() {
        assertTrue(SuggestClient.suggestionRelevant("nature sounds", "nature"))
        assertFalse(SuggestClient.suggestionRelevant("nature of daylight", "nature"))
        assertFalse(SuggestClient.suggestionRelevant("the nature song", "nature"))
        assertTrue(SuggestClient.suggestionRelevant("fifqo farma", "fifqo"))
        assertTrue(SuggestClient.suggestionRelevant("slovakia vs germany", "slovakia"))
        assertFalse(SuggestClient.suggestionRelevant("slovakiax", "slovakia"))
    }

    @Test
    fun `common topic suggestion selection uses video-native youtube leaders only`() {
        val client = SuggestClient()
        val bundle = SuggestClient.SuggestionBundle(
            youtube = listOf(
                "nature sounds", "nature music", "nature 4k", "nature documentary",
                "nature sounds relaxing music", "nature sounds for sleeping",
                "nature of daylight", "nature cooking", "nature boy",
            ),
            google = listOf("nature communications", "nature journal"),
        )
        val common = client.selectForClass(bundle, TopicClass.COMMON)
        assertEquals(
            listOf(
                "nature sounds", "nature music", "nature 4k", "nature documentary",
                "nature sounds relaxing music", "nature sounds for sleeping",
            ),
            common,
        )
        val proper = client.selectForClass(bundle, TopicClass.PROPER)
        assertTrue(proper.contains("nature sounds"))
        assertTrue(proper.contains("nature communications"))
    }

    @Test
    fun `dictionary probe failures are cached so offline runs do not retry every time`() {
        val kv = InMemoryEngineKeyValueStore()
        var now = 1_000L
        val memory = TopicMemoryStore(kv, clockMs = { now }, dictionaryProbeTtlMs = 10_000L)
        assertTrue(memory.needsDictionaryProbe("nature"))
        memory.recordDictionaryProbe("nature", null)
        assertEquals(null, memory.snapshot("nature").commonWord)
        assertFalse(memory.needsDictionaryProbe("nature"))
        now += 11_000L
        assertTrue(memory.needsDictionaryProbe("nature"))
        memory.recordDictionaryProbe("nature", true)
        assertEquals(true, memory.snapshot("nature").commonWord)
        assertFalse(memory.needsDictionaryProbe("nature"))
    }

    @Test
    fun `old loose suggestion cache is refreshed once under new precision version`() {
        val kv = InMemoryEngineKeyValueStore()
        val memory = TopicMemoryStore(kv, clockMs = { 5_000L })
        memory.recordSuggestions("nature", listOf("nature sounds"))
        // Rewind cache version to simulate legacy drift cache.
        val raw = kv.getString("topic_memory_v2")!!.replace("\"suggestVersion\":2", "\"suggestVersion\":1")
        kv.putString("topic_memory_v2", raw)
        assertTrue(memory.needsSuggestions("nature"))
        memory.recordSuggestions("nature", listOf("nature 4k"))
        assertEquals(listOf("nature 4k"), memory.snapshot("nature").suggestions)
        assertFalse(memory.needsSuggestions("nature"))
    }
}
