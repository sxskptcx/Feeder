package com.example.feeder.feed

import com.example.feeder.language.LanguagePolicy
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.decodeFromString

/** Bounded deterministic metadata extracted from a yt-dlp `--dump-json` line. */
data class YoutubeDlMetadata(
    val creatorSubscribers: Long = 0L,
    val chapters: List<String> = emptyList(),
    val language: String = "",
    val captionUrl: String = "",
    val captionLanguage: String = "",
    val captionSource: String = "",
)

/**
 * Pure parser for the extra free metadata already present in yt-dlp's JSON:
 * `channel_follower_count`, meaningful `chapters`, spoken/caption language
 * (including `-orig` auto-caption keys when top-level `language` is null), and
 * a json3 caption track selection (uploaded subtitles first, then automatic
 * captions). No network here; [CaptionSnippetPolicy] performs the tiny bounded
 * caption fetch with soft-fail.
 */
object YoutubeDlMetadataParser {

    const val MAX_CHAPTERS: Int = 8
    const val MAX_CHAPTER_CHARS: Int = 80
    const val MAX_TRANSCRIPT_CHARS: Int = 500
    const val CAPTION_TIMEOUT_MS: Int = 1_500

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    @Serializable
    private data class RawYoutubeDl(
        val channel_follower_count: Long? = null,
        val language: String? = null,
        val chapters: List<RawChapter> = emptyList(),
        val subtitles: Map<String, List<RawTrack>> = emptyMap(),
        val automatic_captions: Map<String, List<RawTrack>> = emptyMap(),
        val requested_formats: List<RawFormat> = emptyList(),
        val formats: List<RawFormat> = emptyList(),
    )

    @Serializable
    private data class RawChapter(val title: String = "")

    @Serializable
    private data class RawTrack(val ext: String = "", val url: String = "")

    @Serializable
    private data class RawFormat(val acodec: String? = null, val language: String? = null)

    private val GENERIC_CHAPTER_TITLES: Set<String> = setOf(
        "intro", "introduction", "outro", "outroduction", "conclusion", "ending",
        "end", "sponsor", "sponsors", "sponsored", "sponsor segment", "ad",
        "advertisement", "credits", "end credits", "end screen", "thanks for watching",
        "thank you for watching", "subscribe", "like and subscribe", "announcement",
        "channel intro", "video intro", "music intro", "outro music", "closing",
        "closing thoughts", "final thoughts", "wrap up", "wrapping up", "summary",
    )

    private val BRACKET_TAG = Regex("\\[[^\\]]{0,60}\\]")
    private val TIMESTAMP = Regex("\\b\\d{1,2}:\\d{2}(?::\\d{2})?(?:[.,]\\d{1,3})?\\b")
    private val SPEAKER_ARROW = Regex("(?:>>+|<<+)")
    private val LEADING_SPEAKER_DASH = Regex("^(?:-|–|—|•)\\s+")
    private val MULTI_SPACE = Regex("\\s+")
    private val CHAPTER_WS = Regex("[\\r\\n\\t]+")

    private val FILLER_PREFIXES: List<Regex> = listOf(
        Regex("(?i)^(?:hey|hi|hello|yo|sup|what's up|whats up)(?: guys| everyone| everybody| friends| there)?[\\s,!.;:\\-–—]+"),
        Regex("(?i)^(?:welcome back|welcome) to (?:the|my|our) (?:channel|video|show)[\\s,!.;:\\-–—]*(?:today[,\\s]+|in this video[,\\s]+)?"),
        Regex("(?i)^(?:in )?today'?s video[\\s,!.;:\\-–—]+"),
        Regex("(?i)^in this video[\\s,!.;:\\-–—]+"),
        Regex("(?i)^(?:let'?s|let us) (?:get|dive|jump) (?:into|right into|started)[\\s,!.;:\\-–—]+"),
        Regex("(?i)^(?:please )?(?:like|subscribe|hit the bell|smash that)[^.!?]{0,100}[.!?]*\\s*"),
        Regex("(?i)^(?:thank you|thanks) for watching[^.!?]{0,100}[.!?]*\\s*"),
        Regex("(?i)^(?:before we (?:start|begin)|quick reminder)[^.!?]{0,120}[.!?]*\\s*"),
        Regex("(?i)^(?:this video is sponsored by|sponsored by)[^.!?]{0,120}[.!?]*\\s*"),
        Regex("(?i)^(?:don'?t forget to|make sure to) (?:like|subscribe)[^.!?]{0,100}[.!?]*\\s*"),
    )

