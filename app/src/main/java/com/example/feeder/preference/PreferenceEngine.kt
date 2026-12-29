package com.example.feeder.preference

import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile

/**
 * The user's evolving taste profile — what they like, learned exclusively from
 * explicit "eat" (double-tap) signals.
 *
 * This is intentionally decoupled from the scoring implementation so the feed
 * UI and discovery pipeline depend only on this transparent contract.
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
    val source: String, // "AI" (auto-organized/legacy marker) or "USER" (manual)
    val lastEaten: Long,
)

/**
 * Deterministic preference engine that scores candidates by keyword matching
 * against the user's menu topics and categories using transparent lexical
 * string matching.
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
        // 3.1c: an eat is evidence, not a menu edit. The menu is written only
        // by an explicit auto-organize run or by the user; a single eat can no
        // longer create a permanent n-gram topic ("https", "think", ...).
        currentProfile = currentProfile.copy(
            totalEats = currentProfile.totalEats + 1,
            lastUpdated = event.timestamp,
        )
    }

    override fun scoreCandidate(item: FeedItem): Double =
        // Shared with the curator (2.9e): token-boundary matching with a 1.5x
        // specificity bonus for multi-word niche phrases, capped to 0..1.
        MenuMatcher.score("${item.title} ${item.creator}", currentProfile.menuItems)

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

}

/** Factory for the deterministic [SimplePreferenceEngine]. */
object PreferenceEngineFactory {

    /** Create an engine from a persisted profile + eat events. */
    fun create(
        profile: StoredUserProfile,
        events: List<StoredEatEvent>,
    ): PreferenceEngine = SimplePreferenceEngine(profile, events)
}
