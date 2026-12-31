package com.example.feeder.discovery

import com.example.feeder.graph.EntityQueryGuards
import com.example.feeder.language.LanguagePolicy
import com.example.feeder.storage.TimeRange
import kotlin.random.Random

/**
 * Pure-JVM per-source fetch plan: stratified keyword selection, native
 * platform parameter mapping (YouTube duration/sort/language), request caps,
 * over-fetch target and deadline.
 *
 * Queries are NEVER mangled with filler words ("niche", "popular",
 * "documentary") on platforms without native parameters. Bare menu keywords
 * (when present in the slice) are placed first so every platform searches the
 * user's exact topic directly.
 */
object SourceFetchPlanPolicy {

    /**
     * Single source of truth for the fixed 50-slot discovery pool.
     * X raised to 9 slots (8-10 target) while keeping YouTube, Reddit and
     * short-form platforms healthy: YouTube 10, Reddit 13, X 9, Instagram 9,
     * TikTok 9 = 50.
     */
    val FIXED_QUOTAS: Map<String, Int> = linkedMapOf(
        "YOUTUBE" to 10,
        "REDDIT" to 13,
        "X" to 9,
        "INSTAGRAM" to 9,
        "TIKTOK" to 9,
    )

    data class EndpointCapabilities(
        val supportsDurationParam: Boolean = false,
        val supportsSortParam: Boolean = false,
        val supportsLanguageParam: Boolean = false,
        val requestCap: Int = 8,
        val overFetchFactor: Int = 3,
        val deadlineMs: Long = FetchBudgetPolicy.SOURCE_DEADLINE_MS,
    )

    data class FetchDials(
        val formatMix: Double = 0.5,
        val popularityMix: Double = 0.5,
        val allowedLanguages: List<String> = emptyList(),
        val timeRange: TimeRange = TimeRange.YEAR,
        /** Epoch ms cutoff computed by the worker; 0 = not supplied. */
        val timeRangeCutoffMs: Long = 0L,
        /** Menu comfort mix (used only for quota-shortfall expansion). */
        val comfortMix: Double = 0.6,
    )

    data class SourceFetchPlan(
        val source: String,
        val quota: Int,
        val overFetchTarget: Int,
        val requestCap: Int,
        val deadlineMs: Long,
        val queries: List<QueryMixPolicy.Query>,
        /** Native platform request params (duration, sort, hl). */
        val params: Map<String, String>,
        val queryModifiersApplied: Boolean = false,
        val reasonCounts: Map<String, Int>,
        /** Epoch ms cutoff; items older than this are excluded client-side. */
        val cutoffEpochMs: Long = 0L,
        /** Full platform target quota (deficit is [quota]). */
        val targetQuota: Int = quota,
        /** True when this plan expanded topic/related/free fallback queries. */
        val shortfallExpanded: Boolean = false,
    )

    /**
     * Live-probed InnerTube WEB Search upload-date filter tokens (connected
     * test device, 2026-12-21). Do NOT use the removed Last-hour token here; the Time
     * Dial starts at Day.
     */
    fun youtubeUploadDateToken(range: TimeRange): String? = when (range) {
        TimeRange.DAY -> "EgIIAg=="   // Today
        TimeRange.WEEK -> "EgIIAw=="  // This week
        TimeRange.MONTH -> "EgIIBA==" // This month
        TimeRange.YEAR -> "EgIIBQ=="  // This year
        TimeRange.ALL -> null         // no upload-date restriction
    }