    fun parse(jsonText: String): YoutubeDlMetadata {
        val raw = runCatching { json.decodeFromString<RawYoutubeDl>(jsonText) }.getOrNull()
            ?: return YoutubeDlMetadata()
        val subscribers = (raw.channel_follower_count ?: 0L).coerceAtLeast(0L)
        val chapters = parseChapters(raw)
        val language = detectLanguage(raw)
        val caption = selectCaptionTrack(raw, language)
        return YoutubeDlMetadata(
            creatorSubscribers = subscribers,
            chapters = chapters,
            language = language,
            captionUrl = caption?.url.orEmpty(),
            captionLanguage = caption?.language.orEmpty(),
            captionSource = caption?.source.orEmpty(),
        )
    }

    private fun parseChapters(raw: RawYoutubeDl): List<String> {
        val out = ArrayList<String>(MAX_CHAPTERS)
        val seen = HashSet<String>()
        for (chapter in raw.chapters) {
            val cleaned = cleanChapterTitle(chapter.title)
            if (cleaned.isEmpty()) continue
            val key = cleaned.lowercase(Locale.ROOT)
            if (!seen.add(key)) continue
            out += cleaned
            if (out.size >= MAX_CHAPTERS) break
        }
        return out
    }

    fun cleanChapterTitle(raw: String): String {
        var title = raw
            .replace('\u00A0', ' ')
            .replace(CHAPTER_WS, " ")
            .replace(MULTI_SPACE, " ")
            .trim()
            .trim('-', '–', '—', '|', ':', '.', ',', ' ')
        if (title.length < 2) return ""
        title = title.take(MAX_CHAPTER_CHARS).trimEnd()
        val lower = title.lowercase(Locale.ROOT)
        if (lower in GENERIC_CHAPTER_TITLES) return ""
        if (lower.startsWith("sponsor") && lower.length <= 24) return ""
        if (lower.startsWith("thanks for watching")) return ""
        if (lower.startsWith("like and subscribe")) return ""
        if (lower.all { !it.isLetter() }) return ""
        return title
    }

    // ------------------------------------------------------------------
    // Language + caption track selection
    // ------------------------------------------------------------------

    private fun detectLanguage(raw: RawYoutubeDl): String {
        val top = LanguagePolicy.normalizeCode(raw.language.orEmpty())
        if (top.isNotEmpty()) return top
        val subtitleKeys = raw.subtitles.keys.toList()
        if (subtitleKeys.isNotEmpty()) {
            val preferred = subtitleKeys.firstOrNull { !it.endsWith("-orig", ignoreCase = true) }
                ?: subtitleKeys.first()
            val code = LanguagePolicy.normalizeCode(preferred.removeSuffix("-orig"))
            if (code.isNotEmpty()) return code
        }
        return detectLanguageFromFormats(raw)
            .ifEmpty { detectLanguageFromAutoCaptions(raw) }
    }

    private fun detectLanguageFromFormats(raw: RawYoutubeDl): String {
        for (array in listOf(raw.requested_formats, raw.formats)) {
            for (fmt in array) {
                if (fmt.acodec == "none") continue
                val code = LanguagePolicy.normalizeCode(fmt.language.orEmpty())
                if (code.isNotEmpty()) return code
            }
        }
        return ""
    }

    private fun detectLanguageFromAutoCaptions(raw: RawYoutubeDl): String {
        val keys = raw.automatic_captions.keys.toList()
        keys.firstOrNull { it.endsWith("-orig", ignoreCase = true) }?.let { key ->
            val code = LanguagePolicy.normalizeCode(key.removeSuffix("-orig"))
            if (code.isNotEmpty()) return code
        }
        for (key in keys) {
            val tracks = raw.automatic_captions[key].orEmpty()
            val firstUrl = tracks.firstOrNull()?.url.orEmpty()
            if (firstUrl.isNotBlank() && !firstUrl.contains("tlang=", ignoreCase = true)) {
                val code = LanguagePolicy.normalizeCode(key)
                if (code.isNotEmpty()) return code
            }
        }
        return LanguagePolicy.normalizeCode(keys.firstOrNull().orEmpty())
    }

