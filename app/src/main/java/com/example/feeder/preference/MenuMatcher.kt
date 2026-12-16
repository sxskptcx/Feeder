package com.example.feeder.preference

import com.example.feeder.storage.StoredMenuItem

/**
 * Shared topic matcher used by the menu learner ([SimplePreferenceEngine]) and
 * the curator ([CurationPolicy]).
 *
 * Phase 2.9e: matching is token-boundary aware, so a menu topic "cat" matches
 * "cat video" but no longer "concatenate" (a limitation listed in README 12.12).
 * Multi-word niche phrases keep their 1.5x specificity bonus over single words.
 * Pure JVM: no Android, no model, no watchtime - only the video's own text and
 * the user's explicit menu.
 */
object MenuMatcher {

    /** Multi-word topics are more specific than single words. */
    const val PHRASE_SPECIFICITY = 1.5

    /** One menu item that matched a piece of text. */
    data class TopicMatch(
        val menuItem: StoredMenuItem,
        /** 1.0 for a single word, [PHRASE_SPECIFICITY] for a multi-word phrase. */
        val specificity: Double,
        /** weight * specificity (uncapped; the caller caps the total). */
        val contribution: Double,
    )

    /**
     * Every menu item whose topic occurs in [text] on token boundaries.
     * Items with blank topics are skipped; each item matches at most once
     * even if the phrase occurs several times.
     */
    fun matches(text: String, menuItems: List<StoredMenuItem>): List<TopicMatch> {
        val haystack = text.lowercase()
        if (haystack.isBlank() || menuItems.isEmpty()) return emptyList()
        val result = ArrayList<TopicMatch>(menuItems.size)
        for (item in menuItems) {
            val topic = item.topic.trim().lowercase()
            if (topic.isEmpty()) continue
            if (!containsWord(haystack, topic)) continue
            val weight = if (item.weight.isFinite()) item.weight.coerceIn(0.0, 1.0) else 0.0
            val specificity = if (topic.contains(' ')) PHRASE_SPECIFICITY else 1.0
            result += TopicMatch(item, specificity, weight * specificity)
        }
        return result
    }

    /** Sum of all contributions, capped to 0..1 (never NaN). */
    fun score(text: String, menuItems: List<StoredMenuItem>): Double =
        matches(text, menuItems)
            .sumOf { it.contribution }
            .coerceIn(0.0, 1.0)

    /**
     * True when [phrase] occurs in the already-lowercased [haystack] and is not
     * glued to a letter or digit on either side ("art" finds the standalone
     * word in "article art" via the second occurrence).
     */
    fun containsWord(haystack: String, phrase: String): Boolean {
        if (phrase.isEmpty() || haystack.isEmpty()) return false
        var start = haystack.indexOf(phrase)
        while (start >= 0) {
            val end = start + phrase.length
            val beforeOk = start == 0 || !haystack[start - 1].isLetterOrDigit()
            val afterOk = end == haystack.length || !haystack[end].isLetterOrDigit()
            if (beforeOk && afterOk) return true
            start = haystack.indexOf(phrase, start + 1)
        }
        return false
    }
}
