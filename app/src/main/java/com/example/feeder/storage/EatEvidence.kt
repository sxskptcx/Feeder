package com.example.feeder.storage

import kotlinx.serialization.Serializable
import java.net.URI

/**
 * Bounded metadata snapshot of an eaten video, captured at eat time (2.9a).
 *
 * The eat event itself stays the source of truth (who ate what, when). This
 * card is the extra context the graph linker and deterministic menu organizer
 * use to understand *what* was eaten:
 * description, hashtags, duration, counts and platform identifiers. It is
 * deliberately text-only and capped - never media, never watchtime.
 *
 * Every field is a hint, not an authority: [EvidencePolicy.sanitize] bounds it
 * before it is persisted, and a future remote enricher (2.9a.1) may fill tags,
 * language and categories that are not available locally today.
 */
@Serializable
data class EatEvidence(
    /** Evidence schema version. Only version 1 is understood today. */
    val version: Int = EvidencePolicy.VERSION,
    /** Cleaned, bounded caption/description. */
    val description: String = "",
    /** Hashtags/keywords (locally: hashtags found in title + description). */
    val tags: List<String> = emptyList(),
    /** Platform genres/categories when a source exposes them. */
    val categories: List<String> = emptyList(),
    /** Bounded meaningful chapter titles from the resolver (Phase 6.5, optional). */
    val chapters: List<String> = emptyList(),
    /** Bounded opening caption/transcript snippet from the resolver (Phase 6.5, optional). */
    val transcriptSnippet: String = "",
    val durationSec: Int = 0,
    /** BCP-47-ish language when known (empty = unknown until 2.9a.1). */
    val language: String = "",
    val viewCount: Long = 0,
    val likeCount: Long = 0,
    val creatorSubscribers: Long = 0,
    /** Platform-native video/post id extracted from the page URL. */
    val platformId: String = "",
    /** Subreddit, @handle, creator handle, ... (platform-specific context). */
    val platformContext: String = "",
    /** Small, bounded platform-specific extras (reserved for enrichers). */
    val platformExtras: Map<String, String> = emptyMap(),
    /** When the card was produced (epoch ms). */
    val enrichedAt: Long = 0,
    /** "feed-metadata" for the local capture, enricher id later. */
    val enrichmentSource: String = "",
)

/**
 * Pure, JVM-testable rules for the eat evidence card.
 *
 * The app already has rich metadata when an eat happens: the visible FeedItem
 * was merged with the validated stream (title, creator, description, duration,
 * view/like counts). This policy captures that locally, derives platform
 * identifiers from the URL and enforces hard bounds so one hostile caption
 * cannot bloat eat_events.json or a monthly archive shard.
 *
 * No network access, no Android APIs, no watchtime.
 */
object EvidencePolicy {

    const val VERSION: Int = 1

    const val MAX_DESCRIPTION_CHARS: Int = 600
    const val MAX_TAGS: Int = 24
    const val MAX_TAG_CHARS: Int = 40
    const val MAX_CATEGORIES: Int = 8
    const val MAX_CATEGORY_CHARS: Int = 40
    const val MAX_CHAPTERS: Int = 8
    const val MAX_CHAPTER_CHARS: Int = 80
    const val MAX_TRANSCRIPT_CHARS: Int = 500
    const val MAX_EXTRAS: Int = 8
    const val MAX_EXTRA_KEY_CHARS: Int = 24
    const val MAX_EXTRA_VALUE_CHARS: Int = 120
    const val MAX_PLATFORM_ID_CHARS: Int = 80
    const val MAX_PLATFORM_CONTEXT_CHARS: Int = 80
    const val MAX_LANGUAGE_CHARS: Int = 16
    const val MAX_ENRICHMENT_SOURCE_CHARS: Int = 40

    /**
     * Hard cap for the whole text card (description + tags + categories +
     * identifiers + extras). Keeps every eat event small enough that a month
     * of history stays far below the 32 MB document ceiling.
     */
    const val MAX_TOTAL_CHARS: Int = 2_000

