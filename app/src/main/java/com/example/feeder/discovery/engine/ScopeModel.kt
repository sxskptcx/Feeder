package com.example.feeder.discovery.engine

import com.example.feeder.discovery.MenuTopicTombstones
import com.example.feeder.storage.MenuItemKind
import com.example.feeder.storage.ScopedTheme
import com.example.feeder.storage.SourcePlatform
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile

/**
 * First-class platform scoping model.
 *
 * - GENERIC: a plain TOPIC item with no platform binding. Eligible on all five
 *   platforms.
 * - SCOPED_TOPIC: a TOPIC item bound to one platform only.
 * - CREATOR / SUBREDDIT / REDDIT_USER: explicit handles, URLs or subreddits,
 *   strictly locked to their own platform and never emitted as generic queries
 *   or on any other platform.
 */
enum class ScopeKind {
    GENERIC_TOPIC,
    SCOPED_TOPIC,
    CREATOR,
    SUBREDDIT,
    REDDIT_USER,
}

/**
 * Category-free discovery projection of one menu item. This is the ONLY menu
 * type the query/routing/subreddit engine consumes, so category renames,
 * moves, creates, deletes or collapse state cannot influence discovery.
 */
data class DiscoveryMenuItem(
    val id: String,
    val label: String,
    val topic: String,
    val weight: Double,
    val kind: MenuItemKind,
    val platform: SourcePlatform?,
    val targetHandle: String,
    val scopedThemes: List<ScopedTheme>,
    val subredditQueries: List<String>,
    val searchInSubreddits: Boolean,
    val portion: Int = 3,
) {
    val scopeKind: ScopeKind
        get() = when {
            kind == MenuItemKind.SUBREDDIT -> ScopeKind.SUBREDDIT
            kind == MenuItemKind.CREATOR && platform == SourcePlatform.REDDIT &&
                targetHandle.trim().lowercase().startsWith("u/") -> ScopeKind.REDDIT_USER
            kind == MenuItemKind.CREATOR -> ScopeKind.CREATOR
            platform == null -> ScopeKind.GENERIC_TOPIC
            else -> ScopeKind.SCOPED_TOPIC
        }

    val isGeneric: Boolean get() = scopeKind == ScopeKind.GENERIC_TOPIC
    val isExplicitTarget: Boolean get() = scopeKind != ScopeKind.GENERIC_TOPIC && scopeKind != ScopeKind.SCOPED_TOPIC
    val isPlatformScoped: Boolean get() = !isGeneric

    /** Strict routing gate: generic items go everywhere; scoped items only to their platform. */
    fun appliesTo(source: String): Boolean {
        if (isGeneric) return true
        return platform?.name.equals(source, ignoreCase = true)
    }

    fun querySeed(): String = when (scopeKind) {
        ScopeKind.GENERIC_TOPIC, ScopeKind.SCOPED_TOPIC -> topic.trim()
        ScopeKind.SUBREDDIT -> "r/" + targetHandle.trim().removePrefix("r/").trimStart('/')
        ScopeKind.REDDIT_USER -> targetHandle.trim().ifBlank { label.trim() }
        ScopeKind.CREATOR -> targetHandle.trim().ifBlank { label.trim() }
    }
}

object DiscoveryMenuProjection {

    /**
     * Project stored menu items into the discovery contract. Deliberately
     * drops category/categoryId/categorySource/subcategory/aliases metadata
     * and preserves item order + every discovery-relevant field.
     */
    fun from(profile: StoredUserProfile): List<DiscoveryMenuItem> =
        profile.menuItems.map(::fromItem)

