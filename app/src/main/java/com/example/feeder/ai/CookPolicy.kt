package com.example.feeder.ai

import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent

/**
 * Phase 3.1c - pure rules for the cook run.
 *
 * Decides how many eaten videos fit into one prompt, renders one compact
 * evidence line per eat and estimates the remaining time. No watchtime, no
 * completion, no scroll depth: only the explicit eat log and its metadata.
 */
object CookPolicy {

    /** Eats per cook batch; measured against 10/100 during tuning. */
    const val DEFAULT_BATCH_EATS: Int = 100
    const val MIN_BATCH_EATS: Int = 5
    const val MAX_BATCH_EATS: Int = 100

    private const val CHARS_PER_TOKEN: Int = 3
    /** The menu answer plus JSON overhead. */
    const val OUTPUT_RESERVE_TOKENS: Int = 900
    private const val SAFETY_TOKENS: Int = 64
    /** Space for the system prompt, the image sections and JSON scaffolding. */
    private const val PROMPT_RESERVE_CHARS: Int = 6_000
    private const val MAX_LINE_CHARS: Int = 220
    private const val MAX_DESCRIPTION_CHARS: Int = 120

    /** One LLM call cannot hold the cook for longer than this. */
    const val CALL_TIMEOUT_MS: Long = 240_000L

    /** The whole cook (digest + rebuild + optional polish + apply) is bounded. */
    const val OVERALL_TIMEOUT_MS: Long = 480_000L

    /** Every cook shows four real stages; skipped stages still advance cleanly. */
    const val TOTAL_STAGES: Int = 4

    /** Hard ceiling on NEW menu items a single delta cook may add. */
    const val MAX_NEW_ADDITIONS_PER_COOK: Int = 3

    /**
     * Proportional cap on new menu additions for small delta batches:
     * 1-3 eats -> at most 1 new item, 4-5 eats -> at most 2, 6+ -> at most 3
     * (also bounded by distinct new cluster count when clusters are known).
     * Four new eats can never dump five new menu items.
     */
    fun maxNewAdditions(newEatCount: Int, distinctNewClusters: Int = -1): Int {
        if (newEatCount <= 0) return 0
        val proportional = minOf(
            MAX_NEW_ADDITIONS_PER_COOK,
            maxOf(1, newEatCount / 2),
        )
        val cappedByClusters = if (distinctNewClusters > 0) {
            minOf(proportional, maxOf(1, distinctNewClusters))
        } else {
            proportional
        }
        return cappedByClusters.coerceAtLeast(1)
    }

    enum class Stage(val label: String) {
        DIGEST("Reading eats"),
        REBUILD("Building your menu"),
        POLISH("Polishing menu"),
        APPLY("Preparing menu update"),
    }

    data class Batch(
        val index: Int,
        val eats: List<StoredEatEvent>,
        val chars: Int,
    )

    /** Tokens available to the prompt part of one call. */
    fun tokenBudget(contextTokens: Int): Int =
        (contextTokens.coerceAtLeast(512) - OUTPUT_RESERVE_TOKENS - SAFETY_TOKENS)
            .coerceAtLeast(128)

    /** Characters one batch may spend on eat lines. */
    fun batchCharBudget(contextTokens: Int): Int =
        tokenBudget(contextTokens) * CHARS_PER_TOKEN - PROMPT_RESERVE_CHARS

    /**
     * Character budget for a rendered prompt view: what is left after the
     * system prompt and a small JSON/scaffolding reserve.
     */
    fun viewCharBudget(contextTokens: Int, systemChars: Int): Int =
        (tokenBudget(contextTokens) * CHARS_PER_TOKEN - systemChars.coerceAtLeast(0) - 600)
            .coerceAtLeast(2_000)

    /**
     * One line per eat with every metadata field we have. URLs are removed so
     * the model can never turn a domain into a "topic".
     */
    fun evidenceLine(event: StoredEatEvent, evidence: EatEvidence?): String {
        val title = clean(event.title, 120).ifBlank { "(untitled)" }
        val creator = clean(event.creator, 60)
        val parts = StringBuilder()
        parts.append('"').append(title).append('"')
        if (creator.isNotEmpty()) parts.append(" by ").append(creator)
        parts.append(" [").append(clean(event.platform, 20))
        val duration = evidence?.durationSec ?: 0
        if (duration > 0) parts.append(", ").append(durationLabel(duration))
        val language = clean(evidence?.language.orEmpty(), 16)
        if (language.isNotEmpty()) parts.append(", ").append(language)
        parts.append(']')
        val tags = evidence?.tags.orEmpty()
            .map { clean(it, 30) }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(8)
        if (tags.isNotEmpty()) parts.append(" tags=").append(tags.joinToString(","))
        val categories = evidence?.categories.orEmpty()
            .map { clean(it, 30) }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(5)
        if (categories.isNotEmpty()) parts.append(" categories=").append(categories.joinToString(","))
        val description = clean(evidence?.description.orEmpty(), MAX_DESCRIPTION_CHARS)
        if (description.isNotEmpty()) parts.append(" desc=").append(description)
        return bound(parts.toString(), MAX_LINE_CHARS)
    }

