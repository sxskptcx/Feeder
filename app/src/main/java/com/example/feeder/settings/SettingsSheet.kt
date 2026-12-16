package com.example.feeder.settings

import android.app.Activity
import android.content.Context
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import com.example.feeder.ai.MenuProposalOutput
import com.example.feeder.ai.MenuProposalPolicy
import com.example.feeder.ai.EmbeddingService
import com.example.feeder.ai.TextGenerationService
import com.example.feeder.ai.InstallAction
import com.example.feeder.ai.InstallPlan
import com.example.feeder.ai.ModelCatalogEntry
import com.example.feeder.ai.ModelStore
import com.example.feeder.ai.ModelStorePolicy
import com.example.feeder.ai.UserImage
import com.example.feeder.ai.VerifyResult
import com.example.feeder.repository.FeedRepository
import com.example.feeder.storage.FeedStorage
import com.example.feeder.storage.StoragePreview
import com.example.feeder.storage.StorageStats
import com.example.feeder.storage.StorageVault
import com.example.feeder.storage.StoredAppSettings
import com.example.feeder.storage.WatchHistoryRetention
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    var showResetConfirm by remember { mutableStateOf(false) }
    var restoreRequest by remember { mutableStateOf<RestoreRequest?>(null) }
    // Phase 2.9d: taste-profile viewer + menu suggestion review.
    var userImage by remember { mutableStateOf<UserImage?>(null) }
    var revisionCount by remember { mutableIntStateOf(0) }
    var viewerOpen by remember { mutableStateOf(false) }
    var suggestionProposal by remember { mutableStateOf<MenuProposalOutput?>(null) }
    var suggestionPlan by remember { mutableStateOf<MenuProposalPolicy.MenuPlan?>(null) }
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
        userImage = withContext(Dispatchers.IO) {
            try {
                repository.getUserImage()
            } catch (error: Exception) {
                Log.w(SETTINGS_TAG, "Taste profile failed", error)
                null
            }
        }
        revisionCount = withContext(Dispatchers.IO) {
            try {
                repository.getProfileRevisionCount()
            } catch (error: Exception) {
                Log.w(SETTINGS_TAG, "Revision count failed", error)
                0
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

    LaunchedEffect(Unit) { refresh() }

    fun recreateActivity() {
        (context as? Activity)?.recreate()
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
        when {
            viewerOpen -> {
                viewerOpen = false
                scope.launch { refresh() }
            }
            suggestionPlan != null -> {
                suggestionPlan = null
                suggestionProposal = null
            }
            else -> onClose()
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
                    Button(
                        onClick = { showResetConfirm = true },
                        enabled = busy == null,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Reset all data")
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
                        "Taste profile",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                item {
                    TasteProfileCard(
                        image = userImage,
                        revisionCount = revisionCount,
                        busy = busy,
                        onOpen = { viewerOpen = true },
                        onUndo = {
                            scope.launch {
                                busy = "Undoing…"
                                try {
                                    val restored = withContext(Dispatchers.IO) {
                                        repository.undoLastUserImageRevision()
                                    }
                                    notify(
                                        if (restored == null) {
                                            "Nothing to undo"
                                        } else {
                                            "Profile change undone"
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
                    MenuSuggestionsCard(
                        busy = busy,
                        onReview = {
                            scope.launch {
                                busy = "Reading your profile…"
                                try {
                                    val proposal = withContext(Dispatchers.IO) {
                                        repository.suggestMenuFromProfile()
                                    }
                                    if (proposal == null) {
                                        notify("Nothing new to suggest yet")
                                    } else {
                                        val plan = withContext(Dispatchers.IO) {
                                            repository.previewMenuProposal(proposal)
                                        }
                                        if (!plan.changed) {
                                            notify("Your menu already covers these topics")
                                        } else {
                                            suggestionProposal = proposal
                                            suggestionPlan = plan
                                        }
                                    }
                                } finally {
                                    busy = null
                                }
                            }
                        },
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
            }
        }
    }

    // Phase 2.9d: full-screen taste-profile viewer over the settings sheet.
    if (viewerOpen) {
        ProfileViewer(
            repository = repository,
            onClose = {
                viewerOpen = false
                scope.launch { refresh() }
            },
            modifier = Modifier.fillMaxSize(),
        )
    }

    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            title = { Text("Reset all data?") },
            text = {
                Text(
                    "This permanently deletes your eats, menu, saved links, video pool" +
                        (if (vault.isConfigured()) " and the copy in ${vault.currentLabel()}" else "") +
                        ". This cannot be undone.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetConfirm = false
                        scope.launch {
                            busy = "Resetting…"
                            try {
                                withContext(Dispatchers.IO) { storage.resetAll() }
                                // Model bytes are device-local and outside the
                                // document store; a full reset removes them too.
                                withContext(Dispatchers.IO) { modelStore.clearAllFiles() }
                                val uri = vault.currentUri()
                                if (uri != null) {
                                    // Drop debounced mirrors first: a late flush
                                    // would write the deleted data back.
                                    withContext(Dispatchers.IO) { vault.discardPending() }
                                    withContext(Dispatchers.IO) { vault.deleteFeederFiles(uri) }
                                }
                                notify("All data reset")
                                delayForSnackbar()
                                recreateActivity()
                            } finally {
                                busy = null
                                refresh()
                            }
                        }
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text("Reset")
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirm = false }) { Text("Cancel") }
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

    // Phase 2.9d: review a menu proposal before anything changes; Apply is
    // followed by an Undo snackbar restoring the exact previous menu.
    suggestionPlan?.let { plan ->
        MenuSuggestionDialog(
            plan = plan,
            onDismiss = {
                suggestionPlan = null
                suggestionProposal = null
            },
            onApply = {
                val proposal = suggestionProposal
                suggestionPlan = null
                suggestionProposal = null
                if (proposal != null) {
                    scope.launch {
                        busy = "Updating your menu…"
                        try {
                            val applied = withContext(Dispatchers.IO) {
                                repository.applyMenuProposal(proposal)
                            }
                            busy = null
                            refresh()
                            snackbarHostState.currentSnackbarData?.dismiss()
                            val result = snackbarHostState.showSnackbar(
                                message = "Menu updated · ${applied.changes.size} change(s)",
                                actionLabel = "Undo",
                                duration = SnackbarDuration.Long,
                            )
                            if (result == SnackbarResult.ActionPerformed) {
                                withContext(Dispatchers.IO) {
                                    repository.undoMenuProposal(applied.previous)
                                }
                                notify("Menu changes undone")
                            }
                        } finally {
                            busy = null
                        }
                    }
                }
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
                    CircularProgressIndicator(modifier = Modifier.size(22.dp))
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

// ---------------------------------------------------------------------------
// Phase 2.9d - taste profile + menu suggestion review
// ---------------------------------------------------------------------------

@Composable
private fun TasteProfileCard(
    image: UserImage?,
    revisionCount: Int,
    busy: String?,
    onOpen: () -> Unit,
    onUndo: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                "What Feeder learned about your taste",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (image == null) {
                Text("Reading…", style = MaterialTheme.typography.bodySmall)
            } else {
                Text(
                    image.summary.ifBlank { "No profile yet - eat videos to build one." },
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${image.facets.size} topics · ${image.signatures.size} patterns · " +
                        "${image.builtFrom.eats} eats · ${image.suppressed.size} hidden",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = onOpen,
                    enabled = busy == null && image != null,
                    modifier = Modifier.weight(1f),
                ) { Text("Open profile") }
                TextButton(onClick = onUndo, enabled = busy == null && revisionCount > 0) {
                    Text(if (revisionCount > 0) "Undo ($revisionCount)" else "Undo")
                }
            }
            Text(
                "Read, rename, hide or delete anything. Only explicit eats and your " +
                    "edits change it - never watch time.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MenuSuggestionsCard(
    busy: String?,
    onReview: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                "Menu suggestions",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Topics from your taste profile that are not on your menu yet. " +
                    "Nothing changes until you review and apply - and Apply can be " +
                    "undone right away.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = onReview,
                enabled = busy == null,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Review menu suggestions") }
        }
    }
}

@Composable
private fun MenuSuggestionDialog(
    plan: MenuProposalPolicy.MenuPlan,
    onDismiss: () -> Unit,
    onApply: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Review menu changes") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    "Applying updates your menu. An Undo action appears right after.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                for (change in plan.changes) {
                    Text(
                        "• ${menuChangeTitle(change)}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (change.detail.isNotBlank()) {
                        Text(
                            change.detail,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 12.dp),
                        )
                    }
                }
                if (plan.skipped.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Skipped",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    for (skip in plan.skipped) {
                        Text(
                            "– ${skip.title}: ${skip.detail}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onApply) { Text("Apply") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Not now") }
        },
    )
}

private fun menuChangeTitle(change: MenuProposalPolicy.MenuChange): String =
    when (change.kind) {
        MenuProposalPolicy.KIND_ADD -> "Add \"${change.title}\""
        MenuProposalPolicy.KIND_MERGE -> "Merge ${change.title}"
        MenuProposalPolicy.KIND_RENAME -> "Rename ${change.title}"
        MenuProposalPolicy.KIND_RECATEGORIZE -> "Categorize ${change.title}"
        MenuProposalPolicy.KIND_WEIGHT -> "Weight ${change.title}"
        else -> "${change.title}${if (change.detail.isBlank()) "" else ": ${change.detail}"}"
    }
