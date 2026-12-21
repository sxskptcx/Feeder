package com.example.feeder.ai

import android.content.Context
import com.example.feeder.storage.StoredUserProfile
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Last processed eat: `timestamp|pageUrl`, stable across archive/reset.
 *
 * [seenKeys] holds the keys of every eat at [timestamp] that was part of the
 * applied cook batch, so same-second/same-timestamp eats are neither dropped
 * nor cooked twice. Legacy cursors decode with an empty list and keep the
 * original timestamp|pageUrl behavior.
 */
@Serializable
data class CookCursor(
    val timestamp: Long,
    val pageUrl: String,
    val seenKeys: List<String> = emptyList(),
) {
    fun encode(): String {
        val base = "${timestamp.coerceAtLeast(0)}|$pageUrl"
        if (seenKeys.isEmpty()) return base
        return base + "\u0001" + seenKeys.joinToString("\u001F")
    }

    companion object {
        fun parse(raw: String?): CookCursor? {
            if (raw.isNullOrBlank()) return null
            val seenSeparator = raw.indexOf('\u0001')
            val head = if (seenSeparator >= 0) raw.substring(0, seenSeparator) else raw
            val seen = if (seenSeparator >= 0) {
                raw.substring(seenSeparator + 1)
                    .split('\u001F')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
            } else {
                emptyList()
            }
            val separator = head.indexOf('|')
            if (separator <= 0 || separator == head.lastIndex) return null
            val timestamp = head.substring(0, separator).toLongOrNull() ?: return null
            val pageUrl = head.substring(separator + 1).trim()
            if (pageUrl.isEmpty()) return null
            return CookCursor(timestamp.coerceAtLeast(0), pageUrl, seen)
        }
    }
}

/**
 * Pure cursor lifecycle rules. The cursor advances ONLY on Apply/Accept,
 * explicit no-op acknowledgment, or remains unchanged on cancel/dismiss/error;
 * Undo restores the snapshot captured before the AI change.
 */
object CookCursorPolicy {
    fun onApply(current: CookCursor?, runWatermark: CookCursor?): CookCursor? =
        runWatermark ?: current

    fun onCancel(current: CookCursor?): CookCursor? = current

    fun onDismiss(current: CookCursor?): CookCursor? = current

    fun onError(current: CookCursor?): CookCursor? = current

    fun onZeroChangesUnacknowledged(current: CookCursor?): CookCursor? = current

    fun onAcknowledge(current: CookCursor?, runWatermark: CookCursor?): CookCursor? =
        runWatermark ?: current

    fun onUndo(current: CookCursor?, previousCursorSnapshot: CookCursor?): CookCursor? =
        previousCursorSnapshot
}

/** Persisted progress through the four cook stages. */
@Serializable
enum class CookCheckpointStage {
    PREPARED,
    DIGEST_READY,
    REBUILD_DONE,
    POLISH_DONE,
}

/**
 * In-progress cook checkpoint. It carries the exact eat snapshot and the
 * stage outputs already produced, so ON_STOP can cancel the native call and a
 * later open can resume without losing completed work.
 */
@Serializable
data class CookCheckpoint(
    val id: String,
    val trigger: String,
    val startedAt: Long,
    val eventKeys: List<String>,
    val eats: Int,
    val stage: CookCheckpointStage,
    val modelId: String = "",
    val menuBefore: StoredUserProfile = StoredUserProfile(),
    val digestText: String = "",
    val matchedSupport: Map<String, Int> = emptyMap(),
    val matchedLabels: List<String> = emptyList(),
    val menuOutput: MenuRebuildOutput? = null,
    val promptIds: List<String> = emptyList(),
    val menuSkipped: List<String> = emptyList(),
    /** Max eat watermark of the delta batch that went into this cook run. */
    val cursor: CookCursor? = null,
    /** Hard cap on new menu additions for this delta-sized run. */
    val maxNewAdditions: Int = Int.MAX_VALUE,
    /** Already-cooked eats skipped before this run (diagnostics only). */
    val skippedAlreadyCooked: Int = 0,
)

