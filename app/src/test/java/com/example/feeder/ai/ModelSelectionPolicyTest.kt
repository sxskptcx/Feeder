package com.example.feeder.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelSelectionPolicyTest {

    private val low = setOf(ModelCatalog.QWEN3_0_6B.id)
    private val mid = low +
        ModelCatalog.LLAMA_3_2_1B.id +
        ModelCatalog.GEMMA_4_E2B.id +
        ModelCatalog.QWEN3_4B_ABLITERATED.id

    @Test
    fun recommendationFollowsRamBoundaries() {
        assertEquals(ModelCatalog.QWEN3_0_6B.id, ModelSelectionPolicy.recommendedId(1024))
        assertEquals(ModelCatalog.LLAMA_3_2_1B.id, ModelSelectionPolicy.recommendedId(4096))
        assertEquals(
            ModelCatalog.QWEN3_4B_ABLITERATED.id,
            ModelSelectionPolicy.recommendedId(6144),
        )
        assertEquals(
            ModelCatalog.QWEN3_4B_ABLITERATED.id,
            ModelSelectionPolicy.recommendedId(12288),
        )
        assertEquals(ModelCatalog.QWEN3_0_6B.id, ModelSelectionPolicy.recommendedId(-5))
    }

    @Test
    fun fitsIsARamComparison() {
        assertTrue(ModelSelectionPolicy.fits(ModelCatalog.QWEN3_4B_ABLITERATED, 8192))
        assertFalse(ModelSelectionPolicy.fits(ModelCatalog.QWEN3_4B_ABLITERATED, 4096))
        assertTrue(ModelSelectionPolicy.fits(ModelCatalog.QWEN3_0_6B, 2048))
        assertFalse(ModelSelectionPolicy.fits(ModelCatalog.QWEN3_0_6B, 0))
    }

    @Test
    fun explicitInstalledChoiceWins() {
        val choice = ModelSelectionPolicy.choose(
            ModelCatalog.LLAMA_3_2_1B.id,
            mid,
            totalRamMb = 12288,
        )
        assertEquals(ModelCatalog.LLAMA_3_2_1B.id, choice.activeId)
        assertFalse(choice.fellBack)
    }

    @Test
    fun uninstalledChoiceFallsBackToTheRecommendation() {
        val choice = ModelSelectionPolicy.choose("gone", mid, totalRamMb = 12288)
        assertEquals(ModelCatalog.QWEN3_4B_ABLITERATED.id, choice.activeId)
        assertTrue(choice.fellBack)
        assertTrue(choice.reason.contains("not installed"))
    }

    @Test
    fun aModelThatDoesNotFitIsNeverRun() {
        val tooTight = ModelSelectionPolicy.choose(
            "",
            setOf(ModelCatalog.QWEN3_4B_ABLITERATED.id),
            totalRamMb = 4096,
        )
        assertNull(tooTight.activeId)
        assertTrue(tooTight.reason.contains("RAM"))

        val smaller = ModelSelectionPolicy.choose("", mid, totalRamMb = 4096)
        assertEquals(ModelCatalog.LLAMA_3_2_1B.id, smaller.activeId)
    }

    @Test
    fun nothingInstalledMeansNoActiveModel() {
        val choice = ModelSelectionPolicy.choose("", emptySet(), totalRamMb = 12288)
        assertNull(choice.activeId)
        assertFalse(choice.fellBack)
        assertTrue(choice.reason.contains("No text model"))
    }
}
