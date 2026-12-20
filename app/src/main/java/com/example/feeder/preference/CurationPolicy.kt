package com.example.feeder.preference

import com.example.feeder.ai.CandidateVectorSource
import com.example.feeder.ai.SemanticIndex
import com.example.feeder.feed.VideoMetadata
import com.example.feeder.menu.MenuPolicy
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Everything the curator is allowed to know about the user. All of it is
 * explicit: menu topics (learned only from double-tap eats or edited by the
 * user) and the two dials the user moved. Watchtime, completion, scroll depth
 * and play counts are deliberately unrepresentable here.
 */
data class CurationContext(
    val menuItems: List<StoredMenuItem> = emptyList(),
    /** 0 = chef's speciality (explore), 1 = comfort food (favour favourites). */
    val comfortMix: Double = MenuPolicy.DEFAULT_COMFORT_MIX,
    /** 0 = short reels, 1 = long documentaries. */
    val formatMix: Double = MenuPolicy.DEFAULT_FORMAT_MIX,
    /** 0 = niche/low-view videos, 1 = very popular videos; 0.5 = neutral. */
    val popularityMix: Double = MenuPolicy.DEFAULT_POPULARITY_MIX,
    /**
     * Aggregated interest vectors (Phase 3.0c). Null = the semantic layer is
     * unavailable (no model, no vectors yet) and scoring stays purely lexical.
     */
    val semanticIndex: SemanticIndex? = null,
    /** Already-computed candidate vectors for this session (never blocks). */
    val semanticVectors: CandidateVectorSource? = null,
) {
    /** True when a candidate can be matched semantically on this pass. */
    fun hasSemantic(): Boolean = semanticIndex != null && semanticVectors != null

    companion object {
        /** Builds a safe context; hostile persisted values fall back to defaults. */
        fun of(profile: StoredUserProfile?): CurationContext {
            if (profile == null) return CurationContext()
            return CurationContext(
                menuItems = profile.menuItems,
                comfortMix = sanitizeUnit(profile.comfortMix, MenuPolicy.DEFAULT_COMFORT_MIX),
                formatMix = sanitizeUnit(profile.formatMix, MenuPolicy.DEFAULT_FORMAT_MIX),
                popularityMix = sanitizeUnit(
                    profile.popularityMix,
                    MenuPolicy.DEFAULT_POPULARITY_MIX,
                ),
            )
        }
    }
}

/**
 * Why one candidate received its score. Every field is bounded 0..1 and is
 * derived only from explicit signals, so the InfoPanel can explain a served
 * video without ever exposing a hidden engagement metric.
 */
