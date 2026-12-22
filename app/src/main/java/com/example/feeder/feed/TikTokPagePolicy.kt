package com.example.feeder.feed

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/**
 * C5 - the TikTok video-page tier.
 *
 * When TikWM cannot resolve a TikTok page, the page itself still carries the
 * video: its hydration JSON contains `itemStruct` with the title, author,
 * stats and a signed CDN `playAddr`. Parsing it here (pure JVM) gives the
 * resolver one more preflight-validated candidate - no WebView, no login.
 *
 * The CDN URL is short-lived by design, so it is only ever used just-in-time
 * at playback and never stored.
 */
object TikTokPagePolicy {

    /** One video page as the resolver needs it. */
    data class PageVideo(
        val playUrl: String,
        val title: String = "",
        val creator: String = "",
        val durationSec: Int = 0,
        val viewCount: Long = 0,
        val likeCount: Long = 0,
        val description: String = "",
        val language: String = "",
        val region: String = "",
        val publishedAt: Long = 0L,
        val isAiGenerated: Boolean = false,
    )

    /** Input/scan bounds: a page is ~300 KB and itemStruct a few KB. */
    const val MAX_HTML_CHARS: Int = 2_000_000
    const val MAX_ITEM_CHARS: Int = 400_000

    /**
     * Parses the first `itemStruct` object and reads video.playAddr
     * (downloadAddr as the backup). Returns null when there is no usable URL.
     */
    fun parseVideoPage(html: String): PageVideo? {
        val item = itemStructJson(html) ?: return null
        val obj = runCatching { Json.parseToJsonElement(item) as? JsonObject }.getOrNull()
            ?: return null
        val video = obj["video"] as? JsonObject ?: return null
        val play = string(video, "playAddr").ifBlank { string(video, "downloadAddr") }
        if (!play.startsWith("http", ignoreCase = true)) return null
        val author = obj["author"] as? JsonObject
        val stats = obj["stats"] as? JsonObject
        val desc = string(obj, "desc")
        val rawCreate = number(obj, "createTime").takeIf { it > 0.0 }
            ?: number(obj, "create_time").takeIf { it > 0.0 }
            ?: 0.0
        val publishedAt = when {
            rawCreate <= 0.0 -> 0L
            rawCreate > 10_000_000_000.0 -> rawCreate.toLong()
            else -> (rawCreate * 1000.0).toLong()
        }
        val aiGenerated = (obj["aigcInfo"] is JsonObject) ||
            string(obj, "isAigc").equals("true", ignoreCase = true) ||
            string(obj, "aigc").equals("true", ignoreCase = true) ||
            string(obj, "isAiGenerated").equals("true", ignoreCase = true) ||
            string(obj, "aiGenerated").equals("true", ignoreCase = true)
        return PageVideo(
            playUrl = play,
            title = desc.lineSequence().firstOrNull().orEmpty().trim(),
            creator = string(author, "nickname").ifBlank { string(author, "uniqueId") },
            durationSec = number(video, "duration").coerceIn(0.0, 24.0 * 3600).toInt(),
            viewCount = number(stats, "playCount").coerceAtLeast(0.0).toLong(),
            likeCount = number(stats, "diggCount").coerceAtLeast(0.0).toLong(),
            description = desc,
            language = string(obj, "textLanguage"),
            region = string(obj, "locationCreated"),
            publishedAt = publishedAt,
            isAiGenerated = aiGenerated,
        )
    }

    /**
     * The first balanced `"itemStruct":{...}` object as raw JSON, or null.
     * String-aware brace counting: a `}` inside a caption cannot end it early.
     */
    fun itemStructJson(html: String): String? {
        if (html.length > MAX_HTML_CHARS) return null
        val marker = Regex("\"itemStruct\"\\s*:\\s*\\{").find(html) ?: return null
        val start = marker.range.last // the opening brace
        var depth = 0
        var inString = false
        var escaped = false
        val end = minOf(html.length, start + MAX_ITEM_CHARS)
        var i = start
        while (i < end) {
            val c = html[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return html.substring(start, i + 1)
                    }
                }
            }
            i++
        }
        return null
    }

    private fun string(obj: JsonObject?, key: String): String =
        ((obj?.get(key)) as? JsonPrimitive)?.contentOrNull.orEmpty().trim()

    private fun number(obj: JsonObject?, key: String): Double =
        ((obj?.get(key)) as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() } ?: 0.0
}
