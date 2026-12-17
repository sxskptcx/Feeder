package com.example.feeder.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileCleanupPolicyTest {

    private fun facet(
        label: String,
        eats: Int = 1,
        modelWeight: Double = 0.0,
        userEdited: Boolean = false,
    ) = UserFacet(
        id = UserImagePolicy.facetId(FacetKind.TOPIC, label),
        kind = FacetKind.TOPIC,
        label = label,
        eats = eats,
        modelWeight = modelWeight,
        userEdited = userEdited,
        lastSeen = 1_000,
    )

    private fun image(vararg facets: UserFacet) = UserImage(
        generation = 5,
        summary = "A model summary",
        summarySource = UserImage.SUMMARY_MODEL,
        facets = facets.toList(),
        formats = mapOf("documentary" to 0.5, "shorts" to 0.5),
        languages = mapOf("de" to 0.3, "en" to 0.7),
        suppressed = listOf(
            SuppressedFacet(label = "hidden thing", reason = "not_interested"),
        ),
        updatedAt = 1_000,
    )

    @Test
    fun keepsModelRepeatedAndUserFacets() {
        val result = ProfileCleanupPolicy.afterCook(
            image(
                facet("noise"),
                facet("repeated", eats = 2),
                facet("model topic", modelWeight = 0.2),
                facet("my topic", userEdited = true),
            ),
            nowMs = 2_000,
        )
        assertEquals(
            setOf("repeated", "model topic", "my topic"),
            result.image.facets.map { it.label }.toSet(),
        )
        assertEquals(3, result.kept)
        assertEquals(1, result.dropped)
        assertEquals(6, result.image.generation)
    }

    @Test
    fun preservesSummarySuppressionsAndDistributions() {
        val result = ProfileCleanupPolicy.afterCook(image(facet("noise")), nowMs = 2_000)
        assertEquals("A model summary", result.image.summary)
        assertEquals(UserImage.SUMMARY_MODEL, result.image.summarySource)
        assertEquals(listOf("hidden thing"), result.image.suppressed.map { it.label })
        assertEquals(0.5, result.image.formats["documentary"] ?: 0.0, 1e-9)
        assertEquals(0.3, result.image.languages["de"] ?: 0.0, 1e-9)
        assertEquals(2_000, result.image.updatedAt)
    }

    @Test
    fun anEmptyImageStaysEmpty() {
        val result = ProfileCleanupPolicy.afterCook(UserImage())
        assertTrue(result.image.facets.isEmpty())
        assertEquals(0, result.dropped)
    }

    @Test
    fun signaturesOfDroppedFacetsArePruned() {
        val a = facet("a", eats = 2)
        val b = facet("b")
        val withSignature = image(a, b).copy(
            signatures = listOf(
                InterestSignature(facets = listOf(a.id, b.id), eats = 1, lastSeen = 1_000),
            ),
        )
        val result = ProfileCleanupPolicy.afterCook(withSignature)
        assertTrue(result.image.facets.none { it.label == "b" })
        assertTrue(result.image.signatures.isEmpty())
    }
}
