package com.example.feeder.menu

import com.example.feeder.storage.StoredUserProfile
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Last processed eat: `timestamp|pageUrl`, stable across archive/reset.
 *
 * [seenKeys] holds the keys of every eat inspected by the applied cook batch
 * (and, for a same-timestamp commit, every previously seen key at that
 * timestamp) so same-second/same-timestamp eats are neither dropped nor
 * processed twice. Legacy cursors decode with an empty list and keep the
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
 * Undo restores the snapshot captured before the menu change.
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

/** Persisted progress through the deterministic cook stages. */
@Serializable
enum class CookCheckpointStage {
    PREPARED,
    CLUSTERED,
    PROPOSAL_READY,
    APPLIED,
}

/**
 * In-progress deterministic cook checkpoint. It carries the exact eat keys,
 * base menu snapshot/hash and cursor watermark so a pending proposal can be
 * restored or safely discarded without advancing the committed cursor.
 */
@Serializable
data class CookCheckpoint(
    val id: String,
    val trigger: String,
    val startedAt: Long,
    val eventKeys: List<String> = emptyList(),
    val eats: Int = 0,
    val stage: CookCheckpointStage = CookCheckpointStage.PREPARED,
    val menuBefore: StoredUserProfile = StoredUserProfile(),
    val baseMenuHash: String = "",
    val baseCursor: CookCursor? = null,
    val cursor: CookCursor? = null,
    val skippedAlreadyProcessed: Int = 0,
    val summary: List<String> = emptyList(),
)

