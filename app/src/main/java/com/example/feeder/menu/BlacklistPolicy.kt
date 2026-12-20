package com.example.feeder.menu

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Pure-JVM ownership rules for the user's blacklist.
 *
 * The blacklist lives in user_settings.json and is user-owned: a cook or any
 * AI task reads it but never writes it. Legacy builds kept the same labels in
 * the taste profile's suppression list; [migrate] folds those into the new
 * field exactly once (the settings schema gate lives in storage).
 */
object BlacklistPolicy {

    const val MAX_TOPICS: Int = 200
    const val MAX_LABEL_CHARS: Int = 80

    private val WHITESPACE = Regex("\\s+")

    /** Trims, collapses whitespace, dedupes case-insensitively and bounds. */
    fun sanitize(raw: Collection<String>): List<String> {
        val out = LinkedHashMap<String, String>()
        for (item in raw) {
            val label = item.replace(WHITESPACE, " ").trim().take(MAX_LABEL_CHARS).trim()
            if (label.isEmpty()) continue
            out.putIfAbsent(label.lowercase(), label)
            if (out.size >= MAX_TOPICS) break
        }
        return out.values.toList()
    }

    /** Adds one topic without creating duplicates or blank entries. */
    fun add(current: Collection<String>, topic: String): List<String> =
        sanitize(current + topic)

    /** Removes one topic case-insensitively. */
    fun remove(current: Collection<String>, topic: String): List<String> {
        val target = topic.replace(WHITESPACE, " ").trim()
        if (target.isEmpty()) return sanitize(current)
        return sanitize(current).filterNot { it.equals(target, ignoreCase = true) }
    }

    /**
     * One-time migration of legacy `user_image.json` suppression labels into
     * the user-owned settings field. Existing settings entries win over
     * duplicates from the legacy list.
     */
    fun migrate(
        current: Collection<String>,
        legacySuppressedLabels: Collection<String>,
    ): List<String> = sanitize(current + legacySuppressedLabels)

    /**
     * Reads `suppressed[].label` from a legacy `user_image.json` payload without
     * redeclaring the retired profile model. Missing, corrupt or hostile
     * payloads simply migrate nothing.
     */
    fun extractLegacySuppressedLabels(rawPayload: String?): List<String> {
        if (rawPayload.isNullOrBlank()) return emptyList()
        return try {
            val root = Json.parseToJsonElement(rawPayload).jsonObject
            val suppressed = root["suppressed"] as? JsonArray ?: return emptyList()
            suppressed.mapNotNull { element ->
                val label = ((element as? JsonObject)?.get("label") as? JsonPrimitive)
                    ?.takeIf { it.isString }
                    ?.content
                label?.takeIf { it.isNotBlank() }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Canonical lowercase form used for matching in query/taste policies. */
    fun canonical(label: String): String =
        label.replace(WHITESPACE, " ").trim().lowercase()
}
