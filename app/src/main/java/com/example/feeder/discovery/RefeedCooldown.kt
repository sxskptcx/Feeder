package com.example.feeder.discovery

import android.content.Context
import android.content.SharedPreferences

/**
 * Pure policy for app-level Refeed coalescing. Rapid repeated Refeeds are
 * blocked for a minimum interval so spamming the button cannot hammer
 * Instagram into checkpoints; an explicit manual Refeed is honored again once
 * the interval has elapsed.
 */
object RefeedCooldownPolicy {
    const val MIN_INTERVAL_MS: Long = 20_000L

    fun remainingMs(lastRefeedAtMs: Long, nowMs: Long): Long {
        if (lastRefeedAtMs <= 0L) return 0L
        val elapsed = (nowMs.coerceAtLeast(0L) - lastRefeedAtMs).coerceAtLeast(0L)
        return (MIN_INTERVAL_MS - elapsed).coerceAtLeast(0L)
    }

    fun canStart(lastRefeedAtMs: Long, nowMs: Long): Boolean =
        remainingMs(lastRefeedAtMs, nowMs) <= 0L
}

/** Persists the last accepted Refeed request timestamp across process death. */
class RefeedCooldownStore(context: Context) {
    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun lastRefeedAtMs(): Long = prefs.getLong(KEY_LAST_REFEED_AT, 0L)

    fun remainingMs(nowMs: Long = System.currentTimeMillis()): Long =
        RefeedCooldownPolicy.remainingMs(lastRefeedAtMs(), nowMs)

    @Synchronized
    fun tryAcquire(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!RefeedCooldownPolicy.canStart(lastRefeedAtMs(), nowMs)) return false
        prefs.edit().putLong(KEY_LAST_REFEED_AT, nowMs.coerceAtLeast(1L)).apply()
        return true
    }

    @Synchronized
    fun reset() {
        prefs.edit().remove(KEY_LAST_REFEED_AT).apply()
    }

    companion object {
        private const val PREFS = "discovery_refeed_cooldown"
        private const val KEY_LAST_REFEED_AT = "last_refeed_at_ms"
    }
}