    fun fromItem(item: StoredMenuItem): DiscoveryMenuItem {
        val topic = normalizeTopicText(item.topic)
        val rawPlatform = item.platform
        val normalizedKind: MenuItemKind
        val normalizedPlatform: SourcePlatform?
        val handle: String
        when {
            item.kind == MenuItemKind.SUBREDDIT ||
                (rawPlatform == SourcePlatform.REDDIT && topic.lowercase().startsWith("r/")) -> {
                normalizedKind = MenuItemKind.SUBREDDIT
                normalizedPlatform = SourcePlatform.REDDIT
                val raw = item.targetHandle.ifBlank { topic }
                handle = "r/" + raw.trim().removePrefix("/r/").removePrefix("r/")
                    .substringBefore('/').removePrefix("r/")
            }
            item.kind == MenuItemKind.CREATOR && rawPlatform != null -> {
                normalizedKind = MenuItemKind.CREATOR
                normalizedPlatform = rawPlatform
                val raw = item.targetHandle.ifBlank { topic }.trim()
                handle = if (rawPlatform == SourcePlatform.REDDIT &&
                    (raw.lowercase().startsWith("u/") || raw.contains("/user/"))
                ) {
                    val name = raw.substringAfterLast('/').removePrefix("u/")
                    "u/$name"
                } else {
                    raw
                }
            }
            item.kind == MenuItemKind.TOPIC && rawPlatform != null -> {
                normalizedKind = MenuItemKind.TOPIC
                normalizedPlatform = rawPlatform
                handle = ""
            }
            item.kind == MenuItemKind.TOPIC -> {
                normalizedKind = MenuItemKind.TOPIC
                normalizedPlatform = null
                handle = ""
            }
            else -> {
                // Corrupt kind without platform must never fall back to a
                // generic all-platform topic silently: keep it out of all
                // platforms by retaining the kind + null platform.
                normalizedKind = item.kind
                normalizedPlatform = null
                handle = item.targetHandle.trim()
            }
        }
        val label = topic.ifBlank {
            handle.ifBlank { item.topic.trim().ifBlank { "Untitled" } }
        }
        return DiscoveryMenuItem(
            id = item.id,
            label = label,
            topic = if (normalizedKind == MenuItemKind.TOPIC) topic else label,
            weight = if (item.weight.isFinite()) item.weight.coerceIn(0.0, 1.0) else 0.0,
            kind = normalizedKind,
            platform = normalizedPlatform,
            targetHandle = handle,
            scopedThemes = item.scopedThemes,
            subredditQueries = item.subredditQueries,
            searchInSubreddits = item.searchInSubreddits,
            portion = item.portion,
        )
    }

    private fun normalizeTopicText(raw: String): String =
        raw.trim().replace(Regex("\\s+"), " ")

    /** Discovery projection is empty when the user has no items; categories never count as items. */
    fun isDiscoveryEmpty(profile: StoredUserProfile): Boolean =
        from(profile).isEmpty()

    /** Compact badge text for the UI: All / YT / r/ / TT / IG / X. */
    fun badge(item: DiscoveryMenuItem): String = when (item.scopeKind) {
        ScopeKind.GENERIC_TOPIC -> "All"
        ScopeKind.SUBREDDIT -> "r/"
        ScopeKind.REDDIT_USER -> "Reddit"
        ScopeKind.CREATOR -> when (item.platform) {
            SourcePlatform.YOUTUBE -> "YT"
            SourcePlatform.TIKTOK -> "TT"
            SourcePlatform.INSTAGRAM -> "IG"
            SourcePlatform.X -> "X"
            SourcePlatform.REDDIT -> "Reddit"
            null -> "?"
        }
        ScopeKind.SCOPED_TOPIC -> when (item.platform) {
            SourcePlatform.YOUTUBE -> "YT"
            SourcePlatform.TIKTOK -> "TT"
            SourcePlatform.INSTAGRAM -> "IG"
            SourcePlatform.X -> "X"
            SourcePlatform.REDDIT -> "Reddit"
            null -> "All"
        }
    }
}

/**
 * Result of parsing free-text menu input with smart explicit-syntax support.
 * A bare `@handle` without a bound platform is never accepted as a generic
 * topic; callers must supply a platform (from the UI selector) or ask the user.
 */
sealed interface ScopeParseResult {
    data class Valid(
        val kind: MenuItemKind,
        val platform: SourcePlatform?,
        val topic: String,
        val targetHandle: String,
        val scopeLabel: String,
    ) : ScopeParseResult

