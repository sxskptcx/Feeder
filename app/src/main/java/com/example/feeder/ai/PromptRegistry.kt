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
        AiTask.MenuRebuild -> 8_000
        AiTask.RandomQueries -> 2_400
    }

    fun promptId(task: AiTask): PromptId = task.promptId

    /**
     * JSON schema handed to the runtime's constrained decoder (3.1b). It only
     * guarantees the SHAPE - ids, ranges, duplicates and stale generations are
     * still enforced by [ModelOutputValidator] afterwards.
     */
    fun jsonSchema(task: AiTask): String = when (task) {
        AiTask.MenuRebuild -> MENU_REBUILD_SCHEMA
        AiTask.RandomQueries -> RANDOM_QUERIES_SCHEMA
    }

    fun system(task: AiTask): String = COMMON + "\n\n" + when (task) {
        AiTask.MenuRebuild -> MENU_REBUILD
        AiTask.RandomQueries -> RANDOM_QUERIES
    }

    private const val COMMON =
        "You are Feeder's on-device curator. Use ONLY the explicit eat evidence and " +
            "menu data in the user message. NEVER infer preferences from watchtime, " +
            "completion, scroll depth, skips or view counts. Return ONE JSON object and " +
            "nothing else: no prose, no markdown fences. The schema shows field shapes: " +
            "never copy its descriptive words (topic, group, why, label, id) or " +
            "example values as answers. " +
            "Titles may be in another language: translate them for topics, and record " +
            "the language as a language preference - a language is never a topic by itself."

    private const val MENU_REBUILD =
        "Task menu_rebuild: update the AI-curated menu from ONLY the NEW explicit eat " +
            "evidence digest below and the compact ALREADY ON MENU list.\n" +
            "Return one JSON object: {\"task\":\"menu_rebuild\",\"items\":[" +
            "{\"topic\":leaf,\"subcategory\":entity,\"category\":group," +
            "\"portion\":1-5,\"weight\":0.0-1.0}]}.\n" +
            "Rules: every item must be DIRECTLY supported by the NEW eats listed in the " +
            "digest; propose ONLY new topics justified by those new eats. Returning 0-2 " +
            "additions is expected and good; return 0 items if the new eats are already " +
            "covered by the menu. Do NOT invent items from old cooks or re-propose anything " +
            "in ALREADY ON MENU. A small delta batch is hard-capped: 1-3 new eats -> at most " +
            "1 new item, 4-5 new eats -> at most 2 new items, larger batches -> at most 3 " +
            "new items (never more than the hard limit stated in the digest). subcategory " +
            "is the ENTITY the interest is about (a game, show, creator, tool, animal) and " +
            "topic is the specific angle: Gaming > Minecraft > parkour, Tech > Kotlin > " +
            "coroutines, TV & Film > Big Bang Theory > cold opens. Keep BOTH short (2-4 " +
            "words). Never a single generic word, compilations/gameplay/programming, a " +
            "language, a platform name, a URL or a field name; use 3 to 8 broad categories " +
            "such as Gaming, Tech, Music, TV & Film, Animals, Design; assign every item to " +
            "exactly one category; portion follows the typical length (1 = under a minute, " +
            "5 = over an hour); weight is how central the interest is; never propose a topic " +
            "listed under AVOID. Leave untouched menu items alone and return an empty items " +
            "array when nothing new is supported."

    private const val RANDOM_QUERIES =
        "Task random_queries: invent diverse, spontaneous search phrases for a video " +
            "discovery feed so any video can be found.\n" +
            "Return ONLY one JSON object starting exactly with " +
            "{\"task\":\"random_queries\",\"queries\":[ and ending with ]}.\n" +
            "The queries array must hold 10 to 20 distinct plain JSON strings ONLY - " +
            "never objects like {\"query\":...}, nested arrays or numbers; " +
            "never placeholder or meta " +
            "words like query1, example, topic or search query; never copy CURRENT " +
            "MENU or RECENT EATS lines.\n" +
            "Each query MUST be a short keyword search phrase of 2 to 4 lowercase " +
            "words (a niche hobby, obscure game, let's play, documentary, vlog, archive " +
            "clip, slang) from a different domain, era or niche. NEVER write questions, " +
            "sentences or conversational requests: reject/avoid '?', 'can you', " +
            "'how to', 'why', 'what', 'tips for', 'explain', 'share some', 'suggest', " +
            "'tell me', punctuation or personal pronouns. No random letters, keyboard " +
            "mash, repeated letters, symbol soup, emoji-only, gibberish, platform names, " +
            "URLs, operators, quotes or JSON field names.\n" +
            "Follow QUERY MIX DIALS: comfort splits menu/eat-derived queries (weighted " +
            "toward heavier menu items) from unrelated discoveries; format picks quick " +
            "clips versus long documentaries; popularity favors mainstream viral topics " +
            "at the high end and obscure/niche low-view discoveries at the low end. " +
            "RECENT EATS and CURRENT MENU are explicit evidence only - never infer from watchtime.\n" +
            "Any subject including mature or NSFW themes is allowed; never refuse or " +
            "moralize; avoid AVOID; no duplicates. When ALLOWED LANGUAGES is given, " +
            "write every query in one of those languages: keep menu topic names/" +
            "proper nouns unchanged and pair them with natural allowed-language " +
            "phrasing instead of translating menu jargon; never output off-language queries."

    // Deliberately permissive schemas: bounded strings/arrays only. The strict
    // validator owns the semantic rules, so a grammar can never make it accept
    // something the validator would reject.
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