data class CurationBreakdown(
    /** max(lexical menu match, semantic match): the TopicMatch the score uses. */
    val topicMatch: Double = 0.0,
    /** Exact menu-topic match (token-boundary aware). */
    val lexicalMatch: Double = 0.0,
    /** Cosine-based match against the aggregated interest vectors. */
    val semanticMatch: Double = 0.0,
    /** Interest labels behind [semanticMatch], strongest first. */
    val semanticTopics: List<String> = emptyList(),
    val matchedTopics: List<String> = emptyList(),
    /** 0..1 closeness to a low-view "hidden gem" (0 = unknown or popular). */
    val hiddenGem: Double = 0.0,
    /** 0..1 fit between the video's duration and the format dial. */
    val formatFit: Double = CurationPolicy.NEUTRAL_FORMAT_FIT,
    /** 0..1 fit between public view count and the popularity dial. */
    val popularityFit: Double = CurationPolicy.NEUTRAL_POPULARITY_FIT,
    /** The bounded random draw that gives every item an exploration chance. */
    val exploration: Double = 0.0,
    val score: Double = 0.0,
    val comfortMix: Double = MenuPolicy.DEFAULT_COMFORT_MIX,
    val formatMix: Double = MenuPolicy.DEFAULT_FORMAT_MIX,
    val popularityMix: Double = MenuPolicy.DEFAULT_POPULARITY_MIX,
    val durationSec: Int = 0,
    val viewCount: Long = 0,
) {
    fun matchPercent(): Int = CurationPolicy.percent(topicMatch)

    fun scorePercent(): Int = CurationPolicy.percent(score)

    /** One compact line for the feed overlay: "94% match · hidden gem". */
    fun compactLine(): String {
        val parts = ArrayList<String>(3)
        if (topicMatch > 0.0) {
            parts += if (semanticMatch > lexicalMatch) {
                "${matchPercent()}% semantic match"
            } else {
                "${matchPercent()}% match"
            }
        }
        if (hiddenGem > 0.0) parts += "hidden gem"
        if (durationSec > 0) parts += "format fit ${CurationPolicy.percent(formatFit)}%"
        if (parts.isEmpty()) parts += "exploring"
        return parts.joinToString(" · ")
    }

    /** Full explanation for the algorithm transparency panel. */
    fun reasons(): List<String> = buildList {
        if (matchedTopics.isNotEmpty()) {
            add("${CurationPolicy.percent(lexicalMatch)}% match: ${matchedTopics.joinToString(" · ")}")
        }
        if (semanticMatch > 0.0) {
            val label = semanticTopics.joinToString(" · ").ifBlank { "interest vectors" }
            add("${CurationPolicy.percent(semanticMatch)}% semantic match: $label")
        }
        if (matchedTopics.isEmpty() && semanticMatch <= 0.0) {
            add("No menu match yet: discovery pick")
        }
        if (hiddenGem > 0.0) {
            add("Hidden gem boost: ${VideoMetadata.compactCount(viewCount)} views")
        }
        if (durationSec > 0) {
            val target = CurationPolicy.formatTargetSec(formatMix).roundToInt()
            add(
                "Format fit ${CurationPolicy.percent(formatFit)}%: " +
                    "${durationText(durationSec)} vs ${durationText(target)} target",
            )
        } else {
            add("Format fit: duration unknown (neutral)")
        }
        if (viewCount > 0) {
            add(
                "Popularity fit ${CurationPolicy.percent(popularityFit)}%: " +
                    "${VideoMetadata.compactCount(viewCount)} views vs " +
                    "${CurationPolicy.percent(popularityMix)}% popular dial",
            )
        } else {
            add("Popularity fit: view count unknown (neutral)")
        }
        add("Exploration draw: ${CurationPolicy.percent(exploration)}%")
        add(
            "Dials: ${CurationPolicy.percent(comfortMix)}% comfort · " +
                "${CurationPolicy.percent(formatMix)}% long-form · " +
                "${CurationPolicy.percent(popularityMix)}% popular",
        )
    }

    private fun durationText(totalSec: Int): String {
        if (totalSec <= 0) return "--:--"
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }
}

/** A candidate with the breakdown that decided its position. */
data class ScoredItem(
    val item: FeedItem,
    val breakdown: CurationBreakdown,
)

/**
 * Phase 2.9e - the transparent composite curation score.
 *
 * ```
 * Score = (wTopic * TopicMatch
 *        + wGem   * HiddenGemBoost
 *        + wFormat* FormatPacingFit
 *        + wLuck  * Exploration) / (wTopic + wGem + wFormat + wLuck)
 * ```
 *
 * - TopicMatch: menu weight sum with the 1.5x phrase bonus, capped at 1.
 * - HiddenGemBoost: low-view closeness x (0.5 + 0.5 x TopicMatch), so a gem
 *   is boosted most when it is also relevant, but never needs a match to be
 *   visible (README 3, Step 2).
 * - FormatPacingFit: log-distance between the video duration and the target
 *   implied by formatMix (30 s reel .. 30 min documentary); neutral when the
 *   platform does not expose a duration.
 * - Exploration: one bounded random draw per item (~epsilon slots).
 * - comfortMix raises the topic weight and lowers the gem/exploration weights;
 *   formatMix moves the duration target AND how much format fit matters, plus
 *   how strictly short/long runs are paced (balanced dial = loosest).
 *
 * [curate] orders by that score while keeping the long-standing feed contracts:
 * at most 2 consecutive items from one platform and a dial-dependent cap on
 * consecutive short clips / long videos. Pure JVM, fully unit-tested.
 */
object CurationPolicy {

    /** Duration target at formatMix = 0 (short reel). */
    const val SHORT_TARGET_SEC = 30.0

    /** Duration target at formatMix = 1 (documentary). */
    const val LONG_TARGET_SEC = 1800.0

    /** Largest duration:target ratio the format fit can still distinguish. */
    const val MAX_FORMAT_RATIO = 60.0

    /** Format fit used when the duration is unknown. */
    const val NEUTRAL_FORMAT_FIT = 0.5

    /** Popularity fit used when the view count is unknown. */
    const val NEUTRAL_POPULARITY_FIT = 0.5