    data class CaptionSelection(
        val url: String,
        val language: String,
        val source: String,
    )

    private fun selectCaptionTrack(raw: RawYoutubeDl, language: String): CaptionSelection? {
        val lang = LanguagePolicy.normalizeCode(language)
        if (raw.subtitles.isNotEmpty()) {
            chooseTrack(raw.subtitles, lang, preferOrig = false)?.let { return it.copy(source = "subtitles") }
        }
        if (raw.automatic_captions.isNotEmpty()) {
            chooseTrack(raw.automatic_captions, lang, preferOrig = true)?.let {
                return it.copy(source = "automatic_captions")
            }
        }
        return null
    }

    private fun chooseTrack(
        tracks: Map<String, List<RawTrack>>,
        language: String,
        preferOrig: Boolean,
    ): CaptionSelection? {
        if (tracks.isEmpty()) return null
        val keys = tracks.keys.toList()
        val ordered = ArrayList<String>(keys.size)
        fun addKey(key: String?) {
            if (key != null && key in tracks && key !in ordered) ordered += key
        }
        if (language.isNotEmpty()) {
            if (preferOrig) addKey("$language-orig")
            addKey(language)
            addKey("$language-orig")
            keys.firstOrNull {
                LanguagePolicy.normalizeCode(it.removeSuffix("-orig")) == language
            }?.let(::addKey)
        }
        if (preferOrig) {
            keys.firstOrNull { it.endsWith("-orig", ignoreCase = true) }?.let(::addKey)
        }
        addKey("en-orig")
        addKey("en")
        keys.firstOrNull { key ->
            val firstUrl = tracks[key].orEmpty().firstOrNull()?.url.orEmpty()
            firstUrl.isNotBlank() && !firstUrl.contains("tlang=", ignoreCase = true)
        }?.let(::addKey)
        keys.forEach(::addKey)

        for (key in ordered) {
            val entries = tracks[key].orEmpty()
            val selected = pickJson3Url(entries) ?: continue
            return CaptionSelection(
                url = selected,
                language = LanguagePolicy.normalizeCode(key.removeSuffix("-orig"))
                    .ifEmpty { key.removeSuffix("-orig") },
                source = "",
            )
        }
        return null
    }

    private fun pickJson3Url(entries: List<RawTrack>): String? {
        var firstUrl = ""
        for (track in entries) {
            val url = track.url.trim()
            if (url.isBlank()) continue
            val ext = track.ext.lowercase(Locale.ROOT)
            if (ext == "json3") return url
            if (firstUrl.isEmpty()) firstUrl = url
        }
        return if (firstUrl.isBlank()) null else toJson3Url(firstUrl)
    }

    fun toJson3Url(url: String): String {
        if (url.contains("fmt=", ignoreCase = true)) {
            return Regex("(?i)([?&])fmt=[^&]*").replace(url) { match ->
                "${match.groupValues[1]}fmt=json3"
            }
        }
        return if (url.contains('?')) "$url&fmt=json3" else "$url?fmt=json3"
    }

    // ------------------------------------------------------------------
    // json3 caption parsing + cleaning
    // ------------------------------------------------------------------

