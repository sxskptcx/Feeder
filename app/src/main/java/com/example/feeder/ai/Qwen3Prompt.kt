package com.example.feeder.ai

/**
 * Phase 3.1a - deterministic Qwen3 prompt rendering.
 *
 * Qwen3 speaks ChatML: every turn is `<|im_start|>role\ncontent<|im_end|>\n`,
 * followed by the assistant prefix. The GGUF carries the same Jinja template,
 * but rendering it here keeps the app independent of the runtime's template
 * support, testable on the JVM and able to switch thinking per task:
 *
 *  - thinking OFF prefills `</think>` after the assistant prefix, which is the
 *    documented Qwen3 way to force an immediate answer (no reasoning tokens);
 *  - thinking ON leaves the prefix open so the model reasons first.
 *
 * Reserved control tokens inside user content are neutralized: a video title
 * containing `<|im_end|>` must never be able to close the turn early.
 */
object Qwen3Prompt {

    const val IM_START: String = "<|im_start|>"
    const val IM_END: String = "<|im_end|>"
    // Concatenated on purpose: some text pipelines treat the raw opening tag
    // as a reasoning delimiter and silently drop it.
    const val THINK_OPEN: String = "<" + "think>"
    const val THINK_CLOSE: String = "</think>"

    private const val ROLE_SYSTEM = "system"
    private const val ROLE_USER = "user"
    private const val ROLE_ASSISTANT = "assistant"
    private val ROLES = setOf(ROLE_SYSTEM, ROLE_USER, ROLE_ASSISTANT)

    private const val TRUNCATION_MARKER = "\n…[truncated]"

    /** One conversation turn, already in plain text. */
    data class Turn(val role: String, val content: String)

    /**
     * Renders one system + user exchange with the assistant prefix appended.
     *
     * [maxUserChars] bounds the user content (the model input budget arrives
     * from [TextGenerationPolicy]); the system prompt and the assistant
     * suffix are always kept intact.
     */
    fun render(
        system: String,
        user: String,
        thinking: Boolean,
        maxUserChars: Int = Int.MAX_VALUE,
    ): String = render(
        turns = listOf(Turn(ROLE_SYSTEM, system), Turn(ROLE_USER, user)),
        thinking = thinking,
        maxUserChars = maxUserChars,
    )

    /**
     * Renders [turns] and appends the assistant prefix. Unknown roles are
     * treated as user content (never as a control turn), blank system turns are
     * dropped, and the last turn is always the model's.
     */
    fun render(
        turns: List<Turn>,
        thinking: Boolean,
        maxUserChars: Int = Int.MAX_VALUE,
    ): String {
        val builder = StringBuilder()
        for (turn in turns) {
            val role = turn.role.trim().lowercase().takeIf { it in ROLES } ?: ROLE_USER
            var content = sanitize(turn.content)
            if (role == ROLE_SYSTEM && content.isBlank()) continue
            if (role == ROLE_USER) content = truncate(content, maxUserChars)
            builder.append(IM_START).append(role).append('\n')
            builder.append(content)
            builder.append(IM_END).append('\n')
        }
        builder.append(IM_START).append(ROLE_ASSISTANT).append('\n')
        if (!thinking) builder.append(THINK_CLOSE).append("\n\n")
        return builder.toString()
    }

    /**
     * Removes turn-control tokens from arbitrary text and normalizes line
     * endings. Idempotent: sanitizing twice gives the same string.
     */
    fun sanitize(text: String): String = text
        .replace("\r\n", "\n")
        .replace("\r", "\n")
        .replace(IM_START, "<im_start>")
        .replace(IM_END, "<im_end>")
        .replace(THINK_CLOSE, "&lt;/think&gt;")
        .replace(THINK_OPEN, "&lt;think&gt;")
        // Also defuse foreign control tokens (Llama/Gemma markers) that a
        // title may contain: they are plain text to Qwen and must stay plain.
        .replace("<|", "< |")
        .replace("|>", "| >")
        .replace("<bos>", "&lt;bos&gt;")
        .replace("<eos>", "&lt;eos&gt;")
        .trim()

    /**
     * Head-first, surrogate-safe truncation with a visible marker. A cap of
     * zero (or less) yields an empty string; the marker is dropped when it
     * alone would not fit.
     */
    fun truncate(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        if (maxChars <= TRUNCATION_MARKER.length) return safePrefix(text, maxChars)
        return safePrefix(text, maxChars - TRUNCATION_MARKER.length) + TRUNCATION_MARKER
    }

    /** Never splits a UTF-16 surrogate pair at the cut point. */
    private fun safePrefix(text: String, length: Int): String {
        if (length <= 0) return ""
        if (length >= text.length) return text
        var end = length
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
        return text.substring(0, end)
    }
}