    data class Error(val message: String) : ScopeParseResult
}

object ScopeParser {

    private val URL_RE = Regex("""(?i)^https?://""")
    private val KNOWN_HOSTS = listOf(
        "youtube.com", "www.youtube.com", "m.youtube.com", "youtu.be",
        "tiktok.com", "www.tiktok.com", "vm.tiktok.com",
        "instagram.com", "www.instagram.com",
        "x.com", "www.x.com", "twitter.com", "www.twitter.com", "mobile.twitter.com",
        "reddit.com", "www.reddit.com", "old.reddit.com", "np.reddit.com",
    )

    private val PREFIX_RE = Regex(
        """^(yt|youtube|tt|tiktok|ig|instagram|x|twitter|reddit|reddit-sub|sub):(.+)$""",
        RegexOption.IGNORE_CASE,
    )

    private val HANDLE_RE = {
        platform: SourcePlatform -> when (platform) {
            SourcePlatform.YOUTUBE -> Regex("""^[A-Za-z0-9._-]{3,30}$""")
            SourcePlatform.TIKTOK -> Regex("""^[A-Za-z0-9._]{2,24}$""")
            SourcePlatform.INSTAGRAM -> Regex("""^[A-Za-z0-9._]{1,30}$""")
            SourcePlatform.X -> Regex("""^[A-Za-z0-9_]{1,15}$""")
            SourcePlatform.REDDIT -> Regex("""^[A-Za-z0-9_]{2,21}$""")
        }
    }

    private val YT_CHANNEL_ID = Regex("""^UC[A-Za-z0-9_-]{22}$""")
    private val SUB_RE = Regex("""^[A-Za-z0-9_]{2,21}$""")

    fun parse(
        raw: String,
        defaultPlatform: SourcePlatform? = null,
    ): ScopeParseResult {
        val input = raw.trim().replace(Regex("\\s+"), " ")
        if (input.isEmpty()) return ScopeParseResult.Error("Enter a topic, channel, handle or subreddit")
        if (input.length > 160) return ScopeParseResult.Error("Too long")

        // 1) Explicit prefixed syntax: `yt:@handle`, `tt:@user`, `reddit:r/sub`, etc.
        PREFIX_RE.matchEntire(input)?.let { m ->
            val prefix = m.groupValues[1].lowercase()
            val rest = m.groupValues[2].trim()
            val platform = when (prefix) {
                "yt", "youtube" -> SourcePlatform.YOUTUBE
                "tt", "tiktok" -> SourcePlatform.TIKTOK
                "ig", "instagram" -> SourcePlatform.INSTAGRAM
                "x", "twitter" -> SourcePlatform.X
                else -> SourcePlatform.REDDIT
            }
            return parseForPlatform(rest, platform, forced = true)
        }

        // 2) Platform URLs (including scheme-less known hosts).
        val lower = input.lowercase()
        val looksUrl = URL_RE.containsMatchIn(input) ||
            KNOWN_HOSTS.any { lower.startsWith("$it/") || lower.startsWith("$it/") || lower == it }
        if (looksUrl) {
            parseUrl(input)?.let { return it }
        }

        // 3) r/subreddit and u/user are always Reddit-only.
        val stripped = input.trimStart('/')
        if (stripped.startsWith("r/", ignoreCase = true)) {
            val name = stripped.substringAfter("r/").substringBefore('/').trim()
            if (!SUB_RE.matches(name)) return ScopeParseResult.Error("Invalid subreddit name")
            return ScopeParseResult.Valid(
                kind = MenuItemKind.SUBREDDIT,
                platform = SourcePlatform.REDDIT,
                topic = "r/$name",
                targetHandle = "r/$name",
                scopeLabel = "Reddit",
            )
        }
        if (stripped.startsWith("u/", ignoreCase = true)) {
            val name = stripped.substringAfter("u/").substringBefore('/').trim()
            if (!SUB_RE.matches(name)) return ScopeParseResult.Error("Invalid Reddit user")
            return ScopeParseResult.Valid(
                kind = MenuItemKind.CREATOR,
                platform = SourcePlatform.REDDIT,
                topic = "u/$name",
                targetHandle = "u/$name",
                scopeLabel = "Reddit user",
            )
        }

        // 4) Explicit @handle: requires a bound platform; never generic.
        if (input.startsWith("@")) {
            if (defaultPlatform == null) {
                return ScopeParseResult.Error(
                    "Pick a platform for $input (e.g. YouTube, TikTok, Instagram or X)",
                )
            }
            return parseForPlatform(input, defaultPlatform, forced = true)
        }

        // 5) Plain text: generic topic, or platform-scoped topic when the UI
        //    selector explicitly bound one.
        val topic = input.take(80)
        return ScopeParseResult.Valid(
            kind = MenuItemKind.TOPIC,
            platform = defaultPlatform,
            topic = topic,
            targetHandle = "",
            scopeLabel = defaultPlatform?.displayName ?: "All platforms",
        )
    }