/** Pure JSON codec for persisted cook state (unit-testable without Android). */
object CookStateCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encodeProposal(proposal: CookProposal): String = json.encodeToString(proposal)

    fun decodeProposal(raw: String?): CookProposal? = decode(raw) { json.decodeFromString(it) }

    fun encodeCheckpoint(checkpoint: CookCheckpoint): String = json.encodeToString(checkpoint)

    fun decodeCheckpoint(raw: String?): CookCheckpoint? =
        decode(raw) { json.decodeFromString(it) }

    private inline fun <reified T> decode(raw: String?, parse: (String) -> T): T? {
        if (raw.isNullOrBlank()) return null
        return try {
            parse(raw)
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Durable cook state in the existing `ai_cook_state` preferences: cursor,
 * cooldowns, pending proposal and in-progress checkpoint. This is runtime
 * state, not a Feeder storage document, so it stays outside the JSON journal
 * envelopes and is already cleared by data/factory reset.
 */
class CookStateStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun readCursor(): CookCursor? = CookCursor.parse(prefs.getString(KEY_CURSOR, null))

    fun writeCursor(cursor: CookCursor?) {
        prefs.edit().apply {
            if (cursor == null) remove(KEY_CURSOR) else putString(KEY_CURSOR, cursor.encode())
        }.commit()
    }

    /**
     * Atomically advances the cook cursor and clears the applied pending
     * proposal/checkpoint in one SharedPreferences commit.
     */
    fun applyProposalCursor(cursor: CookCursor?) {
        prefs.edit().apply {
            if (cursor != null) putString(KEY_CURSOR, cursor.encode())
            remove(KEY_PENDING_PROPOSAL)
            remove(KEY_CHECKPOINT)
        }.commit()
    }

    /** Marks a no-applicable-changes cook acknowledged and advances the cursor. */
    fun acknowledgeNoOpCursor(cursor: CookCursor) {
        prefs.edit().apply {
            putString(KEY_CURSOR, cursor.encode())
            remove(KEY_PENDING_PROPOSAL)
            remove(KEY_CHECKPOINT)
        }.commit()
    }

    fun readLastCookAt(): Long = prefs.getLong(KEY_LAST_COOK_AT, 0L)

    fun writeLastCookAt(value: Long) {
        prefs.edit().putLong(KEY_LAST_COOK_AT, value).commit()
    }

    fun readLastQueriesAt(): Long = prefs.getLong(KEY_LAST_QUERIES_AT, 0L)

    fun writeLastQueriesAt(value: Long) {
        prefs.edit().putLong(KEY_LAST_QUERIES_AT, value).commit()
    }

    fun readPendingProposal(): CookProposal? =
        CookStateCodec.decodeProposal(prefs.getString(KEY_PENDING_PROPOSAL, null))

    fun writePendingProposal(proposal: CookProposal?) {
        prefs.edit().apply {
            if (proposal == null) {
                remove(KEY_PENDING_PROPOSAL)
            } else {
                putString(KEY_PENDING_PROPOSAL, CookStateCodec.encodeProposal(proposal))
            }
        }.commit()
    }

    fun readCheckpoint(): CookCheckpoint? =
        CookStateCodec.decodeCheckpoint(prefs.getString(KEY_CHECKPOINT, null))

    fun writeCheckpoint(checkpoint: CookCheckpoint?) {
        prefs.edit().apply {
            if (checkpoint == null) {
                remove(KEY_CHECKPOINT)
            } else {
                putString(KEY_CHECKPOINT, CookStateCodec.encodeCheckpoint(checkpoint))
            }
        }.commit()
    }

    /** Legacy eat-count cursor from builds before timestamp|pageUrl. */
    fun readLegacyEatCount(): Int = prefs.getInt(KEY_LEGACY_EAT_COUNT, 0)

    fun clearLegacyEatCount() {
        prefs.edit().remove(KEY_LEGACY_EAT_COUNT).commit()
    }

    companion object {
        const val PREFS = "ai_cook_state"
        const val KEY_CURSOR = "cook_cursor"
        const val KEY_LAST_COOK_AT = "last_cook_at"
        const val KEY_LAST_QUERIES_AT = "last_queries_at"
        const val KEY_PENDING_PROPOSAL = "pending_proposal"
        const val KEY_CHECKPOINT = "cook_checkpoint"
        const val KEY_LEGACY_EAT_COUNT = "last_cooked_eat_count"
    }
}