    private fun JsonObject.str(key: String): String {
        val element = this[key]
        if (element == null || element is JsonNull) return ""
        return (element as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    }

    fun parseJson3Snippet(raw: String, maxChars: Int = MAX_TRANSCRIPT_CHARS): String {
        if (raw.isBlank() || maxChars <= 0) return ""
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return ""
        val events = root["events"] as? JsonArray ?: return ""
        val lines = ArrayList<String>()
        val seen = HashSet<String>()
        for (eventElement in events) {
            val event = eventElement as? JsonObject ?: continue
            val segs = event["segs"] as? JsonArray ?: continue
            val rawLine = buildString {
                for (segElement in segs) {
                    val seg = segElement as? JsonObject ?: continue
                    append(seg.str("utf8").replace("\\n", " "))
                }
            }
            if (rawLine.isBlank()) continue
            val cleaned = sanitizeCaptionLine(rawLine)
            if (cleaned.isEmpty()) continue
            val key = cleaned.lowercase(Locale.ROOT)
            if (key in seen) continue
            if (lines.isNotEmpty()) {
                val previous = lines.last()
                val previousKey = previous.lowercase(Locale.ROOT)
                if (key == previousKey) continue
                // Rolling captions often repeat the previous prefix in the next event.
                if (key.startsWith(previousKey) && key.length > previousKey.length) {
                    seen.remove(previousKey)
                    seen += key
                    lines[lines.lastIndex] = cleaned
                    continue
                }
                if (previousKey.startsWith(key) && previousKey.length > key.length) {
                    seen += key
                    continue
                }
            }
            seen += key
            lines += cleaned
        }
        var text = lines.joinToString(" ")
        text = sanitizeCaptionLine(text)
        text = stripFillerOpening(text)
        return boundText(text, maxChars)
    }

    fun sanitizeCaptionLine(raw: String): String {
        var text = raw
            .replace('\u00A0', ' ')
            .replace("&amp;", "&")
            .replace("&#39;", "'")
            .replace("&quot;", "\"")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
        text = BRACKET_TAG.replace(text, " ")
        text = text.replace("♪", " ").replace("♫", " ")
        text = TIMESTAMP.replace(text, " ")
        text = SPEAKER_ARROW.replace(text, " ")
        text = LEADING_SPEAKER_DASH.replace(text, " ")
        text = MULTI_SPACE.replace(text, " ").trim()
        return text
    }

    fun stripFillerOpening(raw: String): String {
        var text = raw.trim()
        var changed = true
        var iterations = 0
        while (changed && iterations < 6 && text.isNotEmpty()) {
            changed = false
            iterations++
            for (regex in FILLER_PREFIXES) {
                val replaced = regex.replaceFirst(text, "").trimStart(' ', ',', '.', ';', ':', '-', '–', '—')
                if (replaced != text) {
                    text = replaced
                    changed = true
                    break
                }
            }
        }
        return MULTI_SPACE.replace(text, " ").trim()
    }

    private fun boundText(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        val cut = text.substring(0, maxChars)
        val lastSpace = cut.lastIndexOf(' ')
        val safe = if (lastSpace >= maxChars / 2) cut.substring(0, lastSpace) else cut
        return safe.trimEnd()
    }
}

/**
 * Bounded caption download with short timeouts and soft-fail to empty. The
 * fetcher is injectable so JVM tests can simulate timeouts/malformed responses
 * without touching the network.
 */
object CaptionSnippetPolicy {
    // YouTube's json3 timedtext payloads are pretty-printed and can exceed
    // 200 KB even for a 20-minute video; keep a bounded 2 MB ceiling.
    const val MAX_RAW_CHARS: Int = 2_000_000

    fun fetch(
        url: String,
        timeoutMs: Int = YoutubeDlMetadataParser.CAPTION_TIMEOUT_MS,
        maxChars: Int = YoutubeDlMetadataParser.MAX_TRANSCRIPT_CHARS,
        fetchRaw: ((String, Int) -> String?)? = null,
    ): String {
        if (url.isBlank()) return ""
        val boundedTimeout = timeoutMs.coerceIn(100, 2_500)
        return try {
            val raw = fetchRaw?.invoke(url, boundedTimeout)
                ?: httpGet(url, boundedTimeout)
            if (raw.isNullOrBlank()) "" else YoutubeDlMetadataParser.parseJson3Snippet(raw, maxChars)
        } catch (_: Throwable) {
            ""
        }
    }

    private fun httpGet(url: String, timeoutMs: Int): String? {
        val connection = URL(url).openConnection() as? HttpURLConnection ?: return null
        connection.requestMethod = "GET"
        connection.connectTimeout = timeoutMs
        connection.readTimeout = timeoutMs
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("Accept", "application/json,text/plain,*/*")
        connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) Feeder/0.1.0")
        return try {
            val code = connection.responseCode
            if (code !in 200..299) return null
            val out = StringBuilder()
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val buffer = CharArray(4096)
                while (out.length < MAX_RAW_CHARS) {
                    val read = reader.read(buffer)
                    if (read <= 0) break
                    out.append(buffer, 0, read)
                }
            }
            out.toString()
        } catch (_: Throwable) {
            null
        } finally {
            connection.disconnect()
        }
    }
}
