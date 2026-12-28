package com.example.feeder

import android.app.Application
import android.content.pm.ApplicationInfo
import com.example.feeder.evidence.EvidenceEnrichmentWorker
import com.example.feeder.discovery.DiscoveryLedger
import com.example.feeder.discovery.DiscoveryTelemetry
import com.example.feeder.discovery.DiscoveryWorker
import com.example.feeder.discovery.PlatformFetchers
import com.example.feeder.feed.StreamResolver
import com.example.feeder.saved.installFeederImageLoader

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
        // Shared Coil ImageLoader (Saved Videos miniatures): one OkHttp-backed
        // loader with bounded memory/disk caches and request deduplication.
        installFeederImageLoader()
        DiscoveryTelemetry.init(this)
        DiscoveryLedger.init(this)
        PlatformFetchers.initSubredditMatcher(this)
        DiscoveryWorker.enqueuePeriodic(this)
        DiscoveryWorker.enqueue(this)
        // Best-effort backfill of evidence for eats captured before 2.9a.
        // Cooldown, network and battery constraints are enforced by the worker.
        EvidenceEnrichmentWorker.enqueue(this)
    }
}
