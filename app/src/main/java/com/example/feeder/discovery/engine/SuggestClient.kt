package com.example.feeder.discovery.engine

import com.example.feeder.discovery.HttpStatusException
import com.example.feeder.discovery.httpGetString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder

/**
 * Keyless live autocomplete / dictionary client used by the dynamic query
 * engine. Both endpoints are public, zero-auth and live-probed on device.
 */
class SuggestClient(
    private val fetch: suspend (url: String, accept: String, timeoutMs: Int) -> String = { url, accept, ms ->
        httpGetString(
            url = url,
            accept = accept,
            connectTimeoutMs = ms.coerceAtLeast(500),
            readTimeoutMs = ms.coerceAtLeast(500),
            userAgent = USER_AGENT,
        )
    },
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    data class SuggestionBundle(
        val youtube: List<String> = emptyList(),
        val google: List<String> = emptyList(),
    ) {
        fun merged(limit: Int = 24): List<String> =
            (youtube + google).distinctBy { it.lowercase() }.take(limit)
    }

    /**
     * Fetches Google + YouTube suggestions separately so callers can prefer
     * video-native YouTube suggestions for common topics while proper nouns
     * still get both surfaces. Each list keeps the upstream ranking order.
     */
    suspend fun fetch(topic: String, hl: String = "en"): SuggestionBundle {
        val clean = DynamicQueryEngine.normalizeTopic(topic)
        if (clean.isEmpty()) return SuggestionBundle()
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val lang = hl.trim().lowercase().ifEmpty { "en" }
        val googleUrl = "https://suggestqueries.google.com/complete/search?client=firefox&hl=$lang&q=$encoded"
        val youtubeUrl = "https://suggestqueries.google.com/complete/search?client=youtube&ds=yt&hl=$lang&q=$encoded"
        return coroutineScope {
            val g = async {
                runCatching {
                    parseGoogleOrYoutube(fetch(googleUrl, "application/json", 2200), youtube = false, topic = clean)
                }.getOrDefault(emptyList())
            }
            val y = async {
                runCatching {
                    parseGoogleOrYoutube(fetch(youtubeUrl, "application/json", 2200), youtube = true, topic = clean)
                }.getOrDefault(emptyList())
            }
            SuggestionBundle(youtube = y.await(), google = g.await())
        }
    }

    /**
     * Combined suggestions kept for callers/tests. Video-native YouTube
     * suggestions lead; order within each source is preserved.
     */
    suspend fun suggestions(topic: String, hl: String = "en"): List<String> =
        fetch(topic, hl).merged()

    /** Selects ranked suggestions according to topic class. */
    fun selectForClass(bundle: SuggestionBundle, topicClass: TopicClass): List<String> =
        when (topicClass) {
            TopicClass.COMMON -> {
                // YouTube suggestions are video-native; keep only the strongest
                // leading results so broad drift phrases ("nature of daylight",
                // "nature cooking", "nature boy") do not enter queries.
                val yt = bundle.youtube.take(COMMON_VIDEO_SUGGESTIONS)
                yt.ifEmpty { bundle.google.take(COMMON_VIDEO_SUGGESTIONS) }
            }
            TopicClass.PROPER, TopicClass.UNKNOWN ->
                (bundle.youtube.take(8) + bundle.google.take(8))
                    .distinctBy { it.lowercase() }
                    .take(12)
        }

    /**
     * Dictionary probe: true = English common word, false = no entry/proper
     * noun, null = probe failed/unavailable. Cached by caller.
     */
    suspend fun dictionaryCommon(topic: String): Boolean? {
        val clean = DynamicQueryEngine.normalizeTopic(topic)
        if (clean.isEmpty() || clean.length > 40) return null
        if (clean.none { it.code < 128 } || clean.contains(' ')) return null
        return try {
            val url = "https://api.dictionaryapi.dev/api/v2/entries/en/" + URLEncoder.encode(clean.lowercase(), "UTF-8")
            fetch(url, "application/json", 2000)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: HttpStatusException) {
            if (error.status == 404) false else null
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseGoogleOrYoutube(body: String, youtube: Boolean, topic: String): List<String> {
        val text = body.trim()
        val payload = if (youtube) {
            val start = text.indexOf('(')
            val end = text.lastIndexOf(')')
            if (start < 0 || end <= start) return emptyList()
            text.substring(start + 1, end).trim().removeSuffix(";")
        } else {
            text
        }
        val root = runCatching { json.parseToJsonElement(payload) }.getOrNull() as? JsonArray
            ?: return emptyList()
        val suggestions = root.getOrNull(1) as? JsonArray ?: return emptyList()
        val out = ArrayList<String>()
        for (entry in suggestions) {
            val raw = when (entry) {
                is JsonPrimitive -> entry.contentOrNullSafe()
                is JsonArray -> (entry.firstOrNull() as? JsonPrimitive)?.contentOrNullSafe()
                else -> null
            } ?: continue
            val cleaned = cleanSuggestion(raw)
            if (cleaned != null && suggestionRelevant(cleaned, topic)) out += cleaned
            if (out.size >= 20) break
        }
        return out
    }

    private fun JsonPrimitive.contentOrNullSafe(): String? {
        if (!isString) return content.takeIf { it.isNotBlank() }
        return content.takeIf { it.isNotBlank() }
    }

    private fun cleanSuggestion(raw: String): String? {
        val clean = raw.replace(Regex("\\s+"), " ").trim()
        if (clean.length !in 2..DynamicQueryEngine.MAX_QUERY_CHARS) return null
        if (clean.any { it.isISOControl() }) return null
        return clean
    }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"

        /** Max suggestion results kept for a verified common English topic. */
        const val COMMON_VIDEO_SUGGESTIONS = 6

        private val TAIL_CONNECTORS = setOf(
            "of", "the", "a", "an", "in", "on", "at", "for", "to", "from",
            "with", "by", "and", "or", "is", "are", "was", "were",
        )

        /**
         * True when [suggestion] starts with [topic] at a word boundary and
         * does not trail into a connective phrase ("nature of daylight").
         * A leading prefix gate is stricter than anywhere-substring matching
         * and prevents suggestion drift while preserving proper-noun variants
         * such as "fifqo farma" or "slovakia vs germany".
         */
        fun suggestionRelevant(suggestion: String, topic: String): Boolean {
            val s = suggestion.lowercase().trim()
            val t = topic.lowercase().trim()
            if (t.isEmpty() || s.isEmpty() || s == t) return false
            if (!s.startsWith(t)) return false
            if (s.length > t.length && s[t.length].isLetterOrDigit()) return false
            val tail = s.substring(t.length).trim()
            if (tail.isEmpty()) return false
            val first = tail.substringBefore(' ')
            return first !in TAIL_CONNECTORS
        }
    }
}
