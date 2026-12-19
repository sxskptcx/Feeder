package com.example.feeder.ai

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

    const val MAX_PROFILE_FACETS: Int = 32
    const val MAX_MERGES: Int = 16
    const val MAX_MENU_OPS: Int = 30
    const val MAX_REBUILD_ITEMS: Int = 100
    const val MAX_REBUILD_CATEGORIES: Int = 20
    const val MAX_ASSIGNMENTS: Int = 100
    const val MAX_QUERIES: Int = 12
    const val MAX_RANDOM_QUERIES: Int = 100
    const val MAX_SUMMARY_CHARS: Int = 1200
    const val MAX_LABEL_CHARS: Int = 60
    const val MAX_CATEGORY_CHARS: Int = 40
    const val MAX_REASON_CHARS: Int = 160
    const val MAX_QUERY_CHARS: Int = 80
    const val MAX_ID_CHARS: Int = 80
    const val MAX_ALIASES: Int = 6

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
            AiTask.ProfileUpdate -> validateProfileUpdate(obj, expectedGeneration)
            AiTask.MenuProposal -> validateMenuProposal(obj, expectedGeneration)
            AiTask.CategorizeTopics -> validateCategorization(obj)
            AiTask.MenuRebuild -> validateMenuRebuild(obj, expectedGeneration)
            AiTask.GenerateQueries -> validateQueries(obj)
            AiTask.RandomQueries -> validateRandomQueries(obj)
        }
    }

    // ------------------------------------------------------------------
    // Per-task schemas
    // ------------------------------------------------------------------

    private fun validateProfileUpdate(
        obj: JsonObject,
        expectedGeneration: Long?,
    ): ValidationResult {
        val base = obj.generation("baseGeneration")
            ?: expectedGeneration
            ?: return ValidationResult.Rejected("baseGeneration must be a non-negative number")
        if (expectedGeneration != null && base != expectedGeneration) {
            return ValidationResult.Rejected("stale baseGeneration $base != $expectedGeneration")
        }
        val summary = obj.optionalString("summary", MAX_SUMMARY_CHARS)

        val facetElements = (obj["facets"] as? JsonArray)?.toList().orEmpty()
        val facets = ArrayList<ProfileFacetSuggestion>()
        val seenLabels = HashSet<String>()
        for ((index, element) in facetElements.withIndex()) {
            if (facets.size >= MAX_PROFILE_FACETS) {
                return ValidationResult.Rejected("too many facets (max $MAX_PROFILE_FACETS)")
            }
            val facet = element as? JsonObject
                ?: return ValidationResult.Rejected("facets[$index] must be an object")
            val label = facet.requiredString("label", MAX_LABEL_CHARS)
                ?: return ValidationResult.Rejected("facets[$index].label is required")
            val kind = facet.optionalString("kind", 20).ifBlank { FacetKind.TOPIC }
            if (kind !in FacetKind.all) {
                return ValidationResult.Rejected("facets[$index].kind is unknown")
            }
            val confidence = facet.number("confidence") ?: 0.5
            if (confidence !in 0.0..1.0) {
                return ValidationResult.Rejected("facets[$index].confidence out of range")
            }
            if (!seenLabels.add(UserImagePolicy.canonicalLabel(label))) continue
            facets += ProfileFacetSuggestion(
                label = label,
                kind = kind,
                parentLabel = facet.optionalString("parent", MAX_LABEL_CHARS),
                confidence = confidence,
                aliases = facet.stringList("aliases", MAX_ALIASES, MAX_LABEL_CHARS),
            )
        }

        val mergeElements = (obj["merges"] as? JsonArray)?.toList().orEmpty()
        val merges = ArrayList<FacetMergeSuggestion>()
        for ((index, element) in mergeElements.withIndex()) {
            if (merges.size >= MAX_MERGES) {
                return ValidationResult.Rejected("too many merges (max $MAX_MERGES)")
            }
            val merge = element as? JsonObject
                ?: return ValidationResult.Rejected("merges[$index] must be an object")
            val from = merge.requiredString("from", MAX_LABEL_CHARS)
                ?: return ValidationResult.Rejected("merges[$index].from is required")
            val into = merge.requiredString("into", MAX_LABEL_CHARS)
                ?: return ValidationResult.Rejected("merges[$index].into is required")
            if (UserImagePolicy.canonicalLabel(from) == UserImagePolicy.canonicalLabel(into)) {
                // A no-op merge is dropped, not a reason to throw the whole
                // (otherwise useful) answer away. A small model repeats this.
                continue
            }
            if (createsMergeCycle(merges, from, into)) {
                // Keep the merges that are safe; the cycle edge is dropped.
                continue
            }
            if (merges.none { it.from.equals(from, true) && it.into.equals(into, true) }) {
                merges += FacetMergeSuggestion(from, into)
            }
        }

        if (summary.isBlank() && facets.isEmpty() && merges.isEmpty()) {
            return ValidationResult.Rejected("empty profile update")
        }
        return ValidationResult.Accepted(
            ProfileUpdateOutput(
                baseGeneration = base,
                summary = summary,
                facets = facets,
                merges = merges,
            ),
        )
    }

    private fun validateMenuProposal(
        obj: JsonObject,
        expectedGeneration: Long?,
    ): ValidationResult {
        val base = obj.generation("baseGeneration")
            ?: expectedGeneration
            ?: return ValidationResult.Rejected("baseGeneration must be a non-negative number")
        if (expectedGeneration != null && base != expectedGeneration) {
            return ValidationResult.Rejected("stale baseGeneration $base != $expectedGeneration")
        }
        val elements = (obj["operations"] as? JsonArray)?.toList()
            ?: return ValidationResult.Rejected("operations is required")
        if (elements.size > MAX_MENU_OPS) {
            return ValidationResult.Rejected("too many operations (max $MAX_MENU_OPS)")
        }
        val operations = ArrayList<MenuOperation>()
        val keys = HashSet<String>()
        for ((index, element) in elements.withIndex()) {
            val op = element as? JsonObject
                ?: return ValidationResult.Rejected("operations[$index] must be an object")
            val type = op.requiredString("op", 20)
                ?: return ValidationResult.Rejected("operations[$index].op is required")
            val parsed = when (type) {
                "add" -> {
                    val topic = op.requiredString("topic", MAX_LABEL_CHARS)
                        ?: return ValidationResult.Rejected("operations[$index].topic is required")
                    val portion = op.intOrNull("portion") ?: 3
                    if (portion !in 1..5) {
                        return ValidationResult.Rejected("operations[$index].portion out of range")
                    }
                    val weight = op.number("weight") ?: 0.5
                    if (weight !in 0.0..1.0) {
                        return ValidationResult.Rejected("operations[$index].weight out of range")
                    }
                    MenuOperation.Add(
                        topic = topic,
                        category = op.optionalString("category", MAX_CATEGORY_CHARS),
                        portion = portion,
                        weight = weight,
                        reason = op.optionalString("reason", MAX_REASON_CHARS),
                    )
                }
                "merge" -> {
                    val from = op.requiredString("from", MAX_LABEL_CHARS)
                        ?: return ValidationResult.Rejected("operations[$index].from is required")
                    val into = op.requiredString("into", MAX_LABEL_CHARS)
                        ?: return ValidationResult.Rejected("operations[$index].into is required")
                    if (UserImagePolicy.canonicalLabel(from) ==
                        UserImagePolicy.canonicalLabel(into)
                    ) {
                        return ValidationResult.Rejected("operations[$index] merges into itself")
                    }
                    MenuOperation.Merge(from, into)
                }
                "recategorize" -> {
                    val id = op.requiredString("id", MAX_ID_CHARS)
                        ?: return ValidationResult.Rejected("operations[$index].id is required")
                    val category = op.requiredString("category", MAX_CATEGORY_CHARS)
                        ?: return ValidationResult.Rejected("operations[$index].category is required")
                    MenuOperation.Recategorize(id, category)
                }
                "set_weight" -> {
                    val id = op.requiredString("id", MAX_ID_CHARS)
                        ?: return ValidationResult.Rejected("operations[$index].id is required")
                    val weight = op.number("weight") ?: -1.0
                    if (weight !in 0.0..1.0) {
                        return ValidationResult.Rejected("operations[$index].weight out of range")
                    }
                    MenuOperation.SetWeight(id, weight)
                }
                else -> return ValidationResult.Rejected("operations[$index].op is unknown")
            }
            val key = when (parsed) {
                is MenuOperation.Add -> "add:${UserImagePolicy.canonicalLabel(parsed.topic)}"
                is MenuOperation.Merge -> "merge:${UserImagePolicy.canonicalLabel(parsed.from)}"
                is MenuOperation.Recategorize -> "recat:${parsed.id}"
                is MenuOperation.SetWeight -> "weight:${parsed.id}"
            }
            if (!keys.add(key)) {
                return ValidationResult.Rejected("operations[$index] duplicates $key")
            }
            operations += parsed
        }
        if (operations.isEmpty()) return ValidationResult.Rejected("no operations")
        return ValidationResult.Accepted(MenuProposalOutput(base, operations))
    }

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
            if (!seenTopics.add(UserImagePolicy.canonicalLabel(topic))) continue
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
        if (items.isEmpty()) return ValidationResult.Rejected("no items")
        return ValidationResult.Accepted(
            MenuRebuildOutput(baseGeneration = base, categories = categories, items = items),
        )
    }

    private fun validateCategorization(obj: JsonObject): ValidationResult {
        val elements = (obj["assignments"] as? JsonArray)?.toList()
            ?: return ValidationResult.Rejected("assignments is required")
        if (elements.size > MAX_ASSIGNMENTS) {
            return ValidationResult.Rejected("too many assignments (max $MAX_ASSIGNMENTS)")
        }
        val assignments = ArrayList<CategoryAssignment>()
        val seen = HashSet<String>()
        for ((index, element) in elements.withIndex()) {
            val assignment = element as? JsonObject
                ?: return ValidationResult.Rejected("assignments[$index] must be an object")
            val id = assignment.requiredString("id", MAX_ID_CHARS)
                ?: return ValidationResult.Rejected("assignments[$index].id is required")
            val category = assignment.requiredString("category", MAX_CATEGORY_CHARS)
                ?: return ValidationResult.Rejected("assignments[$index].category is required")
            if (!seen.add(id)) {
                return ValidationResult.Rejected("assignments[$index] duplicates $id")
            }
            assignments += CategoryAssignment(id, category)
        }
        if (assignments.isEmpty()) return ValidationResult.Rejected("no assignments")
        return ValidationResult.Accepted(CategorizationOutput(assignments))
    }

    private fun validateQueries(obj: JsonObject): ValidationResult {
        val elements = (obj["queries"] as? JsonArray)?.toList()
            ?: return ValidationResult.Rejected("queries is required")
        if (elements.size > MAX_QUERIES) {
            return ValidationResult.Rejected("too many queries (max $MAX_QUERIES)")
        }
        val queries = ArrayList<String>()
        val seen = HashSet<String>()
        for ((index, element) in elements.withIndex()) {
            val primitive = element as? JsonPrimitive
            if (primitive == null || !primitive.isString) {
                return ValidationResult.Rejected("queries[$index] must be a string")
            }
            val query = primitive.content.trim()
            if (query.isEmpty()) continue
            val bounded = bound(query, MAX_QUERY_CHARS)
            if (seen.add(bounded.lowercase())) queries += bounded
        }
        if (queries.isEmpty()) return ValidationResult.Rejected("no queries")
        return ValidationResult.Accepted(QuerySuggestionsOutput(queries))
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
            val primitive = element as? JsonPrimitive
            if (primitive == null || !primitive.isString) {
                return ValidationResult.Rejected("queries[$index] must be a string")
            }
            val query = primitive.content.trim()
            if (query.isEmpty()) continue
            // Boundary: never nonsensical. A query is searchable when it
            // carries real words; symbol soup, single characters and emoji-only
            // entries are rejected so junk can never reach the feed.
            if (!com.example.feeder.discovery.QueryMixPolicy.isRealQuery(query)) {
                return ValidationResult.Rejected("queries[$index] is not a real search phrase")
            }
            val bounded = bound(query, MAX_QUERY_CHARS)
            if (seen.add(bounded.lowercase())) queries += bounded
        }
        if (queries.isEmpty()) return ValidationResult.Rejected("no queries")
        return ValidationResult.Accepted(RandomQueriesOutput(queries))
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun createsMergeCycle(
        existing: List<FacetMergeSuggestion>,
        from: String,
        into: String,
    ): Boolean {
        val edges = existing.associate {
            UserImagePolicy.canonicalLabel(it.from) to UserImagePolicy.canonicalLabel(it.into)
        }
        var cursor = UserImagePolicy.canonicalLabel(into)
        val target = UserImagePolicy.canonicalLabel(from)
        val seen = HashSet<String>()
        while (seen.add(cursor)) {
            if (cursor == target) return true
            cursor = edges[cursor] ?: return false
        }
        return true
    }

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

    private fun JsonObject.stringList(key: String, maxItems: Int, maxChars: Int): List<String> {
        val array = this[key] as? JsonArray ?: return emptyList()
        val result = ArrayList<String>()
        val seen = HashSet<String>()
        for (element in array) {
            if (result.size >= maxItems) break
            val primitive = element as? JsonPrimitive ?: continue
            if (!primitive.isString) continue
            val value = bound(primitive.content.trim(), maxChars)
            if (value.isEmpty()) continue
            if (seen.add(value.lowercase())) result += value
        }
        return result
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
