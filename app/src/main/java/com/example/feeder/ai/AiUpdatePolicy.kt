package com.example.feeder.ai

import com.example.feeder.menu.MenuPolicy
import com.example.feeder.storage.StoredEatEvent
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Phase 3.1b - pure rules for running the local LLM product tasks.
 *
 * This policy decides WHEN an automatic run is worth its CPU cost, how the
 * category assignments and the menu proposal combine into one reviewable
 * batch, and which eats are shown to the model. It has no field for
 * watchtime, completion, scroll depth or play count: explicit eats, the menu
 * and the taste profile are the only inputs.
 */
object AiUpdatePolicy {

    /** One successful automatic run per day. */
    const val SUCCESS_COOLDOWN_MS: Long = 24L * 60L * 60L * 1000L

    /** A failed or cancelled run retries sooner, but not on every app start. */
    const val FAILURE_COOLDOWN_MS: Long = 15L * 60L * 1000L

    /** Below this battery level (and not charging) the automatic run waits. */
    const val MIN_BATTERY_PERCENT: Int = 15

    /** The first automatic run waits until the profile has something to read. */
    const val MIN_TOTAL_EATS_FOR_AUTO: Int = 3

    /** Newest eats attached to one profile-update prompt. */
    const val MAX_EVIDENCE: Int = 20

    /** Category assignments (<=100) + menu proposal (<=30) combined. */
    const val MAX_MERGED_OPERATIONS: Int = 130

    /**
     * One model call may not block the subsystem longer than this. An 8B on a
     * phone CPU can legitimately spend several minutes on prefill + 1500
     * output tokens; the user can always cancel sooner.
     */
    const val TASK_TIMEOUT_MS: Long = 600_000L

    data class Gate(
        val modelInstalled: Boolean,
        val running: Boolean,
        val batteryPercent: Int,
        val charging: Boolean,
        val totalEats: Int,
        val lastEatCount: Int,
        val lastRunAt: Long,
        val lastRunSucceeded: Boolean,
        val nowMs: Long,
        val manual: Boolean = false,
    ) {
        val newEats: Int get() = (totalEats - lastEatCount).coerceAtLeast(0)
    }

    sealed interface Decision {
        data object Ready : Decision
        data class Blocked(val reason: String) : Decision
    }

    fun decide(gate: Gate): Decision {
        val now = gate.nowMs.coerceAtLeast(0)
        if (gate.running) return Decision.Blocked("An AI update is already running")
        if (!gate.modelInstalled) return Decision.Blocked("Install the language model first")
        if (gate.manual) return Decision.Ready

        if (gate.totalEats < MIN_TOTAL_EATS_FOR_AUTO) {
            return Decision.Blocked("Not enough eats yet")
        }
        if (gate.newEats < 1) return Decision.Blocked("No new eats since the last run")
        val cooldown = if (gate.lastRunSucceeded) SUCCESS_COOLDOWN_MS else FAILURE_COOLDOWN_MS
        if (gate.lastRunAt > 0 && now - gate.lastRunAt < cooldown) {
            return Decision.Blocked("Cooling down")
        }
        if (!gate.charging && gate.batteryPercent < MIN_BATTERY_PERCENT) {
            return Decision.Blocked("Battery is low")
        }
        return Decision.Ready
    }

    /**
     * Category operations first, then the menu proposal; a later operation on
     * the same target replaces the earlier one (the proposal has the final
     * say). Implausible categories (schema placeholders such as "<=40", a
     * creator handle, a URL) are dropped here: the validator can only check
     * the shape, and a 0.6B model does copy placeholders. The result is
     * capped, keeping the newest operations.
     */
    fun mergeMenuOperations(
        categoryOperations: List<MenuOperation>,
        proposalOperations: List<MenuOperation>,
        maxOperations: Int = MAX_MERGED_OPERATIONS,
    ): List<MenuOperation> {
        val cap = maxOperations.coerceAtLeast(0)
        if (cap == 0) return emptyList()
        val seen = HashSet<String>()
        val deduped = (categoryOperations + proposalOperations)
            .mapNotNull { sanitizeOperation(it) }
            .asReversed()
            .filter { seen.add(operationKey(it)) }
            .asReversed()
        return deduped.takeLast(cap)
    }

    /**
     * Drops operations whose target is placeholder text and clears an
     * implausible category on an otherwise good add (the topic is still worth
     * keeping, just uncategorized).
     */
    private fun sanitizeOperation(operation: MenuOperation): MenuOperation? = when (operation) {
        is MenuOperation.Add -> {
            if (!isPlausibleTopic(operation.topic)) {
                null
            } else {
                operation.copy(
                    category = operation.category.takeIf {
                        it.isBlank() || isPlausibleCategory(it)
                    } ?: "",
                )
            }
        }
        is MenuOperation.Merge -> operation.takeIf { isPlausibleTopic(it.into) }
        is MenuOperation.Recategorize ->
            operation.takeIf { isPlausibleCategory(it.category) }
        is MenuOperation.SetWeight -> operation
    }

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
     * A model-proposed topic (or merge target) must be a real phrase, not a
     * word copied from the schema template. A user may still name a topic
     * "Group" by hand - this filter only guards the automatic AI path.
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

    /** Same identity rule the validator uses for duplicate detection. */
    fun operationKey(operation: MenuOperation): String = when (operation) {
        is MenuOperation.Add -> "add:${UserImagePolicy.canonicalLabel(operation.topic)}"
        is MenuOperation.Merge -> "merge:${UserImagePolicy.canonicalLabel(operation.from)}"
        is MenuOperation.Recategorize -> "recat:${operation.id}"
        is MenuOperation.SetWeight -> "weight:${operation.id}"
    }

    /** Newest [max] eats, oldest-first so the prompt reads chronologically. */
    fun recentEvidence(
        events: List<StoredEatEvent>,
        max: Int = MAX_EVIDENCE,
    ): List<StoredEatEvent> = events
        .sortedByDescending { it.timestamp }
        .take(max.coerceAtLeast(0))
        .reversed()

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
                else -> "?"
            }
            "$key:$type"
        }.take(300)
    }

    /** Short human line for one task result in the Settings card. */
    fun taskLine(task: AiTask, ok: Boolean, detail: String): String {
        val name = when (task) {
            AiTask.ProfileUpdate -> "Taste profile"
            AiTask.MenuProposal -> "Menu"
            AiTask.CategorizeTopics -> "Categories"
            AiTask.MenuRebuild -> "Menu rebuild"
            AiTask.GenerateQueries -> "Queries"
            AiTask.RandomQueries -> "Discovery ideas"
        }
        val status = if (ok) "updated" else "skipped"
        return "$name $status" + if (detail.isBlank()) "" else ": $detail"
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
                (expectedGeneration?.toString() ?: "shown in PROFILE SUMMARY") +
                " with no quotes."
            "missing task" in lower -> " The object must include \"task\":\"${task.id}\"."
            "not a json object" in lower ->
                " Return exactly one JSON object - no prose, no markdown, no trailing text."
            "merges a label into itself" in lower || "merges into itself" in lower ->
                " A merge must have different from and into values."
            "duplicates" in lower -> " Remove the repeated operation."
            "cycle" in lower ->
                " Each label may appear at most once across merges - no chains or cycles."
            "no operations" in lower || "no assignments" in lower ->
                " Return at least one useful operation or assignment."
            else -> ""
        }
    }
}
