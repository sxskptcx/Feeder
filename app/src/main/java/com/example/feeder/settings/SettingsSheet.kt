package com.example.feeder.settings

import android.app.Activity
import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.feeder.FeederApplication
import com.example.feeder.feed.FeedDebug
import com.example.feeder.graph.sync.EntityHydrationStatus
import com.example.feeder.graph.sync.EntitySyncWorker
import com.example.feeder.menu.AutoOrganizeCard
import com.example.feeder.repository.FeedRepository
import com.example.feeder.storage.FeedStorage
import com.example.feeder.storage.StoragePreview
import com.example.feeder.storage.StorageStats
import com.example.feeder.storage.StorageVault
import com.example.feeder.storage.StoredAppSettings
import com.example.feeder.storage.WatchHistoryRetention
import com.example.feeder.ui.components.FredLoadingMascot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

private const val SETTINGS_TAG = "FeederSettings"

/**
 * Phase 2.7 - Settings overlay opened from the long-press action sheet.
 *
 * Only storage is configurable for now:
 *  - the durable folder (survives uninstall, user-owned through SAF),
 *  - move / copy / restore / export (.zip) / reset.
 *
 * The app-private working store is never shown as a chooser: it is an
 * implementation detail that stays fast and always available. The folder is
 * the durable copy the user controls.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    storage: FeedStorage,
    repository: FeedRepository,
    onClose: () -> Unit,
    onDiscoveryFiltersChanged: () -> Unit = {},
    onDebugModeChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val app = context.applicationContext as? FeederApplication
    val scope = rememberCoroutineScope()
    val vault = remember { storage.vault() }
    val snackbarHostState = remember { SnackbarHostState() }
    val hydrationStatusFlow = remember(app) {
        app?.entitySync?.status ?: MutableStateFlow<EntityHydrationStatus>(EntityHydrationStatus.Idle)
    }
    val hydrationStatus by hydrationStatusFlow.collectAsState()

    var stats by remember { mutableStateOf<StorageStats?>(null) }
    var appSettings by remember { mutableStateOf<StoredAppSettings?>(null) }
    var locationLabel by remember { mutableStateOf(vault.currentLabel()) }
    var locationAvailable by remember { mutableStateOf(vault.isConfigured() && vault.isAvailable()) }
    var busy by remember { mutableStateOf<String?>(null) }
    var resetMode by remember { mutableStateOf<ResetMode?>(null) }
    var restoreRequest by remember { mutableStateOf<RestoreRequest?>(null) }
    var forceTikTokEmbed by remember { mutableStateOf(FeedDebug.forceTikTokEmbed(context)) }
    var forceTikTokPage by remember { mutableStateOf(FeedDebug.forceTikTokPage(context)) }
    var devOverlay by remember { mutableStateOf(FeedDebug.devOverlay(context)) }
    // Query Lab: inspect the weighted mix instead of scrolling.
    var queryLabText by remember { mutableStateOf("") }
    var queryLabComparison by remember { mutableStateOf("") }
    var queryLabSeed by remember { mutableStateOf("1") }
    var queryLabBusy by remember { mutableStateOf(false) }

    // Which action the next folder pick feeds into.
    var pickMode by remember { mutableStateOf(FolderMode.SET) }

    fun notify(message: String) {
        scope.launch { snackbarHostState.showSnackbar(message) }
    }

    suspend fun refresh() {
        stats = withContext(Dispatchers.IO) {
            try {
                storage.storageStats()
            } catch (error: Exception) {
                Log.w(SETTINGS_TAG, "Stats failed", error)
                null
            }
        }
        appSettings = withContext(Dispatchers.IO) {
            try {
                storage.loadAppSettings()
            } catch (error: Exception) {
                Log.w(SETTINGS_TAG, "Settings failed", error)
                null
            }
        }
        locationLabel = vault.currentLabel()
        locationAvailable = vault.isConfigured() && vault.isAvailable()
    }

    fun saveDiscoveryFilters(hideRedditNsfw: Boolean, hideAiGenerated: Boolean) {
        scope.launch {
            busy = "Saving…"
            try {
                val updated = (appSettings ?: StoredAppSettings()).copy(
                    hideRedditNsfw = hideRedditNsfw,
                    hideAiGenerated = hideAiGenerated,
                )
                withContext(Dispatchers.IO) { storage.saveAppSettings(updated) }
                appSettings = updated
                notify(
                    when {
                        !hideRedditNsfw -> "Reddit NSFW allowed (balanced cap)"
                        hideAiGenerated -> "NSFW + AI-generated filters updated"
                        else -> "Reddit NSFW hidden"
                    },
                )
                onDiscoveryFiltersChanged()
            } finally {
                busy = null
                refresh()
            }
        }
    }

    fun saveDebugMode(enabled: Boolean) {
        scope.launch {
            busy = "Saving…"
            try {
                val updated = (appSettings ?: StoredAppSettings()).copy(debugMode = enabled)
                withContext(Dispatchers.IO) { storage.saveAppSettings(updated) }
                appSettings = updated
                onDebugModeChanged(enabled)
                notify(
                    if (enabled) {
                        "Debug mode on: top pool bar shown"
                    } else {
                        "Debug mode off: top pool bar hidden"
                    },
                )
            } finally {
                busy = null
                refresh()
            }
        }
    }

    LaunchedEffect(Unit) { refresh() }

    fun recreateActivity() {
        (context as? Activity)?.recreate()
    }

    /** Data reset: clears every Feeder document and runtime pref, keeps the folder. */
    suspend fun resetData() {
        withContext(Dispatchers.IO) { storage.resetAll() }
        val uri = vault.currentUri()
        if (uri != null) {
            // Drop debounced mirrors first: a late flush would write the
            // deleted data back into the folder.
            withContext(Dispatchers.IO) { vault.discardPending() }
            withContext(Dispatchers.IO) { vault.deleteFeederFiles(uri) }
        }
        clearRuntimePreferences(context)
        notify("Data reset")
        delayForSnackbar()
        recreateActivity()
    }

    /**
     * Factory reset: removes the folder connection and every remaining
     * file/pref, then ends the process so the next launch is fresh.
     */
    suspend fun factoryReset() {
        withContext(Dispatchers.IO) {
            storage.resetAll()
            val uri = vault.currentUri()
            if (uri != null) {
                vault.discardPending()
                vault.deleteFeederFiles(uri)
            }
            clearRuntimePreferences(context)
            // The folder connection is user state too: a factory reset forgets it.
            context.getSharedPreferences("feeder_storage_location", Context.MODE_PRIVATE)
                .edit().clear().commit()
            context.filesDir.listFiles()?.forEach { it.deleteRecursively() }
            context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
            context.getDatabasePath("androidx.work.workdb").parentFile
                ?.listFiles()
                ?.forEach { it.deleteRecursively() }
        }
        exitProcess(0)
    }

    suspend fun adoptFolder(uri: Uri) {
        busy = "Writing durable copy…"
        try {
            val payloads = withContext(Dispatchers.IO) { storage.snapshotPayloads() }
            val transfer = withContext(Dispatchers.IO) { vault.writeToFolder(uri, payloads) }
            if (transfer.failed > 0) {
                notify("Couldn't write every file: ${transfer.error ?: "unknown error"}")
                return
            }
            val oldUri = vault.currentUri()
            val label = SafLabel.of(context, uri)
            if (!vault.setVault(uri, label)) {
                notify("Couldn't keep access to that folder")
                return
            }
            if (oldUri != null && oldUri != uri) {
                withContext(Dispatchers.IO) { vault.deleteFeederFiles(oldUri) }
            }
            notify("Storage folder set. Your data survives uninstall now.")
        } finally {
            busy = null
            refresh()
        }
    }

    suspend fun copyToFolder(uri: Uri) {
        busy = "Copying…"
        try {
            val payloads = withContext(Dispatchers.IO) { storage.snapshotPayloads() }
            val transfer = withContext(Dispatchers.IO) { vault.writeToFolder(uri, payloads) }
            if (transfer.failed > 0) {
                notify("Copy incomplete: ${transfer.error ?: "unknown error"}")
            } else {
                notify("Copied ${transfer.written} file(s) to the folder")
            }
        } finally {
            busy = null
        }
    }

    suspend fun restoreFromFolder(uri: Uri) {
        busy = "Restoring…"
        try {
            val payloads = withContext(Dispatchers.IO) { vault.readFolder(uri) }
            if (payloads.isEmpty()) {
                notify("No readable Feeder data in that folder")
                return
            }
            val result = withContext(Dispatchers.IO) { storage.restorePayloads(payloads) }
            // Re-adopt the folder: after a reinstall the persisted grant is
            // gone, and the restored folder is exactly where future writes
            // should be mirrored again.
            if (vault.currentUri() != uri) {
                vault.setVault(uri, SafLabel.of(context, uri))
            }
            withContext(Dispatchers.IO) { vault.syncAll() }
            notify(
                "Restored ${result.restored.size} file(s). Reopening…",
            )
            delayForSnackbar()
            recreateActivity()
        } finally {
            busy = null
            refresh()
        }
    }

    /** Restores payloads read from an imported .zip backup (Phase 2.7.1). */
    suspend fun restoreImported(payloads: Map<String, String>) {
        busy = "Restoring…"
        try {
            val result = withContext(Dispatchers.IO) { storage.restorePayloads(payloads) }
            withContext(Dispatchers.IO) { vault.syncAll() }
            notify("Restored ${result.restored.size} file(s). Reopening…")
            delayForSnackbar()
            recreateActivity()
        } finally {
            busy = null
            refresh()
        }
    }

    suspend fun exportZip(uri: Uri) {
        busy = "Exporting…"
        try {
            val payloads = withContext(Dispatchers.IO) { storage.snapshotPayloads() }
            val report = withContext(Dispatchers.IO) { vault.exportZip(uri, payloads) }
            if (report.error != null) {
                notify("Export failed: ${report.error}")
            } else {
                notify("Exported ${report.files} file(s) as a .zip")
            }
        } finally {
            busy = null
        }
    }

    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = "Checking folder…"
            try {
                val preview = withContext(Dispatchers.IO) { vault.previewFolder(uri) }
                when {
                    preview.newerSchema -> notify(
                        "That folder was written by a newer Feeder version.",
                    )
                    preview.hasFeederData && pickMode == FolderMode.RESTORE ->
                        restoreRequest = RestoreRequest(
                            uri = uri,
                            payloads = null,
                            preview = preview,
                            mode = pickMode,
                        )
                    preview.hasFeederData -> restoreRequest = RestoreRequest(
                        uri = uri,
                        payloads = null,
                        preview = preview,
                        mode = FolderMode.INSPECT,
                    )
                    pickMode == FolderMode.SET -> adoptFolder(uri)
                    pickMode == FolderMode.COPY -> copyToFolder(uri)
                    pickMode == FolderMode.RESTORE -> notify("No Feeder data in that folder")
                }
            } finally {
                busy = null
            }
        }
    }

    val exportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch { exportZip(uri) }
    }

    val importPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = "Reading backup…"
            try {
                val imported = withContext(Dispatchers.IO) { vault.importZip(uri) }
                if (!imported.hasData) {
                    notify(imported.error ?: "No Feeder data in that archive")
                    return@launch
                }
                val preview = StoragePreview.summarize("Imported backup", imported.payloads)
                restoreRequest = RestoreRequest(
                    uri = null,
                    payloads = imported.payloads,
                    preview = preview,
                    mode = FolderMode.IMPORT,
                )
            } finally {
                busy = null
            }
        }
    }

    fun pickFolder(mode: FolderMode) {
        pickMode = mode
        folderPicker.launch(null)
    }

    BackHandler { onClose() }

    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                TopAppBar(
                    title = { Text("Settings") },
                    navigationIcon = {
                        IconButton(onClick = onClose) {
                            Icon(Icons.Default.Close, contentDescription = "Close settings")
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                    ),
                )
            },
        ) { padding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .navigationBarsPadding(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 4.dp,
                    bottom = 24.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Text(
                        "Storage",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                item {
                    StorageLocationCard(
                        label = locationLabel,
                        available = locationAvailable,
                        configured = vault.isConfigured(),
                    )
                }
                item {
                    StorageActions(
                        busy = busy,
                        onChangeFolder = { pickFolder(FolderMode.SET) },
                        onCopyFolder = { pickFolder(FolderMode.COPY) },
                        onRestore = { pickFolder(FolderMode.RESTORE) },
                        onExport = {
                            val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US)
                                .format(Date())
                            exportPicker.launch("feeder-backup-$stamp.zip")
                        },
                        onImport = {
                            importPicker.launch(
                                arrayOf(
                                    "application/zip",
                                    "application/x-zip-compressed",
                                    "application/octet-stream",
                                ),
                            )
                        },
                    )
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { resetMode = ResetMode.DATA },
                            enabled = busy == null,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            ),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Reset data")
                        }
                        Button(
                            onClick = { resetMode = ResetMode.FACTORY },
                            enabled = busy == null,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                            ),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Factory reset")
                        }
                    }
                }
                item {
                    Text(
                        "The folder is your durable copy: uninstalling Feeder does not " +
                            "delete it. After reinstalling, use Restore from folder to get " +
                            "your menu, eats and saved links back.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                item { HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp)) }
                item {
                    Text(
                        "Data on this device",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                item {
                    StatsCard(stats)
                }
                item { HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp)) }
                item {
                    Text(
                        "Knowledge database",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                item {
                    KnowledgeDatabaseCard(
                        loader = app?.knowledgeDatabase,
                        hydrationStatus = hydrationStatus,
                        onUpdateNow = {
                            app?.let { EntitySyncWorker.enqueueManualSync(it) }
                        },
                        onResetAndRebuild = {
                            app?.entitySync?.resetAndRebuild()
                        },
                    )
                }
                item { HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp)) }
                item {
                    Text(
                        "Menu",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                item {
                    AutoOrganizeCard(
                        autoCook = app?.autoCook,
                        eatEventsReader = { storage.loadEatEvents() },
                        onMenuChanged = { updated ->
                            scope.launch {
                                try {
                                    repository.updateUserMenu(updated)
                                } catch (error: Exception) {
                                    Log.w(SETTINGS_TAG, "Failed to sync organized menu", error)
                                }
                            }
                        },
                        compact = true,
                    )
                }
                item { HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp)) }
                item {
                    Text(
                        "Watch history",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                item {
                    WatchHistoryCard(
                        settings = appSettings,
                        recordCount = stats?.watchHistory ?: 0,
                        busy = busy,
                        onSelect = { retention ->
                            scope.launch {
                                busy = "Saving…"
                                try {
                                    val updated = (appSettings ?: StoredAppSettings())
                                        .copy(watchHistoryRetention = retention.storageValue)
                                    withContext(Dispatchers.IO) { storage.saveAppSettings(updated) }
                                    notify("Watch history: ${retention.label}")
                                } finally {
                                    busy = null
                                    refresh()
                                }
                            }
                        },
                        onClear = {
                            scope.launch {
                                busy = "Clearing…"
                                try {
                                    withContext(Dispatchers.IO) { storage.clearWatchHistory() }
                                    notify("Watch history cleared")
                                } finally {
                                    busy = null
                                    refresh()
                                }
                            }
                        },
                    )
                }
                item { HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp)) }
                item {
                    Text(
                        "Discovery filters",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                item {
                    DiscoveryFilterCard(
                        settings = appSettings,
                        busy = busy,
                        onHideRedditNsfwChange = { enabled ->
                            saveDiscoveryFilters(
                                hideRedditNsfw = enabled,
                                hideAiGenerated = appSettings?.hideAiGenerated ?: false,
                            )
                        },
                        onHideAiGeneratedChange = { enabled ->
                            saveDiscoveryFilters(
                                hideRedditNsfw = appSettings?.hideRedditNsfw ?: true,
                                hideAiGenerated = enabled,
                            )
                        },
                    )
                }
                item {
                    DebugModeCard(
                        settings = appSettings,
                        busy = busy,
                        onDebugModeChange = { enabled -> saveDebugMode(enabled) },
                    )
                }
                if ((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                    item {
                        DevServerCard(
                            forceTikTokEmbed = forceTikTokEmbed,
                            onForceTikTokEmbed = {
                                forceTikTokEmbed = it
                                FeedDebug.setForceTikTokEmbed(context, it)
                            },
                            forceTikTokPage = forceTikTokPage,
                            onForceTikTokPage = {
                                forceTikTokPage = it
                                FeedDebug.setForceTikTokPage(context, it)
                            },
                            devOverlay = devOverlay,
                            onDevOverlay = {
                                devOverlay = it
                                FeedDebug.setDevOverlay(context, it)
                            },
                        )
                    }
                    item {
                        QueryLabCard(
                            text = queryLabText,
                            seed = queryLabSeed,
                            busy = queryLabBusy,
                            onSeedChange = { queryLabSeed = it },
                            comparisonText = queryLabComparison,
                            onPreview = {
                                scope.launch {
                                    queryLabBusy = true
                                    try {
                                        val menu = repository.getUserProfile()
                                        val allowedLanguages = repository.languageFilter()
                                        val mix = com.example.feeder.discovery.QueryMixPolicy.mix(
                                            menu = menu.menuItems.map {
                                                com.example.feeder.discovery.QueryMixPolicy.MenuSeed(
                                                    topic = it.topic,
                                                    weight = it.weight,
                                                    category = it.category,
                                                    subcategory = it.subcategory,
                                                )
                                            },
                                            comfort = menu.comfortMix,
                                            formatMix = menu.formatMix,
                                            blacklist = repository.getBlacklistedTopics(),
                                            popularityMix = menu.popularityMix,
                                            random = kotlin.random.Random(
                                                queryLabSeed.toIntOrNull() ?: 1,
                                            ),
                                            allowedLanguages = allowedLanguages,
                                        )
                                        val plan =
                                            com.example.feeder.discovery.SourceQueryRouter.route(
                                                mix.queries,
                                                repository.sourceWeights(),
                                                allowedLanguages = allowedLanguages,
                                            )
                                        queryLabText =
                                            com.example.feeder.discovery.QueryLabReport.of(
                                                mix = mix,
                                                routing = plan,
                                                allowedLanguages = allowedLanguages,
                                            ).text
                                    } finally {
                                        queryLabBusy = false
                                    }
                                }
                            },
                            onCompareGraph = {
                                scope.launch {
                                    queryLabBusy = true
                                    try {
                                        queryLabComparison = withContext(Dispatchers.IO) {
                                            val menu = repository.getUserProfile()
                                            val blacklist = repository.getBlacklistedTopics()
                                            val weights = repository.sourceWeights()
                                            val seed = queryLabSeed.toIntOrNull() ?: 1
                                            val holder = app?.entityGraph
                                            val pool = if (holder == null) {
                                                com.example.feeder.discovery.GraphQueryPool(
                                                    fallbackReason = "missing",
                                                )
                                            } else {
                                                com.example.feeder.discovery.GraphQueryProvider(
                                                    openCore = { holder.existingOrNull()?.core },
                                                    historyReader = { emptyList() },
                                                    clock = { System.currentTimeMillis() },
                                                    referenceYear = 2026,
                                                ).planForProfile(
                                                    profile = menu,
                                                    blacklist = blacklist,
                                                    targetCount =
                                                        com.example.feeder.discovery.QueryMixPolicy.MAX_QUERIES,
                                                    noveltyMix =
                                                        com.example.feeder.discovery.GraphQueryProfilePolicy
                                                            .DEFAULT_NOVELTY_MIX,
                                                    referenceYear = 2026,
                                                    nowMs = 0L,
                                                    random = kotlin.random.Random(seed),
                                                )
                                            }
                                            com.example.feeder.discovery.QueryLabComparison.compare(
                                                menu = menu.menuItems.map {
                                                    com.example.feeder.discovery.QueryMixPolicy.MenuSeed(
                                                        topic = it.topic,
                                                        weight = it.weight,
                                                        category = it.category,
                                                        subcategory = it.subcategory,
                                                    )
                                                },
                                                comfort = menu.comfortMix,
                                                formatMix = menu.formatMix,
                                                blacklist = blacklist,
                                                popularityMix = menu.popularityMix,
                                                seed = seed,
                                                graphPool = pool,
                                                sourceWeights = weights,
                                            ).text
                                        }
                                    } catch (error: Exception) {
                                        Log.w(SETTINGS_TAG, "Query comparison failed", error)
                                        queryLabComparison =
                                            "Comparison failed: ${error.javaClass.simpleName}"
                                    } finally {
                                        queryLabBusy = false
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    resetMode?.let { mode ->
        AlertDialog(
            onDismissRequest = { resetMode = null },
            title = {
                Text(if (mode == ResetMode.DATA) "Reset all data?" else "Factory reset?")
            },
            text = {
                Text(
                    if (mode == ResetMode.DATA) {
                        "This permanently deletes your eats, menu, saved links, video " +
                            "pool and settings" +
                            (if (vault.isConfigured()) {
                                " and the Feeder copy in ${vault.currentLabel()}"
                            } else {
                                ""
                            }) +
                            ". The storage folder stays connected. This cannot be undone."
                    } else {
                        "This deletes EVERYTHING: eats, menu, saved links, video pool, " +
                            "settings and the storage-folder connection" +
                            (if (vault.isConfigured()) {
                                ", plus the Feeder files in ${vault.currentLabel()}"
                            } else {
                                ""
                            }) +
                            ". The app closes and the next start is completely fresh."
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val chosen = mode
                        resetMode = null
                        scope.launch {
                            busy = "Resetting…"
                            try {
                                if (chosen == ResetMode.DATA) {
                                    resetData()
                                } else {
                                    factoryReset()
                                }
                            } finally {
                                busy = null
                            }
                        }
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text(if (mode == ResetMode.DATA) "Reset data" else "Factory reset")
                }
            },
            dismissButton = {
                TextButton(onClick = { resetMode = null }) { Text("Cancel") }
            },
        )
    }

    restoreRequest?.let { request ->
        RestoreDialog(
            request = request,
            onDismiss = { restoreRequest = null },
            onRestore = {
                restoreRequest = null
                val payloads = request.payloads
                if (payloads != null) {
                    scope.launch { restoreImported(payloads) }
                } else {
                    request.uri?.let { uri -> scope.launch { restoreFromFolder(uri) } }
                }
            },
            onMoveHereAnyway = if (request.mode == FolderMode.INSPECT) {
                {
                    restoreRequest = null
                    request.uri?.let { uri -> scope.launch { adoptFolder(uri) } }
                }
            } else {
                null
            },
        )
    }

    if (busy != null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Surface(
                shape = MaterialTheme.shapes.large,
                tonalElevation = 6.dp,
            ) {
                Row(
                    modifier = Modifier.padding(20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FredLoadingMascot(
                        size = 26.dp,
                        color = LocalContentColor.current,
                    )
                    Spacer(Modifier.width(14.dp))
                    Text(busy.orEmpty())
                }
            }
        }
    }
}

private enum class FolderMode { SET, COPY, RESTORE, INSPECT, IMPORT }

private data class RestoreRequest(
    val uri: Uri?,
    val payloads: Map<String, String>?,
    val preview: StorageVault.FolderPreview,
    val mode: FolderMode,
)

@Composable
private fun StorageLocationCard(
    label: String,
    available: Boolean,
    configured: Boolean,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                "Storage folder",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = if (configured) label.ifBlank { "Selected folder" } else "This device only",
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = when {
                    !configured -> "Durable copy off · data lives in app storage only"
                    available -> "Durable copy active · survives uninstall"
                    else -> "Folder unavailable · reconnect it below"
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (configured && !available) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

@Composable
private fun StorageActions(
    busy: String?,
    onChangeFolder: () -> Unit,
    onCopyFolder: () -> Unit,
    onRestore: () -> Unit,
    onExport: () -> Unit,
    onImport: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = onChangeFolder,
            enabled = busy == null,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Change storage folder") }
        OutlinedButton(
            onClick = onCopyFolder,
            enabled = busy == null,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Copy to another folder") }
        OutlinedButton(
            onClick = onRestore,
            enabled = busy == null,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Restore from folder") }
        OutlinedButton(
            onClick = onExport,
            enabled = busy == null,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Export backup (.zip)") }
        OutlinedButton(
            onClick = onImport,
            enabled = busy == null,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Import backup (.zip)") }
    }
}

@Composable
private fun DebugModeCard(
    settings: StoredAppSettings?,
    busy: String?,
    onDebugModeChange: (Boolean) -> Unit,
) {
    val debugMode = settings?.debugMode ?: false
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = busy == null) {
                    onDebugModeChange(!debugMode)
                }
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "Debug mode",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    if (debugMode) {
                        "Showing top video pool & fetch debug bar"
                    } else {
                        "Top debug pool bar hidden"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "Shows the top discovery pool/fetch debug bar; playback is never interrupted.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = debugMode,
                onCheckedChange = onDebugModeChange,
                enabled = busy == null,
            )
        }
    }
}

@Composable
private fun DiscoveryFilterCard(
    settings: StoredAppSettings?,
    busy: String?,
    onHideRedditNsfwChange: (Boolean) -> Unit,
    onHideAiGeneratedChange: (Boolean) -> Unit,
) {
    val hideRedditNsfw = settings?.hideRedditNsfw ?: true
    val hideAiGenerated = settings?.hideAiGenerated ?: false
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = busy == null) {
                        onHideRedditNsfwChange(!hideRedditNsfw)
                    },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Hide NSFW (Reddit only)",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        if (hideRedditNsfw) {
                            "Reddit NSFW hidden"
                        } else {
                            "Allowed, balanced (~1 in 7 Reddit videos, never back-to-back)"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "Only Reddit is filtered; YouTube, X, TikTok and Instagram are never altered.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = hideRedditNsfw,
                    onCheckedChange = onHideRedditNsfwChange,
                    enabled = busy == null,
                )
            }
            HorizontalDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = busy == null) {
                        onHideAiGeneratedChange(!hideAiGenerated)
                    },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Hide AI-generated",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        if (hideAiGenerated) {
                            "AI-generated videos hidden (all 5 platforms)"
                        } else {
                            "AI-generated videos allowed"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "On-device metadata, hashtag and word-boundary detection; no login or model call.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = hideAiGenerated,
                    onCheckedChange = onHideAiGeneratedChange,
                    enabled = busy == null,
                )
            }
        }
    }
}

@Composable
private fun WatchHistoryCard(
    settings: StoredAppSettings?,
    recordCount: Int,
    busy: String?,
    onSelect: (WatchHistoryRetention) -> Unit,
    onClear: () -> Unit,
) {
    val current = WatchHistoryRetention.fromStorage(settings?.watchHistoryRetention)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                "A local playback record only. The algorithm never learns from it - " +
                    "your eats are the only preference signal.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            for (option in WatchHistoryRetention.entries) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = busy == null) { onSelect(option) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = option == current,
                        onClick = { onSelect(option) },
                        enabled = busy == null,
                    )
                    Column(modifier = Modifier.padding(start = 4.dp)) {
                        Text(option.label, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            option.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "$recordCount record(s) kept",
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(
                    onClick = onClear,
                    enabled = busy == null && recordCount > 0,
                ) { Text("Clear now") }
            }
        }
    }
}

@Composable
private fun StatsCard(stats: StorageStats?) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (stats == null) {
                Text("Reading storage…", style = MaterialTheme.typography.bodySmall)
                return@Column
            }
            StatRow("Videos in pool", "${stats.candidates} (${stats.unplayed} unplayed)")
            StatRow("Played / quarantined", "${stats.played} / ${stats.rejected}")
            StatRow("Eats", "${stats.eats}")
            StatRow("Menu topics", "${stats.menuItems}")
            StatRow("Saved links", "${stats.savedLinks}")
            StatRow(
                "Watch history",
                "${stats.watchHistory} · " +
                    WatchHistoryRetention.fromStorage(stats.watchHistoryRetention).label,
            )
            StatRow(
                "Pending journal",
                "${stats.journalEntries} ops · ${formatSize(stats.journalChars)}",
            )
            StatRow(
                "Documents",
                "${stats.totalFiles} files · ${formatSize(stats.totalChars)}",
            )
        }
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodySmall)
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(start = 12.dp),
        )
    }
}

