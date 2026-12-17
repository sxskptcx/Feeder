package com.example.feeder.ai

/**
 * Phase 3.2 - when an automatic cook is worth its time and heat.
 *
 * Automatic cooking happens only while the app is open (the user's choice), after
 * enough new eats, and only when the device is cool enough. There is deliberately
 * no battery-percentage rule; the thermal guard is what protects low-end phones.
 *
 * Pure JVM: the Android thermal/battery values are passed in.
 */
object CookTriggerPolicy {

    /** New eats needed before an automatic cook (test 5 / 10 / 25 / 50). */
    const val MIN_NEW_EATS: Int = 25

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
        val embeddingInstalled: Boolean = false,
        /** PowerManager thermal status (0 = none ... 6 = shutdown). */
        val thermalStatus: Int = 0,
        /** Battery temperature in Celsius; NaN when unknown. */
        val batteryTempC: Double = Double.NaN,
        val lastCookAt: Long = 0,
        val nowMs: Long = 0,
        /** Debug-only testing switch: ignore heat (never set in release). */
        val ignoreThermal: Boolean = false,
    )

    sealed interface Decision {
        data object Ready : Decision
        data class Blocked(val reason: String) : Decision
    }

    /**
     * Eats after the stored cursor. A shrunken log (reset/restore) or a fresh
     * install returns everything, so nothing is ever silently skipped.
     */
    fun newEats(events: List<com.example.feeder.storage.StoredEatEvent>, lastCount: Int): List<com.example.feeder.storage.StoredEatEvent> =
        when {
            lastCount <= 0 -> events
            lastCount > events.size -> events
            else -> events.drop(lastCount)
        }

    fun decide(input: Input): Decision {
        if (input.running) return Decision.Blocked("A cook is already running")
        if (!input.foreground) return Decision.Blocked("The app is not open")
        if (!input.modelInstalled) return Decision.Blocked("No language model installed")
        if (!input.embeddingInstalled) return Decision.Blocked("No embedding model installed")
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