/** Pure JSON codec for persisted cook state (unit-testable without Android). */
object CookStateCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encodeProposal(proposal: CookProposal): String = json.encodeToString(proposal)

    fun decodeProposal(raw: String?): CookProposal? =
        decode(raw) { json.decodeFromString<CookProposal>(it) }
            ?.takeIf { it.baseMenuHash.isNotBlank() }

    fun encodeCheckpoint(checkpoint: CookCheckpoint): String =
        json.encodeToString(checkpoint)

    fun decodeCheckpoint(raw: String?): CookCheckpoint? =
        decode(raw) { json.decodeFromString<CookCheckpoint>(it) }
            ?.takeIf { it.baseMenuHash.isNotBlank() }

    fun encodeMenuChangeLog(log: MenuChangeLog): String = json.encodeToString(log)

    fun decodeMenuChangeLog(raw: String?): MenuChangeLog? =
        decode(raw) { json.decodeFromString<MenuChangeLog>(it) }

    fun encodeAppliedIds(ids: Collection<String>): String =
        json.encodeToString(ListSerializer(String.serializer()), ids.toList())

    fun decodeAppliedIds(raw: String?): List<String> =
        decode(raw) { json.decodeFromString(ListSerializer(String.serializer()), it) }
            .orEmpty()

    fun encodeProcessedEats(keys: Collection<String>): String =
        json.encodeToString(ListSerializer(String.serializer()), keys.toList())

    fun decodeProcessedEats(raw: String?): List<String> =
        decode(raw) { json.decodeFromString(ListSerializer(String.serializer()), it) }
            .orEmpty()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(CookProcessedEatsPolicy.MAX_PROCESSED_KEYS)

    private inline fun <T> decode(raw: String?, parse: (String) -> T): T? {
        if (raw.isNullOrBlank()) return null
        return try {
            parse(raw)
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Minimal key-value boundary for durable cook state. Android uses
 * SharedPreferences (`ai_cook_state`, preserving legacy cursor keys); JVM
 * tests use [MemoryCookKeyValueStore].
 */
interface CookKeyValueStore {
    fun readString(key: String): String?
    fun readLong(key: String, default: Long = 0L): Long

    /**
     * Commits string and long changes in one batch (one SharedPreferences
     * editor commit on Android). A null string value removes that key.
     */
    fun commit(
        strings: Map<String, String?> = emptyMap(),
        longs: Map<String, Long> = emptyMap(),
    )
}

/** Pure in-memory store used by JVM tests and as a safe default. */
class MemoryCookKeyValueStore : CookKeyValueStore {
    private val strings = HashMap<String, String>()
    private val longs = HashMap<String, Long>()

    @Synchronized
    override fun readString(key: String): String? = strings[key]

    @Synchronized
    override fun readLong(key: String, default: Long): Long = longs[key] ?: default

    @Synchronized
    override fun commit(strings: Map<String, String?>, longs: Map<String, Long>) {
        for ((key, value) in strings) {
            if (value == null) this.strings.remove(key) else this.strings[key] = value
        }
        for ((key, value) in longs) {
            this.longs[key] = value
        }
    }
}

/**
 * Durable deterministic cook state: committed cursor, cooldown timestamp,
 * pending proposal, in-progress checkpoint, undoable menu change log and
 * applied proposal ids. Lives in the existing `ai_cook_state` preferences so
 * no Feeder storage document schema changes.
 */
class CookStateStore(
    private val keyValue: CookKeyValueStore = MemoryCookKeyValueStore(),
) {
    fun readCursor(): CookCursor? = CookCursor.parse(keyValue.readString(KEY_CURSOR))

    fun writeCursor(cursor: CookCursor?) {
        keyValue.commit(strings = mapOf(KEY_CURSOR to cursor?.encode()))
    }

    fun readLastCookAt(): Long = keyValue.readLong(KEY_LAST_COOK_AT, 0L)

    fun writeLastCookAt(value: Long) {
        keyValue.commit(longs = mapOf(KEY_LAST_COOK_AT to value.coerceAtLeast(0L)))
    }

    fun readPendingProposal(): CookProposal? =
        CookStateCodec.decodeProposal(keyValue.readString(KEY_PENDING_PROPOSAL))

    fun writePendingProposal(proposal: CookProposal?) {
        keyValue.commit(
            strings = mapOf(
                KEY_PENDING_PROPOSAL to proposal?.let(CookStateCodec::encodeProposal),
            ),
        )
    }

    fun readCheckpoint(): CookCheckpoint? =
        CookStateCodec.decodeCheckpoint(keyValue.readString(KEY_CHECKPOINT))

    fun writeCheckpoint(checkpoint: CookCheckpoint?) {
        keyValue.commit(
            strings = mapOf(
                KEY_CHECKPOINT to checkpoint?.let(CookStateCodec::encodeCheckpoint),
            ),
        )
    }

    fun readMenuChangeLog(): MenuChangeLog =
        CookStateCodec.decodeMenuChangeLog(keyValue.readString(KEY_MENU_CHANGE_LOG))
            ?: MenuChangeLog()

    fun writeMenuChangeLog(log: MenuChangeLog) {
        keyValue.commit(
            strings = mapOf(KEY_MENU_CHANGE_LOG to CookStateCodec.encodeMenuChangeLog(log)),
        )
    }

    fun readAppliedProposalIds(): Set<String> =
        CookStateCodec.decodeAppliedIds(keyValue.readString(KEY_APPLIED_PROPOSALS))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    /** Persisted per-eat processed ledger (Bug 1): only eats the user organized. */
    fun readProcessedEatKeys(): Set<String> =
        CookStateCodec.decodeProcessedEats(keyValue.readString(KEY_PROCESSED_EATS)).toSet()

    fun writeProcessedEatKeys(keys: Collection<String>) {
        keyValue.commit(
            strings = mapOf(
                KEY_PROCESSED_EATS to CookStateCodec.encodeProcessedEats(
                    CookProcessedEatsPolicy.sanitize(keys),
                ),
            ),
        )
    }

    /**
     * Flags-only reset so eats burned by earlier blanket cursors become
     * reviewable again. Clears the cursor, per-eat ledger and the applied /
     * pending proposal guards (otherwise the identical re-proposal would be
     * rejected as "already applied"); never touches menu, change log or eats.
     */
    fun resetOrganizedEats() {
        keyValue.commit(
            strings = mapOf(
                KEY_CURSOR to null,
                KEY_PROCESSED_EATS to null,
                KEY_LEGACY_EAT_COUNT to null,
                KEY_APPLIED_PROPOSALS to null,
                KEY_PENDING_PROPOSAL to null,
                KEY_CHECKPOINT to null,
            ),
            longs = mapOf(KEY_LEGACY_EAT_COUNT to 0L),
        )
    }

    /** Persists a pending proposal + checkpoint + cooldown timestamp atomically. */
    fun recordProposal(
        proposal: CookProposal,
        checkpoint: CookCheckpoint,
        lastCookAt: Long,
    ) {
        keyValue.commit(
            strings = mapOf(
                KEY_PENDING_PROPOSAL to CookStateCodec.encodeProposal(proposal),
                KEY_CHECKPOINT to CookStateCodec.encodeCheckpoint(checkpoint),
            ),
            longs = mapOf(KEY_LAST_COOK_AT to lastCookAt.coerceAtLeast(0L)),
        )
    }

    /**
     * Atomically advances the committed cursor, appends the change-log entry,
     * remembers the applied proposal id, persists the per-eat processed ledger
     * delta and clears pending/checkpoint state.
     */
    fun recordApplied(
        cursor: CookCursor?,
        change: MenuChange,
        proposalId: String,
        processedEatKeys: Collection<String> = emptyList(),
    ) {
        val updatedLog = MenuChangeLogPolicy.append(readMenuChangeLog(), change)
        val applied = (readAppliedProposalIds() + proposalId.trim())
            .filter { it.isNotEmpty() }
            .sorted()
            .takeLast(MAX_APPLIED_IDS)
        keyValue.commit(
            strings = mapOf(
                KEY_CURSOR to cursor?.encode(),
                KEY_PENDING_PROPOSAL to null,
                KEY_CHECKPOINT to null,
                KEY_MENU_CHANGE_LOG to CookStateCodec.encodeMenuChangeLog(updatedLog),
                KEY_APPLIED_PROPOSALS to CookStateCodec.encodeAppliedIds(applied),
                KEY_PROCESSED_EATS to CookStateCodec.encodeProcessedEats(
                    CookProcessedEatsPolicy.sanitize(processedEatKeys),
                ),
            ),
        )
    }

    /** Persists an undo cursor rollback together with the marked change log. */
    fun recordUndo(
        cursor: CookCursor?,
        log: MenuChangeLog,
        processedEatKeys: Collection<String> = emptyList(),
    ) {
        keyValue.commit(
            strings = mapOf(
                KEY_CURSOR to cursor?.encode(),
                KEY_MENU_CHANGE_LOG to CookStateCodec.encodeMenuChangeLog(log),
                KEY_PROCESSED_EATS to CookStateCodec.encodeProcessedEats(
                    CookProcessedEatsPolicy.sanitize(processedEatKeys),
                ),
            ),
        )
    }

    /** Clears pending proposal/checkpoint without touching committed cursor. */
    fun clearPending() {
        keyValue.commit(
            strings = mapOf(
                KEY_PENDING_PROPOSAL to null,
                KEY_CHECKPOINT to null,
            ),
        )
    }

    /** Marks a no-applicable-changes cook acknowledged and advances the cursor. */
    fun acknowledgeNoOpCursor(cursor: CookCursor) {
        keyValue.commit(
            strings = mapOf(
                KEY_CURSOR to cursor.encode(),
                KEY_PENDING_PROPOSAL to null,
                KEY_CHECKPOINT to null,
            ),
        )
    }

    /** Legacy eat-count cursor from builds before timestamp|pageUrl. */
    fun readLegacyEatCount(): Int =
        keyValue.readLong(KEY_LEGACY_EAT_COUNT, 0L).toInt().coerceAtLeast(0)

    fun clearLegacyEatCount() {
        keyValue.commit(longs = mapOf(KEY_LEGACY_EAT_COUNT to 0L))
    }

    companion object {
        const val PREFS = "ai_cook_state"
        const val KEY_CURSOR = "cook_cursor"
        const val KEY_LAST_COOK_AT = "last_cook_at"
        const val KEY_LAST_QUERIES_AT = "last_queries_at"
        const val KEY_PENDING_PROPOSAL = "pending_proposal"
        const val KEY_CHECKPOINT = "cook_checkpoint"
        const val KEY_MENU_CHANGE_LOG = "menu_change_log"
        const val KEY_APPLIED_PROPOSALS = "applied_proposal_ids"
        const val KEY_LEGACY_EAT_COUNT = "last_cooked_eat_count"
        const val KEY_PROCESSED_EATS = "processed_eat_keys"
        private const val MAX_APPLIED_IDS = 64
    }
}
