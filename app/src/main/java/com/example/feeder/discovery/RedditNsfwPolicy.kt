package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import kotlin.math.floor

/**
 * Central, transparent, user-controlled Reddit NSFW policy.
 *
 * "Hide NSFW (Reddit only)" is persisted in app settings:
 *  - ON  drops every Reddit post flagged `over_18` / `subreddit_over_18`,
 *        NSFW flairs/tags, known NSFW subreddits or parser-stamped `nsfw`.
 *  - OFF keeps NSFW fetchable, bounded by [MAX_REDDIT_NSFW_RATIO] and never
 *        placed back-to-back with another NSFW Reddit item.
 *
 * The policy is strictly Reddit-only: YouTube, X, TikTok and Instagram items
 * are never altered by it. Pure JVM and deterministic.
 */
object RedditNsfwPolicy {

    /** Max share of Reddit videos in a batch allowed to be NSFW (~1 in 7). */
    const val MAX_REDDIT_NSFW_RATIO: Double = 1.0 / 7.0

    private val NSFW_FLAIR_REGEX = Regex(
        """(?i)(?<![\p{L}\p{N}])(nsfw|18\+|nsfl|gonewild|porn|hardcore|explicit|xxx)(?![\p{L}\p{N}])""",
    )

    /** Subreddit names that are NSFW regardless of a missing over_18 flag. */
    private val KNOWN_NSFW_SUBREDDITS: Set<String> = setOf(
        "gonewild", "gonewildaudio", "gonewildcouples", "gonewild30plus", "gonewildcurvy",
        "nsfw", "nsfw_gif", "nsfw_gifs", "nsfwhardcore", "nsfwcyoa", "nsfwfunny",
        "nsfwhumor", "nsfwoutfits", "nsfwcostumes", "nsfwallows",
        "rule34", "rule34video", "rule34cartoons", "rule34_comics",
        "porn", "porn_gifs", "porninfifteenseconds", "porngifs", "pornvids",
        "biggerthanyouthought", "burstingout", "cleavage", "downblouse",
        "upskirt", "realgirls", "jilling", "gettingherselfoff",
        "anal", "blowjobs", "boobies", "boobs", "tittydrop", "nudes",
        "hentai", "hentai_gif", "assgods", "asstastic",
        "bdsm", "bondage", "dirtysnapchat", "exxxtras", "gonewildcd",
        "passionx", "adultgifs", "sexsells", "asiansgonewild", "slutwife",
        "onlyfans", "onlyfansgirls", "tiktoknsfw",
        "yiff", "furryyiff", "bulges", "girlsfinishingthejob",
    )

    private val SUBREDDIT_URL_REGEX = Regex("""/r/([A-Za-z0-9_]+)""", RegexOption.IGNORE_CASE)

    /** Subreddit slug of a Reddit page URL ("" otherwise). */
    fun subredditOf(pageUrl: String): String =
        SUBREDDIT_URL_REGEX.find(pageUrl)?.groupValues?.getOrNull(1)?.lowercase().orEmpty()

