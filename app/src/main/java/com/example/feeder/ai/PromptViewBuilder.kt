package com.example.feeder.ai

import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import java.util.Locale
import kotlin.math.roundToInt

/** One eaten video as the prompt sees it (bounded, text only). */
data class PromptEvidence(
    val title: String,
    val creator: String,
    val platform: String,
    val durationSec: Int = 0,
    val tags: List<String> = emptyList(),
    val language: String = "",
) {
    companion object {
        fun from(event: StoredEatEvent, evidence: EatEvidence?): PromptEvidence =
            PromptEvidence(
                title = event.title,
                creator = event.creator,
                platform = event.platform,
                durationSec = evidence?.durationSec ?: 0,
                tags = evidence?.tags.orEmpty(),
                language = evidence?.language.orEmpty(),
            )
    }
}

/** Everything a task view may read. Note: no watch history by type. */
data class PromptContext(
    val image: UserImage = UserImage(),
    val menu: StoredUserProfile = StoredUserProfile(),
    val evidence: List<PromptEvidence> = emptyList(),
    val topicsToCategorize: List<StoredMenuItem> = emptyList(),
    /**
     * One-line-per-interest digest of ALL eats (3.1e). When present the model
     * reads the whole eat history through it instead of raw batches.
     */
    val digest: String = "",
    /** Topics the user blacklisted; a cook must never propose them. */
    val blacklist: List<String> = emptyList(),
    /**
     * The user's language filter codes (empty = all). A query generator must
     * invent searches a speaker of the allowed languages would type; the
     * filter itself stays user-owned.
     */
    val allowedLanguages: List<String> = emptyList(),
)

/** The bounded, rendered user view of one task. */
data class PromptView(
    val task: AiTask,
    val promptId: PromptId,
    val text: String,
    val estimatedTokens: Int,
    val truncated: Boolean,
    val includedSections: List<String>,
)

/**
 * Projects the user image into a task-specific, budgeted view (2.9c).
 *
 * The full image can hold hundreds of facets; a prompt never does. Sections
 * are priority-ordered and [PromptBudget] enforces the limit. Every string is
 * bounded before it can reach the model.
 */
object PromptViewBuilder {

    private const val MAX_PROFILE_FACETS = 24
    private const val MAX_MENU_FACETS = 30
    private const val MAX_SIGNATURES = 12
    private const val MAX_EVIDENCE = 20
    private const val MAX_TAGS = 8
    private const val MAX_TAG_CHARS = 30
    private const val MAX_TITLE_CHARS = 120
    private const val MAX_CREATOR_CHARS = 60
    private const val MAX_MENU_ITEMS = 40
    private const val MAX_TOPICS = 60
    private const val MAX_CATEGORIES = 40
    private const val MAX_QUERY_SEEDS = 12
    private const val WHITESPACE = "\\s+"

    fun build(
        task: AiTask,
        context: PromptContext,
        budgetChars: Int = PromptRegistry.budgetChars(task),
    ): PromptView {
        val sections = when (task) {
            AiTask.ProfileUpdate -> buildList {
                add(summarySection(context.image))
                if (context.digest.isNotBlank()) {
                    add(digestSection(context.digest))
                }
                // The batch eats are the point of this call: keep them before
                // the (already summarized) facets so a tight budget cannot cut them.
                add(evidenceSection(context.evidence))
                add(facetSection(context.image, MAX_PROFILE_FACETS))
                add(formatSection(context.image))
            }
            AiTask.MenuProposal -> listOf(
                summarySection(context.image),
                facetSection(context.image, MAX_MENU_FACETS),
                signatureSection(context.image, MAX_SIGNATURES),
                menuSection(context.menu),
            )
            AiTask.MenuRebuild -> buildList {
                if (context.digest.isNotBlank()) add(digestSection(context.digest))
                add(menuSection(context.menu))
                if (context.blacklist.isNotEmpty()) add(blacklistSection(context.blacklist))
            }
            AiTask.CategorizeTopics -> listOf(
                summarySection(context.image),
                topicSection(
                    topics = context.topicsToCategorize.ifEmpty {
                        context.menu.menuItems.filter { it.category.isBlank() }
                    },
                    menu = context.menu,
                ),
            )
            AiTask.GenerateQueries -> listOf(
                summarySection(context.image),
                querySection(context.image),
            )
            AiTask.RandomQueries -> buildList {
                if (context.menu.menuItems.isNotEmpty()) add(menuSection(context.menu))
                if (context.blacklist.isNotEmpty()) add(blacklistSection(context.blacklist))
                if (context.allowedLanguages.isNotEmpty()) add(languagesSection(context.allowedLanguages))
            }
        }
        val fitted = PromptBudget.fit(sections, budgetChars)
        return PromptView(
            task = task,
            promptId = PromptRegistry.promptId(task),
            text = fitted.text,
            estimatedTokens = fitted.estimatedTokens,
            truncated = fitted.truncated,
            includedSections = fitted.includedSections,
        )
    }