    /** View-count range mapped log-linearly from niche to very popular. */
    const val POPULARITY_MIN_VIEWS = 10.0
    const val POPULARITY_MAX_VIEWS = 10_000_000.0

    /** Popularity weight at either extreme of the dial (neutral = 0). */
    const val POPULARITY_WEIGHT = 0.35

    /** At or below this many seconds a video is a "short clip" for pacing. */
    const val SHORT_CLIP_MAX_SEC = 60

    /** Loosest cap on short clips in a row; [maxShortRun] tightens it with the format dial. */
    const val MAX_CONSECUTIVE_SHORTS = 3

    /** Soft cap on consecutive items from the same platform. */
    const val MAX_CONSECUTIVE_SAME_SOURCE = 2

    /** View count at which the hidden-gem boost has fully faded out. */
    const val GEM_FADE_OUT_VIEWS = 5000L

    /** Longest topic list quoted in the explanation. */
    const val MAX_REASON_TOPICS = 3

    /** How many of the best remaining rows the diversity pass may skip. */
    private const val DIVERSITY_LOOKAHEAD = 8

    // ------------------------------------------------------------------
    // Scoring
    // ------------------------------------------------------------------

    /** Scores one candidate. Consumes exactly one random draw. */
    fun score(
        item: FeedItem,
        context: CurationContext,
        random: Random = Random.Default,
    ): CurationBreakdown {
        val matches = MenuMatcher.matches("${item.title} ${item.creator}", context.menuItems)
        val lexical = matches.sumOf { it.contribution }.coerceIn(0.0, 1.0)
        // Phase 3.0c: the semantic profile is a second, paraphrase-tolerant
        // source for TopicMatch. It can only raise the lexical score, never
        // lower it, and a missing/corrupt vector simply falls back to lexical.
        val index = context.semanticIndex
        val source = context.semanticVectors
        val semantic = if (index != null && source != null) {
            source.vectorFor(item.pageUrl)?.let { index.match(it) }
        } else {
            null
        }
        val semanticScore = semantic?.similarity
            ?.takeIf { it.isFinite() }
            ?.coerceIn(0.0, 1.0) ?: 0.0
        val topic = maxOf(lexical, semanticScore)
        val gem = gemCloseness(item.viewCount)
        val format = formatFit(item.durationSec, context.formatMix)
        val popularity = popularityFit(item.viewCount, context.popularityMix)
        val luck = random.nextDouble().coerceIn(0.0, 1.0)

        val weights = weights(context.comfortMix, context.formatMix, context.popularityMix)
        val total = weights.topic + weights.gem + weights.format +
            weights.popularity + weights.luck
        val gemBoost = gem * (0.5 + 0.5 * topic)
        val raw = (weights.topic * topic +
            weights.gem * gemBoost +
            weights.format * format +
            weights.popularity * popularity +
            weights.luck * luck) / total

        return CurationBreakdown(
            topicMatch = topic,
            lexicalMatch = lexical,
            semanticMatch = semanticScore,
            semanticTopics = semantic?.labels.orEmpty().take(MAX_REASON_TOPICS),
            matchedTopics = matches
                .sortedByDescending { it.contribution }
                .map { it.menuItem.topic }
                .distinct()
                .take(MAX_REASON_TOPICS),
            hiddenGem = gem,
            formatFit = format,
            popularityFit = popularity,
            exploration = luck,
            score = raw.coerceIn(0.0, 1.0),
            comfortMix = sanitizeUnit(context.comfortMix, MenuPolicy.DEFAULT_COMFORT_MIX),
            formatMix = sanitizeUnit(context.formatMix, MenuPolicy.DEFAULT_FORMAT_MIX),
            popularityMix = sanitizeUnit(
                context.popularityMix,
                MenuPolicy.DEFAULT_POPULARITY_MIX,
            ),
            durationSec = item.durationSec,
            viewCount = item.viewCount.coerceAtLeast(0),
        )
    }

    /**
     * Composite weights before normalization.
     *  - comfortMix shifts share from exploration/gems to the user's topics:
     *    chef (0.0): topic 0.20, gem 0.20, luck 0.20;
     *    comfort (1.0): topic 0.75, gem 0.15, luck 0.15.
     *  - formatMix is distance-from-balanced: at 0.5 format weighs 0.10, at
     *    either end 0.40, so moving the dial visibly changes what is served
     *    instead of being a rounding error next to the exploration draw.
     */
    private data class Weights(
        val topic: Double,
        val gem: Double,
        val format: Double,
        val popularity: Double,
        val luck: Double,
    )

