package com.example.feeder.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelSelectionPolicyTest {

    private val fold = DeviceBackendPolicy.Device(
        socModel = "SM8650",
        socManufacturer = "Qualcomm",
        totalRamMb = 12_288,
        abis = listOf("arm64-v8a"),
        nativeAvailable = true,
    )
    private val exynos8gb = DeviceBackendPolicy.Device(
        socModel = "Exynos 2400",
        socManufacturer = "Samsung",
        totalRamMb = 8_192,
        abis = listOf("arm64-v8a"),
        nativeAvailable = true,
    )
    private val low = setOf(ModelCatalog.QWEN3_0_6B.id)
    private val mid = low +
        ModelCatalog.QWEN3_0_6B_ABLITERATED.id +
        ModelCatalog.LLAMA_3_2_1B.id +
        ModelCatalog.GEMMA_4_E2B.id +
        ModelCatalog.QWEN3_1_7B_ABLITERATED.id +
        ModelCatalog.QWEN3_4B_ABLITERATED.id

    @Test
    fun recommendationFollowsRamAndSocTiers() {
        assertEquals(ModelCatalog.QWEN3_0_6B.id, ModelSelectionPolicy.recommendedId(1024))
        assertEquals(
            ModelCatalog.QWEN3_0_6B_ABLITERATED.id,
            ModelSelectionPolicy.recommendedId(2048),
        )
        assertEquals(
            ModelCatalog.LLAMA_3_2_1B.id,
            ModelSelectionPolicy.recommendedId(4096),
        )
        // Non-Hexagon 8 GB mid-tier: 1.7B, never the 4B CPU trap.
        assertEquals(
            ModelCatalog.QWEN3_1_7B_ABLITERATED.id,
            ModelSelectionPolicy.recommendedId(exynos8gb),
        )
        // Hexagon flagship: the 4B is fast on the NPU.
        assertEquals(
            ModelCatalog.QWEN3_4B_ABLITERATED.id,
            ModelSelectionPolicy.recommendedId(fold),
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
            fold,
        )
        assertEquals(ModelCatalog.LLAMA_3_2_1B.id, choice.activeId)
        assertFalse(choice.fellBack)
    }

    @Test
    fun uninstalledChoiceFallsBackToTheRecommendation() {
        val choice = ModelSelectionPolicy.choose("gone", mid, fold)
        assertEquals(ModelCatalog.QWEN3_4B_ABLITERATED.id, choice.activeId)
        assertTrue(choice.fellBack)
        assertTrue(choice.reason.contains("not installed"))
    }

    @Test
    fun midTierCpuNeverAutoSelectsThe4B() {
        val choice = ModelSelectionPolicy.choose("", mid, exynos8gb)
        assertEquals(ModelCatalog.QWEN3_1_7B_ABLITERATED.id, choice.activeId)
        // Even if the 1.7B were missing, the 4B is skipped for a smaller CPU model.
        val without17 = ModelSelectionPolicy.choose(
            "",
            setOf(
                ModelCatalog.QWEN3_4B_ABLITERATED.id,
                ModelCatalog.LLAMA_3_2_1B.id,
            ),
            exynos8gb,
        )
        assertEquals(ModelCatalog.LLAMA_3_2_1B.id, without17.activeId)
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

    @Test
    fun queryTaskRoutesToTheLightAbliteratedModelWhenInstalled() {
        val installed = setOf(
            ModelCatalog.QWEN3_4B_ABLITERATED.id,
            ModelCatalog.QWEN3_0_6B_ABLITERATED.id,
        )
        val queries = ModelSelectionPolicy.route(AiTask.RandomQueries, "", installed, fold)
        assertEquals(ModelCatalog.QWEN3_0_6B_ABLITERATED.id, queries.activeId)
        assertTrue(queries.reason.contains("Discovery queries"))
        val cook = ModelSelectionPolicy.route(AiTask.MenuRebuild, "", installed, fold)
        assertEquals(ModelCatalog.QWEN3_4B_ABLITERATED.id, cook.activeId)
    }

    @Test
    fun queryTaskFallsBackToTheCookModelWhenNoLightModelIsInstalled() {
        val installed = setOf(ModelCatalog.QWEN3_4B_ABLITERATED.id)
        val queries = ModelSelectionPolicy.route(AiTask.RandomQueries, "", installed, fold)
        assertEquals(ModelCatalog.QWEN3_4B_ABLITERATED.id, queries.activeId)
        assertTrue(queries.reason.contains("fall back"))
    }

    @Test
    fun queryTaskPrefersAbliteratedThenPlainSmallModels() {
        val installed = setOf(
            ModelCatalog.QWEN3_4B_ABLITERATED.id,
            ModelCatalog.QWEN3_0_6B.id,
        )
        val queries = ModelSelectionPolicy.route(AiTask.RandomQueries, "", installed, fold)
        assertEquals(ModelCatalog.QWEN3_0_6B.id, queries.activeId)
    }
}