    private fun parseForPlatform(
        raw: String,
        platform: SourcePlatform,
        forced: Boolean,
    ): ScopeParseResult {
        val value = raw.trim()
        if (value.isEmpty()) return ScopeParseResult.Error("Enter a handle or subreddit")
        if (platform == SourcePlatform.REDDIT) {
            val cleaned = value.removePrefix("/")
            if (cleaned.startsWith("r/", ignoreCase = true)) {
                val name = cleaned.substringAfter("r/").substringBefore('/').trim()
                if (!SUB_RE.matches(name)) return ScopeParseResult.Error("Invalid subreddit name")
                return ScopeParseResult.Valid(
                    kind = MenuItemKind.SUBREDDIT,
                    platform = SourcePlatform.REDDIT,
                    topic = "r/$name",
                    targetHandle = "r/$name",
                    scopeLabel = "Reddit",
                )
            }
            if (cleaned.startsWith("u/", ignoreCase = true) || value.startsWith("@")) {
                val name = cleaned.substringAfter("u/", cleaned).removePrefix("@")
                    .substringBefore('/').trim()
                if (!SUB_RE.matches(name)) return ScopeParseResult.Error("Invalid Reddit user")
                return ScopeParseResult.Valid(
                    kind = MenuItemKind.CREATOR,
                    platform = SourcePlatform.REDDIT,
                    topic = "u/$name",
                    targetHandle = "u/$name",
                    scopeLabel = "Reddit user",
                )
            }
            // Reddit plain text with forced binding: treat as subreddit if valid.
            val name = cleaned.substringBefore('/')
            if (!SUB_RE.matches(name)) return ScopeParseResult.Error("Use r/name for Reddit")
            return ScopeParseResult.Valid(
                kind = MenuItemKind.SUBREDDIT,
                platform = SourcePlatform.REDDIT,
                topic = "r/$name",
                targetHandle = "r/$name",
                scopeLabel = "Reddit",
            )
        }
        // URL parse may apply for platform-prefixed values too.
        if (URL_RE.containsMatchIn(value) || KNOWN_HOSTS.any { value.lowercase().startsWith("$it/") }) {
            parseUrl(value)?.let { parsed ->
                if (parsed is ScopeParseResult.Valid && parsed.platform == platform) return parsed
            }
        }
        var handle = value.substringBefore('?').substringBefore('#').trim('/')
        if (platform == SourcePlatform.YOUTUBE) {
            if (YT_CHANNEL_ID.matches(handle)) {
                return ScopeParseResult.Valid(
                    kind = MenuItemKind.CREATOR,
                    platform = SourcePlatform.YOUTUBE,
                    topic = handle,
                    targetHandle = handle,
                    scopeLabel = "YouTube",
                )
            }
            val channelId = Regex("""channel/(UC[A-Za-z0-9_-]{22})""").find(value)?.groupValues?.get(1)
            if (channelId != null) {
                return ScopeParseResult.Valid(
                    kind = MenuItemKind.CREATOR,
                    platform = SourcePlatform.YOUTUBE,
                    topic = channelId,
                    targetHandle = channelId,
                    scopeLabel = "YouTube",
                )
            }
            handle = handle.substringAfterLast('/').ifBlank { handle }
            handle = handle.removePrefix("@").removePrefix("c/").removePrefix("user/")
        } else {
            handle = handle.substringBefore('/').removePrefix("@")
        }
        if (!HANDLE_RE(platform).matches(handle) || handle.all { it == '.' }) {
            return ScopeParseResult.Error("Invalid ${platform.displayName} handle: $value")
        }
        return ScopeParseResult.Valid(
            kind = MenuItemKind.CREATOR,
            platform = platform,
            topic = "@$handle",
            targetHandle = "@$handle",
            scopeLabel = platform.displayName,
        )
    }

