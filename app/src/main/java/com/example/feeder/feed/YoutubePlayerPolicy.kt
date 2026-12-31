package com.example.feeder.feed

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException

/**
 * Bounded, keyless YouTube player-response parsing.
 *
 * The iOS player endpoint returns direct H.264/AAC URLs without a player-JS
 * challenge. Prefer a progressive MP4 when present; otherwise pair the best
 * 720p-class H.264 video with AAC audio for ExoPlayer's MergingMediaSource.
 */
internal object YoutubePlayerPolicy {

    data class ParsedPlayer(
        val videoUrl: String,
        val audioUrl: String?,
        val title: String,
        val creator: String,
        val durationSec: Int,
        val viewCount: Long,
        val description: String,
        val language: String,
        val publishedAtIso: String,
    )

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(body: String): ParsedPlayer {
        val root = try {
            json.parseToJsonElement(body).obj()
        } catch (error: Exception) {
            throw IOException("YouTube player returned invalid JSON", error)
        } ?: throw IOException("YouTube player returned a non-object JSON response")
        val playability = root["playabilityStatus"].obj()
        val status = playability.str("status")
        if (!status.equals("OK", ignoreCase = true)) {
            val reason = playability.str("reason").ifBlank { status.ifBlank { "unknown" } }
            throw IOException("YouTube player is not playable: $reason")
        }
        val streaming = root["streamingData"].obj()
            ?: throw IOException("YouTube player returned no streaming data")
        val progressive = selectProgressive(streaming["formats"].arr())
        val video: JsonObject?
        val audio: JsonObject?
        if (progressive != null) {
            video = progressive
            audio = null
        } else {
            video = selectVideo(streaming["adaptiveFormats"].arr())
            audio = selectAudio(streaming["adaptiveFormats"].arr())
        }
        val selectedVideo = video ?: throw IOException("YouTube player returned no direct H.264 stream")
        if (progressive == null && audio == null) {
            throw IOException("YouTube player returned no direct AAC audio stream")
        }
        val videoUrl = selectedVideo.str("url")
        val audioUrl = audio.str("url")
        if (!StreamValidation.isSafeHttpUrl(videoUrl) ||
            (progressive == null && !StreamValidation.isSafeHttpUrl(audioUrl))
        ) {
            throw IOException("YouTube player returned an invalid media URL")
        }

        val details = root["videoDetails"].obj()
        val microformat = root["microformat"].obj()?.get("playerMicroformatRenderer").obj()
        return ParsedPlayer(
            videoUrl = videoUrl,
            audioUrl = audioUrl.takeIf { progressive == null && it.isNotEmpty() },
            title = details.str("title").ifBlank { "(untitled)" },
            creator = details.str("author").ifBlank { "YouTube" },
            durationSec = details.str("lengthSeconds").toIntOrNull()?.coerceAtLeast(0) ?: 0,
            viewCount = details.str("viewCount").toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
            description = details.str("shortDescription"),
            language = details.str("audioLanguage"),
            publishedAtIso = microformat.str("publishDate").ifBlank {
                microformat.str("uploadDate")
            },
        )
    }

    private fun selectProgressive(formats: JsonArray?): JsonObject? {
        var best: JsonObject? = null
        var bestArea = -1L
        formats.forEachObject { format ->
            val mime = format.str("mimeType").lowercase()
            val url = format.str("url")
            if (!mime.startsWith("video/mp4") || !mime.contains("avc1") || url.isBlank()) {
                return@forEachObject
            }
            val width = format.int("width")
            val height = format.int("height")
            if (width <= 0 || height <= 0 || width > MAX_WIDTH || height > MAX_HEIGHT) {
                return@forEachObject
            }
            val area = width.toLong() * height
            if (area > bestArea) {
                best = format
                bestArea = area
            }
        }
        return best
    }

    private fun selectVideo(formats: JsonArray?): JsonObject? {
        var best: JsonObject? = null
        var bestArea = -1L
        var bestBitrate = -1L
        formats.forEachObject { format ->
            val mime = format.str("mimeType").lowercase()
            if (!mime.startsWith("video/mp4") || !mime.contains("avc1") || format.str("url").isBlank()) {
                return@forEachObject
            }
            val width = format.int("width")
            val height = format.int("height")
            if (width <= 0 || height <= 0 || width > MAX_WIDTH || height > MAX_HEIGHT) {
                return@forEachObject
            }
            val area = width.toLong() * height
            val bitrate = format.long("bitrate")
            if (area > bestArea || (area == bestArea && bitrate > bestBitrate)) {
                best = format
                bestArea = area
                bestBitrate = bitrate
            }
        }
        return best
    }

    private fun selectAudio(formats: JsonArray?): JsonObject? {
        var best: JsonObject? = null
        var bestBitrate = -1L
        formats.forEachObject { format ->
            val mime = format.str("mimeType").lowercase()
            if (!mime.startsWith("audio/mp4") || !mime.contains("mp4a") || format.str("url").isBlank()) {
                return@forEachObject
            }
            val bitrate = format.long("bitrate")
            if (bitrate > bestBitrate) {
                best = format
                bestBitrate = bitrate
            }
        }
        return best
    }

    private fun JsonElement?.obj(): JsonObject? = this as? JsonObject
    private fun JsonElement?.arr(): JsonArray? = this as? JsonArray
    private fun JsonObject?.str(key: String): String =
        this?.get(key)?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    private fun JsonObject.int(key: String): Int = str(key).toIntOrNull() ?: 0
    private fun JsonObject.long(key: String): Long = str(key).toLongOrNull() ?: 0L

    private inline fun JsonArray?.forEachObject(block: (JsonObject) -> Unit) {
        if (this == null) return
        for (element in this) {
            (element as? JsonObject)?.let(block)
        }
    }

    private const val MAX_WIDTH = 1280
    private const val MAX_HEIGHT = 1280

    const val IOS_CLIENT_VERSION = "20.10.4"
    const val IOS_USER_AGENT =
        "com.google.ios.youtube/$IOS_CLIENT_VERSION (iPhone16,2; U; CPU iOS 18.3.2 like Mac OS X;)"
}
