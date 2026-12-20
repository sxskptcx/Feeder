package com.example.feeder.feed

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.util.Locale

/**
 * C5 - the TikTok `player/v1` embed fallback (research section 21.4).
 *
 * When TikWM and the TikTok video-page parser both fail to resolve a page,
 * the official embed player is the last resort: no API key, no signing, no login. The
 * player runs inside an iframe in a locally hosted wrapper page that forwards
 * `window.postMessage` events to Kotlin through a JS bridge.
 *
 * Everything here is pure JVM: post-id parsing, the wrapper HTML, the
 * host->player JS call and defensive event parsing (the exact payload shape
 * is undocumented, so unknown fields are ignored and hostile numbers are
 * repaired). This fallback affects PLAYBACK only - it is never a discovery,
 * freshness or polling signal, and the position it reports is wired to the
 * scrub bar only (never to the eat log or the curation score).
 */
object TikTokEmbedPolicy {

    /** Hard bound for one bridge message. */
    const val MAX_EVENT_CHARS: Int = 8_000

    /** Hard bound for a reported media position (7 days). */
    private const val MAX_MS: Long = 7L * 24 * 3600 * 1000

    private val postIdRegex = Regex("""/video/(\d{15,22})""")

    /** The numeric post id of a TikTok video URL, or null (mirrors included). */
    fun postId(pageUrl: String): String? {
        if (!pageUrl.contains("tiktok.com", ignoreCase = true)) return null
        return postIdRegex.find(pageUrl)?.groupValues?.get(1)
    }

    /** The official embed player URL, or "" when the id is not plausible. */
    fun playerUrl(postId: String): String {
        val safe = postId.filter { it.isDigit() }.take(22)
        if (safe.length < 15) return ""
        return "https://www.tiktok.com/player/v1/$safe" +
            "?autoplay=1&controls=0&rel=0&music_info=0&description=0&lang=en-US"
    }

    /**
     * The classic single-video embed (`/embed/v2/<id>`) - the surface
     * `embed.js` really creates. Its message protocol is undocumented, so it is
     * only the second surface: if it loads but sends nothing, the page plays
     * with the eat gesture and no scrub bar instead of being quarantined.
     */
    fun embedV2Url(postId: String): String {
        val safe = postId.filter { it.isDigit() }.take(22)
        if (safe.length < 15) return ""
        return "https://www.tiktok.com/embed/v2/$safe"
    }

    /**
     * The relay injected into the player document itself. The player is loaded
     * as the TOP-LEVEL document (not inside a localhost iframe - the foreign
     * origin shape is the top suspect for the 403), so window.parent is
     * window and its postMessage reaches this listener directly.
     */
    fun relayJs(): String = """
        (function () {
          if (window.__feederRelay) return;
          window.__feederRelay = true;
          window.addEventListener('message', function (e) {
            var d = e.data;
            if (!d || !d['x-tiktok-player']) return;
            FeederNative.onEvent(typeof d === 'string' ? d : JSON.stringify(d));
          });
          window.feederSend = function (type, value) {
            window.postMessage({type: type, value: value, 'x-tiktok-player': true}, '*');
          };
        })();
    """.trimIndent()

    /**
     * The JS that sends one command into the player. [type] is whitelisted to
     * letters and [seconds] is clamped, so a hostile caller cannot inject JS.
     */
    fun sendJs(type: String, seconds: Double? = null): String {
        val safeType = type.filter { it.isLetter() }.take(20)
        if (safeType.isEmpty()) return ""
        val value = if (seconds == null) {
            "null"
        } else {
            val clamped = if (!seconds.isFinite()) 0.0 else seconds.coerceIn(0.0, 7.0 * 24 * 3600)
            String.format(Locale.US, "%.3f", clamped)
        }
        return "window.feederSend && window.feederSend(\"$safeType\", $value);"
    }

    /** One parsed bridge message; only the fields the UI needs. */
    data class EmbedEvent(
        val type: String,
        val state: Int = -1,
        val positionMs: Long = 0,
        val durationMs: Long = 0,
        val errorCode: Int = 0,
    )

    /**
     * Parses one `FeederNative.onEvent` payload. Returns null for anything that
     * is not a TikTok player message. Times are assumed to be SECONDS (the
     * documented player convention); they are clamped and converted to ms.
     */
    fun parseEvent(raw: String): EmbedEvent? {
        if (raw.isBlank() || raw.length > MAX_EVENT_CHARS) return null
        val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: return null
        val isPlayer = (obj["x-tiktok-player"] as? JsonPrimitive)?.booleanOrNull == true
        if (!isPlayer) return null
        val type = (obj["type"] as? JsonPrimitive)?.content?.trim()?.take(40)
        if (type.isNullOrEmpty()) return null
        val value = obj["value"]
        val state = (value as? JsonPrimitive)?.intOrNull ?: -1
        var position = 0.0
        var duration = 0.0
        if (value is JsonObject) {
            position = firstNumber(value, "currentTime", "current_time", "time", "position")
            duration = firstNumber(value, "duration", "totalTime", "total_time")
        } else if (value is JsonPrimitive && type.contains("time", ignoreCase = true)) {
            position = value.doubleOrNull ?: 0.0
        }
        if (!position.isFinite() || position < 0) position = 0.0
        if (!duration.isFinite() || duration < 0) duration = 0.0
        val errorCode = if (type.contains("error", ignoreCase = true)) {
            val fromObject = (value as? JsonObject)?.let { firstNumber(it, "errorCode") } ?: 0.0
            val fromValue = (value as? JsonPrimitive)?.intOrNull?.toDouble() ?: 0.0
            (if (fromObject > 0) fromObject else fromValue).toInt().coerceIn(0, 99_999)
        } else {
            0
        }
        return EmbedEvent(
            type = type,
            state = state,
            positionMs = (position * 1000).toLong().coerceIn(0, MAX_MS),
            durationMs = (duration * 1000).toLong().coerceIn(0, MAX_MS),
            errorCode = errorCode,
        )
    }

    private fun firstNumber(obj: JsonObject, vararg keys: String): Double {
        for (key in keys) {
            val n = (obj[key] as? JsonPrimitive)?.doubleOrNull
            if (n != null && n.isFinite()) return n
        }
        return 0.0
    }
}
