package com.example.feeder.ai

/**
 * Phase 3.1a - pure rules for running the local text model.
 *
 * Everything here is JVM-testable and free of Android/llama.cpp types:
 * sampling parameters, the per-task thinking decision, the context budget and
 * output cleanup. [TextGenerationService] only executes these decisions.
 *
 * Core principle (README section 1): generation inputs are prompts built from
 * explicit signals. This policy has no watchtime, completion or scroll input.
 */
object TextGenerationPolicy {

    /** Qwen3 0.6B supports far more, but 4096 keeps the KV cache phone-sized. */
    const val DEFAULT_CONTEXT_TOKENS: Int = 4096

    /** CPU-only llama.cpp: more threads than this thermally throttle phones. */
    const val MAX_THREADS: Int = 4

    /** Prompt-eval batch size; 256 balances prefill speed and peak RAM. */
    const val BATCH_TOKENS: Int = 256

    /** Tokens kept free so the sampler never runs past the context. */
    const val CONTEXT_SAFETY_TOKENS: Int = 8

    /** Floor for the prompt part of the context, even with a huge output cap. */
    private const val MIN_PROMPT_TOKENS: Int = 64

    /** Conservative characters per token when fitting a prompt (English ~4). */
    private const val CHARS_PER_TOKEN: Int = 3

    /** Structured tasks are JSON: no reasoning tokens, deterministic decoding. */
    fun thinkingFor(task: AiTask): Boolean = false

    /**
     * Sampling for one task call. The contract's temperature is honored (0 =
     * deterministic), but hostile values are repaired instead of reaching the
     * native sampler. Qwen3's published non-thinking defaults are top-p 0.8 /
     * top-k 20; thinking mode uses top-p 0.95 / top-k 20.
     */
    fun samplingFor(request: AiRequest, thinking: Boolean): Sampling =
        samplingFor(
            maxTokens = request.maxOutputTokens,
            temperature = request.temperature,
            thinking = thinking,
            hardCap = request.task.maxOutputTokens,
        )

    fun samplingFor(
        maxTokens: Int,
        temperature: Double,
        thinking: Boolean,
        hardCap: Int,
    ): Sampling {
        val cap = hardCap.coerceAtLeast(1)
        val requested = if (maxTokens > 0) maxTokens else cap
        val temp = when {
            temperature.isNaN() -> 0f
            else -> temperature.toFloat().coerceIn(0f, 2f)
        }
        return Sampling(
            temperature = temp,
            maxTokens = requested.coerceIn(1, cap),
            topP = if (thinking) 0.95f else 0.8f,
            topK = 20,
            repeatPenalty = 1.1f,
        )
    }

    /** One to [MAX_THREADS] threads, never more than the device has cores. */
    fun threads(cores: Int = Runtime.getRuntime().availableProcessors()): Int =
        cores.coerceIn(1, MAX_THREADS)

    /** Tokens left for the prompt once the response and safety margin are reserved. */
    fun promptTokenBudget(contextTokens: Int, maxOutputTokens: Int): Int {
        val context = contextTokens.coerceAtLeast(128)
        return (context - maxOutputTokens.coerceAtLeast(1) - CONTEXT_SAFETY_TOKENS)
            .coerceAtLeast(MIN_PROMPT_TOKENS)
    }

    /** Conservative character budget derived from [promptTokenBudget]. */
    fun promptCharBudget(contextTokens: Int, maxOutputTokens: Int): Int =
        promptTokenBudget(contextTokens, maxOutputTokens) * CHARS_PER_TOKEN

    /** Cheap upper-bound estimate used for accounting (never for decisions). */
    fun estimateTokens(text: String): Int =
        if (text.isEmpty()) 0 else (text.length + CHARS_PER_TOKEN) / 4

    /** Bounded text with a truncation marker; delegates to the same safe rule. */
    fun fitText(text: String, maxChars: Int): String = Qwen3Prompt.truncate(text, maxChars)

    /**
     * Cleans raw model text before it can reach the validator or the UI:
     * cuts at the first turn-control token and, outside thinking mode, removes
     * any reasoning block the model emitted anyway.
     */
    fun cleanOutput(
        raw: String,
        thinking: Boolean,
        family: String = ModelFamily.QWEN3,
    ): String {
        var text = raw
        val cut = listOf(
            Qwen3Prompt.IM_END,
            Qwen3Prompt.IM_START,
            END_OF_TEXT,
            ChatPromptPolicy.LLAMA_EOT,
            "<|end_of_text|>",
            ChatPromptPolicy.GEMMA_TURN_CLOSE,
        ).mapNotNull { marker -> text.indexOf(marker).takeIf { it >= 0 } }.minOrNull()
        if (cut != null) text = text.substring(0, cut)
        if (family == ModelFamily.GEMMA4) text = stripGemmaThoughts(text, keep = thinking)
        if (!thinking) text = stripThinking(text)
        return text.trim()
    }

    /**
     * Removes Gemma 4's `<|channel>thought ... <channel|>` blocks (complete or
     * dangling). In thinking mode they are kept for the Settings smoke test.
     */
    fun stripGemmaThoughts(text: String, keep: Boolean): String {
        if (keep) return text
        var out = text
        while (true) {
            val open = out.indexOf(ChatPromptPolicy.GEMMA_THOUGHT_OPEN)
            if (open < 0) break
            val close = out.indexOf(
                ChatPromptPolicy.GEMMA_THOUGHT_CLOSE,
                open + ChatPromptPolicy.GEMMA_THOUGHT_OPEN.length,
            )
            out = if (close >= 0) {
                out.removeRange(
                    open,
                    close + ChatPromptPolicy.GEMMA_THOUGHT_CLOSE.length,
                )
            } else {
                out.substring(0, open)
            }
        }
        val dangling = out.indexOf(ChatPromptPolicy.GEMMA_THOUGHT_CLOSE)
        if (dangling >= 0) {
            out = out.substring(dangling + ChatPromptPolicy.GEMMA_THOUGHT_CLOSE.length)
        }
        return out.trim()
    }

    /**
     * Removes ` thinking...</think>` blocks (complete or dangling). A closing
     * tag without an opener keeps only the answer after it - some Qwen3
     * templates prefill the opener, so the raw output can start mid-block.
     */
    fun stripThinking(text: String): String {
        var out = text
        while (true) {
            val open = out.indexOf(Qwen3Prompt.THINK_OPEN)
            if (open < 0) break
            val close = out.indexOf(
                Qwen3Prompt.THINK_CLOSE,
                open + Qwen3Prompt.THINK_OPEN.length,
            )
            out = if (close >= 0) {
                out.removeRange(open, close + Qwen3Prompt.THINK_CLOSE.length)
            } else {
                out.substring(0, open)
            }
        }
        val dangling = out.indexOf(Qwen3Prompt.THINK_CLOSE)
        if (dangling >= 0) out = out.substring(dangling + Qwen3Prompt.THINK_CLOSE.length)
        return out.trim()
    }

    private const val END_OF_TEXT = "<|endoftext|>"

    /** Fully resolved sampler settings handed to the native runtime. */
    data class Sampling(
        val temperature: Float,
        val maxTokens: Int,
        val topP: Float,
        val topK: Int,
        val repeatPenalty: Float,
    )
}