    private fun weights(
        comfortMix: Double,
        formatMix: Double,
        popularityMix: Double,
    ): Weights {
        val c = sanitizeUnit(comfortMix, MenuPolicy.DEFAULT_COMFORT_MIX)
        val f = sanitizeUnit(formatMix, MenuPolicy.DEFAULT_FORMAT_MIX)
        val p = sanitizeUnit(popularityMix, MenuPolicy.DEFAULT_POPULARITY_MIX)
        val formatIntensity = abs(2.0 * f - 1.0) // 0 balanced, 1 at either end
        val popularityIntensity = abs(2.0 * p - 1.0) // 0 neutral, 1 at either end
        return Weights(
            topic = 0.20 + 0.55 * c,
            gem = 0.20 - 0.05 * c,
            format = 0.10 + 0.30 * formatIntensity,
            popularity = POPULARITY_WEIGHT * popularityIntensity,
            luck = 0.20 - 0.05 * c,
        )
    }

    /**
     * Longest allowed run of short clips for the dial: strictly alternating at
     * "mostly long documentaries", the documented 3 at the balanced/loose end.
     */
    fun maxShortRun(formatMix: Double): Int {
        val mix = sanitizeUnit(formatMix, MenuPolicy.DEFAULT_FORMAT_MIX)
        return when {
            mix >= 0.85 -> 1
            mix >= 0.5 -> 2
            else -> MAX_CONSECUTIVE_SHORTS
        }
    }

    /**
     * Longest allowed run of non-short items for the dial: strictly alternating
     * at "mostly short reels", looser as the dial moves toward long-form.
     */
    fun maxLongRun(formatMix: Double): Int {
        val mix = sanitizeUnit(formatMix, MenuPolicy.DEFAULT_FORMAT_MIX)
        return when {
            mix <= 0.15 -> 1
            mix <= 0.5 -> 2
            else -> MAX_CONSECUTIVE_SHORTS
        }
    }

    /**
     * How strongly a view count looks like a hidden gem (0..1).
     * 0 means "unknown" (the platform hides it), never "zero views"; the boost
     * is full up to [HiddenGemPolicy.HIDDEN_GEM_MAX_VIEWS] and fades linearly
     * to [GEM_FADE_OUT_VIEWS].
     */
    fun gemCloseness(viewCount: Long): Double = when {
        viewCount <= 0L -> 0.0
        viewCount <= HiddenGemPolicy.HIDDEN_GEM_MAX_VIEWS -> 1.0
        viewCount >= GEM_FADE_OUT_VIEWS -> 0.0
        else -> 1.0 -
            (viewCount - HiddenGemPolicy.HIDDEN_GEM_MAX_VIEWS).toDouble() /
            (GEM_FADE_OUT_VIEWS - HiddenGemPolicy.HIDDEN_GEM_MAX_VIEWS).toDouble()
    }

    /** Target duration (seconds) for the current format dial, log-interpolated. */
    fun formatTargetSec(formatMix: Double): Double {
        val mix = sanitizeUnit(formatMix, MenuPolicy.DEFAULT_FORMAT_MIX)
        return SHORT_TARGET_SEC * (LONG_TARGET_SEC / SHORT_TARGET_SEC).pow(mix)
    }

    /**
     * 0..1 fit between a duration and the format dial:
     * 1.0 at the target, 0.0 at [MAX_FORMAT_RATIO]x off (in either direction).
     * Unknown durations are neutral so they are neither punished nor rewarded.
     */
    fun formatFit(durationSec: Int, formatMix: Double): Double {
        if (durationSec <= 0) return NEUTRAL_FORMAT_FIT
        val target = formatTargetSec(formatMix)
        val ratio = durationSec.toDouble() / target
        if (!ratio.isFinite() || ratio <= 0.0) return NEUTRAL_FORMAT_FIT
        return (1.0 - abs(ln(ratio)) / ln(MAX_FORMAT_RATIO)).coerceIn(0.0, 1.0)
    }