    private val NSFW_NAME_PATTERN = Regex(
        """(porn|nsfw|gonewild|onlyfans|hentai|incest|3some|threesome|rule34|xxx|milf)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Curated SFW "Porn network" communities (Reddit slang for high-quality
     * images/video, not adult content). Kept explicit so safe curated anchors
     * like r/EarthPorn or r/ArtifactPorn are not misclassified by the broad
     * `porn` substring guard, while explicit adult names remain blocked.
     */
    val KNOWN_SFW_EDGE_NAMES: Set<String> = setOf(
        "spaceporn", "engineeringporn", "machineporn", "unixporn",
        "earthporn", "mapporn", "cityporn", "architectureporn",
        "abandonedporn", "infrastructureporn", "historyporn",
        "artifactporn", "foodporn",
    )

    /** True when [name] is a known SFW "Porn network" edge case name. */
    fun isKnownSfwEdgeName(name: String): Boolean {
        val clean = name.trim().removePrefix("r/").removePrefix("/r/").lowercase()
        return clean in KNOWN_SFW_EDGE_NAMES
    }

    /** True when [name] is a known NSFW community (case/`r/` insensitive). */
    fun isKnownNsfwSubreddit(name: String): Boolean {
        val clean = name.trim().removePrefix("r/").removePrefix("/r/").lowercase()
        if (clean in KNOWN_NSFW_SUBREDDITS) return true
        if (clean in KNOWN_SFW_EDGE_NAMES) return false
        return NSFW_NAME_PATTERN.containsMatchIn(clean)
    }

    /** True when [raw] contains a NSFW flair/tag token at a word boundary. */
    fun isNsfwFlair(raw: String): Boolean =
        raw.isNotBlank() && NSFW_FLAIR_REGEX.containsMatchIn(raw)

    private fun isNsfwMarkerDescription(description: String): Boolean =
        description.trim().equals("nsfw", ignoreCase = true)

    /**
     * True when this Reddit item is NSFW by any deterministic zero-login
     * signal: platform flags first, then flairs/tags, then known sub names.
     * Non-Reddit items are always false (cross-platform isolation).
     */
    fun isNsfw(
        item: FeedItem,
        knownNsfwSubreddits: Set<String> = emptySet(),
        over18Flag: Boolean = false,
    ): Boolean {
        if (!item.source.equals("REDDIT", ignoreCase = true)) return false
        if (over18Flag || item.isNsfw) return true
        // Parsers stamp confirmed NSFW embeds with a literal "nsfw" marker.
        if (isNsfwMarkerDescription(item.description)) return true
        val sub = subredditOf(item.pageUrl)
        if (sub.isNotEmpty() && (
                sub in KNOWN_NSFW_SUBREDDITS ||
                    sub in knownNsfwSubreddits ||
                    knownNsfwSubreddits.any { it.equals(sub, ignoreCase = true) }
                )
        ) {
            return true
        }
        // Only the FIRST description line can be a flair; long captions that
        // merely mention the word never trip the filter.
        val flair = item.description.lineSequence().firstOrNull()?.trim().orEmpty()
        if (flair.isNotEmpty() && isNsfwFlair(flair)) return true
        return isNsfwFlair(item.title) && item.title.length <= 120
    }

    /** ON: keeps only SFW Reddit items. Non-Reddit items pass untouched. */
    fun filterSfwOnly(
        items: List<FeedItem>,
        knownNsfwSubreddits: Set<String> = emptySet(),
    ): List<FeedItem> = items.filter { !isNsfw(it, knownNsfwSubreddits) }

    /** Max NSFW Reddit items allowed among [redditCount] Reddit videos. */
    fun capFor(redditCount: Int): Int {
        if (redditCount <= 0) return 0
        return floor(redditCount * MAX_REDDIT_NSFW_RATIO).toInt().coerceAtLeast(0)
    }

    /**
     * OFF: NSFW stays fetchable but bounded. At most [capFor] (based on the
     * Reddit-item count) NSFW items survive, and two NSFW Reddit items are
     * never kept back-to-back. Non-Reddit items always pass unchanged.
     */
    fun applyRatioCap(items: List<FeedItem>): List<FeedItem> {
        if (items.isEmpty()) return items
        val redditCount = items.count { it.source.equals("REDDIT", ignoreCase = true) }
        if (redditCount == 0) return items
        val allowed = capFor(redditCount)
        val kept = ArrayList<FeedItem>(items.size)
        var used = 0
        var lastKeptNsfw = false
        for (item in items) {
            if (!item.source.equals("REDDIT", ignoreCase = true)) {
                kept += item
                lastKeptNsfw = false
                continue
            }
            val nsfw = isNsfw(item)
            if (!nsfw) {
                kept += item
                lastKeptNsfw = false
            } else if (used < allowed && !lastKeptNsfw) {
                kept += item
                used++
                lastKeptNsfw = true
            }
            // else: over the ratio cap or adjacent to another NSFW item.
        }
        return kept
    }

    /**
     * Combined toggle-aware filter for one Reddit-only batch (preserves order):
     *  - [hideRedditNsfw] true  -> drop every NSFW Reddit item
     *  - [hideRedditNsfw] false -> enforce ratio cap + no back-to-back
     */
    fun filterRedditBatch(items: List<FeedItem>, hideRedditNsfw: Boolean): List<FeedItem> =
        if (hideRedditNsfw) filterSfwOnly(items) else applyRatioCap(items)
}
