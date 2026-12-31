package com.example.feeder.feed

import com.example.feeder.storage.FeedItem
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToLong

/**
 * Pure helpers for the video metadata shown under the title: compact view/like
 * counts, safe description cleaning, and merging freshly resolved extractor
 * metadata into a discovery candidate. Kept Android-free for JVM tests.
 */
object VideoMetadata {

    private val TAB_FORMFEED = Regex("[\\t\\u000B\\u000C]+")
    private val SPACES_AROUND_NEWLINE = Regex(" *\\n *")
    private val MANY_NEWLINES = Regex("\\n{3,}")

    /** Longest description kept in memory/storage (UI can still expand it). */
    const val MAX_DESCRIPTION_CHARS = 4_000

    /**
     * Normalizes extractor text for display: unifies line endings, strips
     * control characters, collapses runs of blank lines and bounds the length.
     * Returns an empty string for blank input so the UI can hide the section.
     */
    fun cleanDescription(raw: String, maxChars: Int = MAX_DESCRIPTION_CHARS): String {
        if (raw.isBlank()) return ""
        var text = raw
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .filter { it == '\n' || (it.code >= 0x20 && it.code != 0x7F) }
        text = text.replace(TAB_FORMFEED, " ")
        text = text.replace(SPACES_AROUND_NEWLINE, "\n")
        text = text.replace(MANY_NEWLINES, "\n\n")
        text = text.trim()
        // Archived posts often keep a "[deleted]" selftext even when the post
        // itself is still playable; never show that as a description.
        if (text.equals("[deleted]", ignoreCase = true) ||
            text.equals("[removed]", ignoreCase = true)
        ) {
            return ""
        }
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        val cut = text.substring(0, maxChars)
        // Prefer a word boundary, but never return almost nothing for text
        // without spaces (e.g. CJK or a single very long token).
        val lastSpace = cut.lastIndexOf(' ')
        val safe = if (lastSpace > maxChars / 2) cut.substring(0, lastSpace) else cut
        return safe.trimEnd() + "…"
    }

    /**
     * Compact human count: 999, 1.2K, 34K, 5.6M, 1.1B. Zero/negative values are
     * "unknown" and render as an empty string so the UI can omit them.
     */
    fun compactCount(value: Long): String {
        if (value <= 0L) return ""
        val units = listOf("", "K", "M", "B")
        var scaled = value.toDouble()
        var unit = 0
        // Rounding at one decimal can turn 999_950 into 1000.0K; promote it to
        // the next unit instead of printing "1000K".
        while (scaled >= 999.95 && unit < units.lastIndex) {
            scaled /= 1_000.0
            unit++
        }
        val rounded = (scaled * 10.0).roundToLong() / 10.0
        val number = if (rounded % 1.0 == 0.0) {
            rounded.toLong().toString()
        } else {
            String.format(Locale.US, "%.1f", rounded)
        }
        return number + units[unit]
    }

    private val SUBREDDIT_URL_REGEX = Regex("""/r/([A-Za-z0-9_]{2,21})""", RegexOption.IGNORE_CASE)
    private val UNKNOWN_SUBREDDITS = setOf(
        "all", "popular", "unknown", "deleted", "frontpage", "rand", "random",
    )

    /**
     * Formatted subreddit line for Reddit videos only ("r/videos"), placed
     * directly under the creator/duration line. Returns "" for non-Reddit rows
     * or when the URL has no known subreddit so the UI omits the line cleanly.
     */
    fun redditSubredditLine(source: String, pageUrl: String): String {
        if (!source.trim().equals("REDDIT", ignoreCase = true)) return ""
        val name = SUBREDDIT_URL_REGEX.find(pageUrl)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
            .orEmpty()
        if (name.isEmpty()) return ""
        if (name.lowercase() in UNKNOWN_SUBREDDITS) return ""
        return "r/$name"
    }

    /** Bottom discovery query line; "" when the query is blank so UI omits it. */
    fun discoveryQueryLine(query: String): String {
        val clean = com.example.feeder.graph.EntityTextPolicy.collapseWhitespace(query).trim()
        if (clean.isEmpty()) return ""
        return "🔍 $clean"
    }

    /** Creator + duration line used in both folded overlay and unfolded InfoPanel. */
    fun creatorDurationLine(creator: String, durationSec: Int): String {
        val cleanCreator = creator.trim()
        val duration = if (durationSec > 0) {
            val h = durationSec / 3600
            val m = (durationSec % 3600) / 60
            val s = durationSec % 60
            if (h > 0) {
                String.format(Locale.US, "%d:%02d:%02d", h, m, s)
            } else {
                String.format(Locale.US, "%d:%02d", m, s)
            }
        } else {
            "--:--"
        }
        return if (cleanCreator.isEmpty()) duration else "$cleanCreator · $duration"
    }