    /**
     * Splits the eat log into chronological batches that fit the context.
     * A single oversized eat is still batched alone - never dropped.
     */
    fun batches(
        events: List<StoredEatEvent>,
        contextTokens: Int,
        batchEats: Int = DEFAULT_BATCH_EATS,
        evidenceFor: (StoredEatEvent) -> EatEvidence? = { null },
    ): List<Batch> {
        if (events.isEmpty()) return emptyList()
        val maxEats = batchEats.coerceIn(MIN_BATCH_EATS, MAX_BATCH_EATS)
        val charBudget = batchCharBudget(contextTokens).coerceAtLeast(1)
        val result = ArrayList<Batch>()
        var current = ArrayList<StoredEatEvent>()
        var chars = 0
        for (event in events.sortedBy { it.timestamp }) {
            val lineChars = evidenceLine(event, evidenceFor(event)).length + 1
            if (current.isNotEmpty() && (current.size >= maxEats || chars + lineChars > charBudget)) {
                result += Batch(result.size, current.toList(), chars)
                current = ArrayList()
                chars = 0
            }
            current += event
            chars += lineChars
        }
        if (current.isNotEmpty()) result += Batch(result.size, current.toList(), chars)
        return result
    }

    /**
     * Short raw-eat fallback used when there is only one eat or embeddings are
     * unavailable. Each line is built by [evidenceLine] so it stays bounded
     * and carries no URLs/watch signals.
     */
    fun rawEatDigest(
        events: List<StoredEatEvent>,
        evidenceFor: (StoredEatEvent) -> EatEvidence? = { null },
        maxChars: Int = CookDigest.MAX_DIGEST_CHARS,
    ): String {
        if (events.isEmpty()) return ""
        val selected = events.takeLast(CookDigest.MAX_EATS)
        val lines = ArrayList<String>(selected.size + 1)
        lines += "Raw eaten videos (${events.size})"
        for (event in selected) {
            lines += "- " + evidenceLine(event, evidenceFor(event))
        }
        return bound(lines.joinToString("\n"), maxChars)
    }

    // ------------------------------------------------------------------
    // Progress / ETA
    // ------------------------------------------------------------------

    data class Progress(
        val stage: String,
        val step: Int,
        val totalSteps: Int,
        val elapsedMs: Long,
        /** -1 while there is not enough data for an estimate. */
        val etaMs: Long,
        val percent: Int,
    )

    fun progress(
        stage: String,
        step: Int,
        totalSteps: Int,
        startedAt: Long,
        nowMs: Long,
    ): Progress {
        val total = totalSteps.coerceAtLeast(0)
        val done = step.coerceIn(0, total)
        val elapsed = (nowMs - startedAt).coerceAtLeast(0)
        val eta = if (done <= 0) -1L else elapsed * (total - done) / done
        val percent = if (total == 0) 0 else (done * 100 / total).coerceIn(0, 100)
        return Progress(stage, done, total, elapsed, eta, percent)
    }

    /** Progress while [stage] is active: its completed step index of 4. */
    fun stageProgress(
        stage: Stage,
        startedAt: Long,
        nowMs: Long,
    ): Progress = progress(
        stage = stage.label,
        step = stage.ordinal,
        totalSteps = TOTAL_STAGES,
        startedAt = startedAt,
        nowMs = nowMs,
    )

    fun formatEta(etaMs: Long): String = when {
        etaMs < 0 -> "estimating…"
        etaMs < 15_000 -> "almost done"
        etaMs < 60_000 -> "${(etaMs / 1000).coerceAtLeast(1)} s left"
        else -> "${(etaMs / 60_000).coerceAtLeast(1)} min left"
    }

    fun durationLabel(seconds: Int): String = when {
        seconds <= 0 -> "?"
        seconds < 60 -> "${seconds}s"
        seconds < 60 * 60 -> "${seconds / 60}m"
        else -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /**
     * Cleans arbitrary platform text: control characters removed, URLs and
     * line breaks collapsed. Kept public so the prompt and tests share it.
     */
    fun clean(raw: String, maxChars: Int): String {
        val noUrls = raw
            .replace(Regex("https?://\\S+"), " ")
            .replace(Regex("www\\.\\S+"), " ")
        val text = noUrls
            .filter { it.code >= 0x20 && it.code != 0x7F || it == '\n' || it == '\t' }
            .replace(Regex("\\s+"), " ")
            .trim()
        return bound(text, maxChars)
    }

    private fun bound(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        var end = maxChars - 1
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
        return text.substring(0, end).trimEnd() + "…"
    }
}
