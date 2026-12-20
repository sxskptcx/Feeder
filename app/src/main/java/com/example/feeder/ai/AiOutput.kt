package com.example.feeder.ai

import kotlinx.serialization.Serializable

/**
 * Typed, validated model outputs (2.9c). The model never writes storage
 * directly: it returns one of these, the validator builds it, and a policy
 * applies it later.
 */
sealed interface AiOutput {
    val task: AiTask
}

/** Category tree and complete AI menu proposed by a cook. */
@Serializable
data class MenuRebuildOutput(
    val baseGeneration: Long,
    val categories: List<String>,
    val items: List<MenuRebuildItem>,
) : AiOutput {
    override val task: AiTask get() = AiTask.MenuRebuild
}

@Serializable
data class MenuRebuildItem(
    val topic: String,
    val category: String,
    val portion: Int,
    val weight: Double,
    val reason: String = "",
    val subcategory: String = "",
)

/** Spontaneous discovery queries invented by the model (3.3 query randomizer). */
data class RandomQueriesOutput(val queries: List<String>) : AiOutput {
    override val task: AiTask get() = AiTask.RandomQueries
}

/** Result of parsing + validating one raw model response. */
sealed interface ValidationResult {
    data class Accepted(val output: AiOutput) : ValidationResult
    data class Rejected(val reason: String) : ValidationResult
}