    const val SOURCE_FEED_METADATA: String = "feed-metadata"
    const val SOURCE_RESOLVER_METADATA: String = "resolver-metadata"

    private val YT_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
    private val HASHTAG_REGEX = Regex("#([\\p{L}\\p{N}_]{1,$MAX_TAG_CHARS})")
    private val WHITESPACE = Regex("\\s+")

    /** Platform-native identity derived from a page URL. */
    data class PlatformIdentity(
        val id: String = "",
        val context: String = "",
    )

    /**
     * Builds the evidence card from the metadata the app already has.
     *
     * [tags], [categories], [language] and [creatorSubscribers] come from the
     * validated stream extractor when available (2.9a.1); they stay empty for
     * a metadata-only capture. The storage package deliberately does not
     * depend on the feed package, so callers pass the primitive fields.
     */
    fun from(
        item: FeedItem,
        nowMs: Long,
        tags: List<String> = emptyList(),
        categories: List<String> = emptyList(),
        language: String = "",
        creatorSubscribers: Long = 0,
        chapters: List<String> = emptyList(),
        transcriptSnippet: String = "",
    ): EatEvidence {
        val identity = platformIdentity(item.pageUrl)
        val hasResolverMetadata = tags.isNotEmpty() || categories.isNotEmpty() ||
            language.isNotBlank() || creatorSubscribers > 0 ||
            chapters.isNotEmpty() || transcriptSnippet.isNotBlank()
        return sanitize(
            EatEvidence(
                description = item.description,
                tags = hashtags("${item.title}\n${item.description}") + tags,
                categories = (categories + item.categories)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinctBy { it.lowercase() },
                chapters = chapters,
                transcriptSnippet = transcriptSnippet,
                durationSec = item.durationSec,
                language = language,
                viewCount = item.viewCount,
                likeCount = item.likeCount,
                creatorSubscribers = creatorSubscribers,
                platformId = identity.id,
                platformContext = identity.context,
                enrichedAt = nowMs,
                enrichmentSource = if (hasResolverMetadata) {
                    SOURCE_RESOLVER_METADATA
                } else {
                    SOURCE_FEED_METADATA
                },
            ),
        )
    }

    /**
     * Combines an embedded card with a later enrichment card (2.9a.1).
     *
     * Union for lists, fresher non-zero numbers, non-blank strings preferred
     * from [overlay], longer description wins. The result is sanitized, so the
     * merged card obeys exactly the same bounds as a captured one.
     */
    fun merge(base: EatEvidence, overlay: EatEvidence): EatEvidence {
        if (overlay == EatEvidence()) return sanitize(base)
        if (base == EatEvidence()) return sanitize(overlay)
        return sanitize(
            EatEvidence(
                description = if (overlay.description.length >= base.description.length) {
                    overlay.description
                } else {
                    base.description
                },
                tags = base.tags + overlay.tags,
                categories = base.categories + overlay.categories,
                chapters = base.chapters + overlay.chapters,
                transcriptSnippet = if (overlay.transcriptSnippet.length >= base.transcriptSnippet.length) {
                    overlay.transcriptSnippet
                } else {
                    base.transcriptSnippet
                },
                durationSec = overlay.durationSec.takeIf { it > 0 } ?: base.durationSec,
                language = overlay.language.ifBlank { base.language },
                viewCount = overlay.viewCount.takeIf { it > 0 } ?: base.viewCount,
                likeCount = overlay.likeCount.takeIf { it > 0 } ?: base.likeCount,
                creatorSubscribers = overlay.creatorSubscribers.takeIf { it > 0 }
                    ?: base.creatorSubscribers,
                platformId = overlay.platformId.ifBlank { base.platformId },
                platformContext = overlay.platformContext.ifBlank { base.platformContext },
                platformExtras = base.platformExtras + overlay.platformExtras,
                enrichedAt = maxOf(base.enrichedAt, overlay.enrichedAt),
                enrichmentSource = listOf(base.enrichmentSource, overlay.enrichmentSource)
                    .filter { it.isNotBlank() }
                    .distinct()
                    .joinToString("+"),
            ),
        )
    }