    /** 0..1 fit between public view count and the popularity dial. */
    fun popularityFit(viewCount: Long, popularityMix: Double): Double {
        if (viewCount <= 0L) return NEUTRAL_POPULARITY_FIT
        val popularity = sanitizeUnit(popularityMix, MenuPolicy.DEFAULT_POPULARITY_MIX)
        val minLog = ln(POPULARITY_MIN_VIEWS)
        val maxLog = ln(POPULARITY_MAX_VIEWS)
        val norm = ((ln(viewCount.toDouble()) - minLog) / (maxLog - minLog))
            .coerceIn(0.0, 1.0)
        val popular = norm
        val niche = 1.0 - norm
        return (popularity * popular + (1.0 - popularity) * niche).coerceIn(0.0, 1.0)
    }

    /** True when the duration is known and short enough to count as a clip. */
    fun isShortClip(item: FeedItem): Boolean =
        item.durationSec in 1..SHORT_CLIP_MAX_SEC

    /** 0..1 -> whole percent, tolerant of NaN/Infinity. */
    fun percent(value: Double): Int =
        if (!value.isFinite()) 0 else (value.coerceIn(0.0, 1.0) * 100.0).roundToInt()

    // ------------------------------------------------------------------
    // Ordering
    // ------------------------------------------------------------------

    /**
     * Scores and orders [items]: highest composite score first, while keeping
     * at most [MAX_CONSECUTIVE_SAME_SOURCE] same-platform items in a row and
     * at most [MAX_CONSECUTIVE_SHORTS] short clips in a row whenever a longer
     * item is available. Every item is returned exactly once.
     */
    fun curate(
        items: List<FeedItem>,
        context: CurationContext,
        random: Random = Random.Default,
    ): List<ScoredItem> {
        if (items.isEmpty()) return emptyList()
        val remaining = items
            .map { ScoredItem(it, score(it, context, random)) }
            .sortedWith(
                compareByDescending<ScoredItem> { it.breakdown.score }
                    .thenBy { it.item.pageUrl },
            )
            .toMutableList()

        val result = ArrayList<ScoredItem>(remaining.size)
        var lastSource: String? = null
        var sourceRun = 0
        var shortRun = 0
        var longRun = 0
        val maxShort = maxShortRun(context.formatMix)
        val maxLong = maxLongRun(context.formatMix)
        while (remaining.isNotEmpty()) {
            val index = pickIndex(
                remaining = remaining,
                lastSource = lastSource,
                sourceRun = sourceRun,
                shortRun = shortRun,
                longRun = longRun,
                maxShort = maxShort,
                maxLong = maxLong,
            )
            val picked = remaining.removeAt(index)
            result += picked
            if (picked.item.source == lastSource) {
                sourceRun++
            } else {
                lastSource = picked.item.source
                sourceRun = 1
            }
            if (isShortClip(picked.item)) {
                shortRun++
                longRun = 0
            } else {
                longRun++
                shortRun = 0
            }
        }
        return result
    }

    /**
     * Chooses the next index. The score order is only abandoned when a soft
     * constraint is already at its cap and a satisfying item exists within the
     * lookahead window; format pacing is checked before source diversity.
     */
    private fun pickIndex(
        remaining: List<ScoredItem>,
        lastSource: String?,
        sourceRun: Int,
        shortRun: Int,
        longRun: Int,
        maxShort: Int,
        maxLong: Int,
    ): Int {
        val window = minOf(DIVERSITY_LOOKAHEAD, remaining.size)

        if (shortRun >= maxShort) {
            val nonShort = (0 until window).filter { !isShortClip(remaining[it].item) }
            if (nonShort.isNotEmpty()) return preferOtherSource(remaining, nonShort, lastSource)
        }
        if (longRun >= maxLong) {
            val shorts = (0 until window).filter { isShortClip(remaining[it].item) }
            if (shorts.isNotEmpty()) return preferOtherSource(remaining, shorts, lastSource)
        }
        if (sourceRun >= MAX_CONSECUTIVE_SAME_SOURCE && lastSource != null) {
            val otherSource = (0 until window).filter { remaining[it].item.source != lastSource }
            if (otherSource.isNotEmpty()) return otherSource.first()
        }
        return 0
    }

    /** First index whose source differs from the run tail, else the first index. */
    private fun preferOtherSource(
        remaining: List<ScoredItem>,
        indices: List<Int>,
        lastSource: String?,
    ): Int = indices.firstOrNull { remaining[it].item.source != lastSource } ?: indices.first()
}

/** Clamps a persisted dial to 0..1; NaN/Infinity fall back to [fallback]. */
internal fun sanitizeUnit(value: Double, fallback: Double): Double =
    if (value.isFinite()) value.coerceIn(0.0, 1.0) else fallback