    /**
     * Builds the InnerTube `params` filter token combining the Time Dial
     * upload-date filter with the Format Dial duration filter. Both live in
     * the same nested filter message (field 2): upload-date = inner field 1,
     * type=video = inner field 2, duration = inner field 3.
     *
     * Live-probed 2026-12-31 against InnerTube WEB with YEAR token: duration
     * enum is 1 = short (<4 min), 2 = long (>20 min), 3 = medium (4-20 min).
     * The earlier 2/3 mapping was swapped; YEAR+medium now returns 4-18 min
     * results, YEAR+long 30+ min, YEAR+short under 4 min.
     */
    fun youtubeSearchFilterParams(uploadDateToken: String?, duration: String): String? {
        val inner = java.io.ByteArrayOutputStream()
        if (!uploadDateToken.isNullOrBlank()) {
            val decoded = runCatching {
                java.util.Base64.getDecoder().decode(uploadDateToken.trim())
            }.getOrNull()
            // Expected outer shape: 0x12, len, <inner bytes...>
            if (decoded != null && decoded.size >= 4 && (decoded[0].toInt() and 0xFF) == 0x12) {
                val len = decoded[1].toInt() and 0xFF
                if (2 + len <= decoded.size) {
                    inner.write(decoded, 2, len)
                }
            }
        }
        val durationFilter = when (duration.trim().lowercase()) {
            "short" -> 1
            "medium" -> 3
            "long" -> 2
            else -> 0
        }
        if (durationFilter > 0) {
            // type = video (field 2 = 1), duration field 3 = 1 short / 2 long / 3 medium
            inner.write(byteArrayOf(0x10, 0x01, 0x18, durationFilter.toByte()))
        }
        if (inner.size() == 0) return null
        val payload = inner.toByteArray()
        val out = ByteArray(payload.size + 2)
        out[0] = 0x12
        out[1] = payload.size.toByte()
        System.arraycopy(payload, 0, out, 2, payload.size)
        return java.util.Base64.getEncoder().encodeToString(out)
    }

    fun capabilitiesFor(source: String): EndpointCapabilities = when (source.uppercase()) {
        "YOUTUBE" -> EndpointCapabilities(
            supportsDurationParam = true,
            supportsSortParam = true,
            supportsLanguageParam = true,
            requestCap = 8,
            overFetchFactor = 4,
            deadlineMs = FetchBudgetPolicy.sourceDeadlineMs("YOUTUBE"),
        )
        "REDDIT" -> EndpointCapabilities(
            supportsLanguageParam = true,
            requestCap = 5,
            overFetchFactor = 3,
            deadlineMs = FetchBudgetPolicy.sourceDeadlineMs("REDDIT"),
        )
        "X" -> EndpointCapabilities(
            supportsLanguageParam = true,
            requestCap = 10,
            overFetchFactor = 4,
            deadlineMs = FetchBudgetPolicy.sourceDeadlineMs("X"),
        )
        "INSTAGRAM" -> EndpointCapabilities(
            supportsLanguageParam = true,
            requestCap = 6,
            overFetchFactor = 4,
            deadlineMs = FetchBudgetPolicy.sourceDeadlineMs("INSTAGRAM"),
        )
        "TIKTOK" -> EndpointCapabilities(
            supportsLanguageParam = true,
            requestCap = 6,
            overFetchFactor = 3,
            deadlineMs = FetchBudgetPolicy.sourceDeadlineMs("TIKTOK"),
        )
        else -> EndpointCapabilities(
            supportsLanguageParam = true,
            requestCap = 6,
            overFetchFactor = 3,
            deadlineMs = FetchBudgetPolicy.sourceDeadlineMs(source),
        )
    }

    /** Native YouTube duration hint from the format dial. */
    fun durationFor(formatMix: Double): String = when {
        !formatMix.isFinite() -> "any"
        formatMix <= 0.35 -> "short"
        formatMix >= 0.65 -> "long"
        else -> "any"
    }

    /** Native sort ordering from the popularity dial. */
    fun sortFor(popularityMix: Double): String = when {
        !popularityMix.isFinite() -> "relevance"
        popularityMix >= 0.65 -> "view_count"
        popularityMix <= 0.35 -> "upload_date"
        else -> "relevance"
    }

    fun languageHintFor(allowedLanguages: Collection<String>): String? =
        allowedLanguages.asSequence()
            .map { it.trim().lowercase() }
            .firstOrNull { it.isNotEmpty() }
}