    /**
     * Repairs and bounds a card. Idempotent: sanitize(sanitize(x)) == sanitize(x).
     *
     * Priority when the total budget is exceeded: description > tags >
     * categories > extras. Extras are dropped first, then the tail of the
     * categories/tags, and only then is the description truncated.
     */
    fun sanitize(raw: EatEvidence): EatEvidence {
        var evidence = EatEvidence(
            version = VERSION,
            description = cleanMultiline(raw.description, MAX_DESCRIPTION_CHARS),
            tags = sanitizeTags(raw.tags),
            categories = sanitizeList(raw.categories, MAX_CATEGORIES, MAX_CATEGORY_CHARS),
            chapters = sanitizeList(raw.chapters, MAX_CHAPTERS, MAX_CHAPTER_CHARS),
            transcriptSnippet = cleanSingleLine(raw.transcriptSnippet, MAX_TRANSCRIPT_CHARS),
            durationSec = raw.durationSec.coerceAtLeast(0),
            language = cleanSingleLine(raw.language, MAX_LANGUAGE_CHARS),
            viewCount = raw.viewCount.coerceAtLeast(0),
            likeCount = raw.likeCount.coerceAtLeast(0),
            creatorSubscribers = raw.creatorSubscribers.coerceAtLeast(0),
            platformId = cleanSingleLine(raw.platformId, MAX_PLATFORM_ID_CHARS),
            platformContext = cleanSingleLine(raw.platformContext, MAX_PLATFORM_CONTEXT_CHARS),
            platformExtras = sanitizeExtras(raw.platformExtras),
            enrichedAt = raw.enrichedAt.coerceAtLeast(0),
            enrichmentSource = cleanSingleLine(raw.enrichmentSource, MAX_ENRICHMENT_SOURCE_CHARS),
        )

        while (evidence.platformExtras.isNotEmpty() && totalChars(evidence) > MAX_TOTAL_CHARS) {
            evidence = evidence.copy(
                platformExtras = evidence.platformExtras.entries
                    .toList()
                    .dropLast(1)
                    .associate { it.key to it.value },
            )
        }
        while (evidence.chapters.isNotEmpty() && totalChars(evidence) > MAX_TOTAL_CHARS) {
            evidence = evidence.copy(chapters = evidence.chapters.dropLast(1))
        }
        if (evidence.transcriptSnippet.isNotEmpty() && totalChars(evidence) > MAX_TOTAL_CHARS) {
            val withoutTranscript = totalChars(evidence) - evidence.transcriptSnippet.length
            val allowed = (MAX_TOTAL_CHARS - withoutTranscript).coerceAtLeast(0)
            evidence = evidence.copy(
                transcriptSnippet = bound(evidence.transcriptSnippet, allowed),
            )
        }
        while (evidence.categories.isNotEmpty() && totalChars(evidence) > MAX_TOTAL_CHARS) {
            evidence = evidence.copy(categories = evidence.categories.dropLast(1))
        }
        while (evidence.tags.isNotEmpty() && totalChars(evidence) > MAX_TOTAL_CHARS) {
            evidence = evidence.copy(tags = evidence.tags.dropLast(1))
        }
        if (totalChars(evidence) > MAX_TOTAL_CHARS) {
            val nonDescription = totalChars(evidence) - evidence.description.length
            val allowed = (MAX_TOTAL_CHARS - nonDescription).coerceAtLeast(0)
            evidence = evidence.copy(description = bound(evidence.description, allowed))
        }
        return evidence
    }

    /** Length of every text field in the card (the value the budget caps). */
    fun totalChars(evidence: EatEvidence): Int =
        evidence.description.length +
            evidence.tags.sumOf { it.length } +
            evidence.categories.sumOf { it.length } +
            evidence.chapters.sumOf { it.length } +
            evidence.transcriptSnippet.length +
            evidence.language.length +
            evidence.platformId.length +
            evidence.platformContext.length +
            evidence.enrichmentSource.length +
            evidence.platformExtras.entries.sumOf { it.key.length + it.value.length }

