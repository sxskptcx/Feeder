package com.example.feeder.ai

import com.example.feeder.menu.LabelPolicy
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Strict, bounded validation of raw model JSON (2.9c).
 *
 * The model is untrusted: it may hallucinate, repeat, overflow, emit NaN,
 * produce stale generations or try to smuggle instructions. Only known fields
 * and known operations survive; every string is bounded; every list is capped;
 * a stale `baseGeneration` rejects the whole response. A rejected response is
 * discarded as a unit - never partially applied.
 */
object ModelOutputValidator {

    const val MAX_REBUILD_ITEMS: Int = 100
    const val MAX_REBUILD_CATEGORIES: Int = 20
    const val MAX_RANDOM_QUERIES: Int = 100
    const val MAX_LABEL_CHARS: Int = 60
    const val MAX_CATEGORY_CHARS: Int = 40
    const val MAX_REASON_CHARS: Int = 160
    const val MAX_QUERY_CHARS: Int = 80

    fun validate(
        task: AiTask,
        raw: String,
        expectedGeneration: Long? = null,
    ): ValidationResult {
        val obj = JsonOutputParser.parseObject(raw)
            ?: return ValidationResult.Rejected("not a JSON object")
        val declared = obj.requiredString("task", 40)
            ?: return ValidationResult.Rejected("missing task")
        if (declared != task.id) {
            return ValidationResult.Rejected("task mismatch: $declared != ${task.id}")
        }
        return when (task) {
            AiTask.MenuRebuild -> validateMenuRebuild(obj, expectedGeneration)
            AiTask.RandomQueries -> validateRandomQueries(obj)
        }
    }

    // ------------------------------------------------------------------
    // Per-task schemas
    // ------------------------------------------------------------------

    private fun validateMenuRebuild(
        obj: JsonObject,
        expectedGeneration: Long?,
    ): ValidationResult {
        // 3.1f: the menu no longer depends on a profile generation. The field
        // is accepted for compatibility but not required; a wrong value is
        // still rejected when the caller does expect one.
        val base = obj.generation("baseGeneration") ?: expectedGeneration ?: 0L
        if (expectedGeneration != null && base != expectedGeneration) {
            return ValidationResult.Rejected("stale baseGeneration $base != $expectedGeneration")
        }
        val categories = ArrayList<String>()
        val seenCategories = HashSet<String>()
        for (element in (obj["categories"] as? JsonArray)?.toList().orEmpty()) {
            if (categories.size >= MAX_REBUILD_CATEGORIES) break
            val primitive = element as? JsonPrimitive ?: continue
            if (!primitive.isString) continue
            val category = bound(primitive.content.trim(), MAX_CATEGORY_CHARS)
            if (category.isEmpty()) continue
            if (seenCategories.add(category.lowercase())) categories += category
        }
        val elements = (obj["items"] as? JsonArray)?.toList()
            ?: return ValidationResult.Rejected("items is required")
        if (elements.size > MAX_REBUILD_ITEMS) {
            return ValidationResult.Rejected("too many items (max $MAX_REBUILD_ITEMS)")
        }
        val items = ArrayList<MenuRebuildItem>()
        val seenTopics = HashSet<String>()
        for ((index, element) in elements.withIndex()) {
            val item = element as? JsonObject
                ?: return ValidationResult.Rejected("items[$index] must be an object")
            val topic = item.requiredString("topic", MAX_LABEL_CHARS)
                ?: return ValidationResult.Rejected("items[$index].topic is required")
            if (!seenTopics.add(LabelPolicy.canonicalLabel(topic))) continue
            val portion = item.intOrNull("portion") ?: 3
            if (portion !in 1..5) {
                return ValidationResult.Rejected("items[$index].portion out of range")
            }
            val weight = item.number("weight") ?: 0.5
            if (weight !in 0.0..1.0) {
                return ValidationResult.Rejected("items[$index].weight out of range")
            }
            items += MenuRebuildItem(
                topic = topic,
                category = item.optionalString("category", MAX_CATEGORY_CHARS),
                portion = portion,
                weight = weight,
                reason = item.optionalString("reason", MAX_REASON_CHARS),
                subcategory = item.optionalString("subcategory", MAX_CATEGORY_CHARS)
                    .ifEmpty { item.optionalString("entity", MAX_CATEGORY_CHARS) },
            )
        }
        // An explicit empty array is valid and expected when the new delta eats
        // are already covered by the existing menu (0 additions is a good answer).
        return ValidationResult.Accepted(
            MenuRebuildOutput(baseGeneration = base, categories = categories, items = items),
        )
    }