    // ------------------------------------------------------------------
    // Sections (priority order matters)
    // ------------------------------------------------------------------

    private fun summarySection(image: UserImage): PromptBudget.Section =
        PromptBudget.Section(
            id = "summary",
            required = true,
            text = buildString {
                append("PROFILE SUMMARY\n")
                append(image.summary.ifBlank { "(no profile yet)" })
                append("\nEats processed: ").append(image.builtFrom.eats)
                append(" | Generation: ").append(image.generation)
                if (image.formats.isNotEmpty()) {
                    append(" | Forms: ").append(formatDistribution(image.formats, 3))
                }
                if (image.languages.isNotEmpty()) {
                    append(" | Languages: ").append(formatDistribution(image.languages, 3))
                }
            },
        )

    private fun facetSection(image: UserImage, max: Int): PromptBudget.Section {
        val facets = image.facets
            .sortedWith(compareByDescending<UserFacet> { it.weight }.thenBy { it.label })
            .take(max)
        return PromptBudget.Section(
            id = "facets",
            text = buildString {
                append("TOP FACETS\n")
                if (facets.isEmpty()) {
                    append("(none)")
                } else {
                    facets.forEach {
                        append("- ").append(bounded(it.label, 60))
                        append(" [").append(it.kind).append("]")
                        append(" w=").append(fmt(it.weight))
                        append(" eats=").append(it.eats)
                        append(" conf=").append(fmt(it.confidence))
                        append('\n')
                    }
                }
            },
        )
    }

    private fun signatureSection(image: UserImage, max: Int): PromptBudget.Section {
        val labels = image.facets.associate { it.id to it.label }
        val signatures = image.signatures
            .sortedWith(compareByDescending<InterestSignature> { it.weight })
            .take(max)
        return PromptBudget.Section(
            id = "signatures",
            text = buildString {
                append("COMBINATIONS\n")
                if (signatures.isEmpty()) {
                    append("(none)")
                } else {
                    signatures.forEach { signature ->
                        val names = signature.facets.mapNotNull { labels[it] }
                        if (names.size < 2) return@forEach
                        append("- ").append(names.joinToString(" + "))
                        append(" w=").append(fmt(signature.weight))
                        append(" eats=").append(signature.eats)
                        append('\n')
                    }
                }
            },
        )
    }

    private fun formatSection(image: UserImage): PromptBudget.Section =
        PromptBudget.Section(
            id = "formats",
            text = buildString {
                append("FORMAT & LENGTH\n")
                append("Forms: ").append(
                    if (image.formats.isEmpty()) "(unknown)" else formatDistribution(image.formats, 6),
                )
                append("\nLength: avg ").append(formatDuration(image.length.averageSec.roundToInt()))
                append(" (n=").append(image.length.total).append(")")
                if (image.length.buckets.isNotEmpty()) {
                    append(" | ").append(
                        image.length.buckets.entries
                            .sortedByDescending { it.value }
                            .joinToString(", ") { "${it.key} ${it.value}" },
                    )
                }
                if (image.platforms.isNotEmpty()) {
                    append("\nPlatform mix: ").append(formatDistribution(image.platforms, 5))
                }
            },
        )

    private fun languagesSection(codes: List<String>): PromptBudget.Section =
        PromptBudget.Section(
            id = "languages",
            text = "LANGUAGES\nInvent queries a speaker of: " +
                codes.joinToString(", ") +
                ". Only content in these languages is served, so every query " +
                "must be a search these speakers would type.",
        )

    private fun digestSection(digest: String): PromptBudget.Section =
        PromptBudget.Section(
            id = "digest",
            required = true,
            text = "WHAT THE EATS SHOW\n" + digest.take(6_500),
        )

    private fun evidenceSection(evidence: List<PromptEvidence>): PromptBudget.Section =        PromptBudget.Section(
            id = "evidence",
            text = buildString {
                append("NEW EATS\n")
                if (evidence.isEmpty()) {
                    append("(none)")
                } else {
                    evidence.take(MAX_EVIDENCE).forEach { item ->
                        append("- \"").append(bounded(item.title, MAX_TITLE_CHARS)).append("\" by ")
                        append(bounded(item.creator, MAX_CREATOR_CHARS))
                        append(" [").append(item.platform)
                        if (item.durationSec > 0) {
                            append(", ").append(formatDuration(item.durationSec))
                        }
                        append("]")
                        if (item.tags.isNotEmpty()) {
                            append(" tags=").append(
                                item.tags.take(MAX_TAGS).joinToString(",") {
                                    bounded(it, MAX_TAG_CHARS)
                                },
                            )
                        }
                        if (item.language.isNotBlank()) {
                            append(" lang=").append(bounded(item.language, 16))
                        }
                        append('\n')
                    }
                }
            },
        )

