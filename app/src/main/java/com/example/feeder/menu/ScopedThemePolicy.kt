package com.example.feeder.menu

import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.ScopedTheme
import java.text.Normalizer
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Pure-JVM scoped-theme matching and soft/strict mixing for direct
 * Creator / Subreddit items.
 *
 * Matching looks at title, description (including collapsed hashtags such as
 * `#clashroyale`), creator, source label and any metadata text — never title
 * alone. Soft ("Mostly") mixes target ~75% theme matches + ~25% other videos
 * from the same creator, while checked "Only" themes act as a strict hard gate
 * and never leak off-theme videos.
 */
object ScopedThemePolicy {

    data class MatchResult(
        val matched: Boolean,
        /** "title" | "hashtag" | "description" | "creator" | "none". */
        val reason: String,
    )

    data class ScopedMixResult(
        val items: List<FeedItem>,
        val matchedCount: Int,
        val otherCount: Int,
        val label: String,
        val status: String,
    )

    private val WORD_REGEX = Regex("[\\p{L}\\p{N}]+")
    private val HASHTAG_REGEX = Regex("#([\\p{L}\\p{N}_]+)")
    private val NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")

    /** Lowercase, strip accents, split into word tokens. */
    fun tokens(raw: String): List<String> {
        val normalized = Normalizer.normalize(raw, Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase()
        return WORD_REGEX.findAll(normalized).map { it.value }.toList()
    }

    /** Compact lowercase alphanumeric form (used for collapsed hashtags/phrases). */
    fun compact(raw: String): String {
        val normalized = Normalizer.normalize(raw, Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase()
        return NON_ALNUM.replace(normalized, "")
    }

    /** Light plural stemming for matching ("videos" ~ "video", "cities" ~ "city"). */
    private fun stem(token: String): String {
        if (token.length <= 3) return token
        return when {
            token.endsWith("ies") && token.length > 4 -> token.dropLast(3) + "y"
            token.endsWith("es") && token.length > 4 -> token.dropLast(2)
            token.endsWith("s") && !token.endsWith("ss") -> token.dropLast(1)
            else -> token
        }
    }

    private fun matchesTokens(themeWords: List<String>, haystackTokens: List<String>): Boolean {
        if (themeWords.isEmpty()) return false
        val stemmedHaystack = haystackTokens.map(::stem).toSet()
        return themeWords.all { stem(it) in stemmedHaystack }
    }

    /**
     * Match one theme against all textual metadata of a FeedItem. Returns the
     * first matching surface for transparent logging (title > hashtag >
     * description > creator), or [MatchResult] false when nothing matches.
     */
    fun match(item: FeedItem, themeQuery: String): MatchResult {
        val themeWords = tokens(themeQuery)
        if (themeWords.isEmpty()) return MatchResult(false, "none")
        val compactTheme = compact(themeQuery)

        // 1. Title — word-boundary + plural-stemmed match, or compact phrase.
        val titleTokens = tokens(item.title)
        if (matchesTokens(themeWords, titleTokens) ||
            (compactTheme.length >= 3 && compact(item.title).contains(compactTheme))
        ) {
            return MatchResult(true, "title")
        }

        // 2. Hashtags in description/caption/title — #ClashRoyale matches
        //    "Clash Royale" after stripping '#' and whitespace/punctuation.
        val allText = listOf(item.title, item.description, item.creator).joinToString(" ")
        val hashtags = HASHTAG_REGEX.findAll(allText).map { it.groupValues[1] }.toList()
        if (hashtags.any { tag ->
                val c = compact(tag)
                c == compactTheme || (compactTheme.length >= 4 && c.contains(compactTheme))
            }
        ) {
            return MatchResult(true, "hashtag")
        }

        // 3. Description — full word-boundary/plural match or compact phrase
        //    (catches descriptions that write "ClashRoyale" or separated words).
        val descTokens = tokens(item.description)
        if (matchesTokens(themeWords, descTokens) ||
            (compactTheme.length >= 4 && compact(item.description).contains(compactTheme))
        ) {
            return MatchResult(true, "description")
        }

        // 4. Creator / source label fallback.
        val metaTokens = tokens(item.creator + " " + item.sourceLabel)
        if (matchesTokens(themeWords, metaTokens)) return MatchResult(true, "creator")
        return MatchResult(false, "none")
    }

    fun matchesAny(item: FeedItem, themes: List<ScopedTheme>): Pair<ScopedTheme, MatchResult>? {
        for (theme in themes) {
            val result = match(item, theme.query)
            if (result.matched) return theme to result
        }
        return null
    }

    private fun labelFor(base: String, theme: String?, only: Boolean): String = when {
        theme.isNullOrBlank() -> base
        only -> "$base · $theme (only)"
        else -> "$base · $theme"
    }

    private fun tag(items: List<FeedItem>, label: String): List<FeedItem> =
        items.map { it.copy(sourceLabel = label, discoveryQuery = label) }

    /**
     * Applies scoped-theme rules to one creator's candidates.
     *
     * @param baseLabel exact label prefix, e.g. "@FiFqoYT" or "r/videos".
     */
    fun apply(
        candidates: List<FeedItem>,
        scopedThemes: List<ScopedTheme>,
        baseLabel: String,
        limit: Int,
        random: Random = Random(0),
    ): ScopedMixResult {
        if (limit <= 0) {
            return ScopedMixResult(emptyList(), 0, 0, baseLabel, "limit=0")
        }
        val themes = scopedThemes
            .mapNotNull { theme ->
                val q = theme.query.trim()
                if (q.isEmpty()) null else ScopedTheme(q, theme.onlyThisTheme)
            }
            .distinctBy { it.query.lowercase() }
        val pool = candidates.distinctBy { it.pageUrl }
        if (themes.isEmpty()) {
            val out = tag(pool.take(limit), baseLabel)
            return ScopedMixResult(
                items = out,
                matchedCount = 0,
                otherCount = out.size,
                label = baseLabel,
                status = "no themes: served ${out.size}/${pool.size}",
            )
        }

        val onlyThemes = themes.filter { it.onlyThisTheme }
        if (onlyThemes.isNotEmpty()) {
            val matched = ArrayList<Pair<FeedItem, ScopedTheme>>()
            for (item in pool) {
                val hit = matchesAny(item, onlyThemes) ?: continue
                matched += item to hit.first
            }
            val selected = matched.take(limit)
            val primaryTheme = onlyThemes.first().query
            val out = selected.map { (item, theme) ->
                val themeName = if (onlyThemes.size == 1) primaryTheme else theme.query
                item.copy(
                    sourceLabel = labelFor(baseLabel, themeName, only = true),
                    discoveryQuery = labelFor(baseLabel, themeName, only = true),
                )
            }
            val status = if (out.isEmpty()) {
                "strict only: 0/${pool.size} matched ${onlyThemes.joinToString(",") { it.query }}"
            } else {
                "strict only: ${out.size}/${pool.size} matched ${onlyThemes.joinToString(",") { it.query }}"
            }
            return ScopedMixResult(
                items = out,
                matchedCount = out.size,
                otherCount = 0,
                label = baseLabel,
                status = status,
            )
        }

        // Soft "Mostly" mix: ~75% theme matches + ~25% other videos from this
        // same creator/subreddit.
        val matched = ArrayList<Pair<FeedItem, ScopedTheme>>()
        val other = ArrayList<FeedItem>()
        for (item in pool) {
            val hit = matchesAny(item, themes)
            if (hit != null) matched += item to hit.first else other += item
        }
        val targetMatched = ((limit * 0.75).roundToInt().coerceAtLeast(1)).coerceAtMost(limit)
        val targetOther = limit - targetMatched
        val matchedTake = minOf(matched.size, maxOf(targetMatched, limit - other.size))
        val otherTake = minOf(other.size, limit - matchedTake)
        val finalMatched = minOf(matched.size, limit - otherTake)
        val chosenMatched = matched.take(finalMatched)
        val chosenOther = other.take(minOf(other.size, limit - chosenMatched.size))

        // Deterministic interleave: three matched then one other, with graceful
        // fill once either bucket runs out.
        val out = ArrayList<FeedItem>(limit)
        var mi = 0
        var oi = 0
        for (slot in 0 until limit) {
            val wantOther = slot % 4 == 3 && oi < chosenOther.size
            val pickMatched = when {
                mi >= chosenMatched.size -> false
                oi >= chosenOther.size -> true
                else -> !wantOther
            }
            if (pickMatched) {
                val (item, theme) = chosenMatched[mi++]
                val label = labelFor(baseLabel, theme.query, only = false)
                out += item.copy(sourceLabel = label, discoveryQuery = label)
            } else if (oi < chosenOther.size) {
                val item = chosenOther[oi++]
                out += item.copy(sourceLabel = baseLabel, discoveryQuery = baseLabel)
            } else {
                break
            }
        }
        // If limit > chosen buckets (empty pool), stay honest; no padding.
        val finalMatchedCount = out.count { it.sourceLabel != baseLabel }
        val finalOtherCount = out.size - finalMatchedCount
        val status = "mostly: matched=$finalMatchedCount other=$finalOtherCount " +
            "pool=${pool.size} availableMatched=${matched.size} availableOther=${other.size}"
        return ScopedMixResult(
            items = out,
            matchedCount = finalMatchedCount,
            otherCount = finalOtherCount,
            label = baseLabel,
            status = status,
        )
    }
}
