package com.example.feeder.ai

import kotlinx.serialization.Serializable

/**
 * The persistent, bounded picture of what one user likes (2.9b).
 *
 * It is derived ONLY from explicit signals: eat events (plus their evidence
 * cards) and explicit user edits. It is never derived from watchtime,
 * completion, scroll depth or skips.
 *
 * Design:
 *  - the full image is a database of [UserFacet]s and [InterestSignature]s;
 *  - every prompt later receives only a bounded top-K view of it;
 *  - [UserImagePolicy] owns every cap, merge, hierarchy and weight rule;
 *  - [builtFrom] is a cursor over the merged eat log, so rebuilding is
 *    incremental and idempotent;
 *  - the user can read and edit it in Settings (2.9d).
 */
@Serializable
data class UserImage(
    val format: String = UserImagePolicy.FORMAT,
    val version: Int = UserImagePolicy.VERSION,
    val generation: Long = 0,
    /** Cursor into the merged (oldest-first) eat log. */
    val builtFrom: ProfileCursor = ProfileCursor(),
    /** Short prose anchor; always the first thing a prompt sees. */
    val summary: String = "",
    /** "heuristic" or "model" - who wrote [summary]. */
    val summarySource: String = SUMMARY_HEURISTIC,
    val facets: List<UserFacet> = emptyList(),
    /** Combinations such as "Rain World + speedrun" that a flat tag loses. */
    val signatures: List<InterestSignature> = emptyList(),
    /** Content-form shares: lets_play, tutorial, documentary, ... */
    val formats: Map<String, Double> = emptyMap(),
    val length: LengthProfile = LengthProfile(),
    val languages: Map<String, Double> = emptyMap(),
    /** Context only (availability/diversity), never a taste proxy by itself. */
    val platforms: Map<String, Double> = emptyMap(),
    /** User vetoes: hidden/removed topics the model must not re-add at once. */
    val suppressed: List<SuppressedFacet> = emptyList(),
    val updatedAt: Long = 0,
) {
    companion object {
        const val SUMMARY_HEURISTIC = "heuristic"
        const val SUMMARY_MODEL = "model"
    }
}

/** How much of the eat log has been folded into the image. */
@Serializable
data class ProfileCursor(
    val eats: Int = 0,
    val lastEatAt: Long = 0,
)

/**
 * One learned topic. [weight] is an absolute 0..1 evidence strength (not a
 * share that shrinks as the profile grows); [confidence] expresses how much
 * evidence backs it.
 */
@Serializable
data class UserFacet(
    val id: String = "",
    val kind: String = FacetKind.TOPIC,
    val label: String = "",
    val aliases: List<String> = emptyList(),
    /** Parent facet id for the open-vocabulary hierarchy (depth <= 4). */
    val parent: String = "",
    val weight: Double = 0.0,
    val confidence: Double = 0.0,
    /**
     * Weight contributed by a local-model proposal (3.1b). Evidence always
     * wins: the effective weight is max(evidence weight, decayed model weight),
     * so a model topic can never outrank a genuinely eaten one and fades away
     * unless the user eats matching videos.
     */
    val modelWeight: Double = 0.0,
    val eats: Int = 0,
    val negative: Int = 0,
    val lastSeen: Long = 0,
    val state: String = FacetState.ACTIVE,
    /** Eat event ids used as "why" evidence in the profile viewer. */
    val exemplars: List<String> = emptyList(),
    /** Key into feed_embeddings.json once embeddings exist. */
    val embeddingKey: String = "",
    /**
     * Set when the user explicitly edits this facet (rename, alias). A cook
     * rebuild keeps it even when no model weight backs it (3.1d).
     */
    val userEdited: Boolean = false,
)

/**
 * A repeated co-occurrence of 2-3 facets ("Rain World" + "speedrun").
 * Captures the difference between a subject and the *way* it is enjoyed.
 */
@Serializable
data class InterestSignature(
    /** Sorted, distinct facet ids. */
    val facets: List<String> = emptyList(),
    val weight: Double = 0.0,
    val eats: Int = 0,
    val confidence: Double = 0.0,
    val lastSeen: Long = 0,
)

/** Duration distribution and a running average (seconds). */
@Serializable
data class LengthProfile(
    val total: Int = 0,
    val averageSec: Double = 0.0,
    /** bite / small / medium / long / feast -> eat count. */
    val buckets: Map<String, Int> = emptyMap(),
)

/** An explicit user veto on a topic (removed or "not interested"). */
@Serializable
data class SuppressedFacet(
    val facetId: String = "",
    val label: String = "",
    val reason: String = "",
    /** Epoch ms; 0 means "until enough new evidence arrives". */
    val until: Long = 0,
)

/** Fixed vocabulary of facet roles; topics themselves stay open. */
object FacetKind {
    const val SUBJECT = "subject"
    const val FORM = "form"
    const val MODIFIER = "modifier"
    const val CREATOR = "creator"
    const val LANGUAGE = "language"
    const val LENGTH = "length"
    const val PLATFORM = "platform"
    const val DOMAIN = "domain"
    const val TOPIC = "topic"

    val all: Set<String> = setOf(
        SUBJECT, FORM, MODIFIER, CREATOR, LANGUAGE, LENGTH, PLATFORM, DOMAIN, TOPIC,
    )
}

object FacetState {
    const val ACTIVE = "active"
    const val DORMANT = "dormant"
    const val MERGED = "merged"

    val all: Set<String> = setOf(ACTIVE, DORMANT, MERGED)
}

/** Duration buckets shared by the image and the menu portion model. */
object LengthBuckets {
    const val BITE = "bite"
    const val SMALL = "small"
    const val MEDIUM = "medium"
    const val LONG = "long"
    const val FEAST = "feast"

    val all: Set<String> = setOf(BITE, SMALL, MEDIUM, LONG, FEAST)
}

/** One proposed label from the heuristic (or later LLM) extractor. */
data class ProfileObservation(
    val label: String,
    val kind: String = FacetKind.TOPIC,
    val parentLabel: String = "",
    /** 0..1; multi-word/primary observations are more specific than keywords. */
    val confidence: Double = 1.0,
)

/** Everything one eat contributes to the image. */
data class EatObservation(
    val observations: List<ProfileObservation> = emptyList(),
    val exemplar: String = "",
    val timestamp: Long = 0,
    /** Content-form key (lets_play, tutorial, ...); empty = unknown. */
    val format: String = "",
    val durationSec: Int = 0,
    val language: String = "",
    val platform: String = "",
)