    /** Unicode-aware hashtag extraction, case-insensitively deduplicated. */
    fun hashtags(text: String): List<String> =
        HASHTAG_REGEX.findAll(text)
            .map { it.groupValues[1] }
            .filter { it.isNotBlank() }
            .distinctBy { it.lowercase() }
            .take(MAX_TAGS)
            .toList()

    /**
     * Extracts a platform-native id/context without throwing on malformed
     * input. Unknown hosts keep the host as context so downstream consumers
     * still know where the video came from.
     */
    fun platformIdentity(pageUrl: String): PlatformIdentity {
        val raw = pageUrl.trim()
        if (raw.isEmpty()) return PlatformIdentity()
        val uri = runCatching { URI(raw) }.getOrNull()
        val host = normalizeHost(
            uri?.host
                ?: Regex("^(?:[a-zA-Z][a-zA-Z0-9+.-]*:)?//([^/?#]+)")
                    .find(raw)?.groupValues?.get(1)
                    .orEmpty(),
        )
        val path = uri?.rawPath.orEmpty()
        val query = uri?.rawQuery.orEmpty()

        if (host == "youtu.be") {
            val id = path.trim('/').substringBefore('/')
            return PlatformIdentity(id = validYouTubeId(id))
        }
        if (hostIs(host, "youtube.com")) {
            val fromQuery = queryParam(query, "v")
            val fromPath = Regex("/(?:shorts|embed|live)/([^/?#]+)").find(path)
                ?.groupValues?.get(1)
            val id = validYouTubeId(fromQuery)
                .ifEmpty { validYouTubeId(fromPath.orEmpty()) }
            return PlatformIdentity(id = id)
        }
        if (hostIs(host, "reddit.com")) {
            val withSub = Regex("/r/([^/]+)/comments/([^/?#]+)").find(path)
            if (withSub != null) {
                return PlatformIdentity(
                    id = cleanSingleLine(withSub.groupValues[2], MAX_PLATFORM_ID_CHARS),
                    context = cleanSingleLine(
                        "r/${withSub.groupValues[1]}",
                        MAX_PLATFORM_CONTEXT_CHARS,
                    ),
                )
            }
            val idOnly = Regex("/comments/([^/?#]+)").find(path)
            if (idOnly != null) {
                return PlatformIdentity(
                    id = cleanSingleLine(idOnly.groupValues[1], MAX_PLATFORM_ID_CHARS),
                    context = cleanSingleLine(host, MAX_PLATFORM_CONTEXT_CHARS),
                )
            }
            return PlatformIdentity(context = cleanSingleLine(host, MAX_PLATFORM_CONTEXT_CHARS))
        }
        if (hostIs(host, "x.com") || hostIs(host, "twitter.com")) {
            val match = Regex("/([^/]+)/status/(\\d+)").find(path)
                ?: return PlatformIdentity(context = cleanSingleLine(host, MAX_PLATFORM_CONTEXT_CHARS))
            return PlatformIdentity(
                id = cleanSingleLine(match.groupValues[2], MAX_PLATFORM_ID_CHARS),
                context = cleanSingleLine(
                    "@${match.groupValues[1]}",
                    MAX_PLATFORM_CONTEXT_CHARS,
                ),
            )
        }
        if (hostIs(host, "instagram.com")) {
            val match = Regex("/(?:reel|reels|p|tv)/([^/?#]+)").find(path)
            return PlatformIdentity(
                id = cleanSingleLine(match?.groupValues?.get(1).orEmpty(), MAX_PLATFORM_ID_CHARS),
                context = if (match == null) {
                    cleanSingleLine(host, MAX_PLATFORM_CONTEXT_CHARS)
                } else {
                    ""
                },
            )
        }
        if (hostIs(host, "tiktok.com")) {
            val match = Regex("@([^/]+)/video/(\\d+)").find(path)
            if (match != null) {
                return PlatformIdentity(
                    id = cleanSingleLine(match.groupValues[2], MAX_PLATFORM_ID_CHARS),
                    context = cleanSingleLine(
                        "@${match.groupValues[1]}",
                        MAX_PLATFORM_CONTEXT_CHARS,
                    ),
                )
            }
            return PlatformIdentity(context = cleanSingleLine(host, MAX_PLATFORM_CONTEXT_CHARS))
        }
        return PlatformIdentity(context = cleanSingleLine(host, MAX_PLATFORM_CONTEXT_CHARS))
    }

