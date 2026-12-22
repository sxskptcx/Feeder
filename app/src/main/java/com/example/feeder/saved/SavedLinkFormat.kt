package com.example.feeder.saved

import com.example.feeder.storage.SourcePlatform
import com.example.feeder.storage.StoredSavedLink
import java.security.MessageDigest
import java.util.Locale

/**
 * Pure, JVM-testable formatting + platform-inference rules for the Saved
 * Videos page. No Android imports so every function is unit-testable.
 */
object SavedLinkFormat {

    // ------------------------------------------------------------------
    // Platform inference (legacy rows have only a URL)
    // ------------------------------------------------------------------

    /** Infers the platform from the URL host when the stored source is blank. */
    fun inferPlatform(link: StoredSavedLink): SourcePlatform? {
        link.platform?.let { return it }
        if (link.source.isNotBlank()) {
            normalizedSourcePlatform(link.source)?.let { return it }
        }
        val url = link.pageUrl.lowercase()
        return when {
            "youtube.com" in url || "youtu.be" in url -> SourcePlatform.YOUTUBE
            "tiktok.com" in url -> SourcePlatform.TIKTOK
            "instagram.com" in url -> SourcePlatform.INSTAGRAM
            "x.com" in url || "twitter.com" in url -> SourcePlatform.X
            "reddit.com" in url || "redd.it" in url -> SourcePlatform.REDDIT
            else -> null
        }
    }

    /** Maps a stored `source` string (e.g. "YOUTUBE") to a platform enum. */
    fun normalizedSourcePlatform(source: String): SourcePlatform? =
        SourcePlatform.entries.firstOrNull { it.name.equals(source.trim(), ignoreCase = true) }

    /** Tiny platform tag shown on the miniature: YT / TT / IG / X / R. */
    fun platformTag(platform: SourcePlatform?): String = when (platform) {
        SourcePlatform.YOUTUBE -> "YT"
        SourcePlatform.TIKTOK -> "TT"
        SourcePlatform.INSTAGRAM -> "IG"
        SourcePlatform.X -> "X"
        SourcePlatform.REDDIT -> "R"
        null -> ""
    }

    // ------------------------------------------------------------------
    // Compact display formatting (never fabricate missing numbers)
    // ------------------------------------------------------------------

    /**
     * `1:24`, `12:05`, `1:02:03`; null/0 stays null so the UI can omit the
     * badge entirely (never render a fake `0:00`).
     */
    fun formatDuration(durationMs: Long?): String? {
        if (durationMs == null || durationMs <= 0L) return null
        val totalSeconds = durationMs / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%d:%02d".format(minutes, seconds)
        }
    }

    /** `42K`, `3.1M`, `1.2B`; null/unknown/non-positive stays null (omitted). */
    fun formatCompactCount(count: Long?): String? {
        if (count == null || count <= 0L) return null
        return when {
            count >= 1_000_000_000L -> trimZero(count / 1_000_000_000.0) + "B"
            count >= 1_000_000L -> trimZero(count / 1_000_000.0) + "M"
            count >= 1_000L -> trimZero(count / 1_000.0) + "K"
            else -> count.toString()
        }
    }

    private fun trimZero(value: Double): String {
        val oneDecimal = (value * 10).toLong() / 10.0
        val text = if (oneDecimal % 1.0 == 0.0) {
            oneDecimal.toLong().toString()
        } else {
            String.format(Locale.US, "%.1f", oneDecimal)
        }
        return text
    }

    /**
     * Single muted stats line: `1:24 · 42K views · 3.1K likes` including ONLY
     * the fields that are actually known. Never emits `0 views` or `0:00`.
     */
    fun statsLine(link: StoredSavedLink): String {
        val parts = ArrayList<String>()
        formatDuration(link.durationMs)?.let { parts += it }
        formatCompactCount(link.viewCount)?.let { parts += it + " views" }
        formatCompactCount(link.likeCount)?.let { parts += it + " likes" }
        return parts.joinToString(" · ")
    }

    // ------------------------------------------------------------------
    // Short display link (tap = open externally; long-press = copy)
    // ------------------------------------------------------------------

    /**
     * `youtube.com/watch?v=…`, `x.com/…/status/…`, `reddit.com/r/…`,
     * `tiktok.com/@user/video/…`, `instagram.com/reel/…`; falls back to the
     * URL host. Query characters after `v=` are kept, everything else trimmed
     * to one compact line.
     */
    fun shortDisplayLink(pageUrl: String): String {
        val noScheme = pageUrl
            .removePrefix("https://")
            .removePrefix("http://")
            .removePrefix("www.")
            .trimEnd('/')
        return noScheme.take(48)
    }

    // ------------------------------------------------------------------
    // Pinned thumbnail file naming (deterministic per URL)
    // ------------------------------------------------------------------

    /**
     * Deterministic filename for the pinned thumbnail under
     * `files/saved_thumbs/`: first 16 hex chars of the URL's SHA-256 plus a
     * `.jpg` extension. Same URL always maps to the same file, so a re-save
     * never duplicates thumbnails and a missing file is trivially re-derived.
     */
    fun thumbFileName(pageUrl: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(pageUrl.toByteArray(Charsets.UTF_8))
        val hex = buildString {
            for (byte in digest) {
                append((byte.toInt() and 0xFF).toString(16).padStart(2, '0'))
            }
        }
        return hex.take(16) + ".jpg"
    }
}