    private fun validateRandomQueries(obj: JsonObject): ValidationResult {
        val elements = (obj["queries"] as? JsonArray)?.toList()
            ?: return ValidationResult.Rejected("queries is required")
        if (elements.size > MAX_RANDOM_QUERIES) {
            return ValidationResult.Rejected("too many queries (max $MAX_RANDOM_QUERIES)")
        }
        val queries = ArrayList<String>()
        val seen = HashSet<String>()
        for ((index, element) in elements.withIndex()) {
            // Small models occasionally wrap each keyword in a single-field
            // object ({"query":"slow food"}) despite the schema. Accept only
            // an explicit string field and still pass it through the strict
            // keyword filter below; never accept numbers/nested structures.
            val rawQuery = when (element) {
                is JsonPrimitive -> element.takeIf { it.isString }?.content
                is JsonObject -> listOf("query", "text", "phrase", "keyword", "value")
                    .firstNotNullOfOrNull { key ->
                        (element[key] as? JsonPrimitive)
                            ?.takeIf { it.isString }
                            ?.content
                    }
                else -> null
            }
            if (rawQuery == null) {
                return ValidationResult.Rejected("queries[$index] must be a string")
            }
            val query = rawQuery.trim()
            if (query.isEmpty()) continue
            val bounded = bound(query, MAX_QUERY_CHARS)
            // Boundary: short keyword phrases only. Small models sometimes
            // return sentences; normalize them to 2-4 keyword words and still
            // enforce the strict keyword gate before accepting.
            val keyword = com.example.feeder.discovery.QueryMixPolicy
                .normalizeModelKeyword(bounded) ?: continue
            if (seen.add(keyword.lowercase())) queries += keyword
        }
        if (queries.isEmpty()) return ValidationResult.Rejected("no plausible queries")
        return ValidationResult.Accepted(RandomQueriesOutput(queries))
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun JsonObject.requiredString(key: String, maxChars: Int): String? =
        optionalString(key, maxChars).takeIf { it.isNotEmpty() }

    private fun JsonObject.optionalString(key: String, maxChars: Int): String {
        val element = this[key] ?: return ""
        if (element is JsonNull) return ""
        val primitive = element as? JsonPrimitive ?: return ""
        if (!primitive.isString) return ""
        return bound(primitive.content.trim(), maxChars)
    }

    private fun JsonObject.generation(key: String): Long? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        // A weak model sometimes quotes the number ("3"). That is
        // unambiguous, so it is accepted; the value is still range-checked.
        val value = if (primitive.isString) {
            primitive.content.trim().toLongOrNull()
        } else {
            primitive.longOrNull
        }
        return value?.takeIf { it >= 0 }
    }

    private fun JsonObject.intOrNull(key: String): Int? =
        (this[key] as? JsonPrimitive)
            ?.takeIf { !it.isString }
            ?.intOrNull

    private fun JsonObject.number(key: String): Double? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.doubleOrNull?.takeIf { it.isFinite() }
    }

    /** Truncates without splitting a UTF-16 surrogate pair. */
    private fun bound(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        var end = maxChars
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
        return text.substring(0, end).trimEnd()
    }
}
