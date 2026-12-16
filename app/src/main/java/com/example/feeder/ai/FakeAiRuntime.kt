package com.example.feeder.ai

/**
 * Scripted in-memory runtime for contract and eval tests (2.9c).
 *
 * No model, no network: each task gets a queue of canned responses, requests
 * are recorded for assertions, and embeddings are deterministic hashing
 * vectors. This is what lets the eval harness exercise the real validator and
 * prompt builder on the JVM.
 */
class FakeAiRuntime(
    override val modelId: String = "fake-model",
    override val dimension: Int = 8,
) : TextGenerator, Embedder {

    private val scripts = LinkedHashMap<String, ArrayDeque<String>>()
    val requests: MutableList<AiRequest> = mutableListOf()

    /** Response used when no scripted response is queued for a task. */
    var defaultResponse: String = """{"task":"unknown"}"""

    fun enqueue(task: AiTask, response: String): FakeAiRuntime {
        scripts.getOrPut(task.id) { ArrayDeque() }.addLast(response)
        return this
    }

    fun clear() {
        scripts.clear()
        requests.clear()
    }

    override suspend fun generate(request: AiRequest): AiResponse {
        requests += request
        val queue = scripts[request.task.id]
        val text = if (queue.isNullOrEmpty()) defaultResponse else queue.removeFirst()
        return AiResponse(
            text = text,
            modelId = modelId,
            promptTokens = PromptBudget.estimateTokens(request.user),
            outputTokens = PromptBudget.estimateTokens(text),
        )
    }

    override suspend fun embed(texts: List<String>): List<FloatArray> = texts.map { text ->
        val vector = FloatArray(dimension)
        text.lowercase()
            .split(Regex("\\W+"))
            .filter { it.isNotEmpty() }
            .forEach { token ->
                vector[Math.floorMod(token.hashCode(), dimension)] += 1f
            }
        vector
    }
}
