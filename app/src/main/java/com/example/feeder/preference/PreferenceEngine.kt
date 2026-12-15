package com.example.feeder.preference

import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import kotlin.math.roundToInt

/**
 * The user's evolving taste profile — what they like, learned exclusively from
 * explicit "eat" (double-tap) signals.
 *
 * This is intentionally decoupled from any ML/embedding backend so we can
 * swap in smarter implementations (local LLM, sentence embeddings, ...) without
 * touching the feed UI or discovery pipeline.
 *
 * Core contract (non-negotiable, documented in README):
 *   - Learns ONLY from eat events (double-tap = "I like this").
 *   - NEVER infers preference from watchtime, completion rate, scroll depth,
 *     or any other hidden engagement metric. Watch time is not a vote.
 *   - Every topic in the menu is transparent and user-editable.
 */
sealed interface PreferenceEngine {

    /** The current user profile (menu + stats). */
    val userProfile: StoredUserProfile

    /** All eat events recorded so far. */
    val eatEvents: List<StoredEatEvent>

    /**
     * Process a new eat event and update the menu. Called by the repository
     * whenever the user double-taps a video.
     */
    suspend fun onEat(event: StoredEatEvent)

    /**
     * Score an unplayed candidate against the user's menu.
     * Higher = more relevant to the user's current tastes.
     * Implementations may return 0.0 for completely unknown content —
     * the feed layer is responsible for hidden-gem slots.
     */
    fun scoreCandidate(item: FeedItem): Double

    /**
     * Topics currently in the user's menu, sorted by weight (descending).
     * Used by the Menu UI (Phase 2.6) and the algorithm transparency panel.
     */
    fun menuTopics(): List<MenuTopic>

    /** Manually add / edit / remove a topic (user-controlled). */
    suspend fun setMenuItems(items: List<StoredMenuItem>)

    /**
     * Replace the full persisted profile after an explicit menu edit
     * (menu items, global dials, stats). Keeps the live engine in sync with
     * what the Menu UI saved so the next eat cannot overwrite newer settings.
     */
    suspend fun updateProfile(profile: StoredUserProfile)

    /** Total lifetime eats. */
    fun totalEats(): Int
}

/** A topic in the user's menu, with its learned weight. */
data class MenuTopic(
    val id: String,
    val topic: String,
    /** 0.0–1.0. Derived from eat frequency; higher = stronger preference. */
    val weight: Double,
    val eatCount: Int,
    val source: String, // "AUTO" (learned) or "USER" (manual)
    val lastEaten: Long,
)

/**
 * Neutral baseline engine that learns from keywords extracted from eaten
 * video titles/creators. No ML, no embeddings — just transparent string
 * matching. Good enough for first-run while the local LLM/embedding backend
 * is being integrated.
 *
 * This is the implementation that ships in 2.5c. Later phases swap in
 * [EmbeddingPreferenceEngine] (all-MiniLM-L6-v2) and [LLMPreferenceEngine]
 * without changing any caller.
 */