    private const val STATS_SEPARATOR = "  ·  "
    private const val MAX_PLAUSIBLE_EPOCH_MS = 253_402_300_799_000L // 9999-12-31T23:59:59Z

    /**
     * Compact release date from an epoch timestamp: accepts Unix seconds
     * (< 1e12, normalized to milliseconds) or epoch milliseconds; returns null
     * for <= 0 or invalid/out-of-range timestamps so callers omit the segment
     * cleanly (never fabricates 1970 / "Unknown" / today's date).
     */
    fun formatReleaseDate(publishedAtMs: Long): String? {
        if (publishedAtMs <= 0L) return null
        val millis = if (publishedAtMs < 1_000_000_000_000L) {
            if (publishedAtMs > Long.MAX_VALUE / 1000L) return null
            publishedAtMs * 1000L
        } else {
            publishedAtMs
        }
        if (millis <= 0L || millis > MAX_PLAUSIBLE_EPOCH_MS) return null
        return try {
            val format = SimpleDateFormat("MMM d, yyyy", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            format.format(Date(millis))
        } catch (_: Exception) {
            null
        }
    }

    /**
     * One seamless stats line for every platform:
     * "1.2M views  ·  34K likes  ·  Dec 18, 2026". Missing counts/date are
     * omitted with zero stray separators; returns "" when nothing is known.
     */
    fun statsText(
        viewCount: Long,
        likeCount: Long,
        publishedAtMs: Long = 0L,
    ): String {
        val parts = buildList {
            if (viewCount > 0) {
                add("${compactCount(viewCount)} ${if (viewCount == 1L) "view" else "views"}")
            }
            if (likeCount > 0) {
                add("${compactCount(likeCount)} ${if (likeCount == 1L) "like" else "likes"}")
            }
            formatReleaseDate(publishedAtMs)?.let { add(it) }
        }
        return parts.joinToString(STATS_SEPARATOR)
    }

    /**
     * Merges resolved stream metadata over a discovery candidate.
     *
     * Counts from the extractor win as a pair whenever it reports at least one
     * of them: an extractor that knows likes but reports no views means views
     * are genuinely unavailable there (0), not that an older, differently
     * labelled discovery number should be kept. This also repairs legacy rows
     * that stored Reddit score / X likes in the view field. Text falls back to
     * discovery when the extractor has nothing better.
     */
    fun merge(candidate: FeedItem, stream: ResolvedStream): FeedItem {
        val streamTitle = stream.title.takeIf { it.isNotBlank() && it != "(untitled)" }
        val streamCreator = stream.creator.takeIf {
            it.isNotBlank() && it != "Unknown" && it != "Unknown creator"
        }
        val streamHasCounts = stream.viewCount > 0 || stream.likeCount > 0
        val streamDescription = stream.description.trim()
        // Never let a thin resolver stub ("nsfw" from an embed-only resolve)
        // overwrite rich discovery metadata (e.g. Shreddit selftext).
        val description = when {
            candidate.description.isNotBlank() &&
                (streamDescription.isBlank() ||
                    streamDescription.equals("nsfw", ignoreCase = true)) ->
                candidate.description
            streamDescription.isNotEmpty() -> streamDescription
            else -> candidate.description
        }
        val categories = (stream.categories + candidate.categories)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals("nsfw", ignoreCase = true) }
            .distinctBy { it.lowercase() }
        return candidate.copy(
            title = streamTitle ?: candidate.title,
            creator = streamCreator ?: candidate.creator,
            durationSec = stream.durationSec.takeIf { it > 0 } ?: candidate.durationSec,
            viewCount = (if (streamHasCounts) stream.viewCount else candidate.viewCount)
                .coerceAtLeast(0),
            likeCount = (if (streamHasCounts) stream.likeCount else candidate.likeCount)
                .coerceAtLeast(0),
            description = description,
            categories = categories,
            // The resolver declares the video's own language (audio/spoken),
            // which beats title guessing at pick time. Bounded, never a signal.
            videoLanguage = stream.language.take(16),
            publishedAt = stream.publishedAt.takeIf { it > 0L } ?: candidate.publishedAt,
            isNsfw = candidate.isNsfw || stream.isNsfw,
            isAiGenerated = candidate.isAiGenerated || stream.isAiGenerated,
        )
    }
}
