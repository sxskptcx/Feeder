package com.example.feeder.ai

/**
 * Stable identity of a prompt: a name plus a version. Every model output is
 * stored next to the prompt id that produced it, so a later prompt change can
 * never be confused with an older result (2.9c).
 */
data class PromptId(val name: String, val version: Int) {
    init {
        require(name.isNotBlank()) { "Prompt name must not be blank" }
        require(version > 0) { "Prompt version must be positive" }
    }

    override fun toString(): String = "$name.v$version"
}

/**
 * Every job the AI subsystem can do. Keeping them in one registry is what makes
 * the subsystem reusable for future tasks (search, summaries, Q&A) instead of
 * being hardwired to preference learning.
 *
 * [maxOutputTokens] is a hard request limit; the validator enforces the actual
 * structural caps.
 */
sealed class AiTask(
    val id: String,
    val promptId: PromptId,
    val maxOutputTokens: Int,
) {
    data object ProfileUpdate : AiTask(
        id = "profile_update",
        promptId = PromptId("profile-update", 2),
        maxOutputTokens = 1536,
    )

    data object MenuProposal : AiTask(
        id = "menu_proposal",
        promptId = PromptId("menu-proposal", 1),
        maxOutputTokens = 768,
    )

    data object CategorizeTopics : AiTask(
        id = "categorize_topics",
        promptId = PromptId("categorize-topics", 1),
        maxOutputTokens = 512,
    )

    data object MenuRebuild : AiTask(
        id = "menu_rebuild",
        promptId = PromptId("menu-rebuild", 2),
        maxOutputTokens = 1536,
    )

    data object RandomQueries : AiTask(
        id = "random_queries",
        promptId = PromptId("random-queries", 1),
        // Up to 100 short queries need room; 256 truncated the JSON and made
        // every large generation fail validation.
        maxOutputTokens = 1_200,
    )

    data object GenerateQueries : AiTask(
        id = "generate_queries",
        promptId = PromptId("generate-queries", 1),
        maxOutputTokens = 256,
    )

    companion object {
        /**
         * Recomputed on every access on purpose. A stored `val` can be
         * initialized while the data objects are still mid-initialization
         * (circular class init) and then permanently contain nulls; a getter
         * always observes the finished objects.
         */
        val all: List<AiTask>
            get() = listOf(
                ProfileUpdate,
                MenuProposal,
                CategorizeTopics,
                MenuRebuild,
                GenerateQueries,
                RandomQueries,
            )

        fun fromId(id: String): AiTask? = all.firstOrNull { it.id == id }
    }
}

/** One model call: versioned prompt, rendered system + user text, sampling. */
data class AiRequest(
    val task: AiTask,
    val promptId: PromptId,
    val system: String,
    val user: String,
    val maxOutputTokens: Int = task.maxOutputTokens,
    val temperature: Double = 0.0,
    val seed: Long = 0,
)

/** Raw model text plus accounting. Never parsed here - the validator does. */
data class AiResponse(
    val text: String,
    val modelId: String = "",
    val promptTokens: Int = 0,
    val outputTokens: Int = 0,
)

/** Text generation backend (llama.cpp later, fake in tests today). */
interface TextGenerator {
    val modelId: String
    suspend fun generate(request: AiRequest): AiResponse
}

/** Vector backend (LiteRT later). Kept separate so a text model is not required. */
interface Embedder {
    val modelId: String
    val dimension: Int
    suspend fun embed(texts: List<String>): List<FloatArray>
}
