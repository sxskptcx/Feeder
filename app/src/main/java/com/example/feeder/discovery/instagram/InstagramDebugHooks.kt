package com.example.feeder.discovery.instagram

import android.content.Context
import android.content.pm.ApplicationInfo

/**
 * Debug-build-only fault injection used to live-verify Instagram endpoint
 * rotation recovery (`HTTP 200 {"data":null,"errors":[...]}`).
 *
 * Inert in release builds (`FLAG_DEBUGGABLE` false) and whenever the persisted
 * one-shot flag `ig_debug.xml/force_stale_graphql_once` is absent/false.
 * Never logs cookies or header values.
 */
object InstagramDebugHooks {
    private const val PREFS = "ig_debug"
    private const val KEY_FORCE_STALE_ONCE = "force_stale_graphql_once"
    const val STALE_GRAPHQL_URL: String = "https://www.instagram.com/api/graphql"
    const val STALE_DOC_ID: String = "debug-stale"

    fun isDebuggable(context: Context?): Boolean {
        val app = context?.applicationContext ?: return false
        return (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    fun consumeForceStaleOnce(context: Context?): Boolean {
        if (!isDebuggable(context)) return false
        val prefs = context!!.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_FORCE_STALE_ONCE, false)) return false
        prefs.edit().putBoolean(KEY_FORCE_STALE_ONCE, false).commit()
        return true
    }

    /** Testable predicate for the synthetic stale response body (no secrets). */
    fun isStaleDebugRequest(url: String, method: String, body: String?): Boolean =
        url == STALE_GRAPHQL_URL &&
            method.equals("POST", ignoreCase = true) &&
            body.orEmpty().contains("doc_id=$STALE_DOC_ID")

    fun forcedStaleResponseBody(): String =
        """{"data":null,"errors":[{"message":"debug forced stale doc_id"}]}"""
}