@Composable
private fun RestoreDialog(
    request: RestoreRequest,
    onDismiss: () -> Unit,
    onRestore: () -> Unit,
    onMoveHereAnyway: (() -> Unit)?,
) {
    val preview = request.preview
    val savedAt = remember(preview.lastSavedAt) {
        if (preview.lastSavedAt <= 0) null else SimpleDateFormat(
            "MMM d, yyyy HH:mm",
            Locale.getDefault(),
        ).format(Date(preview.lastSavedAt))
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (request.mode == FolderMode.IMPORT) "Feeder backup found" else "Feeder data found")
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    if (request.mode == FolderMode.IMPORT) {
                        "This backup contains:"
                    } else {
                        "This folder contains another Feeder copy" +
                            (savedAt?.let { " saved $it" } ?: "") + ":"
                    },
                )
                Spacer(Modifier.height(4.dp))
                Text("• ${preview.eatCount} eats")
                Text("• ${preview.menuItems} menu topics")
                Text("• ${preview.savedLinks} saved links")
                Text(
                    "• ${preview.candidates} videos " +
                        "(${preview.played} played, ${preview.rejected} rejected)",
                )
                if (preview.corruptFiles.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Unreadable files will be skipped: ${preview.corruptFiles.joinToString()}",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "Restoring replaces matching data on this device " +
                        "(a safety snapshot is kept).",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onRestore) { Text("Restore") }
        },
        dismissButton = {
            Row {
                if (onMoveHereAnyway != null) {
                    TextButton(onClick = onMoveHereAnyway) { Text("Overwrite folder") }
                }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

/** Best-effort human-readable SAF folder name ("Documents/Feeder"). */
private object SafLabel {
    fun of(context: Context, uri: Uri): String {
        val documentId = try {
            android.provider.DocumentsContract.getTreeDocumentId(uri)
        } catch (_: Exception) {
            null
        }
        val path = documentId?.substringAfter(':', missingDelimiterValue = documentId)
            ?.trim('/')
            .orEmpty()
        return path.ifBlank { uri.lastPathSegment ?: uri.toString() }
    }
}

private fun formatSize(chars: Long): String {
    val bytes = chars // UTF-8 JSON is ASCII-dominant; close enough for a status line.
    return when {
        bytes >= 1_000_000 -> "%.1f MB".format(Locale.US, bytes / 1_000_000.0)
        bytes >= 1_000 -> "%.1f KB".format(Locale.US, bytes / 1_000.0)
        else -> "$bytes B"
    }
}

/** Lets the snackbar become visible before the activity is recreated. */
private suspend fun delayForSnackbar() {
    kotlinx.coroutines.delay(900)
}

/** 3.1c: which reset the confirmation dialog is for. */
private enum class ResetMode { DATA, FACTORY }

/**
 * Clears the runtime preferences that describe derived/testing state. The
 * durable-folder location is deliberately kept by a data reset; a factory
 * reset clears it separately.
 */
private fun clearRuntimePreferences(context: Context) {
    listOf(
        "discovery_cooldowns",
        "discovery_diagnostics",
        "discovery_state",
        "instagram_backlog",
        "endpoint_registry",
        "eat_enrichment",
        "stream_resolver",
        "ai_update_state",
        "ai_cook_state",
        "ai_dev",
        "discovery_query_history",
        "discovery_subreddit_deck",
    ).forEach { name ->
        context.getSharedPreferences(name, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }
}
