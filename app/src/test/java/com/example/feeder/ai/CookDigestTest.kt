package com.example.feeder.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CookDigestTest {

    private fun eat(
        title: String,
        vector: FloatArray,
        creator: String = "",
        platform: String = "YOUTUBE",
        tags: List<String> = emptyList(),
        language: String = "",
        durationSec: Int = 0,
    ) = CookDigest.Eat(vector, title, creator, platform, tags, language, durationSec)

    @Test
    fun similarEatsJoinOneCluster() {
        val clusters = CookDigest.cluster(
            listOf(
                eat("minecraft castle", floatArrayOf(1f, 0f)),
                eat("minecraft survival", floatArrayOf(0.98f, 0.05f)),
                eat("minecraft speedrun", floatArrayOf(0.95f, 0.1f)),
            ),
        )
        assertEquals(1, clusters.size)
        assertEquals(3, clusters.first().size)
    }

    @Test
    fun differentTopicsSplit() {
        val clusters = CookDigest.cluster(
            listOf(
                eat("minecraft", floatArrayOf(1f, 0f)),
                eat("jazz piano", floatArrayOf(0f, 1f)),
                eat("spacex launch", floatArrayOf(-1f, 0f)),
            ),
        )
        assertEquals(3, clusters.size)
        assertTrue(clusters.all { it.size == 1 })
    }

    @Test
    fun theCapIsRespectedAndNoEatIsDropped() {
        val eats = (0 until 8).map { i ->
            val angle = i * 0.7f
            eat("topic $i", floatArrayOf(kotlin.math.cos(angle), kotlin.math.sin(angle)))
        }
        val clusters = CookDigest.cluster(eats, maxClusters = 2)
        assertEquals(2, clusters.size)
        assertEquals(8, clusters.sumOf { it.size })
    }

    @Test
    fun nearDuplicateCentroidsAreMerged() {
        // Four directions: two pairs that end up close enough to merge.
        val clusters = CookDigest.cluster(
            listOf(
                eat("a", floatArrayOf(1f, 0f)),
                eat("b", floatArrayOf(0.9f, 0.1f)),
                eat("c", floatArrayOf(0f, 1f)),
                eat("d", floatArrayOf(0.1f, 0.9f)),
            ),
        )
        assertEquals(2, clusters.size)
    }

    @Test
    fun clusterMetadataIsAggregated() {
        val clusters = CookDigest.cluster(
            listOf(
                eat(
                    "dog adopts kitten",
                    floatArrayOf(1f, 0f),
                    creator = "The Dodo",
                    tags = listOf("dog", "kitten"),
                    language = "en",
                    durationSec = 180,
                ),
                eat(
                    "cat meets parrot",
                    floatArrayOf(0.99f, 0.01f),
                    creator = "The Dodo",
                    tags = listOf("cat", "parrot"),
                    language = "en",
                    durationSec = 240,
                ),
                eat(
                    "dog adopts kitten",
                    floatArrayOf(0.98f, 0.02f),
                    creator = "Other",
                    tags = listOf("dog"),
                    language = "de",
                    durationSec = 0,
                ),
            ),
        ).single()
        assertEquals(3, clusters.size)
        assertEquals(listOf("dog adopts kitten", "cat meets parrot"), clusters.titles.map { it })
        assertEquals("The Dodo", clusters.creators.first())
        assertEquals("dog", clusters.tags.first())
        assertEquals("en", clusters.languages.first())
        assertEquals(listOf("YOUTUBE"), clusters.platforms)
        assertEquals(210, clusters.averageDurationSec)
    }

    @Test
    fun renderIncludesHeaderAndLines() {
        val digest = CookDigest.render(
            listOf(
                eat("minecraft castle", floatArrayOf(1f, 0f), tags = listOf("minecraft")),
                eat("jazz piano", floatArrayOf(0f, 1f)),
            ),
        )
        assertEquals(2, digest.clustered)
        assertEquals(0, digest.withoutVector)
        assertTrue(digest.text.startsWith("Clustered from 2 eaten videos"))
        assertTrue(digest.text.contains("\"minecraft castle\""))
        assertTrue(digest.text.contains("tags=minecraft"))
        assertTrue(digest.text.contains("\"jazz piano\""))
    }

    @Test
    fun eatsWithoutUsableVectorsAreCountedNotDropped() {
        val digest = CookDigest.render(
            listOf(
                eat("good", floatArrayOf(1f, 0f)),
                eat("zero", floatArrayOf(0f, 0f)),
                eat("nan", floatArrayOf(Float.NaN, 1f)),
                eat("other dimension", floatArrayOf(1f, 0f, 0f)),
                eat("empty", FloatArray(0)),
            ),
        )
        assertEquals(1, digest.clustered)
        assertEquals(4, digest.withoutVector)
        assertTrue(digest.text.contains("4 without embeddings"))
    }

    @Test
    fun emptyInputRendersEmpty() {
        val digest = CookDigest.render(emptyList())
        assertEquals("", digest.text)
        assertTrue(digest.clusters.isEmpty())
    }

    @Test
    fun textIsBounded() {
        val eats = (0 until 40).map { i ->
            val angle = i * 0.31f
            eat(
                "a long topic title number $i " + "x".repeat(100),
                floatArrayOf(kotlin.math.cos(angle), kotlin.math.sin(angle)),
                tags = (0..20).map { "tag$it" },
            )
        }
        val digest = CookDigest.render(eats, maxChars = 500)
        assertTrue(digest.text.length <= 500)
        assertTrue(digest.clusters.isNotEmpty())
    }

    @Test
    fun clusteringIsDeterministic() {
        val eats = (0 until 30).map { i ->
            val angle = i * 0.4f
            eat("t$i", floatArrayOf(kotlin.math.cos(angle), kotlin.math.sin(angle)))
        }
        val first = CookDigest.cluster(eats).map { "${it.size}:${it.titles}" }
        val second = CookDigest.cluster(eats).map { "${it.size}:${it.titles}" }
        assertEquals(first, second)
    }

    @Test
    fun renderClustersRendersOnlySuppliedUnmatchedClusters() {
        val all = CookDigest.render(
            listOf(
                eat("minecraft castle", floatArrayOf(1f, 0f)),
                eat("jazz piano", floatArrayOf(0f, 1f)),
            ),
        )
        val unmatched = all.clusters.filter { cluster ->
            cluster.titles.any { it.contains("jazz") }
        }
        val text = CookDigest.renderClusters(unmatched)
        assertTrue(text.contains("Clustered from 1 eaten videos"))
        assertTrue(text.contains("jazz piano"))
        assertTrue(!text.contains("minecraft castle"))
        assertEquals("", CookDigest.renderClusters(emptyList(), totalEats = 0))
    }

    @Test
    fun normalizeHandlesHostileVectors() {
        assertEquals(null, CookDigest.normalize(FloatArray(0)))
        assertEquals(null, CookDigest.normalize(floatArrayOf(0f, 0f)))
        assertEquals(null, CookDigest.normalize(floatArrayOf(Float.NaN, 1f)))
        val unit = CookDigest.normalize(floatArrayOf(3f, 4f))!!
        assertTrue(abs(unit[0] - 0.6f) < 1e-6)
        assertTrue(abs(unit[1] - 0.8f) < 1e-6)
    }
}
