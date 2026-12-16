package com.example.feeder.ai

/**
 * Deterministic prompt budgeting (2.9c).
 *
 * Sections are priority-ordered. The fitter appends whole sections while they
 * fit, truncates a required section when needed, and stops at the first
 * optional section that does not fit - so a prompt never silently drops the
 * summary to make room for low-value tail content.
 *
 * Token counts are the standard rough estimate for English text (4 chars per
 * token); the real tokenizer arrives with the model in 3.1.
 */
object PromptBudget {

    const val CHARS_PER_TOKEN: Int = 4

    data class Section(
        val id: String,
        val text: String,
        val required: Boolean = false,
    )

    data class Fitted(
        val text: String,
        val includedSections: List<String>,
        val truncated: Boolean,
        val estimatedTokens: Int,
    )

    fun estimateTokens(text: String): Int =
        if (text.isEmpty()) 0 else (text.length + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN

    fun fit(sections: List<Section>, maxChars: Int): Fitted {
        val limit = maxChars.coerceAtLeast(0)
        if (limit == 0) return Fitted("", emptyList(), false, 0)

        val builder = StringBuilder()
        val included = ArrayList<String>()
        var truncated = false

        for (section in sections) {
            val text = section.text.trim()
            if (text.isEmpty()) continue
            val separator = if (builder.isEmpty()) "" else "\n\n"
            val remaining = limit - builder.length - separator.length
            if (remaining <= 0) {
                truncated = true
                break
            }
            if (text.length <= remaining) {
                builder.append(separator).append(text)
                included += section.id
            } else {
                if (section.required || included.isEmpty()) {
                    val cut = bound(text, remaining)
                    if (cut.isNotEmpty()) {
                        builder.append(separator).append(cut)
                        included += section.id
                    }
                }
                truncated = true
                break
            }
        }

        val text = builder.toString()
        return Fitted(
            text = text,
            includedSections = included,
            truncated = truncated,
            estimatedTokens = estimateTokens(text),
        )
    }

    private fun bound(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        var end = maxChars
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
        return text.substring(0, end).trimEnd()
    }
}
