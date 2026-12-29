package com.example.feeder

import android.app.Application
import android.content.pm.ApplicationInfo
import com.example.feeder.evidence.EvidenceEnrichmentWorker
import com.example.feeder.discovery.DiscoveryLedger
import com.example.feeder.discovery.DiscoveryTelemetry
import com.example.feeder.discovery.DiscoveryWorker
import com.example.feeder.discovery.PlatformFetchers
import com.example.feeder.feed.StreamResolver
import com.example.feeder.graph.EntityGraphDatabaseHolder
import com.example.feeder.graph.sync.EntitySyncCoordinator
import com.example.feeder.graph.sync.EntitySyncWorker
import com.example.feeder.menu.AutoCookService
import com.example.feeder.menu.CookStateStore
import com.example.feeder.menu.SharedPreferencesCookKeyValueStore
import com.example.feeder.saved.installFeederImageLoader
import com.example.feeder.settings.KnowledgeDatabaseStateLoader
import com.example.feeder.storage.FeedStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Starts the app-scoped resolver before any feed URL can be resolved, and
 * schedules background discovery so the candidate pool fills even before the
 * user opens the feed (periodic 30-min top-ups + one immediate run).
 */
class FeederApplication : Application() {
    /** Lazy app-scoped production `entity_graph.db` holder (no I/O until first use). */
    lateinit var entityGraph: EntityGraphDatabaseHolder
        private set

    /** Serialized first-boot seed hydrator + incremental source sync coordinator. */
    lateinit var entitySync: EntitySyncCoordinator
        private set

    /** IO-backed snapshot loader for the Settings "Knowledge database" card. */
    lateinit var knowledgeDatabase: KnowledgeDatabaseStateLoader
        private set

    /** Deterministic, AI-free auto-cook coordinator (no model/network dependency). */
    lateinit var autoCook: AutoCookService
        private set

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
        com.example.feeder.discovery.reddit.RedditSessionStore.init(this)
        PlatformFetchers.initSubredditMatcher(this)
        // Warm the Reddit fallback query/audit cache off the main thread so
        // the first Refeed never pays the cold query-planning cost inline.
        applicationScope.launch {
            runCatching {
                com.example.feeder.discovery.RedditDiscoveryPolicy.prewarm(0.5)
            }
        }
        DiscoveryWorker.enqueuePeriodic(this)
        DiscoveryWorker.enqueue(this)
        // Best-effort backfill of evidence for eats captured before 2.9a.
        // Cooldown, network and battery constraints are enforced by the worker.
        EvidenceEnrichmentWorker.enqueue(this)

        // Knowledge graph: app-scoped DB holder + serialized hydrator/sync.
        // All DB/gzip/network work happens on IO inside workers; enqueue here
        // only posts lightweight WorkManager requests.
        entityGraph = EntityGraphDatabaseHolder(this)
        entitySync = EntitySyncCoordinator(
            openGraph = { entityGraph.components() },
        )
        knowledgeDatabase = KnowledgeDatabaseStateLoader(
            openCore = { entityGraph.components().core },
            statusProvider = { entitySync.status.value },
        )
        EntitySyncWorker.enqueueHydration(this)
        EntitySyncWorker.enqueuePeriodicSync(this)

        // Deterministic AutoCook: pure menu proposal/apply/undo over the
        // existing storage + optional entity graph, with zero model calls.
        val storage = FeedStorage.getInstance(this, applicationScope)
        autoCook = AutoCookService(
            menuReader = { storage.loadUserProfile() },
            menuWriter = { storage.saveUserProfile(it) },
            eatReader = { storage.loadEatEvents() },
            blacklistReader = { storage.loadAppSettings().blacklistedTopics },
            graphProvider = { entityGraph.existingOrNull()?.core },
            stateStore = CookStateStore(SharedPreferencesCookKeyValueStore(this)),
        )
    }
}
