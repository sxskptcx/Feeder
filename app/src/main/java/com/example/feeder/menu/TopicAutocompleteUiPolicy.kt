package com.example.feeder.menu

import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntitySuggestion

/** Result of applying one autocomplete suggestion to a topic add/edit draft. */
data class TopicSuggestionSelection(
    val topic: String,
    val category: String,
)

/**
 * Pure UI-helper rules for Menu's live FTS5 topic autocomplete:
 * debounce/eligibility, category pre-fill without overwriting manual input, and
 * compact metadata labels (kind/domain/year only — no source IDs or AI badges).
 */
object TopicAutocompleteUi {
    const val MIN_QUERY_CHARS: Int = 2
    const val DEBOUNCE_MS: Long = 150L
    const val MAX_SUGGESTIONS: Int = 8

    /** Ignore short/blank queries while the user is still typing. */
    fun shouldRequest(query: String): Boolean {
        val trimmed = query.trim()
        if (trimmed.length < MIN_QUERY_CHARS) return false
        return trimmed.count { it.isLetterOrDigit() } >= MIN_QUERY_CHARS
    }

    /**
     * Fills the topic name from [suggestion] and pre-selects its category ONLY
     * when the user has not manually edited the category; a blank suggested
     * category never wipes an existing category.
     */
    fun applySuggestion(
        currentCategory: String,
        categoryManuallyEdited: Boolean,
        suggestion: EntitySuggestion,
    ): TopicSuggestionSelection {
        val topic = MenuPolicy.normalizeTopic(suggestion.name)
            .take(MenuPolicy.MAX_TOPIC_LENGTH)
            .trim()
        val category = if (categoryManuallyEdited) {
            currentCategory
        } else {
            suggestion.suggestedCategory.trim()
                .take(MenuPolicy.MAX_CATEGORY_LENGTH)
                .ifBlank { currentCategory }
        }
        return TopicSuggestionSelection(topic = topic, category = category)
    }

    fun kindLabel(kind: String): String = when (kind.trim().lowercase()) {
        EntityKinds.GAME -> "Game"
        EntityKinds.MUSIC_ARTIST -> "Artist"
        EntityKinds.ALBUM -> "Album"
        EntityKinds.FILM -> "Film"
        EntityKinds.TV_SHOW -> "TV show"
        EntityKinds.ANIME -> "Anime"
        EntityKinds.BOOK -> "Book"
        EntityKinds.ATHLETE -> "Athlete"
        EntityKinds.TEAM -> "Team"
        EntityKinds.CREATOR -> "Creator"
        EntityKinds.TECH -> "Tech"
        EntityKinds.SCIENCE -> "Science"
        EntityKinds.HISTORY -> "History"
        EntityKinds.PLACE -> "Place"
        EntityKinds.TOPIC -> "Topic"
        else -> "Item"
    }

    fun suggestionMeta(suggestion: EntitySuggestion): String {
        val base = "${kindLabel(suggestion.kind)} · ${suggestion.domain.trim()}"
        val year = suggestion.releaseYear
        return if (year != null && year in 1000..2100) "$base · $year" else base
    }
}