    // ------------------------------------------------------------------
    // Pure helpers
    // ------------------------------------------------------------------

    private fun hostIs(host: String, domain: String): Boolean =
        host == domain || host.endsWith(".$domain")

    private fun normalizeHost(raw: String): String {
        var host = raw.lowercase().trim()
        if (host.startsWith("www.")) host = host.removePrefix("www.")
        if (host.startsWith("m.")) host = host.removePrefix("m.")
        return host
    }

    private fun queryParam(query: String, key: String): String =
        query.split('&').firstNotNullOfOrNull { part ->
            val separator = part.indexOf('=')
            if (separator <= 0) {
                null
            } else if (part.substring(0, separator) == key) {
                part.substring(separator + 1)
            } else {
                null
            }
        }.orEmpty()

    private fun validYouTubeId(raw: String): String =
        raw.takeIf { YT_ID_REGEX.matches(it) }.orEmpty()

    /** Tags are stored without the leading '#', matching [hashtags]. */
    private fun sanitizeTags(raw: List<String>): List<String> =
        sanitizeList(
            raw.map { it.trim().removePrefix("#") },
            MAX_TAGS,
            MAX_TAG_CHARS,
        )

    private fun sanitizeList(raw: List<String>, maxItems: Int, maxChars: Int): List<String> {
        val seen = HashSet<String>()
        val result = ArrayList<String>(minOf(raw.size, maxItems))
        for (value in raw) {
            if (result.size >= maxItems) break
            val cleaned = cleanSingleLine(value, maxChars)
            if (cleaned.isEmpty()) continue
            if (seen.add(cleaned.lowercase())) result += cleaned
        }
        return result
    }

    private fun sanitizeExtras(raw: Map<String, String>): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for ((key, value) in raw) {
            if (result.size >= MAX_EXTRAS) break
            val cleanKey = cleanSingleLine(key, MAX_EXTRA_KEY_CHARS)
            val cleanValue = cleanSingleLine(value, MAX_EXTRA_VALUE_CHARS)
            if (cleanKey.isEmpty() || cleanValue.isEmpty()) continue
            result.putIfAbsent(cleanKey, cleanValue)
        }
        return result
    }

    private fun cleanSingleLine(raw: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        // Collapse whitespace FIRST so tabs/newlines become spaces instead of
        // being deleted by the control-character filter.
        val collapsed = raw
            .replace(WHITESPACE, " ")
            .filter { it.code >= 0x20 && it.code != 0x7F }
            .trim()
        return bound(collapsed, maxChars)
    }

    private fun cleanMultiline(raw: String, maxChars: Int): String {
        if (raw.isBlank() || maxChars <= 0) return ""
        val text = raw
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace(Regex("[\\t\\u000B\\u000C]+"), " ")
            .filter { it == '\n' || (it.code >= 0x20 && it.code != 0x7F) }
            .replace(Regex(" *\\n *"), "\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
        if (text.length <= maxChars) return text
        val cut = text.substring(0, maxChars)
        val lastSpace = cut.lastIndexOf(' ')
        return if (lastSpace > maxChars / 2) {
            cut.substring(0, lastSpace).trimEnd()
        } else {
            bound(text, maxChars)
        }
    }

    /** Truncates without ever splitting a UTF-16 surrogate pair. */
    private fun bound(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        var end = maxChars
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
        return text.substring(0, end).trimEnd()
    }
}
