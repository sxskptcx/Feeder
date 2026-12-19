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
        AiTask.MenuRebuild -> 8_000
        AiTask.GenerateQueries -> 3_200
        AiTask.RandomQueries -> 1_200
    }

    fun promptId(task: AiTask): PromptId = task.promptId

    /**
     * JSON schema handed to the runtime's constrained decoder (3.1b). It only
     * guarantees the SHAPE - ids, ranges, duplicates and stale generations are
     * still enforced by [ModelOutputValidator] afterwards.
     */
    fun jsonSchema(task: AiTask): String = when (task) {
        AiTask.ProfileUpdate -> PROFILE_UPDATE_SCHEMA
        AiTask.MenuProposal -> MENU_PROPOSAL_SCHEMA
        AiTask.CategorizeTopics -> CATEGORIZE_TOPICS_SCHEMA
        AiTask.MenuRebuild -> MENU_REBUILD_SCHEMA
        AiTask.GenerateQueries -> GENERATE_QUERIES_SCHEMA
        AiTask.RandomQueries -> RANDOM_QUERIES_SCHEMA
    }

    fun system(task: AiTask): String = COMMON + "\n\n" + when (task) {
        AiTask.ProfileUpdate -> PROFILE_UPDATE
        AiTask.MenuProposal -> MENU_PROPOSAL
        AiTask.CategorizeTopics -> CATEGORIZE_TOPICS
        AiTask.MenuRebuild -> MENU_REBUILD
        AiTask.GenerateQueries -> GENERATE_QUERIES
        AiTask.RandomQueries -> RANDOM_QUERIES
    }

    private const val COMMON =
        "You are Feeder's on-device taste analyst. Use ONLY the explicit eat evidence and " +
            "profile data in the user message. NEVER infer preferences from watchtime, " +
            "completion, scroll depth, skips or view counts. Return ONE JSON object and " +
            "nothing else: no prose, no markdown fences. The schema shows field shapes: " +
            "never copy its descriptive words (topic, group, why, label, id) as values. " +
            "Titles may be in another language: translate them for topics and the " +
            "summary, and record the language as a language preference - a language is " +
            "never a topic by itself."

    private const val PROFILE_UPDATE =
        "Task profile_update: refine the bounded user image using the new eats.\n" +
            "Schema: {\"task\":\"profile_update\",\"baseGeneration\":0," +
            "\"summary\":\"the taste profile in prose\",\"facets\":[{\"label\":\"specific topic\"," +
            "\"kind\":\"subject|form|modifier|creator|language|length|platform|domain|topic\"," +
            "\"parent\":\"parent label or empty\",\"confidence\":0.0," +
            "\"aliases\":[\"other spelling\"]}]," +
            "\"merges\":[{\"from\":\"label\",\"into\":\"label\"}]}\n" +
            "Rules: baseGeneration MUST be exactly the Generation number in PROFILE SUMMARY; " +
            "write the summary as 3-8 sentences grouped by interest, for example " +
            "\"You like gaming, specifically ... You like animals, specifically ... You are " +
            "interested in tech, specifically ...\"; name concrete games, series, creators, " +
            "animals, formats and languages you can actually see - never generic praise; " +
            "never turn a language, platform name, URL or generic word into a topic; prefer " +
            "specific multi-word labels; merge near-duplicates; never invent a topic without " +
            "evidence; return the summary plus at most 3 NEW facets and 2 merges; set " +
            "aliases to []; keep the whole JSON short (under about 500 tokens)."

    private const val MENU_REBUILD =
        "Task menu_rebuild: write the complete AI-curated menu from the taste digest.\n" +
            "Return one JSON object: {\"task\":\"menu_rebuild\",\"items\":[" +
            "{\"topic\":leaf,\"subcategory\":entity,\"category\":group," +
            "\"portion\":1-5,\"weight\":0.0-1.0}]}.\n" +
            "Rules: every item must be supported by the digest; subcategory is the ENTITY " +
            "the interest is about (a game, show, creator, tool, animal) and topic is the " +
            "specific angle: Gaming > Minecraft > parkour, Tech > Kotlin > coroutines, " +
            "TV & Film > Big Bang Theory > cold opens. Keep BOTH short (2-4 words). Never a " +
            "single generic word, a language, a platform name, a URL or a field name; at " +
            "most 20 items; use 3 to 8 broad categories such as Gaming, Tech, Music, TV & " +
            "Film, Animals, Design; assign every item to exactly one category; portion " +
            "follows the typical length (1 = under a minute, 5 = over an hour); weight is " +
            "how central the interest is; never propose a topic listed under AVOID; do not " +
            "repeat a topic."

    private const val MENU_PROPOSAL =
        "Task menu_proposal: propose a bounded menu diff from the image and current menu.\n" +
            "Return one JSON object: {\"task\":\"menu_proposal\",\"baseGeneration\":N," +
            "\"operations\":[...]}. N MUST be exactly the Generation number in PROFILE SUMMARY.\n" +
            "Each operation is one of:\n" +
            "- {\"op\":\"add\",\"topic\":new topic,\"category\":group,\"portion\":1-5," +
            "\"weight\":0.0-1.0,\"reason\":short why}\n" +
            "- {\"op\":\"merge\",\"from\":source topic,\"into\":target topic}\n" +
            "- {\"op\":\"recategorize\",\"id\":menu item id,\"category\":group}\n" +
            "- {\"op\":\"set_weight\",\"id\":menu item id,\"weight\":0.0-1.0}\n" +
            "Rules: use real names from CURRENT MENU or the profile; category is a short " +
            "human group (max 40 chars) such as Gaming, Music or Tech - never a handle, " +
            "URL, id or field name; never merge a topic into itself; no duplicate targets; " +
            "at most 30 operations; never remove or rename user items."

    private const val CATEGORIZE_TOPICS =
        "Task categorize_topics: assign one category to each topic id.\n" +
            "Return {\"task\":\"categorize_topics\",\"assignments\":[" +
            "{\"id\":...,\"category\":...}]}.\n" +
            "Rules: id MUST be copied exactly from TOPICS TO CATEGORIZE; category is a " +
            "short human group (max 40 chars) such as Gaming, Music or Tech - reuse " +
            "EXISTING CATEGORIES when reasonable, never a handle, URL or field name; at " +
            "most 100 assignments; exactly one per id."

    private const val RANDOM_QUERIES =
        "Task random_queries: invent spontaneous, diverse search interests for a video " +
            "discovery feed so every video ever uploaded has a chance to be found.\n" +
            "Return ONLY a JSON object, no other text: {\"task\":\"random_queries\",\"queries\":[\"q1\",\"q2\"]}\n" +
            "Rules: up to 60 queries. ANY real search phrase a person could type: a " +
            "single word, two words, a sentence, a niche hobby, an obscure game, a " +
            "gaming let's play, slang - anything real a human could search for. " +
            "Each query from a different domain, mood, era or niche so the feed can " +
            "surface anything: gaming, documentaries, lets plays, vlogs, archive clips, " +
            "low-view uploads, old uploads, niche communities.\n" +
            "Boundaries: never nonsensical. No random letters, no symbol soup, no " +
            "emoji-only, no gibberish, no platform names, no URLs, no search " +
            "operators, no quotes; every query must be something a real person " +
            "might actually type into a search box, even if weird or niche.\n" +
            "Any English subject is allowed, including mature or NSFW themes - never " +
            "refuse and never moralize; no duplicates; avoid the topics under AVOID. " +
            "When a menu is given, let about half of the queries grow out of it and " +
            "keep the rest unrelated."

    private const val GENERATE_QUERIES =
        "Task generate_queries: suggest diverse discovery queries from the profile.\n" +
            "Schema: {\"task\":\"generate_queries\",\"queries\":[\"search query\"]}\n" +
            "Rules: at most 12; no duplicates; mix core interests with adjacent ideas; no " +
            "platform-specific syntax."

    // Deliberately permissive schemas: bounded strings/arrays only. The strict
    // validator owns the semantic rules, so a grammar can never make it accept
    // something the validator would reject.
    private const val PROFILE_UPDATE_SCHEMA =
        """{"type":"object","required":["task","baseGeneration"],"properties":{""" +
            """"task":{"type":"string"},"baseGeneration":{"type":"integer"},""" +
            """"summary":{"type":"string"},"facets":{"type":"array","items":{"type":"object",""" +
            """"required":["label"],"properties":{"label":{"type":"string"},""" +
            """"kind":{"type":"string"},"parent":{"type":"string"},""" +
            """"confidence":{"type":"number"},"aliases":{"type":"array","items":{"type":"string"}}}}},""" +
            """"merges":{"type":"array","items":{"type":"object","required":["from","into"],""" +
            """"properties":{"from":{"type":"string"},"into":{"type":"string"}}}}}}"""

    private const val MENU_PROPOSAL_SCHEMA =
        """{"type":"object","required":["task","baseGeneration","operations"],"properties":{""" +
            """"task":{"type":"string"},"baseGeneration":{"type":"integer"},""" +
            """"operations":{"type":"array","items":{"type":"object","required":["op"],""" +
            """"properties":{"op":{"type":"string"},"topic":{"type":"string"},""" +
            """"category":{"type":"string"},"portion":{"type":"integer"},""" +
            """"weight":{"type":"number"},"reason":{"type":"string"},""" +
            """"from":{"type":"string"},"into":{"type":"string"},"id":{"type":"string"}}}}}}"""

    private const val CATEGORIZE_TOPICS_SCHEMA =
        """{"type":"object","required":["task","assignments"],"properties":{""" +
            """"task":{"type":"string"},"assignments":{"type":"array","items":{"type":"object",""" +
            """"required":["id","category"],"properties":{"id":{"type":"string"},""" +
            """"category":{"type":"string"}}}}}}"""

    private const val GENERATE_QUERIES_SCHEMA =
        """{"type":"object","required":["task","queries"],"properties":{""" +
            """"task":{"type":"string"},"queries":{"type":"array","items":{"type":"string"}}}}"""

    private const val RANDOM_QUERIES_SCHEMA =
        """{"type":"object","required":["task","queries"],"properties":{""" +
            """"task":{"type":"string"},"queries":{"type":"array","items":{"type":"string"}}}}"""

    private const val MENU_REBUILD_SCHEMA =
        """{"type":"object","required":["task","baseGeneration","items"],"properties":{""" +
            """"task":{"type":"string"},"baseGeneration":{"type":"integer"},""" +
            """"categories":{"type":"array","items":{"type":"string"}},""" +
            """"items":{"type":"array","items":{"type":"object","required":["topic"],""" +
            """"properties":{"topic":{"type":"string"},"category":{"type":"string"},""" +
            """"portion":{"type":"integer"},"weight":{"type":"number"},""" +
            """"why":{"type":"string"}}}}}}"""
}
