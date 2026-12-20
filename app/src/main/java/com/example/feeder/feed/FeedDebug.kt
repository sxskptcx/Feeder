package com.example.feeder.feed

import android.content.Context
import android.content.pm.ApplicationInfo

/**
 * Debug-only testing switches: force the TikTok embed player or the TikTok
 * video-page resolver so both fallback paths can be exercised on a real
 * device. A release build always returns false for every switch.
 */
internal object FeedDebug {
    private const val PREFS = "feed_debug"
    private const val KEY_FORCE_EMBED = "force_tiktok_embed"
    private const val KEY_FORCE_PAGE = "force_tiktok_page"
    private const val KEY_DEV_OVERLAY = "dev_overlay"

    fun forceTikTokEmbed(context: Context): Boolean =
        debug(context) && prefs(context).getBoolean(KEY_FORCE_EMBED, false)

    fun setForceTikTokEmbed(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_FORCE_EMBED, value).apply()
    }

    fun forceTikTokPage(context: Context): Boolean =
        debug(context) && prefs(context).getBoolean(KEY_FORCE_PAGE, false)

    fun setForceTikTokPage(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_FORCE_PAGE, value).apply()
    }

    /** Debug-only discovery diagnostics overlay on the main feed. */
    fun devOverlay(context: Context): Boolean =
        debug(context) && prefs(context).getBoolean(KEY_DEV_OVERLAY, false)

    fun setDevOverlay(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_DEV_OVERLAY, value).apply()
    }

    fun isDebuggable(context: Context): Boolean = debug(context)

    /**
     * Persisted embed-tier evidence (debug builds): how often the WebView
     * surfaces mounted and whether they ended ready, throttled (2005) or dead.
     * Aggregated across sessions so the tier can be judged from data instead of
     * inferred from one IP that development has made unrepresentative.
     */
    fun recordEmbedOutcome(context: Context, outcome: String) {
        if (!debug(context)) return
        val key = "embed_" + outcome.filter { it.isLetter() }.take(16)
        if (key == "embed_") return
        val p = prefs(context)
        val count = p.getInt(key, 0) + 1
        p.edit().putInt(key, count).apply()
        android.util.Log.i("FeedDebug", "embed outcome=$outcome total=$count")
    }

    /** Current embed counters (debug inspection). */
    fun embedCounters(context: Context): Map<String, Int> =
        prefs(context).all
            .filterKeys { it.startsWith("embed_") }
            .mapValues { (it.value as? Int) ?: 0 }

    private fun debug(context: Context): Boolean =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
