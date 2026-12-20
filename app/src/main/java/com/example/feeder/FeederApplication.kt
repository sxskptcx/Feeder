package com.example.feeder

import android.app.Application
import android.content.pm.ApplicationInfo
import com.example.feeder.ai.EvidenceEnrichmentWorker
import com.example.feeder.discovery.DiscoveryLedger
import com.example.feeder.discovery.DiscoveryTelemetry
import com.example.feeder.discovery.DiscoveryWorker
import com.example.feeder.discovery.EndpointRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.example.feeder.feed.StreamResolver

/**
 * Starts the app-scoped resolver before any feed URL can be resolved, and
 * schedules background discovery so the candidate pool fills even before the
 * user opens the feed (periodic 30-min top-ups + one immediate run).
 */
class FeederApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Debug builds: the embed WebView is inspectable via chrome://inspect
        // from the development computer. Release builds never enable it.
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            android.webkit.WebView.setWebContentsDebuggingEnabled(true)
        }
        StreamResolver.initialize(this)
        DiscoveryTelemetry.init(this)
        DiscoveryLedger.init(this)
        // Dynamic public instance lists refresh at most once/24h, cached in
        // prefs; bundled seeds always remain available when offline.
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { EndpointRegistry.refreshIfStale(this@FeederApplication) }
        }
        DiscoveryWorker.enqueuePeriodic(this)
        DiscoveryWorker.enqueue(this)
        // Best-effort backfill of evidence for eats captured before 2.9a.
        // Cooldown, network and battery constraints are enforced by the worker.
        EvidenceEnrichmentWorker.enqueue(this)
    }
}
