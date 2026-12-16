package com.example.feeder.ai

/**
 * Phase 3.1c - one chat renderer per model family.
 *
 * Qwen3 keeps the proven hand-written ChatML renderer (it can force
 * non-thinking with a pre-filled `</think>`). Llama 3.2 and Gemma 4 get their
 * own minimal templates, taken from the official chat templates. All three
 * neutralize reserved control tokens in user content, so a video title can
 * never close a turn early, and all three bound the user text.
 */
object ChatPromptPolicy {

    fun render(
        family: String,
        system: String,
        user: String,
        thinking: Boolean,
        maxUserChars: Int = Int.MAX_VALUE,
    ): String = when (family) {
        ModelFamily.LLAMA3 -> renderLlama(system, user, maxUserChars)
        ModelFamily.GEMMA4 -> renderGemma(system, user, thinking, maxUserChars)
        else -> Qwen3Prompt.render(system, user, thinking, maxUserChars)
    }

    // ------------------------------------------------------------------
    // Llama 3.2
    // ------------------------------------------------------------------

    const val LLAMA_BEGIN: String = "<|begin_of_text|>"
    const val LLAMA_HEADER_START: String = "<|start_header_id|>"
    const val LLAMA_HEADER_END: String = "<|end_header_id|>"
    const val LLAMA_EOT: String = "<|eot_id|>"

    fun renderLlama(system: String, user: String, maxUserChars: Int): String = buildString {
        append(LLAMA_BEGIN)
        val cleanSystem = sanitizeCommon(system)
        if (cleanSystem.isNotBlank()) {
            append(LLAMA_HEADER_START).append("system").append(LLAMA_HEADER_END)
            append("\n\n").append(cleanSystem).append(LLAMA_EOT)
        }
        append(LLAMA_HEADER_START).append("user").append(LLAMA_HEADER_END).append("\n\n")
        append(Qwen3Prompt.truncate(sanitizeCommon(user), maxUserChars)).append(LLAMA_EOT)
        append(LLAMA_HEADER_START).append("assistant").append(LLAMA_HEADER_END).append("\n\n")
    }

    // ------------------------------------------------------------------
    // Gemma 4
    // ------------------------------------------------------------------

    const val GEMMA_BOS: String = "<bos>"
    const val GEMMA_TURN_OPEN: String = "<|turn>"
    const val GEMMA_TURN_CLOSE: String = "<turn|>"
    const val GEMMA_THOUGHT_OPEN: String = "<|channel>thought\n"
    const val GEMMA_THOUGHT_CLOSE: String = "<channel|>"

    fun renderGemma(
        system: String,
        user: String,
        thinking: Boolean,
        maxUserChars: Int,
    ): String = buildString {
        append(GEMMA_BOS)
        val cleanSystem = sanitizeCommon(system)
        if (cleanSystem.isNotBlank()) {
            append(GEMMA_TURN_OPEN).append("system\n")
            append(cleanSystem).append(GEMMA_TURN_CLOSE).append('\n')
        }
        append(GEMMA_TURN_OPEN).append("user\n")
        append(Qwen3Prompt.truncate(sanitizeCommon(user), maxUserChars))
        append(GEMMA_TURN_CLOSE).append('\n')
        append(GEMMA_TURN_OPEN).append("model\n")
        if (thinking) append(GEMMA_THOUGHT_OPEN)
    }

    // ------------------------------------------------------------------
    // Shared
    // ------------------------------------------------------------------

    /**
     * Removes turn-control openers/closers shared by the templates. Idempotent:
     * the replacement text can never form a token again.
     */
    fun sanitizeCommon(text: String): String = text
        .replace("\r\n", "\n")
        .replace("\r", "\n")
        .replace("<|", "< |")
        .replace("|>", "| >")
        .replace("<bos>", "&lt;bos&gt;")
        .replace("<eos>", "&lt;eos&gt;")
        .trim()
}
