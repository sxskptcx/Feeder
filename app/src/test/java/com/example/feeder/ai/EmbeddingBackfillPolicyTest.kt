package com.example.feeder.ai

import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.EmbeddingTable
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredEmbedding
import com.example.feeder.storage.StoredMenuItem
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbeddingBackfillPolicyTest {

    private val model = "minilm:v1"
    private val dim = 3

    private fun eat(
        url: String,
        timestamp: Long,
        title: String = "Rain World speedrun",
        creator: String = "gamer",
        evidence: EatEvidence? = null,
    ) = StoredEatEvent(
        videoId = "v-$url",
        platform = "YOUTUBE",
        pageUrl = url,
        title = title,
        creator = creator,
        timestamp = timestamp,
        foodEmoji = "🍕",
        evidence = evidence,
    )

    private fun topic(
        id: String,
        text: String,
        lastEaten: Long = 0,
        category: String = "",
    ) = StoredMenuItem(id = id, topic = text, lastEaten = lastEaten, category = category)

    private fun row(
        key: String,
        updatedAt: Long = 0,
        modelId: String = model,
        dims: Int = dim,
    ) = StoredEmbedding(
        key = key,
        kind = EmbeddingBackfillPolicy.KIND_VIDEO,
        model = modelId,
        dim = dims,
        vector = EmbeddingTable.encodeVector(FloatArray(dims) { 1f }),
        updatedAt = updatedAt,
    )

    private fun plan(
        eats: List<StoredEatEvent> = emptyList(),
        topics: List<StoredMenuItem> = emptyList(),
        menuUpdatedAt: Long = 0,
        existing: List<StoredEmbedding> = emptyList(),
        maxEatVectors: Int = EmbeddingBackfillPolicy.MAX_EAT_VECTORS,
        facets: List<UserFacet> = emptyList(),
        imageUpdatedAt: Long = 0,
    ) = EmbeddingBackfillPolicy.plan(
        eats = eats,
        menuItems = topics,
        menuUpdatedAt = menuUpdatedAt,
        existing = existing,
        modelId = model,
        dim = dim,
        maxEatVectors = maxEatVectors,
        facets = facets,
        imageUpdatedAt = imageUpdatedAt,
    )

    @Test
    fun `eat text merges title creator and evidence and is bounded`() {
        val text = EmbeddingBackfillPolicy.eatText(
            eat(
                "https://youtu.be/abc",
                1,
                title = "  Rain   World\nspeedrun ",
                creator = "gamer",
                evidence = EatEvidence(
                    tags = listOf("platformer", "indie"),
                    categories = listOf("Gaming"),
                    description = "a very hard game",
                ),
            ),
        )
        assertTrue(text.contains("Rain World speedrun"))
        assertTrue(text.contains("by gamer"))
        assertTrue(text.contains("platformer indie"))
        assertTrue(text.contains("Gaming"))
        assertTrue(text.contains("a very hard game"))
        assertFalse(text.contains("\n"))
        assertTrue(text.length <= EmbeddingBackfillPolicy.MAX_TEXT_CHARS)
        assertEquals(
            EmbeddingBackfillPolicy.MAX_TEXT_CHARS,
            EmbeddingBackfillPolicy.eatText(eat("u", 1, title = "x".repeat(2000))).length,
        )
    }

    @Test
    fun `topic text includes a real category but not the uncategorized placeholder`() {
        assertEquals(
            "Rain World Gaming",
            EmbeddingBackfillPolicy.topicText(topic("t1", "Rain World", category = "Gaming")),
        )
        assertEquals(
            "Rain World",
            EmbeddingBackfillPolicy.topicText(topic("t1", "Rain World", category = "Uncategorized")),
        )
        assertEquals("", EmbeddingBackfillPolicy.topicText(topic("t1", "   ")))
    }

    @Test
    fun `keys are stable and namespaced`() {
        assertEquals("video:https://x.com/a", EmbeddingBackfillPolicy.eatKey("https://x.com/a"))
        assertEquals("topic:42", EmbeddingBackfillPolicy.topicKey("42"))
    }

    @Test
    fun `missing rows are planned with their kind and text`() {
        val result = plan(
            eats = listOf(eat("https://a", 10)),
            topics = listOf(topic("t1", "Rain World")),
        )
        assertEquals(2, result.jobs.size)
        assertEquals(setOf("video:https://a", "topic:t1"), result.jobs.map { it.key }.toSet())
        assertEquals(
            EmbeddingBackfillPolicy.KIND_TOPIC,
            result.jobs.first { it.key == "topic:t1" }.kind,
        )
        assertEquals(1, result.eatVectors)
        assertEquals(1, result.topicVectors)
        assertTrue(result.needsWrite)
    }

    @Test
    fun `up-to-date rows are not re-embedded`() {
        val event = eat("https://a", 10)
        val existing = listOf(row("video:https://a", updatedAt = 10))
        val result = plan(eats = listOf(event), existing = existing)
        assertTrue(result.jobs.isEmpty())
        assertFalse(result.needsWrite)
        assertEquals(setOf("video:https://a"), result.keepKeys)
    }

    @Test
    fun `newer evidence re-embeds an existing row`() {
        val event = eat("https://a", 10, evidence = EatEvidence(enrichedAt = 50))
        val stale = plan(eats = listOf(event), existing = listOf(row("video:https://a", 10)))
        assertEquals(listOf("video:https://a"), stale.jobs.map { it.key })
        assertEquals(50, stale.jobs.single().updatedAt)

        val fresh = plan(eats = listOf(event), existing = listOf(row("video:https://a", 50)))
        assertTrue(fresh.jobs.isEmpty())
    }

    @Test
    fun `a menu edit re-embeds topic rows`() {
        val topics = listOf(topic("t1", "Rain World"))
        val existing = listOf(row("topic:t1", updatedAt = 10))
        assertTrue(plan(topics = topics, menuUpdatedAt = 10, existing = existing).jobs.isEmpty())
        assertEquals(
            listOf("topic:t1"),
            plan(topics = topics, menuUpdatedAt = 11, existing = existing).jobs.map { it.key },
        )
    }

    @Test
    fun `a changed model or dimension re-embeds and drops incompatible rows`() {
        val eats = listOf(eat("https://a", 10))
        val existing = listOf(row("video:https://a", 10, modelId = "other", dims = 3))
        val result = plan(eats = eats, existing = existing)
        assertEquals(listOf("video:https://a"), result.jobs.map { it.key })

        val rows = EmbeddingBackfillPolicy.integrate(
            existing = existing,
            plan = result,
            vectors = mapOf("video:https://a" to floatArrayOf(1f, 0f, 0f)),
            modelId = model,
            dim = dim,
        )
        assertEquals(1, rows.size)
        assertEquals(model, rows.single().model)
    }

    @Test
    fun `eat vectors are capped newest first while topics are always kept`() {
        val eats = listOf(eat("https://old", 1), eat("https://mid", 2), eat("https://new", 3))
        val topics = listOf(topic("t1", "Rain World"))
        val existing = eats.map { row("video:${it.pageUrl}", it.timestamp) } +
            row("topic:t1", updatedAt = 1)
        val result = plan(
            eats = eats,
            topics = topics,
            menuUpdatedAt = 1,
            existing = existing,
            maxEatVectors = 2,
        )
        assertEquals(setOf("video:https://new", "video:https://mid", "topic:t1"), result.keepKeys)
        assertEquals(listOf("video:https://old"), result.droppedKeys)
        assertEquals(2, result.eatVectors)
        assertEquals(1, result.topicVectors)
    }

    @Test
    fun `duplicate eats of one page dedupe to the newest event`() {
        val result = plan(
            eats = listOf(
                eat("https://a", 10, title = "old"),
                eat("https://a", 20, title = "new"),
            ),
        )
        assertEquals(1, result.jobs.size)
        assertEquals(20, result.jobs.single().updatedAt)
        assertTrue(result.jobs.single().text.contains("new"))
    }

    @Test
    fun `blank urls and blank model identity are skipped safely`() {
        assertTrue(plan(eats = listOf(eat("", 1))).jobs.isEmpty())

        val noModel = EmbeddingBackfillPolicy.plan(
            eats = listOf(eat("https://a", 1)),
            menuItems = emptyList(),
            menuUpdatedAt = 0,
            existing = listOf(row("video:https://a", 10)),
            modelId = "",
            dim = dim,
        )
        assertTrue(noModel.jobs.isEmpty())
        assertEquals(listOf("video:https://a"), noModel.droppedKeys)
    }

    @Test
    fun `hostile timestamps and a zero cap are clamped`() {
        val result = plan(
            eats = listOf(eat("https://a", -100)),
            existing = listOf(row("video:https://a", updatedAt = -5)),
        )
        assertEquals(0, result.jobs.single().updatedAt)

        val zeroCap = plan(eats = listOf(eat("https://a", 1)), maxEatVectors = 0)
        assertTrue(zeroCap.jobs.isEmpty())
        assertEquals(0, zeroCap.eatVectors)
    }

    @Test
    fun `integrate upserts vectors and prunes unreferenced rows`() {
        val existing = listOf(
            row("video:a", updatedAt = 1),
            row("video:b", updatedAt = 1),
        )
        val result = plan(
            eats = listOf(eat("https://a", 5), eat("https://c", 6)),
            existing = existing,
            maxEatVectors = 2,
        )
        val vectors = mapOf(
            "video:https://a" to floatArrayOf(1f, 0f, 0f),
            "video:https://c" to floatArrayOf(0f, 1f, 0f),
        )
        val rows = EmbeddingBackfillPolicy.integrate(existing, result, vectors, model, dim)
        assertEquals(2, rows.size)
        assertEquals(setOf("video:https://a", "video:https://c"), rows.map { it.key }.toSet())
        val decoded = EmbeddingTable.decodeVector(
            rows.first { it.key == "video:https://c" }.vector,
            dim,
        )
        assertArrayEquals(floatArrayOf(0f, 1f, 0f), decoded, 0f)
    }

    @Test
    fun `integrate ignores missing malformed and non-finite vectors`() {
        val plan = plan(eats = listOf(eat("https://a", 1)))
        val rows = EmbeddingBackfillPolicy.integrate(
            existing = emptyList(),
            plan = plan,
            vectors = mapOf(
                "video:https://a" to floatArrayOf(1f, Float.NaN, 0f),
            ),
            modelId = model,
            dim = dim,
        )
        assertTrue(rows.isEmpty())

        val wrongSize = EmbeddingBackfillPolicy.integrate(
            existing = emptyList(),
            plan = plan,
            vectors = mapOf("video:https://a" to floatArrayOf(1f, 2f)),
            modelId = model,
            dim = dim,
        )
        assertTrue(wrongSize.isEmpty())

        val missing = EmbeddingBackfillPolicy.integrate(
            existing = emptyList(),
            plan = plan,
            vectors = emptyMap(),
            modelId = model,
            dim = dim,
        )
        assertTrue(missing.isEmpty())
    }

    @Test
    fun `prune-only plans write when keys disappeared`() {
        val result = plan(
            eats = emptyList(),
            topics = emptyList(),
            existing = listOf(row("video:gone", 1)),
        )
        assertTrue(result.jobs.isEmpty())
        assertEquals(listOf("video:gone"), result.droppedKeys)
        assertTrue(result.needsWrite)

        val rows = EmbeddingBackfillPolicy.integrate(
            existing = listOf(row("video:gone", 1)),
            plan = result,
            vectors = emptyMap(),
            modelId = model,
            dim = dim,
        )
        assertTrue(rows.isEmpty())
    }

    @Test
    fun `a stored vector round-trips through the table`() {
        val result = plan(eats = listOf(eat("https://a", 1)))
        val vector = floatArrayOf(0.1f, -0.2f, 0.3f)
        val rows = EmbeddingBackfillPolicy.integrate(
            existing = emptyList(),
            plan = result,
            vectors = mapOf("video:https://a" to vector),
            modelId = model,
            dim = dim,
        )
        val stored = rows.single()
        assertNotNull(EmbeddingTable.decodeVector(stored.vector, dim))
        assertArrayEquals(vector, EmbeddingTable.decodeVector(stored.vector, dim)!!, 0f)
        assertEquals(1, stored.updatedAt)
    }

    // ------------------------------------------------------------------
    // User-image facets (Phase 3.0c)
    // ------------------------------------------------------------------

    private fun facet(
        id: String,
        label: String,
        state: String = FacetState.ACTIVE,
        lastSeen: Long = 0,
    ) = UserFacet(
        id = id,
        label = label,
        weight = 0.5,
        state = state,
        lastSeen = lastSeen,
    )

    @Test
    fun `active facets are planned with their own kind and pruned when gone`() {
        val facets = listOf(
            facet("f1", "Rain World"),
            facet("f2", "hidden", state = FacetState.DORMANT),
            facet("f3", "   "),
        )
        val result = plan(facets = facets, imageUpdatedAt = 10)
        assertEquals(listOf("facet:f1"), result.jobs.map { it.key })
        assertEquals(EmbeddingBackfillPolicy.KIND_FACET, result.jobs.single().kind)
        assertEquals("Rain World", result.jobs.single().text)
        assertEquals(10, result.jobs.single().updatedAt)
        assertEquals(1, result.facetVectors)
        assertTrue(result.keepKeys.contains("facet:f1"))

        val pruned = plan(existing = listOf(row("facet:f1", updatedAt = 10)))
        assertEquals(listOf("facet:f1"), pruned.droppedKeys)
    }

    @Test
    fun `a facet edit re-embeds only stale facet rows`() {
        val facets = listOf(facet("f1", "Rain World"))
        val existing = listOf(row("facet:f1", updatedAt = 10))
        assertTrue(plan(facets = facets, imageUpdatedAt = 10, existing = existing).jobs.isEmpty())
        assertEquals(
            listOf("facet:f1"),
            plan(facets = facets, imageUpdatedAt = 11, existing = existing).jobs.map { it.key },
        )
    }
}
