package com.example.feeder.preference

import kotlin.random.Random

/**
 * Generates diverse, spontaneous discovery keywords so the feed can surface
 * ANY video — not just the popular ones that hardcoded pools keep returning
 * (mrbeast, top pop songs, ...).
 *
 * Instead of a fixed list of queries/subs/accounts/tags, we combine random
 * words from broad, neutral banks to produce effectively infinite unique
 * search terms. On first run (no preferences yet) the discovery worker uses
 * these generated terms, so the user meets a truly random algorithm that
 * shows them all the possibilities of what they can watch.
 *
 * Later phases can feed the local LLM here to generate even smarter,
 * topic-aware queries based on the user's eaten history.
 */
object DiscoveryKeywordGenerator {

    private const val SEED = 1597343213L

    // Neutral, topic-agnostic word banks. None of these are platform-specific
    // or popularity-biased — they're just building blocks for random queries.
    private val ADJECTIVES = listOf(
        "old", "new", "rare", "deep", "quiet", "wild", "strange", "hidden",
        "slow", "fast", "bright", "dark", "cold", "warm", "raw", "clean",
        "odd", "true", "live", "full", "short", "long", "small", "big",
        "local", "global", "night", "day", "open", "closed", "pure", "real",
    )

    private val NOUNS = listOf(
        "film", "tape", "clip", "show", "view", "scene", "shot", "tape",
        "walk", "talk", "story", "life", "world", "time", "space", "mind",
        "hand", "eye", "foot", "head", "line", "dot", "mark", "sign",
        "city", "town", "road", "path", "way", "step", "run", "play",
        "game", "song", "tape", "disc", "wave", "tone", "beat", "key",
    )

    private val TOPICS = listOf(
        "documentary", "tutorial", "review", "essay", "vlog", "archive",
        "demo", "walkthrough", "experiment", "interview", "lecture",
        "performance", "recording", "session", "broadcast", "stream",
        "report", "feature", "short", "featurette", "piece",
    )

    private val ACTIONS = listOf(
        "how to", "making of", "behind the", "about", "exploring",
        "understanding", "learning", "building", "fixing", "creating",
        "watching", "listening", "reading", "trying", "testing",
    )

    /** Generate [count] random search queries. No two runs need to be the same. */
    fun randomQueries(count: Int, random: Random = Random(SEED)): List<String> {
        return (1..count).map { _ ->
            when (random.nextInt(4)) {
                0 -> "${ADJECTIVES.random(random)} ${NOUNS.random(random)}"
                1 -> "${ACTIONS.random(random)} ${TOPICS.random(random)}"
                2 -> "${TOPICS.random(random)} ${NOUNS.random(random)}"
                else -> "${ADJECTIVES.random(random)} ${TOPICS.random(random)}"
            }
        }
    }

    /** Generate [count] random subreddit-style community hints (single words). */
    fun randomCommunityHints(count: Int, random: Random = Random(SEED + 1)): List<String> {
        return (1..count).map { _ ->
            listOf(
                NOUNS.random(random), ADJECTIVES.random(random), TOPICS.random(random),
            ).random(random)
        }
    }

    /** Generate [count] random account-style hints. */
    fun randomAccountHints(count: Int, random: Random = Random(SEED + 2)): List<String> {
        return (1..count).map { _ ->
            val a = ADJECTIVES.random(random)
            val n = NOUNS.random(random)
            when (random.nextInt(3)) {
                0 -> "$a$n"
                1 -> "${n}_${a}"
                else -> "$a $n"
            }
        }
    }

    /** Generate [count] random tag-style hints. */
    fun randomTags(count: Int, random: Random = Random(SEED + 3)): List<String> {
        return (1..count).map { _ ->
            when (random.nextInt(3)) {
                0 -> TOPICS.random(random)
                1 -> "${ADJECTIVES.random(random)} ${NOUNS.random(random)}"
                else -> NOUNS.random(random)
            }
        }
    }
}
