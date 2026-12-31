package com.example.feeder

import android.app.Application
import android.content.pm.ApplicationInfo
import com.example.feeder.evidence.EvidenceEnrichmentWorker
import com.example.feeder.discovery.DiscoveryLedger
import com.example.feeder.discovery.DiscoveryTelemetry
import com.example.feeder.discovery.DiscoveryWorker
import com.example.feeder.discovery.PlatformFetchers
import com.example.feeder.discovery.PrefetchScheduler
import com.example.feeder.feed.StreamResolver
import com.example.feeder.graph.EntityGraphDatabaseHolder
import com.example.feeder.graph.sync.EntitySyncCoordinator
import com.example.feeder.graph.sync.EntitySyncWorker
import com.example.feeder.menu.AutoCookService
import com.example.feeder.menu.CookStateStore
import com.example.feeder.menu.SharedPreferencesCookKeyValueStore
import com.example.feeder.repository.FeedRepository
import com.example.feeder.saved.installFeederImageLoader
import com.example.feeder.settings.KnowledgeDatabaseStateLoader
import com.example.feeder.discovery.DiscoveryHttpCache
import com.example.feeder.discovery.FallbackQueryPolicy
import com.example.feeder.discovery.GoogleNewsDecodeCache
import com.example.feeder.discovery.QueryHistoryStore
import com.example.feeder.discovery.QueryMixPolicy
import com.example.feeder.discovery.SerpCache
import com.example.feeder.discovery.TopicSuffixPolicy
import com.example.feeder.graph.EntityDomainPolicy
import com.example.feeder.graph.EntityQueryGuards
import com.example.feeder.graph.EntityTextPolicy
import com.example.feeder.storage.FeedStorage
import com.example.feeder.util.AppMemoryPressure
import com.example.feeder.util.MemoryPressureActions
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

    /**
     * Phase 8.0a: `onTrimMemory` / `onLowMemory` hygiene. Releases only
     * non-visible playback, drops image/network/planner caches and never
     * mutates persisted menu/history/prefetch state or bumps menuRevision.
     */
    private val memoryActions = object : MemoryPressureActions {
        override fun releaseBackgroundPlayback() {
            AppMemoryPressure.releaseBackgroundPlayback()
        }

        override fun trimImageCache(clear: Boolean) {
            runCatching {
                coil3.SingletonImageLoader.get(this@FeederApplication).memoryCache?.clear()
            }
        }

        override fun clearNetworkCaches() {
            runCatching { DiscoveryHttpCache.clear() }
            runCatching { SerpCache.clearAll() }
            runCatching { GoogleNewsDecodeCache.clear() }
        }

        override fun dropPlannerCaches() {
            runCatching { EntityTextPolicy.clearCaches() }
            runCatching { EntityQueryGuards.clearCaches() }
            runCatching { EntityDomainPolicy.clearCaches() }
            runCatching { QueryMixPolicy.clearCaches() }
            runCatching { TopicSuffixPolicy.clearCaches() }
            runCatching { FallbackQueryPolicy.clearExpandedCache() }
            runCatching { QueryHistoryStore.dropCachedEntries() }
            if (::entityGraph.isInitialized) runCatching { entityGraph.dropMemoryCaches() }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        runCatching { AppMemoryPressure.coordinator.onTrimMemory(level, memoryActions) }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        runCatching { AppMemoryPressure.coordinator.onLowMemory(memoryActions) }
    }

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
        com.example.feeder.discovery.instagram.InstagramSessionStore.init(this)
        PlatformFetchers.initCreatorFetcher(this)
        DiscoveryWorker.enqueuePeriodic(this)
        PrefetchScheduler.schedulePeriodic(this)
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
        val menuRepository = FeedRepository(
            storage = storage,
            scope = applicationScope,
            appContext = this,
            entityIdResolver = { topic ->
                runCatching {
                    entityGraph.existingOrNull()?.core
                        ?.entitiesByNormalizedName(topic)
                        ?.map { it.id }
                        ?.distinct()
                        .orEmpty()
                }.getOrDefault(emptyList())
            },
        )
        autoCook = AutoCookService(
            menuReader = { storage.loadUserProfile() },
            menuWriter = { menuRepository.updateUserMenu(it) },
            eatReader = { storage.loadEatEvents() },
            blacklistReader = { storage.loadAppSettings().blacklistedTopics },
            graphProvider = { entityGraph.existingOrNull()?.core },
            stateStore = CookStateStore(SharedPreferencesCookKeyValueStore(this)),
        )
    }
}