    private fun parseUrl(raw: String): ScopeParseResult? {
        val withScheme = if (URL_RE.containsMatchIn(raw)) raw else "https://$raw"
        val uri = runCatching { java.net.URI(withScheme) }.getOrNull() ?: return null
        val host = uri.host?.lowercase()?.removePrefix("www.")?.removePrefix("m.") ?: return null
        val segments = uri.path.orEmpty().split('/').filter { it.isNotBlank() }
        val first = segments.firstOrNull().orEmpty()
        return when {
            host == "youtu.be" -> ScopeParseResult.Error(
                "youtu.be links are videos, not channels — use @handle or youtube.com/channel/…",
            )
            host.endsWith("youtube.com") -> {
                if (first in setOf("watch", "shorts", "embed", "live", "playlist", "results", "feed")) {
                    ScopeParseResult.Error("Use a YouTube channel/profile URL or @handle, not a video URL")
                } else {
                    parseForPlatformUri(
                        raw = if (first == "channel" && segments.size >= 2) segments[1]
                        else first.ifBlank { return ScopeParseResult.Error("Missing YouTube handle or channel") },
                        platform = SourcePlatform.YOUTUBE,
                    )
                }
            }
            host.endsWith("tiktok.com") -> {
                val handle = first.removePrefix("@")
                if (handle.isBlank()) ScopeParseResult.Error("Missing TikTok handle")
                else parseForPlatform("@$handle", SourcePlatform.TIKTOK, forced = true)
            }
            host.endsWith("instagram.com") -> {
                if (first in setOf("p", "reel", "reels", "tv", "explore", "stories")) {
                    ScopeParseResult.Error("Use a profile URL or @handle, not a post/reel URL")
                } else if (first.isBlank()) {
                    ScopeParseResult.Error("Missing Instagram handle")
                } else {
                    parseForPlatform("@$first", SourcePlatform.INSTAGRAM, forced = true)
                }
            }
            host == "x.com" || host.endsWith(".x.com") || host.endsWith("twitter.com") -> {
                if (first.isBlank() || first in setOf("search", "home", "i", "intent", "share")) {
                    ScopeParseResult.Error("Missing X handle")
                } else {
                    parseForPlatform("@$first", SourcePlatform.X, forced = true)
                }
            }
            host.endsWith("reddit.com") -> {
                when {
                    first.equals("r", ignoreCase = true) && segments.size >= 2 ->
                        parseForPlatform("r/${segments[1]}", SourcePlatform.REDDIT, forced = true)
                    first.equals("u", ignoreCase = true) && segments.size >= 2 ->
                        parseForPlatform("u/${segments[1]}", SourcePlatform.REDDIT, forced = true)
                    first.equals("user", ignoreCase = true) && segments.size >= 2 ->
                        parseForPlatform("u/${segments[1]}", SourcePlatform.REDDIT, forced = true)
                    else -> ScopeParseResult.Error("Use a reddit.com/r/<sub> or /user/<name> URL")
                }
            }
            else -> ScopeParseResult.Error("Unknown site: $host")
        }
    }

    private fun parseForPlatformUri(raw: String, platform: SourcePlatform): ScopeParseResult =
        parseForPlatform(raw, platform, forced = true)
}
