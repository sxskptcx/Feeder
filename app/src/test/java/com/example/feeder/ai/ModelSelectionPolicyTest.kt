package com.example.feeder.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelSelectionPolicyTest {

    private val low = setOf(ModelCatalog.QWEN3_0_6B.id)
    private val mid = low + ModelCatalog.LLAMA_3_2_1B.id + ModelCatalog.GEMMA_4_E2B.id
    private val high = mid + ModelCatalog.QWEN3_8B.id

    @Test
    fun recommendationFollowsRamBoundaries() {
        assertEquals(ModelCatalog.QWEN3_0_6B.id, ModelSelectionPolicy.recommendedId(1024))
        assertEquals(ModelCatalog.LLAMA_3_2_1B.id, ModelSelectionPolicy.recommendedId(4096))
        assertEquals(ModelCatalog.GEMMA_4_E2B.id, ModelSelectionPolicy.recommendedId(8192))
        assertEquals(ModelCatalog.QWEN3_8B.id, ModelSelectionPolicy.recommendedId(12288))
        assertEquals(ModelCatalog.QWEN3_0_6B.id, ModelSelectionPolicy.recommendedId(-5))
    }

    @Test
    fun fitsIsARamComparison() {
        assertTrue(ModelSelectionPolicy.fits(ModelCatalog.GEMMA_4_E2B, 8192))
        assertFalse(ModelSelectionPolicy.fits(ModelCatalog.QWEN3_8B, 8192))
        assertTrue(ModelSelectionPolicy.fits(ModelCatalog.QWEN3_0_6B, 2048))
        assertFalse(ModelSelectionPolicy.fits(ModelCatalog.QWEN3_0_6B, 0))
    }

    @Test
    fun explicitInstalledChoiceWins() {
        val choice = ModelSelectionPolicy.choose(
            ModelCatalog.GEMMA_4_E2B.id,
            high,
            totalRamMb = 12288,
        )
        assertEquals(ModelCatalog.GEMMA_4_E2B.id, choice.activeId)
        assertFalse(choice.fellBack)
    }

    @Test
    fun uninstalledChoiceFallsBackToLargestFitting() {
        val choice = ModelSelectionPolicy.choose(
            ModelCatalog.QWEN3_8B.id,
            mid,
            totalRamMb = 12288,
        )
        assertEquals(ModelCatalog.GEMMA_4_E2B.id, choice.activeId)
        assertTrue(choice.fellBack)
        assertTrue(choice.reason.contains("not installed"))
    }

    @Test
    fun aModelThatDoesNotFitIsNeverRun() {
        val choice = ModelSelectionPolicy.choose(
            ModelCatalog.QWEN3_8B.id,
            high,
            totalRamMb = 4096,
        )
        assertEquals(ModelCatalog.LLAMA_3_2_1B.id, choice.activeId)
        assertTrue(choice.fellBack)

        val tooTight = ModelSelectionPolicy.choose(
            "",
            setOf(ModelCatalog.QWEN3_8B.id),
            totalRamMb = 4096,
        )
        assertNull(tooTight.activeId)
        assertTrue(tooTight.reason.contains("RAM"))
    }

    @Test
    fun nothingInstalledMeansNoActiveModel() {
        val choice = ModelSelectionPolicy.choose("", emptySet(), totalRamMb = 12288)
        assertNull(choice.activeId)
        assertFalse(choice.fellBack)
        assertTrue(choice.reason.contains("No text model"))
    }
}
