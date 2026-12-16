package com.example.feeder.ai

import com.example.feeder.storage.EmbeddingTable
import com.example.feeder.storage.StoredEmbedding
import com.example.feeder.storage.StoredMenuItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SemanticProfilePolicyTest {

    private val model = "minilm:v1"
    private val dim = 3

    private fun row(
        key: String,
        vector: FloatArray,
        kind: String = SemanticProfilePolicy.KIND_TOPIC,
        modelId: String = model,
        dims: Int = dim,
        updatedAt: Long = 0,
    ) = StoredEmbedding(
        key = key,
        kind = kind,
        model = modelId,
        dim = dims,
        vector = EmbeddingTable.encodeVector(vector),
        updatedAt = updatedAt,
    )

    private fun topic(id: String, name: String, weight: Double = 0.5) =
        StoredMenuItem(id = id, topic = name, weight = weight)

    private fun facet(
        id: String,
        label: String,
        weight: Double = 0.5,
        state: String = FacetState.ACTIVE,
        lastSeen: Long = 0,
    ) = UserFacet(
        id = id,
        label = label,
        weight = weight,
        state = state,
        lastSeen = lastSeen,
    )

    private fun aggregate(
        rows: List<StoredEmbedding>,
        menu: List<StoredMenuItem> = emptyList(),
        facets: List<UserFacet> = emptyList(),
        eatLabels: Map<String, String> = emptyMap(),
        maxInterests: Int = SemanticProfilePolicy.MAX_INTERESTS,
        nowMs: Long = 0,
    ) = SemanticProfilePolicy.aggregate(
        rows = rows,
        menuItems = menu,
        facets = facets,
        eatLabels = eatLabels,
        modelId = model,
        dim = dim,
        maxInterests = maxInterests,
        nowMs = nowMs,
    )

    // ------------------------------------------------------------------
    // Aggregation
    // ------------------------------------------------------------------

    @Test
    fun `aggregates topic and facet rows with labels and weights`() {
        val out = aggregate(
            rows = listOf(
                row("topic:t1", floatArrayOf(1f, 0f, 0f)),
                row("facet:f1", floatArrayOf(0f, 1f, 0f), kind = SemanticProfilePolicy.KIND_FACET),
            ),
            menu = listOf(topic("t1", "Rain World", 0.8)),
            facets = listOf(facet("f1", "speedrun", 0.5)),
        )
        assertEquals(listOf("Rain World", "speedrun"), out.map { it.label })
        assertEquals(0.8, out[0].weight, 1e-9)
        assertEquals(0.5, out[1].weight, 1e-9)
        assertEquals(SemanticProfilePolicy.KIND_TOPIC, out[0].kind)
        assertEquals(SemanticProfilePolicy.KIND_FACET, out[1].kind)
    }

    @Test
    fun `rows from another model or dimension are ignored`() {
        val out = aggregate(
            rows = listOf(
                row("topic:t1", floatArrayOf(1f, 0f, 0f), modelId = "other:v1"),
                row("topic:t2", floatArrayOf(1f, 0f, 0f), dims = 4),
                row("topic:t3", floatArrayOf(0f, 1f, 0f)),
            ),
            menu = listOf(topic("t1", "a"), topic("t2", "b"), topic("t3", "c")),
        )
        assertEquals(listOf("c"), out.map { it.label })
    }

    @Test
    fun `corrupt vectors blank labels and orphan rows are skipped`() {
        val out = aggregate(
            rows = listOf(
                StoredEmbedding("topic:t1", model = model, dim = dim, vector = "not-base64"),
                row("topic:t2", floatArrayOf(1f, 0f, 0f)),
                row("topic:missing", floatArrayOf(0f, 1f, 0f)),
                row("facet:f1", floatArrayOf(0f, 0f, 1f), kind = SemanticProfilePolicy.KIND_FACET),
            ),
            menu = listOf(topic("t1", "valid id, bad bytes"), topic("t2", "   ")),
            facets = listOf(facet("f1", "  ")),
        )
        assertTrue(out.isEmpty())
    }

    @Test
    fun `dormant facets are not indexed`() {
        val out = aggregate(
            rows = listOf(
                row("facet:f1", floatArrayOf(1f, 0f, 0f), kind = SemanticProfilePolicy.KIND_FACET),
            ),
            facets = listOf(facet("f1", "hidden", state = FacetState.DORMANT)),
        )
        assertTrue(out.isEmpty())
    }

    @Test
    fun `near-duplicate interests merge into the strongest label`() {
        val out = aggregate(
            rows = listOf(
                row("topic:t1", floatArrayOf(1f, 0f, 0f)),
                row("topic:t2", floatArrayOf(1f, 0.1f, 0f)),
            ),
            menu = listOf(topic("t1", "first", 0.5), topic("t2", "second", 0.6)),
        )
        assertEquals(1, out.size)
        assertEquals("second", out[0].label)
        assertEquals(0.6, out[0].weight, 1e-9)
        assertTrue(EmbeddingTable.cosine(out[0].vector, floatArrayOf(1f, 0f, 0f)) > 0.99)
    }

    @Test
    fun `a merged facet never renames a menu topic`() {
        val out = aggregate(
            rows = listOf(
                row("topic:t1", floatArrayOf(1f, 0f, 0f)),
                row(
                    "facet:f1",
                    floatArrayOf(1f, 0.05f, 0f),
                    kind = SemanticProfilePolicy.KIND_FACET,
                ),
            ),
            menu = listOf(topic("t1", "rain world", 0.4)),
            facets = listOf(facet("f1", "noisy facet label", 0.9)),
        )
        assertEquals(1, out.size)
        assertEquals("rain world", out[0].label)
        assertEquals(SemanticProfilePolicy.KIND_TOPIC, out[0].kind)
        assertEquals(0.9, out[0].weight, 1e-9)
    }

    @Test
    fun `distinct interests are capped by weight`() {
        val out = aggregate(
            rows = listOf(
                row("topic:t1", floatArrayOf(1f, 0f, 0f)),
                row("topic:t2", floatArrayOf(0f, 1f, 0f)),
                row("topic:t3", floatArrayOf(0f, 0f, 1f)),
            ),
            menu = listOf(topic("t1", "low", 0.3), topic("t2", "high", 0.9), topic("t3", "mid", 0.5)),
            maxInterests = 2,
        )
        assertEquals(listOf("high", "mid"), out.map { it.label })
    }

    @Test
    fun `video rows use the eat label and decay with recency`() {
        val url = "https://youtu.be/a"
        val now = 400L * 24 * 3600 * 1000
        val fresh = aggregate(
            rows = listOf(
                row(
                    SemanticProfilePolicy.videoKey(url),
                    floatArrayOf(1f, 0f, 0f),
                    kind = SemanticProfilePolicy.KIND_VIDEO,
                    updatedAt = now,
                ),
            ),
            eatLabels = mapOf(url to "Rain World speedrun"),
            nowMs = now,
        )
        val old = aggregate(
            rows = listOf(
                row(
                    SemanticProfilePolicy.videoKey(url),
                    floatArrayOf(1f, 0f, 0f),
                    kind = SemanticProfilePolicy.KIND_VIDEO,
                    updatedAt = now - 180L * 24 * 3600 * 1000,
                ),
            ),
            eatLabels = mapOf(url to "Rain World speedrun"),
            nowMs = now,
        )
        assertEquals("Rain World speedrun", fresh.single().label)
        assertEquals(SemanticProfilePolicy.VIDEO_WEIGHT, fresh.single().weight, 1e-9)
        assertEquals(SemanticProfilePolicy.VIDEO_WEIGHT / 2.0, old.single().weight, 1e-9)
        // Without a readable eat title the raw vector is not indexed.
        assertTrue(aggregate(listOf(row(SemanticProfilePolicy.videoKey(url), floatArrayOf(1f, 0f, 0f)))).isEmpty())
    }

    @Test
    fun `hostile menu weights are clamped or dropped`() {
        val nan = aggregate(
            rows = listOf(row("topic:t1", floatArrayOf(1f, 0f, 0f))),
            menu = listOf(topic("t1", "nan", Double.NaN)),
        )
        assertTrue(nan.isEmpty())
        val negative = aggregate(
            rows = listOf(row("topic:t1", floatArrayOf(1f, 0f, 0f))),
            menu = listOf(topic("t1", "negative", -1.0)),
        )
        assertTrue(negative.isEmpty())
        val huge = aggregate(
            rows = listOf(row("topic:t1", floatArrayOf(1f, 0f, 0f))),
            menu = listOf(topic("t1", "huge", 5.0)),
        )
        assertEquals(1.0, huge.single().weight, 1e-9)
    }

    @Test
    fun `empty or inconsistent input yields an empty profile`() {
        assertTrue(SemanticProfilePolicy.aggregate(rows = emptyList(), modelId = model, dim = dim).isEmpty())
        assertTrue(SemanticProfilePolicy.aggregate(rows = emptyList(), modelId = "", dim = dim).isEmpty())
        assertTrue(SemanticProfilePolicy.aggregate(rows = emptyList(), modelId = model, dim = 0).isEmpty())
    }

    @Test
    fun `aggregation is deterministic regardless of row order`() {
        val rows = listOf(
            row("topic:t1", floatArrayOf(1f, 0f, 0f)),
            row("topic:t2", floatArrayOf(0f, 1f, 0f)),
            row("topic:t3", floatArrayOf(0f, 0f, 1f)),
        )
        val menu = listOf(topic("t1", "a", 0.4), topic("t2", "b", 0.4), topic("t3", "c", 0.4))
        val forward = aggregate(rows, menu)
        val backward = aggregate(rows.reversed(), menu)
        assertEquals(forward.map { it.key }, backward.map { it.key })
        assertEquals(forward.map { it.label }, backward.map { it.label })
    }

    // ------------------------------------------------------------------
    // Score mapping and text
    // ------------------------------------------------------------------

    @Test
    fun `match score maps the noise floor to zero and full match to one`() {
        assertEquals(0.0, SemanticProfilePolicy.matchScore(0.0), 0.0)
        assertEquals(0.0, SemanticProfilePolicy.matchScore(SemanticProfilePolicy.NOISE_FLOOR), 0.0)
        assertEquals(0.5, SemanticProfilePolicy.matchScore(0.5), 1e-9)
        assertEquals(1.0, SemanticProfilePolicy.matchScore(SemanticProfilePolicy.FULL_MATCH), 0.0)
        assertEquals(1.0, SemanticProfilePolicy.matchScore(2.0), 0.0)
        assertEquals(0.0, SemanticProfilePolicy.matchScore(Double.NaN), 0.0)
        assertEquals(0.0, SemanticProfilePolicy.matchScore(Double.POSITIVE_INFINITY), 0.0)
    }

    @Test
    fun `normalize rejects hostile vectors`() {
        assertTrue(SemanticProfilePolicy.normalize(null) == null)
        assertTrue(SemanticProfilePolicy.normalize(FloatArray(0)) == null)
        assertTrue(SemanticProfilePolicy.normalize(floatArrayOf(0f, 0f)) == null)
        assertTrue(SemanticProfilePolicy.normalize(floatArrayOf(Float.NaN, 1f)) == null)
        assertEquals(1.0, SemanticProfilePolicy.normalize(floatArrayOf(3f, 4f))!!.let {
            it[0] * it[0] + it[1] * it[1]
        }.toDouble(), 1e-6)
    }

    @Test
    fun `candidate text is collapsed and bounded`() {
        assertEquals(
            "Rain World by gamer",
            SemanticProfilePolicy.candidateText("  Rain   World ", "gamer", "  "),
        )
        val long = SemanticProfilePolicy.candidateText("t", "c", "x".repeat(2000))
        assertEquals(SemanticProfilePolicy.MAX_TEXT_CHARS, long.length)
        assertFalse(long.contains("\n"))
        assertEquals("", SemanticProfilePolicy.candidateText(" ", "", ""))
    }
}
