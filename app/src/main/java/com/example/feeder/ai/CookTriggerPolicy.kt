package com.example.feeder.ai

import com.example.feeder.storage.StoredEatEvent

/**
 * Phase 3.2 - when an automatic cook is worth its time and heat.
 *
 * Automatic cooking happens only while the app is open (the user's choice), after
 * enough new eats, and only when the device is cool enough. There is deliberately
 * no battery-percentage rule; the thermal guard is what protects low-end phones.
 * Embeddings are optional: without them the cook falls back to raw eat lines.
 *
 * Pure JVM: the Android thermal/battery values are passed in.
 */
object CookTriggerPolicy {

    /**
     * New eats needed before an automatic cook. Chosen after measuring the
     * Fold 6 with thermal bypass: 5 eats ~20s, 10 eats ~21s, 25 eats ~32s,
     * 50 eats ~34s. Ten keeps the menu fresh without paying the 25+ eat run
     * on every small burst.
     */
    const val MIN_NEW_EATS: Int = 10

    /** Wait a little after an eat burst so one cook covers several eats. */
    const val DEBOUNCE_MS: Long = 15_000L

    /** Never cook twice within this window automatically. */
    const val COOLDOWN_MS: Long = 5L * 60L * 1000L

    /** PowerManager thermal status from which an automatic cook waits. */
    const val MAX_THERMAL_STATUS: Int = 2 // MODERATE and above are blocked

    /** Battery temperature above which an automatic cook waits. */
    const val MAX_BATTERY_TEMP_C: Double = 38.0

    /** How long an automatic result waits for Review/Cancel before applying. */
    const val AUTO_APPLY_DELAY_MS: Long = 20_000L

    data class Input(
        val newEats: Int = 0,
        val running: Boolean = false,
        val foreground: Boolean = true,
        val modelInstalled: Boolean = false,
        /** PowerManager thermal status (0 = none ... 6 = shutdown). */
        val thermalStatus: Int = 0,
        /** Battery temperature in Celsius; NaN when unknown. */
        val batteryTempC: Double = Double.NaN,
        val lastCookAt: Long = 0,
        val nowMs: Long = 0,
        /** Debug-only testing switch: ignore heat (never set in release). */
        val ignoreThermal: Boolean = false,
        /** A finished proposal/checkpoint is already waiting for the user. */
        val pendingProposal: Boolean = false,
    )

    sealed interface Decision {
        data object Ready : Decision
        data class Blocked(val reason: String) : Decision
    }

    /** Stable eat identity used by the `timestamp|pageUrl` cursor. */
    fun eventKey(event: StoredEatEvent): String =
        CookCursor(event.timestamp, event.pageUrl).encode()

    fun cursorFor(event: StoredEatEvent): CookCursor =
        CookCursor(event.timestamp, event.pageUrl)

    /**
     * Watermark for a batch: the newest timestamp, its max pageUrl, and the
     * keys of ALL eats at that timestamp so same-second ties are remembered.
     */
    fun latestCursor(events: List<StoredEatEvent>): CookCursor? {
        if (events.isEmpty()) return null
        val maxTimestamp = events.maxOf { it.timestamp }
        val atMax = events.filter { it.timestamp == maxTimestamp }
        val last = atMax.maxByOrNull { it.pageUrl } ?: return null
        val seen = atMax.map { cursorFor(it).encode() }.distinct().sorted()
        return CookCursor(maxTimestamp, last.pageUrl, seen)
    }

    /**
     * Eats strictly newer than the stored cursor. Handles both the legacy
     * `timestamp|pageUrl` cursor and the newer seen-keys cursor so
     * same-timestamp eats are never dropped or repeated. A shrunken log
     * (reset/restore) or a fresh install returns everything.
     */
    fun newEats(events: List<StoredEatEvent>, cursor: CookCursor?): List<StoredEatEvent> {
        if (events.isEmpty() || cursor == null) return events
        val maxTimestamp = events.maxOfOrNull { it.timestamp } ?: return emptyList()
        if (cursor.timestamp > maxTimestamp) return events
        if (cursor.seenKeys.isNotEmpty()) {
            val seenPages = HashSet<String>()
            seenPages += cursor.pageUrl
            for (key in cursor.seenKeys) {
                val sep = key.indexOf('|')
                if (sep >= 0 && sep < key.lastIndex) {
                    seenPages += key.substring(sep + 1).trim()
                }
            }
            return events.filter { event ->
                event.timestamp > cursor.timestamp ||
                    (event.timestamp == cursor.timestamp && event.pageUrl !in seenPages)
            }
        }
        val match = events.indexOfFirst {
            it.timestamp == cursor.timestamp && it.pageUrl == cursor.pageUrl
        }
        if (match >= 0) return events.drop(match + 1)
        return events.filter { event ->
            event.timestamp > cursor.timestamp ||
                (event.timestamp == cursor.timestamp && event.pageUrl > cursor.pageUrl)
        }
    }

    fun decide(input: Input): Decision {
        if (input.running) return Decision.Blocked("A cook is already running")
        if (input.pendingProposal) {
            return Decision.Blocked("A cook result is waiting for review")
        }
        if (!input.foreground) return Decision.Blocked("The app is not open")
        if (!input.modelInstalled) return Decision.Blocked("No language model installed")
        if (input.newEats < MIN_NEW_EATS) {
            return Decision.Blocked("${MIN_NEW_EATS - input.newEats} more new eats needed")
        }
        if (!input.ignoreThermal && input.thermalStatus >= MAX_THERMAL_STATUS) {
            return Decision.Blocked("The device is warm - waiting")
        }
        if (!input.ignoreThermal && input.batteryTempC.isFinite() &&
            input.batteryTempC >= MAX_BATTERY_TEMP_C
        ) {
            return Decision.Blocked("The battery is warm - waiting")
        }
        if (input.lastCookAt > 0 && input.nowMs - input.lastCookAt < COOLDOWN_MS) {
            return Decision.Blocked("Cooling down between cooks")
        }
        return Decision.Ready
    }
}
