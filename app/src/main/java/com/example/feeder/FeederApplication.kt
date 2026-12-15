package com.example.feeder

import android.app.Application
import com.example.feeder.ai.EvidenceEnrichmentWorker
import com.example.feeder.discovery.DiscoveryWorker
import com.example.feeder.feed.StreamResolver

/**
 * Starts the app-scoped resolver before any feed URL can be resolved, and
 * schedules background discovery so the candidate pool fills even before the
 * user opens the feed (periodic 30-min top-ups + one immediate run).
 */
class FeederApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        StreamResolver.initialize(this)
        DiscoveryWorker.enqueuePeriodic(this)
        DiscoveryWorker.enqueue(this)
        // Best-effort backfill of evidence for eats captured before 2.9a.
        // Cooldown, network and battery constraints are enforced by the worker.
        EvidenceEnrichmentWorker.enqueue(this)
    }
}