    private fun menuSection(menu: StoredUserProfile): PromptBudget.Section =
        PromptBudget.Section(
            id = "menu",
            text = buildString {
                append("CURRENT MENU\n")
                if (menu.menuItems.isEmpty()) {
                    append("(empty)")
                } else {
                    menu.menuItems.take(MAX_MENU_ITEMS).forEach {
                        append("- ").append(bounded(it.id, 80))
                        append(" [").append(it.source)
                        if (it.locked) append(", locked")
                        append("] ")
                        append(bounded(it.topic, 60))
                        append(" | weight=").append(fmt(it.weight))
                        append(" | category=").append(
                            bounded(it.category.ifBlank { "-" }, 40),
                        )
                        append(" | portion=").append(it.portion)
                        append('\n')
                    }
                }
                append("Dials: comfort=").append(pct(menu.comfortMix))
                append("% long-form=").append(pct(menu.formatMix)).append('%')
            },
        )

    private fun topicSection(
        topics: List<StoredMenuItem>,
        menu: StoredUserProfile,
    ): PromptBudget.Section {
        val categories = menu.menuItems
            .map { it.category.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .take(MAX_CATEGORIES)
        return PromptBudget.Section(
            id = "topics",
            text = buildString {
                append("EXISTING CATEGORIES\n")
                append(if (categories.isEmpty()) "(none)" else categories.joinToString(", "))
                append("\nTOPICS TO CATEGORIZE\n")
                if (topics.isEmpty()) {
                    append("(none)")
                } else {
                    topics.take(MAX_TOPICS).forEach {
                        append("- ").append(bounded(it.id, 80))
                        append(": ").append(bounded(it.topic, 60))
                        append('\n')
                    }
                }
            },
        )
    }

    private fun blacklistSection(blacklist: List<String>): PromptBudget.Section =
        PromptBudget.Section(
            id = "avoid",
            text = buildString {
                append("AVOID (never propose these)\n")
                blacklist.take(30).forEach {
                    append("- ").append(bounded(it, 60)).append('\n')
                }
            },
        )

    private fun querySection(image: UserImage): PromptBudget.Section =
        PromptBudget.Section(
            id = "query_seeds",
            text = buildString {
                append("QUERY SEEDS\n")
                image.facets
                    .sortedWith(compareByDescending<UserFacet> { it.weight }.thenBy { it.label })
                    .take(MAX_QUERY_SEEDS)
                    .forEach {
                        append("- ").append(bounded(it.label, 60))
                        append(" (").append(it.kind).append(", w=").append(fmt(it.weight))
                        append(")\n")
                    }
                if (image.formats.isNotEmpty()) {
                    append("Preferred forms: ").append(formatDistribution(image.formats, 4))
                    append('\n')
                }
                if (image.suppressed.isNotEmpty()) {
                    append("Avoid: ").append(
                        image.suppressed.take(10).joinToString(", ") {
                            bounded(it.label, 60)
                        },
                    )
                }
            },
        )

    // ------------------------------------------------------------------
    // Formatting helpers
    // ------------------------------------------------------------------

    private fun formatDistribution(
        distribution: Map<String, Double>,
        limit: Int,
    ): String = distribution.entries
        .sortedWith(
            compareByDescending<Map.Entry<String, Double>> { it.value }
                .thenBy { it.key },
        )
        .take(limit)
        .joinToString(", ") { "${it.key} ${pct(it.value)}%" }

    private fun pct(value: Double): Int =
        ((if (value.isFinite()) value.coerceIn(0.0, 1.0) else 0.0) * 100).roundToInt()

    private fun fmt(value: Double): String =
        String.format(Locale.US, "%.2f", if (value.isFinite()) value else 0.0)

    private fun formatDuration(seconds: Int): String = when {
        seconds <= 0 -> "?"
        seconds < 60 -> "${seconds}s"
        seconds < 60 * 60 -> "${seconds / 60}m"
        else -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
    }

    private fun bounded(raw: String, maxChars: Int): String {
        val text = raw.replace(Regex(WHITESPACE), " ").trim()
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        if (maxChars <= 1) return text.take(maxChars)
        var end = maxChars - 1
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
        return text.substring(0, end).trimEnd() + "…"
    }
}