class SimplePreferenceEngine(
    private val profile: StoredUserProfile,
    private val events: List<StoredEatEvent>,
) : PreferenceEngine {

    override val userProfile: StoredUserProfile get() = currentProfile
    override val eatEvents: List<StoredEatEvent> = events

    private var currentProfile: StoredUserProfile

    init {
        currentProfile = profile
    }

    override suspend fun onEat(event: StoredEatEvent) {
        val keywords = extractNichePhrases(event.title, event.creator)
        if (keywords.isEmpty()) {
            // Still count the eat even if we can't extract a topic.
            currentProfile = currentProfile.copy(
                totalEats = currentProfile.totalEats + 1,
                lastUpdated = event.timestamp,
            )
            return
        }

        // Use the most specific (longest) keyword as the primary topic.
        val primaryTopic = keywords.maxByOrNull { it.length } ?: keywords.first()
        val existingIndex =
            currentProfile.menuItems.indexOfFirst { it.topic.equals(primaryTopic, ignoreCase = true) }

        val updatedMenuItems = if (existingIndex >= 0) {
            val existing = currentProfile.menuItems[existingIndex]
            currentProfile.menuItems.toMutableList().apply {
                set(
                    existingIndex,
                    existing.copy(
                        eatCount = existing.eatCount + 1,
                        lastEaten = event.timestamp,
                        weight = recalculateWeight(existing.eatCount + 1, currentProfile.totalEats + 1),
                    ),
                )
            }
        } else {
            currentProfile.menuItems +
                StoredMenuItem(
                    id = java.util.UUID.randomUUID().toString(),
                    topic = primaryTopic,
                    weight = recalculateWeight(1, currentProfile.totalEats + 1),
                    source = "AUTO",
                    eatCount = 1,
                    lastEaten = event.timestamp,
                )
        }

        // Also record secondary keywords as weaker associations.
        val secondaryTopics = keywords.drop(1).take(3)
        var finalMenuItems = updatedMenuItems.toMutableList()
        for (secondary in secondaryTopics) {
            val secIndex = finalMenuItems.indexOfFirst { it.topic.equals(secondary, ignoreCase = true) }
            if (secIndex < 0) {
                finalMenuItems += StoredMenuItem(
                    id = java.util.UUID.randomUUID().toString(),
                    topic = secondary,
                    weight = recalculateWeight(1, currentProfile.totalEats + 1) * 0.5,
                    source = "AUTO",
                    eatCount = 1,
                    lastEaten = event.timestamp,
                )
            }
        }

        currentProfile = currentProfile.copy(
            menuItems = finalMenuItems,
            totalEats = currentProfile.totalEats + 1,
            lastUpdated = event.timestamp,
        )
    }

    override fun scoreCandidate(item: FeedItem): Double {
        if (currentProfile.menuItems.isEmpty()) return 0.0
        val text = "${item.title} ${item.creator}".lowercase()
        var score = 0.0
        for (menuItem in currentProfile.menuItems) {
            val topicLower = menuItem.topic.lowercase()
            if (topicLower.isNotEmpty() && text.contains(topicLower)) {
                // Niche exact-phrase matches score much higher than generic
                // single-word matches — a "rain world playthrough" eat should
                // outweigh a generic "gaming" eat.
                val specificityBonus = if (topicLower.contains(" ")) 1.5 else 1.0
                score += menuItem.weight * specificityBonus
            }
        }
        return score.coerceIn(0.0, 1.0)
    }

    override fun menuTopics(): List<MenuTopic> =
        currentProfile.menuItems
            .map { MenuTopic(it.id, it.topic, it.weight, it.eatCount, it.source, it.lastEaten) }
            .sortedByDescending { it.weight }

    override suspend fun setMenuItems(items: List<StoredMenuItem>) {
        currentProfile = currentProfile.copy(
            menuItems = items,
            lastUpdated = System.currentTimeMillis(),
        )
    }

    override suspend fun updateProfile(profile: StoredUserProfile) {
        currentProfile = profile
    }

    override fun totalEats(): Int = currentProfile.totalEats

    // ------------------------------------------------------------------
    // Private helpers
    // ------------------------------------------------------------------

    private fun recalculateWeight(eatCount: Int, totalEats: Int): Double =
        if (totalEats <= 0) 0.0 else (eatCount.toDouble() / totalEats.toDouble()).coerceIn(0.0, 1.0)

    /**
     * Extract niche, multi-word phrases from title + creator instead of just
     * single stop-word-filtered tokens.
     *
     * Examples:
     *   "Rain World speedrun part 12"      → ["rain world speedrun", "rain world", "speedrun"]
     *   "Modded Binding of Isaac run"     → ["modded binding of isaac", "binding of isaac", "modded"]
     *   "How to grow a baobab tree"       → ["how to grow a baobab tree", "grow a baobab", "baobab tree"]
     *   "Underground cloud rap mixtape"   → ["underground cloud rap", "cloud rap", "underground"]
     *   "Documentary about Bangladesh"    → ["documentary about bangladesh", "bangladesh"]
     *
     * This lets the menu capture root-level preferences ("binding of isaac")
     * instead of collapsing everything into generic buckets ("gaming").
     */
    private fun extractNichePhrases(title: String, creator: String): List<String> {
        val stopWords = setOf(
            "the", "a", "an", "and", "or", "but", "in", "on", "at", "to", "for",
            "of", "with", "by", "is", "are", "was", "were", "be", "been", "being",
            "have", "has", "had", "do", "does", "did", "will", "would", "could",
            "should", "may", "might", "must", "shall", "can", "this", "that",
            "these", "those", "i", "you", "he", "she", "it", "we", "they",
            "what", "which", "who", "when", "where", "why", "how", "all", "each",
            "few", "more", "most", "other", "some", "any", "such", "no", "nor",
            "not", "only", "own", "same", "so", "than", "too", "very", "just",
            "part", "episode", "video", "full", "hd", "official",
        )
        val text = "$title $creator".lowercase()
        val tokens = text.split(Regex("\\W+")).filter { it.isNotEmpty() }

        // Build n-grams (2-4 words) first — these capture niche specificity.
        val phrases = mutableListOf<String>()
        for (n in 4 downTo 2) {
            for (i in 0 until tokens.size - n + 1) {
                val phraseTokens = tokens.subList(i, i + n)
                if (phraseTokens.all { it.length >= 2 && it !in stopWords }) {
                    phrases += phraseTokens.joinToString(" ")
                }
            }
        }
        // Then single meaningful tokens.
        val singleTokens = tokens.filter { it.length >= 3 && it !in stopWords }

        // Deduplicate, preferring longer/more specific phrases first.
        val all = (phrases + singleTokens).distinct()
        return all.take(8)
    }
}

/**
 * Factory: creates the right engine based on what's available on the device.
 *
 * Phase 2.5c ships SimplePreferenceEngine. Phase 3 adds EmbeddingPreferenceEngine
 * (all-MiniLM-L6-v2) and LLMPreferenceEngine (local LLM) behind this same
 * interface, so the rest of the app never changes.
 */
object PreferenceEngineFactory {

    /**
     * Create an engine from a persisted profile + eat events.
     * [preferEmbeddings] is reserved for Phase 3 — for now it always returns
     * SimplePreferenceEngine until the TFLite/ONNX embedding model is bundled.
     */
    fun create(
        profile: StoredUserProfile,
        events: List<StoredEatEvent>,
        preferEmbeddings: Boolean = false,
    ): PreferenceEngine {
        // Phase 3 hook: return EmbeddingPreferenceEngine when the model is bundled.
        // For 2.5c we always use SimplePreferenceEngine (no ML).
        return SimplePreferenceEngine(profile, events)
    }
}
