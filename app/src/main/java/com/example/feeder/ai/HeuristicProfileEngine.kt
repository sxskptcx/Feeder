package com.example.feeder.ai

import com.example.feeder.preference.NichePhraseExtractor
import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent

/**
 * Deterministic, model-free understanding of one eat (2.9b).
 *
 * It only proposes observations; [UserImagePolicy] decides what they do to the
 * image. Input is the explicit eat event plus its bounded evidence card -
 * never watchtime or any hidden engagement signal.
 */
class HeuristicProfileEngine {

    /** One recognizable content form, e.g. lets_play / tutorial. */
    data class ContentForm(val key: String, val label: String)

    /**
     * Turns one eat into observations and context. Evidence may be null
     * (legacy eat); the event itself is always enough to learn something.
     */
    fun observe(event: StoredEatEvent, evidence: EatEvidence?): EatObservation {
        val text = buildString {
            append(event.title)
            append(' ')
            append(event.creator)
            append(' ')
            append(evidence?.description.orEmpty())
            append(' ')
            append(evidence?.tags?.joinToString(" ").orEmpty())
            append(' ')
            append(evidence?.categories?.joinToString(" ").orEmpty())
        }
        val form = classifyForm(text)
        val observations = ArrayList<ProfileObservation>()

        if (form != null) {
            observations += ProfileObservation(
                label = form.label,
                kind = FacetKind.FORM,
                confidence = 0.9,
            )
        }

        val phrases = NichePhraseExtractor.extract(event.title, event.creator)
        phrases.take(4).forEachIndexed { index, phrase ->
            observations += ProfileObservation(
                label = bounded(phrase),
                kind = if (index == 0) FacetKind.SUBJECT else FacetKind.TOPIC,
                confidence = if (index == 0) 1.0 else 0.5,
            )
        }

        val creator = bounded(event.creator)
        val phraseLabels = phrases.mapTo(HashSet()) { UserImagePolicy.canonicalLabel(it) }
        if (creator.length >= 3 &&
            UserImagePolicy.canonicalLabel(creator) !in phraseLabels
        ) {
            observations += ProfileObservation(
                label = creator,
                kind = FacetKind.CREATOR,
                confidence = 0.4,
            )
        }

        evidence?.tags?.take(6)?.forEach { tag ->
            observations += ProfileObservation(
                label = bounded(tag),
                kind = FacetKind.MODIFIER,
                confidence = 0.3,
            )
        }

        return EatObservation(
            observations = observations.distinctBy {
                it.kind to UserImagePolicy.canonicalLabel(it.label)
            },
            exemplar = EatEnrichmentPolicy.eventKey(event),
            timestamp = event.timestamp.coerceAtLeast(0),
            format = form?.key.orEmpty(),
            durationSec = evidence?.durationSec ?: 0,
            language = evidence?.language.orEmpty(),
            platform = event.platform,
        )
    }

    /**
     * First matching rule wins. Rules are ordered from the most specific
     * intent (a tutorial is a tutorial even when the game is a let's play)
     * to the broadest (gameplay is the fallback form).
     */
    fun classifyForm(text: String): ContentForm? {
        val lower = text.lowercase()
        return FORM_RULES.firstOrNull { rule ->
            rule.keywords.any { lower.contains(it) }
        }?.form
    }

    private fun bounded(raw: String): String =
        raw.trim().take(UserImagePolicy.MAX_LABEL_CHARS)

    private data class FormRule(
        val form: ContentForm,
        val keywords: List<String>,
    )

    companion object {
        private val FORM_RULES = listOf(
            FormRule(
                ContentForm("tutorial", "Tutorial"),
                listOf("tutorial", "how to", "guide", "explained", "step by step"),
            ),
            FormRule(
                ContentForm("documentary", "Documentary"),
                listOf("documentary", "video essay", "deep dive", "essay"),
            ),
            FormRule(
                ContentForm("review", "Review"),
                listOf("review", "unboxing", "first look"),
            ),
            FormRule(
                ContentForm("rant", "Rant"),
                listOf("rant", "hot take", "opinion"),
            ),
            FormRule(
                ContentForm("music", "Music"),
                listOf("official video", "music video", "mixtape", "album", "song"),
            ),
            FormRule(
                ContentForm("comedy", "Comedy"),
                listOf("comedy", "funny", "skit", "stand up"),
            ),
            FormRule(
                ContentForm("talk", "Talk"),
                listOf("podcast", "interview", "conversation"),
            ),
            FormRule(
                ContentForm("news", "News"),
                listOf("news", "breaking", "report"),
            ),
            FormRule(
                ContentForm("lecture", "Lecture"),
                listOf("lecture", "lesson", "course", "class"),
            ),
            FormRule(
                ContentForm("vlog", "Vlog"),
                listOf("vlog", "day in my life", "travel vlog"),
            ),
            FormRule(
                ContentForm("lets_play", "Let's play"),
                listOf("let's play", "lets play", "gameplay", "playthrough", "walkthrough", "speedrun", "speed run"),
            ),
        )
    }
}
