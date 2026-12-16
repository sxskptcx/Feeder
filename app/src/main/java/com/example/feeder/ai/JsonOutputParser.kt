package com.example.feeder.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Extracts one JSON object from raw model text (2.9c).
 *
 * Models wrap JSON in code fences or prose, so the parser scans for the first
 * balanced object while respecting strings and escapes, then parses it
 * strictly. It never evaluates text and never accepts an unbounded response.
 */
object JsonOutputParser {

    /** Hard cap for a model response; anything larger is rejected unread. */
    const val MAX_OUTPUT_CHARS: Int = 64_000

    private val json = Json { ignoreUnknownKeys = true }

    fun parseObject(raw: String): JsonObject? {
        if (raw.isBlank() || raw.length > MAX_OUTPUT_CHARS) return null
        val candidate = extractFirstObject(raw) ?: return null
        return runCatching {
            json.parseToJsonElement(candidate) as? JsonObject
        }.getOrNull()
    }

    /**
     * Returns the first balanced `{...}` block, ignoring braces inside JSON
     * strings (including escaped quotes). Null when there is no complete object.
     */
    fun extractFirstObject(raw: String): String? {
        var depth = 0
        var start = -1
        var inString = false
        var escaped = false
        for (index in raw.indices) {
            val character = raw[index]
            if (inString) {
                when {
                    escaped -> escaped = false
                    character == '\\' -> escaped = true
                    character == '"' -> inString = false
                }
                continue
            }
            when (character) {
                '"' -> if (depth > 0) inString = true
                '{' -> {
                    if (depth == 0) start = index
                    depth++
                }
                '}' -> if (depth > 0) {
                    depth--
                    if (depth == 0 && start >= 0) {
                        return raw.substring(start, index + 1)
                    }
                }
            }
        }
        return null
    }
}
