package com.example.feeder.preference

import com.example.feeder.storage.FeedItem
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Policy for reserving discovery slots for "hidden gems" — videos the user
 * would never find through their own menu, with low view counts and topics
 * they've never considered.
 *
 * This is the anti-echo-chamber guardrail: no matter how strongly the user's
 * menu converges on a few topics, a fixed fraction of discovery always goes to
 * completely random, low-popularity content so the algorithm never traps the
 * user in their own taste bubble.
 */
object HiddenGemPolicy {

    /** Fraction of discovery slots reserved for hidden gems (10–15%). */
    const val HIDDEN_GEM_FRACTION = 0.12

    /** A video counts as a hidden gem when its view count is at or below this. */
    const val HIDDEN_GEM_MAX_VIEWS = 1000L

    /**
     * Given [allCandidates] (unplayed, non-rejected), pick a subset that
     * qualifies as hidden gems: low view count and/or topics not in the user's
     * current menu.
     */
    fun selectHiddenGems(
        allCandidates: List<FeedItem>,
        menuTopics: List<String>,
        maxGems: Int,
        random: Random = Random.Default,
    ): List<FeedItem> {
        if (allCandidates.isEmpty() || maxGems <= 0) return emptyList()

        val topicSet = menuTopics.map { it.lowercase() }.toSet()

        val gems = allCandidates.filter { item ->
            // 0 means "unknown", not "zero views": otherwise every platform
            // that hides view counts would be labelled a hidden gem.
            val isLowView = item.viewCount in 1..HIDDEN_GEM_MAX_VIEWS
            val text = "${item.title} ${item.creator}".lowercase()
            val isUnknownTopic = topicSet.none { topic -> topic.isNotEmpty() && text.contains(topic) }
            isLowView || isUnknownTopic
        }

        return gems.shuffled(random).take(maxGems)
    }

    /**
     * How many of [totalSlots] discovery slots should be hidden gems.
     * Always at least 1 when there are slots, so the feed never fully
     * converges on the user's existing menu.
     */
    fun hiddenGemSlotCount(totalSlots: Int): Int =
        if (totalSlots <= 0) 0 else maxOf(1, (totalSlots * HIDDEN_GEM_FRACTION).roundToInt()).coerceAtMost(totalSlots)
}
