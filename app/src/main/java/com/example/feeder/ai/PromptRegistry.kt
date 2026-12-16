package com.example.feeder.ai

/**
 * The versioned prompt and output-schema registry (2.9c).
 *
 * Every prompt is identified by [PromptId] and every response must match the
 * schema documented here. Changing a schema means a new prompt version, so old
 * stored results stay attributable.
 */
object PromptRegistry {

    /** Character budget for the rendered user view, per task. */
    fun budgetChars(task: AiTask): Int = when (task) {
        AiTask.ProfileUpdate -> 10_000
        AiTask.MenuProposal -> 8_000
        AiTask.CategorizeTopics -> 4_000
        AiTask.GenerateQueries -> 3_200
    }

    fun promptId(task: AiTask): PromptId = task.promptId

    fun system(task: AiTask): String = COMMON + "\n\n" + when (task) {
        AiTask.ProfileUpdate -> PROFILE_UPDATE
        AiTask.MenuProposal -> MENU_PROPOSAL
        AiTask.CategorizeTopics -> CATEGORIZE_TOPICS
        AiTask.GenerateQueries -> GENERATE_QUERIES
    }

    private const val COMMON =
        "You are Feeder's on-device taste analyst. Use ONLY the explicit eat evidence and " +
            "profile data in the user message. NEVER infer preferences from watchtime, " +
            "completion, scroll depth, skips or view counts. Return ONE JSON object and " +
            "nothing else: no prose, no markdown fences."

    private const val PROFILE_UPDATE =
        "Task profile_update: refine the bounded user image using the new eats.\n" +
            "Schema: {\"task\":\"profile_update\",\"baseGeneration\":<int>," +
            "\"summary\":\"<=600 chars\",\"facets\":[{\"label\":\"<=60\"," +
            "\"kind\":\"subject|form|modifier|creator|language|length|platform|domain|topic\"," +
            "\"parent\":\"\",\"confidence\":0.0,\"aliases\":[\"<=60\"]}]," +
            "\"merges\":[{\"from\":\"...\",\"into\":\"...\"}]}\n" +
            "Rules: prefer specific multi-word labels; merge near-duplicates; never invent a " +
            "topic without evidence; at most 32 facets and 16 merges."

    private const val MENU_PROPOSAL =
        "Task menu_proposal: propose a bounded menu diff from the image and current menu.\n" +
            "Schema: {\"task\":\"menu_proposal\",\"baseGeneration\":<int>,\"operations\":[" +
            "{\"op\":\"add\",\"topic\":\"...\",\"category\":\"...\",\"portion\":1," +
            "\"weight\":0.5,\"reason\":\"<=160\"},{\"op\":\"merge\",\"from\":\"...\"," +
            "\"into\":\"...\"},{\"op\":\"recategorize\",\"id\":\"...\",\"category\":\"...\"}," +
            "{\"op\":\"set_weight\",\"id\":\"...\",\"weight\":0.5}]}\n" +
            "Rules: never remove or rename user items; at most 30 operations; no duplicate " +
            "targets; category <=40 chars."

    private const val CATEGORIZE_TOPICS =
        "Task categorize_topics: assign one category to each topic id.\n" +
            "Schema: {\"task\":\"categorize_topics\",\"assignments\":[" +
            "{\"id\":\"...\",\"category\":\"<=40\"}]}\n" +
            "Rules: reuse existing categories when reasonable; at most 100 assignments; " +
            "exactly one per id."

    private const val GENERATE_QUERIES =
        "Task generate_queries: suggest diverse discovery queries from the profile.\n" +
            "Schema: {\"task\":\"generate_queries\",\"queries\":[\"<=80\"]}\n" +
            "Rules: at most 12; no duplicates; mix core interests with adjacent ideas; no " +
            "platform-specific syntax."
}
