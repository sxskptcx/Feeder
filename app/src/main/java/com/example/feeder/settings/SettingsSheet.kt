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
import com.example.feeder.ai.CookService
import com.example.feeder.ai.EmbeddingService
import com.example.feeder.ai.TextGenerationService
import com.example.feeder.ai.InstallAction
import com.example.feeder.ai.InstallPlan
import com.example.feeder.ai.ModelCatalogEntry
import com.example.feeder.ai.ModelStore
import com.example.feeder.ai.ModelStorePolicy
import com.example.feeder.ai.VerifyResult
import com.example.feeder.feed.FeedDebug
import com.example.feeder.repository.FeedRepository
import com.example.feeder.storage.FeedStorage
import com.example.feeder.storage.StoragePreview
import com.example.feeder.storage.StorageStats
import com.example.feeder.storage.StorageVault
import com.example.feeder.storage.StoredAppSettings
import com.example.feeder.storage.WatchHistoryRetention
import com.example.feeder.ui.components.FredLoadingMascot
import kotlinx.coroutines.Dispatchers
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
    val scope = rememberCoroutineScope()
    val vault = remember { storage.vault() }
    val snackbarHostState = remember { SnackbarHostState() }

    var stats by remember { mutableStateOf<StorageStats?>(null) }
    var appSettings by remember { mutableStateOf<StoredAppSettings?>(null) }
    var locationLabel by remember { mutableStateOf(vault.currentLabel()) }
    var locationAvailable by remember { mutableStateOf(vault.isConfigured() && vault.isAvailable()) }
    var busy by remember { mutableStateOf<String?>(null) }
    var resetMode by remember { mutableStateOf<ResetMode?>(null) }
    var restoreRequest by remember { mutableStateOf<RestoreRequest?>(null) }
    // Phase 3.0a: model store (catalog, download progress, delete/verify).
    var modelStates by remember { mutableStateOf<List<ModelStore.State>?>(null) }
    var downloadingModelId by remember { mutableStateOf<String?>(null) }
    var modelProgress by remember { mutableStateOf(0f) }
    var modelProgressLabel by remember { mutableStateOf("") }
    var pendingModelInstall by remember { mutableStateOf<PendingModelInstall?>(null) }
    var pendingModelDelete by remember { mutableStateOf<ModelStore.State?>(null) }
    val modelStore = remember { ModelStore(context, storage) }
    // Phase 3.0b: embedding vectors of eats + menu topics.
    var embeddingStatus by remember { mutableStateOf<EmbeddingService.Status?>(null) }
    var embeddingRunning by remember { mutableStateOf(false) }
    val embeddingService = remember { EmbeddingService.getInstance(context, storage) }
    // Phase 3.1a: llama.cpp / Qwen3 smoke test.
    var textStatus by remember { mutableStateOf<TextGenerationService.Status?>(null) }
    var textRunning by remember { mutableStateOf(false) }
    var textPrompt by remember { mutableStateOf("Reply with exactly one word: ready") }
    var textThinking by remember { mutableStateOf(false) }
    var textResult by remember { mutableStateOf<TextGenerationService.Result?>(null) }
    val textService = remember { TextGenerationService.getInstance(context, storage) }
    // Phase 3.1c: the cook (manual, reviewed) replaces the old AI update.
    val cookService = remember { CookService.getInstance(context, storage, repository) }
    val cookStatus by cookService.state.collectAsState()
    var ignoreThermal by remember { mutableStateOf(cookService.ignoreThermal()) }
    var forceTikTokEmbed by remember { mutableStateOf(FeedDebug.forceTikTokEmbed(context)) }
    var forceTikTokPage by remember { mutableStateOf(FeedDebug.forceTikTokPage(context)) }
    var devOverlay by remember { mutableStateOf(FeedDebug.devOverlay(context)) }
    // Query Lab: inspect the weighted mix instead of scrolling.
    var queryLabText by remember { mutableStateOf("") }
    var queryLabSeed by remember { mutableStateOf("1") }
    var queryLabBusy by remember { mutableStateOf(false) }
    var cookReviewOpen by remember { mutableStateOf(false) }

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
        modelStates = withContext(Dispatchers.IO) {
            try {
                modelStore.states()
            } catch (error: Exception) {
                Log.w(SETTINGS_TAG, "Model store failed", error)
                null
            }
        }
        embeddingStatus = withContext(Dispatchers.IO) {
            try {
                embeddingService.status()
            } catch (error: Exception) {
                Log.w(SETTINGS_TAG, "Embedding status failed", error)
                null
            }
        }
        textStatus = withContext(Dispatchers.IO) {
            try {
                textService.status()
            } catch (error: Exception) {
                Log.w(SETTINGS_TAG, "Text model status failed", error)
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

    // A finished cook changes the menu: reload the cards.
    LaunchedEffect(cookStatus.proposal?.id, cookStatus.lastResult) {
        if (cookStatus.proposal != null || cookStatus.lastResult != null) refresh()
    }

    fun recreateActivity() {
        (context as? Activity)?.recreate()
    }

    /**
     * 3.1c data reset: every Feeder document, AI history and runtime pref is
     * cleared, but downloaded model bytes stay. The model manifest is restored
     * afterwards so the kept files remain visible/deletable in Settings.
     */
    suspend fun resetDataKeepingModels() {
        val models = withContext(Dispatchers.IO) { storage.loadAiModels() }
        withContext(Dispatchers.IO) { storage.resetAll() }
        val uri = vault.currentUri()
        if (uri != null) {
            // Drop debounced mirrors first: a late flush would write the
            // deleted data back into the folder.
            withContext(Dispatchers.IO) { vault.discardPending() }
            withContext(Dispatchers.IO) { vault.deleteFeederFiles(uri) }
        }
        val kept = models.copy(
            models = models.models.filter {
                java.io.File(modelStore.directory(), it.fileName).exists()
            },
        )
        withContext(Dispatchers.IO) { storage.saveAiModels(kept) }
        clearRuntimePreferences(context)
        notify("Data reset - AI models kept")
        delayForSnackbar()
        recreateActivity()
    }

    /**
     * 3.1c factory reset: also removes models, the folder connection and every
     * remaining file/pref, then ends the process so the next launch is fresh.
     */
    suspend fun factoryReset() {
        withContext(Dispatchers.IO) {
            storage.resetAll()
            val uri = vault.currentUri()
            if (uri != null) {
                vault.discardPending()
                vault.deleteFeederFiles(uri)
            }
            modelStore.clearAllFiles()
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

    /**
     * Downloads one model. The version rules live in ModelStorePolicy: a
     * downgrade or a changed same-version file comes back as
     * NeedsConfirmation and is only retried after the dialog below.
     */
    fun startModelInstall(
        entry: ModelCatalogEntry,
        allowDowngrade: Boolean = false,
        force: Boolean = false,
    ) {
        if (downloadingModelId != null) return
        downloadingModelId = entry.id
        modelProgress = 0f
        modelProgressLabel = "Starting…"
        scope.launch {
            try {
                val outcome = modelStore.install(
                    entry = entry,
                    allowDowngrade = allowDowngrade,
                    force = force,
                ) { read, total ->
                    modelProgress = if (total > 0) {
                        (read.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    modelProgressLabel = buildString {
                        append(ModelStorePolicy.formatBytes(read))
                        if (total > 0) append(" / ").append(ModelStorePolicy.formatBytes(total))
                    }
                }
                when (outcome) {
                    is ModelStore.InstallOutcome.Installed -> notify(
                        if (outcome.previousVersion != null) {
                            "${entry.displayName} updated from v${outcome.previousVersion}"
                        } else {
                            "${entry.displayName} installed"
                        },
                    )

                    ModelStore.InstallOutcome.UpToDate ->
                        notify("${entry.displayName} is already installed")

                    is ModelStore.InstallOutcome.NeedsConfirmation ->
                        pendingModelInstall = PendingModelInstall(entry, outcome.plan)

                    is ModelStore.InstallOutcome.Failed ->
                        notify("Model download failed: ${outcome.message}")
                }
            } finally {
                downloadingModelId = null
                modelProgress = 0f
                modelProgressLabel = ""
                try {
                    refresh()
                } catch (_: kotlinx.coroutines.CancellationException) {
                    // Settings closed while downloading; nothing left to refresh.
                }
            }
        }
    }

    fun deleteModel(state: ModelStore.State) {
        scope.launch {
            busy = "Deleting model…"
            try {
                val id = state.installed?.id ?: state.id
                val removed = withContext(Dispatchers.IO) { modelStore.delete(id) }
                notify(if (removed) "Model deleted" else "Nothing to delete")
            } finally {
                busy = null
                refresh()
            }
        }
    }

    fun verifyModel(state: ModelStore.State) {
        scope.launch {
            busy = "Verifying model…"
            try {
                val result = withContext(Dispatchers.IO) { modelStore.verify(state.id) }
                notify(
                    when (result) {
                        VerifyResult.Ok -> "Checksum OK"
                        VerifyResult.Missing -> "The model file is missing"
                        is VerifyResult.SizeMismatch ->
                            "Wrong size: ${ModelStorePolicy.formatBytes(result.actual)}"
                        is VerifyResult.ChecksumMismatch ->
                            "Checksum mismatch - delete and download it again"
                        is VerifyResult.Failed -> "Could not verify: ${result.message}"
                    },
                )
            } finally {
                busy = null
                refresh()
            }
        }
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

    BackHandler {
        if (cookReviewOpen) {
            // Keep the finished cook; the card can reopen the review.
            cookReviewOpen = false
        } else {
            onClose()
        }
    }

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
                item { HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp)) }
                item {
                    CookCard(
                        status = cookStatus,
                        modelInstalled = textStatus?.modelInstalled == true,
                        enabled = busy == null && !cookStatus.running,
                        onCook = { cookService.cook() },
                        onCancel = { cookService.cancel() },
                        onReview = { cookReviewOpen = true },
                        onAcknowledge = { cookService.acknowledgeNoOp() },
                    )
                }
                item { HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp)) }
                item {
                    Text(
                        "AI models",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                item {
                    ModelStoreCard(
                        states = modelStates,
                        downloadingId = downloadingModelId,
                        progress = modelProgress,
                        progressLabel = modelProgressLabel,
                        enabled = busy == null,
                        onDownload = { state ->
                            state.entry?.let { startModelInstall(it) }
                        },
                        onDelete = { state -> pendingModelDelete = state },
                        onVerify = { state -> verifyModel(state) },
                    )
                }
                item {
                    TextModelPickerCard(
                        status = textStatus,
                        busy = busy,
                        onSelect = { id ->
                            scope.launch {
                                busy = "Saving…"
                                try {
                                    val updated = (appSettings ?: StoredAppSettings())
                                        .copy(activeTextModelId = id)
                                    withContext(Dispatchers.IO) {
                                        storage.saveAppSettings(updated)
                                    }
                                    notify(
                                        if (id.isEmpty()) {
                                            "The app will choose a model"
                                        } else {
                                            "Language model selected"
                                        },
                                    )
                                } finally {
                                    busy = null
                                    refresh()
                                }
                            }
                        },
                    )
                }
                item {
                    EmbeddingCard(
                        status = embeddingStatus,
                        busy = embeddingRunning,
                        enabled = busy == null && downloadingModelId == null,
                        onUpdate = {
                            scope.launch {
                                embeddingRunning = true
                                busy = "Embedding…"
                                try {
                                    val result = withContext(Dispatchers.IO) {
                                        embeddingService.backfill()
                                    }
                                    notify(
                                        when {
                                            result.skippedNoModel ->
                                                "Install the embedding model first"
                                            result.message.isNotBlank() -> result.message
                                            result.changed -> "Embedded ${result.embedded} · " +
                                                "removed ${result.removed} · ${result.total} total"
                                            else -> "Vectors are up to date (${result.total})"
                                        },
                                    )
                                } finally {
                                    embeddingRunning = false
                                    busy = null
                                    refresh()
                                }
                            }
                        },
                    )
                }
                item {
                    TextModelCard(
                        status = textStatus,
                        enabled = busy == null && downloadingModelId == null,
                        running = textRunning,
                        prompt = textPrompt,
                        thinking = textThinking,
                        result = textResult,
                        onPromptChange = { textPrompt = it },
                        onThinkingChange = { textThinking = it },
                        onRun = {
                            scope.launch {
                                textRunning = true
                                textResult = null
                                try {
                                    textResult = withContext(Dispatchers.IO) {
                                        textService.generateFreeform(
                                            system = "You are a concise assistant running on a phone.",
                                            user = textPrompt,
                                            thinking = textThinking,
                                        )
                                    }
                                } finally {
                                    textRunning = false
                                    textStatus = withContext(Dispatchers.IO) {
                                        runCatching { textService.status() }.getOrNull()
                                    }
                                }
                            }
                        },
                        onCancel = {
                            scope.launch {
                                withContext(Dispatchers.Default) { textService.cancel() }
                            }
                        },
                        onUnload = {
                            scope.launch {
                                withContext(Dispatchers.Default) { textService.unload() }
                                textStatus = withContext(Dispatchers.IO) {
                                    runCatching { textService.status() }.getOrNull()
                                }
                                notify("Language model unloaded")
                            }
                        },
                    )
                }
                if ((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                    item {
                        DevServerCard(
                            currentUrl = textStatus?.devServerUrl.orEmpty(),
                            busy = busy != null,
                            ignoreThermal = ignoreThermal,
                            forceTikTokEmbed = forceTikTokEmbed,
                            onIgnoreThermal = {
                                ignoreThermal = it
                                cookService.setIgnoreThermal(it)
                            },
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
                            onApply = { url ->
                                textService.setDevServerUrl(url)
                                scope.launch {
                                    refresh()
                                    notify("Host server: $url")
                                }
                            },
                            onClear = {
                                textService.setDevServerUrl("")
                                scope.launch {
                                    refresh()
                                    notify("Using the on-device model")
                                }
                            },
                        )
                    }
                    item {
                        QueryLabCard(
                            text = queryLabText,
                            seed = queryLabSeed,
                            busy = queryLabBusy,
                            onSeedChange = { queryLabSeed = it },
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
                                                )
                                            },
                                            comfort = menu.comfortMix,
                                            formatMix = menu.formatMix,
                                            blacklist = repository.getBlacklistedTopics(),
                                            popularityMix = menu.popularityMix,
                                            aiSeeds = repository.discoveryQueries(),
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
                        )
                    }
                }
            }
        }
    }

    // Phase 3.1c: review a finished cook before anything is written.
    if (cookReviewOpen) {
        val proposal = cookStatus.proposal
        if (proposal != null) {
            CookReviewSheet(
                proposal = proposal,
                busy = busy != null,
                onAccept = { review ->
                    scope.launch {
                        busy = "Applying your cook…"
                        try {
                            val result = cookService.accept(proposal, review)
                            cookReviewOpen = false
                            notify(result.message)
                        } finally {
                            busy = null
                            refresh()
                        }
                    }
                },
                onReject = {
                    cookService.discardProposal()
                    cookReviewOpen = false
                },
                modifier = Modifier.fillMaxSize(),
            )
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
                            "pool, AI history and settings" +
                            (if (vault.isConfigured()) {
                                " and the Feeder copy in ${vault.currentLabel()}"
                            } else {
                                ""
                            }) +
                            ". Downloaded AI models are kept - delete one in AI models. " +
                            "The storage folder stays connected. This cannot be undone."
                    } else {
                        "This deletes EVERYTHING: eats, menu, saved links, video pool, " +
                            "downloaded AI models, settings and the storage-folder " +
                            "connection" +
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
                                    resetDataKeepingModels()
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

    // Phase 3.0a: a downgrade or a changed same-version file needs an explicit yes.
    pendingModelInstall?.let { request ->
        val plan = request.plan
        AlertDialog(
            onDismissRequest = { pendingModelInstall = null },
            title = {
                Text(
                    when (plan.action) {
                        InstallAction.BLOCKED -> "Install an older model?"
                        InstallAction.CONFLICT -> "Replace the model file?"
                        else -> "Install model?"
                    },
                )
            },
            text = {
                Text(
                    plan.reason + "\n\n" +
                        "The download is checked against the checksum pinned in the app " +
                        "before it replaces anything.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingModelInstall = null
                        startModelInstall(
                            entry = request.entry,
                            allowDowngrade = plan.action == InstallAction.BLOCKED,
                            force = plan.action == InstallAction.CONFLICT,
                        )
                    },
                ) { Text("Continue") }
            },
            dismissButton = {
                TextButton(onClick = { pendingModelInstall = null }) { Text("Cancel") }
            },
        )
    }

    pendingModelDelete?.let { state ->
        AlertDialog(
            onDismissRequest = { pendingModelDelete = null },
            title = { Text("Delete ${state.displayName}?") },
            text = {
                Text(
                    "The model file and its entry are removed from this device. " +
                        "You can download it again later.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingModelDelete = null
                        deleteModel(state)
                    },
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { pendingModelDelete = null }) { Text("Cancel") }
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

/** A model install the version rules asked the user to confirm. */
private data class PendingModelInstall(
    val entry: ModelCatalogEntry,
    val plan: InstallPlan,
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
    ).forEach { name ->
        context.getSharedPreferences(name, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }
}
