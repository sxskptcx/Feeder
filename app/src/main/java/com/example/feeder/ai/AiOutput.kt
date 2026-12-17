package com.example.feeder.ai

/**
 * Typed, validated model outputs (2.9c). The model never writes storage
 * directly: it returns one of these, the validator builds it, and a policy
 * applies it later.
 */
sealed interface AiOutput {
    val task: AiTask
}

/** Proposed edit to the user image. Applied by a later policy, not by 2.9c. */
data class ProfileUpdateOutput(
    val baseGeneration: Long,
    val summary: String,
    val facets: List<ProfileFacetSuggestion>,
    val merges: List<FacetMergeSuggestion>,
) : AiOutput {
    override val task: AiTask get() = AiTask.ProfileUpdate
}

data class ProfileFacetSuggestion(
    val label: String,
    val kind: String,
    val parentLabel: String = "",
    val confidence: Double = 0.5,
    val aliases: List<String> = emptyList(),
)

data class FacetMergeSuggestion(
    val from: String,
    val into: String,
)

/** Proposed edit to the user's menu. Review/apply is 2.9d. */
data class MenuProposalOutput(
    val baseGeneration: Long,
    val operations: List<MenuOperation>,
) : AiOutput {
    override val task: AiTask get() = AiTask.MenuProposal
}

sealed interface MenuOperation {
    val op: String

    data class Add(
        val topic: String,
        val category: String,
        val portion: Int,
        val weight: Double,
        val reason: String,
    ) : MenuOperation {
        override val op: String get() = "add"
    }

    data class Merge(
        val from: String,
        val into: String,
    ) : MenuOperation {
        override val op: String get() = "merge"
    }

    data class Recategorize(
        val id: String,
        val category: String,
    ) : MenuOperation {
        override val op: String get() = "recategorize"
    }

    data class SetWeight(
        val id: String,
        val weight: Double,
    ) : MenuOperation {
        override val op: String get() = "set_weight"
    }
}

/** Category tree and complete AI menu proposed by a cook. */
data class MenuRebuildOutput(
    val baseGeneration: Long,
    val categories: List<String>,
    val items: List<MenuRebuildItem>,
) : AiOutput {
    override val task: AiTask get() = AiTask.MenuRebuild
}

data class MenuRebuildItem(
    val topic: String,
    val category: String,
    val portion: Int,
    val weight: Double,
    val reason: String = "",
    val subcategory: String = "",
)

/** Category assignment for existing menu items. */
data class CategorizationOutput(
    val assignments: List<CategoryAssignment>,
) : AiOutput {
    override val task: AiTask get() = AiTask.CategorizeTopics
}

data class CategoryAssignment(
    val id: String,
    val category: String,
)

/** Spontaneous discovery queries invented by the model (3.3 query randomizer). */
data class RandomQueriesOutput(val queries: List<String>) : AiOutput {
    override val task: AiTask get() = AiTask.RandomQueries
}

/** Discovery query suggestions derived from the profile. */
data class QuerySuggestionsOutput(
    val queries: List<String>,
) : AiOutput {
    override val task: AiTask get() = AiTask.GenerateQueries
}

/** Result of parsing + validating one raw model response. */
sealed interface ValidationResult {
    data class Accepted(val output: AiOutput) : ValidationResult
    data class Rejected(val reason: String) : ValidationResult
}
