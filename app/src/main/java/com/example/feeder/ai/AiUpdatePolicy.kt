package com.example.feeder.ai

import com.example.feeder.menu.MenuPolicy
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Pure rules shared by the local LLM task runner.
 *
 * The menu rebuild and query tasks are the only live AI tasks; this policy
 * owns topic/category plausibility checks, log-safe response shapes and the
 * concrete repair hints appended to the single retry. It has no field for
 * watchtime, completion, scroll depth or play count.
 */
object AiUpdatePolicy {

    /**
     * A category must look like a human group name. This is a safety net, not
     * a semantic judge: it only rejects the failure modes seen with the small
     * model (placeholder text, handles, URLs, ids).
     */
    fun isPlausibleCategory(raw: String): Boolean {
        val category = raw.replace(Regex("\\s+"), " ").trim()
        if (category.isEmpty()) return false
        if (category.length > MenuPolicy.MAX_CATEGORY_LENGTH) return false
        if (category.none { it.isLetterOrDigit() }) return false
        if (category.any { it == '<' || it == '>' || it == '=' }) return false
        val lower = category.lowercase()
        if (lower.startsWith("u/") || lower.startsWith("r/") || lower.startsWith("@")) {
            return false
        }
        if (lower.startsWith("http") || lower.contains("://")) return false
        if (lower in PLACEHOLDER_WORDS) return false
        return true
    }

    /**
     * A model-proposed topic must be a real phrase, not a word copied from the
     * schema template. A user may still name a topic "Group" by hand - this
     * filter only guards the automatic AI path.
     */
    fun isPlausibleTopic(raw: String): Boolean {
        val topic = raw.replace(Regex("\\s+"), " ").trim()
        if (topic.isEmpty() || topic.length > MenuPolicy.MAX_TOPIC_LENGTH) return false
        if (topic.none { it.isLetterOrDigit() }) return false
        if (topic.any { it == '<' || it == '>' || it == '=' }) return false
        val lower = topic.lowercase()
        if (lower.startsWith("http") || lower.contains("://")) return false
        if (lower in PLACEHOLDER_WORDS) return false
        return true
    }

    /**
     * Words that appear in the prompt templates as field descriptions. A
     * 0.6B model copies them into values ("category":"group"), so they are
     * never accepted as an AI-made topic or category.
     */
    private val PLACEHOLDER_WORDS: Set<String> = setOf(
        "group",
        "topic",
        "category",
        "why",
        "reason",
        "label",
        "id",
        "query",
        "summary",
        "alias",
        "parent",
        "value",
        "string",
        "number",
        "integer",
        "array",
        "object",
        "null",
        "true",
        "false",
        "example",
        "name",
        "text",
    )

    /**
     * Field names and JSON types of a model answer, for the log only. Values
     * are never included: the answer may contain the user's topics.
     */
    fun describeShape(raw: String): String {
        val obj = JsonOutputParser.parseObject(raw) ?: return "not a JSON object"
        return obj.entries.joinToString(", ") { (key, value) ->
            val type = when (value) {
                is JsonObject -> "object"
                is JsonArray -> "array"
                is JsonNull -> "null"
                is JsonPrimitive -> if (value.isString) "string" else "number/bool"
            }
            "$key:$type"
        }.take(300)
    }

    /**
     * Extra instruction appended to the one repair retry. The small model
     * repeats the same structural mistake when it only reads the reason, so
     * the most common rejections get a concrete, copy-free correction.
     */
    fun repairHint(task: AiTask, reason: String, expectedGeneration: Long?): String {
        val lower = reason.lowercase()
        return when {
            "basegeneration" in lower -> " baseGeneration must be the bare number " +
                (expectedGeneration?.toString() ?: "shown in the schema") +
                " with no quotes."
            "missing task" in lower -> " The object must include \"task\":\"${task.id}\"."
            "not a json object" in lower ->
                " Return exactly one JSON object - no prose, no markdown, no trailing text."
            "duplicates" in lower -> " Remove the repeated item."
            "must be a string" in lower ->
                " Every item in queries must be a plain JSON string, never an array, " +
                    "object or number."
            "no plausible queries" in lower ->
                " Write 10 to 20 NEW short real search phrases as plain strings; never " +
                    "copy placeholders, menu lines or eat evidence lines."
            "no items" in lower ->
                " Return at least one menu item with a non-empty topic."
            else -> ""
        }
    }
}
