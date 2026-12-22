package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Pure time-window helpers shared by discovery fetchers, the worker and tests.
 */
object TimeWindowPolicy {

    private val RELATIVE_REGEX = Regex(
        """(?i)(\d+)\s*(seconds?|secs?|minutes?|mins?|hours?|hrs?|days?|weeks?|months?|years?|yrs?|mos?|s|m|h|d|w|y)(?![a-z])""",
    )

    /** Parses "3 hours ago" / "2 days ago" / "4 months ago" / "2w ago". */
    fun parseRelativeAgeMs(raw: String, nowMs: Long): Long? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val match = RELATIVE_REGEX.find(text) ?: return null
        val amount = match.groupValues[1].toLongOrNull() ?: return null
        val unit = match.groupValues[2].lowercase()
        val secondsPer = when (unit) {
            "s", "sec", "secs", "second", "seconds" -> 1L
            "m", "min", "mins", "minute", "minutes" -> 60L
            "h", "hr", "hrs", "hour", "hours" -> 3_600L
            "d", "day", "days" -> 86_400L
            "w", "week", "weeks" -> 7L * 86_400L
            "mo", "mos", "month", "months" -> 30L * 86_400L
            "y", "yr", "yrs", "year", "years" -> 365L * 86_400L
            else -> return null
        }
        return (nowMs - amount * secondsPer * 1000L).coerceAtLeast(0L)
    }

    /** Parses RFC/ISO-8601 timestamps commonly found in YouTube RSS / JSON. */
    fun parseIso8601Ms(raw: String): Long? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd HH:mm:ss",
            "EEE MMM dd HH:mm:ss Z yyyy",
        )
        for (pattern in patterns) {
            try {
                val format = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                    isLenient = true
                }
                val date = format.parse(text)
                if (date != null) return date.time
            } catch (_: Exception) {
                // try next pattern
            }
        }
        return null
    }

    fun epochSecondsToMs(raw: Any?): Long {
        val value = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.toDoubleOrNull()
            is kotlinx.serialization.json.JsonPrimitive -> raw.content.toDoubleOrNull()
            else -> null
        } ?: return 0L
        if (!value.isFinite() || value <= 0.0) return 0L
        // Accept either seconds (10 digits) or milliseconds (13 digits).
        return if (value > 10_000_000_000.0) value.toLong() else (value * 1000.0).toLong()
    }

    fun isOlderThan(item: FeedItem, cutoffEpochMs: Long): Boolean =
        cutoffEpochMs > 0L && item.publishedAt > 0L && item.publishedAt < cutoffEpochMs

    data class FilterResult(
        val kept: List<FeedItem>,
        val droppedOlder: Int,
        val unknownAge: Int,
    )

    /**
     * Client-side hard enforcement of a [cutoffEpochMs]. Items with a known
     * timestamp older than the cutoff are always dropped; genuinely
     * unknown-age items are kept and counted so we can log/report the gap
     * honestly instead of pretending every platform exposes upload dates.
     */
    fun filterByCutoff(items: List<FeedItem>, cutoffEpochMs: Long): FilterResult {
        if (cutoffEpochMs <= 0L) {
            return FilterResult(items, 0, items.count { it.publishedAt <= 0L })
        }
        val kept = ArrayList<FeedItem>(items.size)
        var dropped = 0
        var unknown = 0
        for (item in items) {
            when {
                item.publishedAt <= 0L -> {
                    unknown++
                    kept += item
                }
                item.publishedAt < cutoffEpochMs -> dropped++
                else -> kept += item
            }
        }
        return FilterResult(kept, dropped, unknown)
    }
}
