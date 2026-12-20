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
    val menu: StoredUserProfile = StoredUserProfile(),
    val evidence: List<PromptEvidence> = emptyList(),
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
 * Projects the user's menu and explicit eat evidence into a task-specific,
 * budgeted view. Sections are priority-ordered and [PromptBudget] enforces the
 * limit. Every string is bounded before it can reach the model.
 */
object PromptViewBuilder {

    private const val MAX_EVIDENCE = 20
    private const val MAX_TAGS = 8
    private const val MAX_TAG_CHARS = 30
    private const val MAX_TITLE_CHARS = 120
    private const val MAX_CREATOR_CHARS = 60
    private const val MAX_MENU_ITEMS = 40
    private const val MAX_QUERY_MENU_ITEMS = 16
    private const val MAX_QUERY_EVIDENCE = 8
    private const val WHITESPACE = "\\s+"

    fun build(
        task: AiTask,
        context: PromptContext,
        budgetChars: Int = PromptRegistry.budgetChars(task),
    ): PromptView {
        val sections = when (task) {
            AiTask.MenuRebuild -> buildList {
                if (context.digest.isNotBlank()) add(digestSection(context.digest))
                add(menuSection(context.menu))
                if (context.blacklist.isNotEmpty()) add(blacklistSection(context.blacklist))
            }
            AiTask.RandomQueries -> buildList {
                // Language rules and dials come first so a long menu can never
                // truncate them out of the bounded prompt.
                if (context.allowedLanguages.isNotEmpty()) add(languagesSection(context.allowedLanguages))
                add(queryDialsSection(context.menu))
                add(queryOutputSection())
                if (context.menu.menuItems.isNotEmpty()) add(queryMenuSection(context.menu))
                if (context.evidence.isNotEmpty()) add(queryEvidenceSection(context.evidence))
                if (context.blacklist.isNotEmpty()) add(blacklistSection(context.blacklist))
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

    /**
     * Conditional second naming pass over a validated menu. Only called when
     * [MenuRebuildPolicy.needsPolish] says the menu is large or messy.
     */
    fun polishMenu(output: MenuRebuildOutput): PromptView {
        val listing = output.items.joinToString("\n") {
            "- ${it.topic} [${it.category} / ${it.subcategory}]"
        }
        val text = buildString {
            append("POLISH THIS MENU (rename only, keep every item)\n")
            append(listing).append("\n\n")
            append("Rules: keep the same number of items and their category; ")
            append("subcategory = the ENTITY (a game, show, creator, tool, animal; 1-3 words); ")
            append("topic = the LEAF (the specific angle; 1-3 words, never repeats the entity). ")
            append("Examples: \"Minecraft Speedrun World Record\" -> subcategory \"Minecraft\", topic \"speedrun\"; ")
            append("\"Big Bang Theory Cold Opens\" -> subcategory \"Big Bang Theory\", topic \"cold opens\". ")
            append("Never use gameplay, compilation, music, programming, technology or animal behavior as a subcategory. ")
            append("Return {\"task\":\"menu_rebuild\",\"items\":[{\"topic\":...,\"subcategory\":...,")
            append("\"category\":...,\"portion\":1-5,\"weight\":0.0-1.0}]} and nothing else.")
        }
        return PromptView(
            task = AiTask.MenuRebuild,
            promptId = PromptId("menu-polish", 2),
            text = text,
            estimatedTokens = text.length / 4,
            truncated = false,
            includedSections = listOf("polish"),
        )
    }

    // ------------------------------------------------------------------
    // Sections (priority order matters)
    // ------------------------------------------------------------------

    private fun languagesSection(codes: List<String>): PromptBudget.Section {
        val labels = codes.map { code ->
            val option = com.example.feeder.language.LanguageCatalog.find(code)
            if (option != null) "${option.name} ($code)" else code
        }
        return PromptBudget.Section(
            id = "languages",
            required = true,
            text = buildString {
                append("ALLOWED LANGUAGES\n")
                append(labels.joinToString(", "))
                append("\nEvery query must be a real search phrase a speaker of one of ")
                append("these languages would type, written in that language. ")
                append("Pair CURRENT MENU topics with allowed-language phrasing ")
                append("(keep topic names/proper nouns unchanged) instead of literally ")
                append("translating menu jargon. Pair menu topics or recent eat ")
                append("interests with natural wording; never invent off-language queries.")
            },
        )
    }

    /**
     * The user dials, stated explicitly for the query generator:
     * comfortMix splits menu-derived vs unrelated queries; formatMix tunes
     * pacing between quick clips and long documentaries; popularityMix tunes
     * niche/low-view versus very popular queries.
     */
    private fun queryDialsSection(menu: StoredUserProfile): PromptBudget.Section {
        val comfort = pct(menu.comfortMix)
        val format = pct(menu.formatMix)
        val popularity = pct(menu.popularityMix)
        val menuShare = if (menu.menuItems.isEmpty()) 0 else comfort
        val formatRule = when {
            format >= 65 -> "mostly long documentaries, deep dives, full episodes, essays"
            format <= 35 -> "mostly quick clips, shorts, highlights, fast moments"
            else -> "a balanced mix of quick clips and long documentaries/deep dives"
        }
        val popularityRule = when {
            popularity >= 65 -> "favor broadly popular, viral topics and mainstream hits"
            popularity <= 35 -> "favor obscure, niche, low-view, hidden-gem discoveries"
            else -> "mix popular and niche topics"
        }
        return PromptBudget.Section(
            id = "dials",
            required = true,
            text = buildString {
                append("QUERY MIX DIALS\n")
                if (menu.menuItems.isEmpty()) {
                    append("Comfort ").append(comfort).append("%: menu is empty, so ")
                    append("all queries should be unrelated random discoveries.\n")
                } else {
                    append("Comfort ").append(comfort).append("%: about ").append(menuShare)
                    append("% of queries grow from CURRENT MENU / RECENT EATS ")
                    append("(heavier menu weight = more queries); about ")
                    append((100 - menuShare).coerceAtLeast(0))
                    append("% are unrelated random discoveries across other domains, eras and niches.\n")
                }
                append("Format ").append(format).append("% long-form: ").append(formatRule).append(".\n")
                append("Popularity ").append(popularity).append("% popular: ")
                append(popularityRule).append('.')
            },
        )
    }

    /**
     * Explicit output reminder placed before the data sections: small models
     * otherwise answer an empty array or a nested array instead of the list.
     */
    private fun queryOutputSection(): PromptBudget.Section =
        PromptBudget.Section(
            id = "output",
            required = true,
            text = "OUTPUT FORMAT\nReturn ONLY one JSON object starting with " +
                "{\"task\":\"random_queries\",\"queries\":[ and list 10 to 20 plain " +
                "quoted real search phrases separated by commas, ending with ]}. " +
                "Never use nested arrays or objects, and never copy menu or eat lines.",
        )

    /** Compact menu projection for the query task: weights lead the line. */
    private fun queryMenuSection(menu: StoredUserProfile): PromptBudget.Section =
        PromptBudget.Section(
            id = "menu",
            text = buildString {
                append("CURRENT MENU (higher weight = more menu-derived queries)\n")
                menu.menuItems
                    .sortedWith(
                        compareByDescending<StoredMenuItem> { it.weight }
                            .thenBy { it.topic.lowercase() },
                    )
                    .take(MAX_QUERY_MENU_ITEMS)
                    .forEach {
                        append("- ").append(bounded(it.topic, 60))
                        append(" (weight ").append(fmt(it.weight))
                        if (it.category.isNotBlank()) {
                            append(", ").append(bounded(it.category, 40))
                        }
                        if (it.subcategory.isNotBlank()) {
                            append(" / ").append(bounded(it.subcategory, 40))
                        }
                        append(")\n")
                    }
            },
        )

    /**
     * Query-task evidence: just the eaten titles (plus tags), one per unique
     * eat, without platform brackets or pipe separators. A small query model
     * otherwise copies the menu/evidence formatting verbatim into seeds.
     */
    private fun queryEvidenceSection(evidence: List<PromptEvidence>): PromptBudget.Section =
        PromptBudget.Section(
            id = "evidence",
            text = buildString {
                append("RECENT EATS (explicit interest evidence - write NEW queries, never copy these lines)\n")
                evidence
                    .distinctBy { it.title.trim().lowercase() to it.creator.trim().lowercase() }
                    .take(MAX_QUERY_EVIDENCE)
                    .forEach { item ->
                        append("- ").append(bounded(item.title, MAX_TITLE_CHARS))
                        if (item.tags.isNotEmpty()) {
                            append(" (tags: ").append(
                                item.tags.take(MAX_TAGS).joinToString(", ") {
                                    bounded(it, MAX_TAG_CHARS)
                                },
                            ).append(')')
                        }
                        append('\n')
                    }
            },
        )

    private fun digestSection(digest: String): PromptBudget.Section =
        PromptBudget.Section(
            id = "digest",
            required = true,
            text = "WHAT THE EATS SHOW\n" + digest.take(6_500),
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
                append("% long-form=").append(pct(menu.formatMix))
                append("% popular=").append(pct(menu.popularityMix)).append('%')
            },
        )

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

    // ------------------------------------------------------------------
    // Formatting helpers
    // ------------------------------------------------------------------

    private fun pct(value: Double): Int =
        ((if (value.isFinite()) value.coerceIn(0.0, 1.0) else 0.0) * 100).roundToInt()

    private fun fmt(value: Double): String =
        String.format(Locale.US, "%.2f", if (value.isFinite()) value else 0.0)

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
