package com.example.feeder.discovery

import java.net.SocketTimeoutException

/**
 * Pure-JVM decision for Reddit's query phase.
 *
 * Arctic Shift's full-text search systemically answers HTTP 422 ("Timeout.
 * Maybe slow down a bit"). Only that shape - or a real socket/network timeout
 * - justifies abandoning the query phase for the scope fallback. Ordinary
 * network blips (resets, 5xx, DNS) must retry/continue instead of silently
 * switching the whole run away from the user's routed queries.
 */
object RedditQueryPolicy {

    /** Broad video-heavy scopes used only as free/exploration fallback. */
    val EXPLORATION_SCOPES = listOf(
        "nextfuckinglevel", "interestingasfuck", "Damnthatsinteresting",
        "oddlysatisfying", "BeAmazed", "mealtimevideos", "Documentaries",
        "ArtisanVideos", "PublicFreakout", "Unexpected",
    )

    /**
     * Local topic→community mapping (no extra network dependency needed and
     * unit-testable). Arctic Shift /api/subreddits/search can add more
     * dynamically, but menu-share queries always get a relevant local scope
     * even when that probe times out.
     */
    private val TOPIC_SCOPE_MAP: List<Pair<List<String>, List<String>>> = listOf(
        listOf("minecraft") to listOf("Minecraft", "Minecraftbuilds"),
        listOf("kotlin", "android", "programming", "coding", "code", "software", "developer") to
            listOf("androiddev", "Kotlin", "programming", "learnprogramming"),
        listOf("simpsons", "movie", "film", "cinema", "tv", "series", "show", "anime") to
            listOf("television", "movies", "television", "Documentaries"),
        listOf("cooking", "recipe", "food", "baking", "kitchen", "chef", "street food") to
            listOf("Cooking", "recipes", "Baking", "food", "foodhacks"),
        listOf("game", "gaming", "gameplay", "speedrun", "lets play", "walkthrough") to
            listOf("gaming", "Games", "LivestreamFail"),
        listOf("science", "physics", "chemistry", "biology", "space", "astronomy") to
            listOf("science", "Physics", "space", "Astronomy"),
        listOf("history", "documentary", "war", "ancient", "archive") to
            listOf("history", "Documentaries", "HistoryMemes"),
        listOf("music", "guitar", "piano", "song", "concert", "orchestra") to
            listOf("Music", "guitar", "piano", "listentothis"),
        listOf("sport", "sports", "football", "soccer", "basketball", "nba", "f1", "racing") to
            listOf("sports", "soccer", "nba", "formula1"),
        listOf("nature", "animal", "wildlife", "ocean", "dog", "cat") to
            listOf("NatureIsFuckingLit", "aww", "AnimalsBeingDerps", "wildlife"),
        listOf("travel", "road trip", "hiking", "camping", "van life") to
            listOf("travel", "hiking", "camping", "vandwellers"),
        listOf("car", "cars", "motorcycle", "dashcam", "plane", "aviation") to
            listOf("cars", "motorcycles", "aviation", "dashcamgifs"),
        listOf("diy", "woodworking", "restoration", "repair", "engineering", "3d printing") to
            listOf("DIY", "woodworking", "restoration", "engineering", "3Dprinting"),
        listOf("art", "painting", "drawing", "pottery", "craft", "design") to
            listOf("Art", "pottery", "crafts", "painting"),
        listOf("comedy", "stand up", "funny", "prank") to
            listOf("StandUpComedy", "ContagiousLaughter"),
        listOf("fitness", "workout", "gym", "yoga", "running") to
            listOf("fitness", "yoga", "running"),
    )

    fun shouldAbandonQueryPhase(error: Throwable): Boolean {
        if (error is SocketTimeoutException) return true
        if (error is HttpStatusException && error.status == 422) return true
        val message = error.message?.lowercase().orEmpty()
        return message.contains("http 422") ||
            message.contains("timed out") ||
            message.contains("timeout")
    }

    /**
     * Query-aware subreddit scopes for a menu/AI/fallback query. Matches local
     * topic keywords plus a safe set of public video subreddits. Never returns
     * an empty scope for a searchable query.
     */
    fun scopesForQuery(
        queryText: String,
        menuTopic: String = "",
        limit: Int = 2,
    ): List<String> {
        val haystack = "$menuTopic $queryText".lowercase()
        val out = LinkedHashSet<String>()
        for ((keywords, scopes) in TOPIC_SCOPE_MAP) {
            if (keywords.any { haystack.contains(it) }) {
                for (scope in scopes) {
                    if (out.size < limit.coerceAtLeast(1)) out += scope
                }
            }
            if (out.size >= limit.coerceAtLeast(1)) break
        }
        if (out.isEmpty()) {
            // Neutral video-heavy scopes for queries with no specific mapping;
            // the full-text query still provides the topical selection.
            val fallback = listOf(
                "videos", "mealtimevideos", "Documentaries", "interestingasfuck",
                "nextfuckinglevel", "BeAmazed", "ArtisanVideos",
            )
            for (scope in fallback) {
                if (out.size < limit.coerceAtLeast(1)) out += scope
            }
        }
        return out.toList()
    }

    /** Scope fallback (no-query browsing) is allowed only for free share. */
    fun allowsScopeFallback(reason: String): Boolean =
        reason != QueryMixPolicy.REASON_MENU
}
