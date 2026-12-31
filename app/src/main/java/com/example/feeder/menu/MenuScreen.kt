package com.example.feeder.menu

import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.feeder.FeederApplication
import com.example.feeder.discovery.DiscoveryLedger
import com.example.feeder.discovery.DiscoveryTelemetry
import com.example.feeder.discovery.SourceWeightPolicy
import com.example.feeder.graph.EntityAutocomplete
import com.example.feeder.graph.EntitySuggestion
import com.example.feeder.language.LanguageCatalog
import com.example.feeder.language.LanguagePolicy
import com.example.feeder.repository.FeedRepository
import com.example.feeder.discovery.SubredditIndex
import com.example.feeder.discovery.engine.DiscoveryMenuProjection
import com.example.feeder.discovery.engine.DynamicQueryEngine
import com.example.feeder.discovery.engine.ScopeParseResult
import com.example.feeder.discovery.engine.ScopeParser
import com.example.feeder.storage.MenuItemKind
import com.example.feeder.storage.ScopedTheme
import com.example.feeder.storage.SourcePlatform
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import com.example.feeder.storage.TimeRange
import com.example.feeder.ui.components.FredLoadingOverlay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

private const val MENU_TAG = "FeederMenu"

/**
 * User Menu & Feed Control Sheet.
 *
 * Four focused tabs:
 *  - Menu: instant inline topic add and clean, scannable item cards with
 *    accurate normalized share badges, frequency slider, explicit portion chips,
 *    Edit dialog, and Delete (+ optional Blacklist).
 *  - Dials: Comfort (Random ↔ Menu), Format (Short ↔ Long), Popularity (Niche ↔ Viral),
 *    Novelty (Retro ↔ Balanced ↔ New & upcoming).
 *  - Languages: searchable user-owned language filter.
 *  - Sources: per-platform weights with live deficit/health hints and Refeed.
 *
 * Every mutation serializes through [saveMutex] so fast edits, rapid tab
 * switching, or closing immediately after an edit can never drop changes.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MenuScreen(
    repository: FeedRepository,
    onClose: () -> Unit,
    onRefeed: () -> Unit = {},
    onConfigChanged: () -> Unit = {},
    onLanguagesChanged: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val app = LocalContext.current.applicationContext as? FeederApplication
    val autoCook = app?.autoCook
    val entityAutocomplete = remember(app) {
        app?.entityGraph?.let { EntityAutocomplete(it) }
    }

    var profile by remember { mutableStateOf<StoredUserProfile?>(null) }
    var eatCount by remember { mutableIntStateOf(0) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var allowedLanguages by remember { mutableStateOf(emptyList<String>()) }
    var sourceWeights by remember { mutableStateOf(SourceWeightPolicy.BALANCED) }
    var blacklistedTopics by remember { mutableStateOf(emptyList<String>()) }
    var editTarget by remember { mutableStateOf<StoredMenuItem?>(null) }
    var removeTarget by remember { mutableStateOf<StoredMenuItem?>(null) }
    var dirty by remember { mutableStateOf(false) }
    // Monotonic edit generation: a save only clears [dirty] when no newer edit
    // landed while it was running, so rapid add/edit/close cannot lose work.
    var editEpoch by remember { mutableIntStateOf(0) }

    val telemetryState by DiscoveryTelemetry.state.collectAsState()
    val ledgerState by DiscoveryLedger.state.collectAsState()

    // Single save serializer across Menu, Languages, and Sources so closing or
    // hitting Refeed ALWAYS awaits the latest write.
    val latestProfile = remember { AtomicReference<StoredUserProfile?>(null) }
    val latestLanguages = remember { AtomicReference<List<String>?>(null) }
    val latestSourceWeights = remember { AtomicReference<Map<String, Double>?>(null) }
    val saveMutex = remember { Mutex() }

    suspend fun reloadMenuAndHistory() {
        val fresh = withContext(Dispatchers.IO) {
            try {
                repository.getUserProfile()
            } catch (error: Exception) {
                Log.w(MENU_TAG, "Failed to reload menu profile", error)
                latestProfile.get() ?: StoredUserProfile()
            }
        }
        val safe = MenuPolicy.sanitizeProfile(fresh)
        saveMutex.withLock {
            profile = safe
            latestProfile.set(safe)
        }
        val events = withContext(Dispatchers.IO) {
            try {
                repository.getEatEvents()
            } catch (_: Exception) {
                emptyList()
            }
        }
        eatCount = if (events.isNotEmpty()) events.size else safe.totalEats
    }

    LaunchedEffect(Unit) {
        reloadMenuAndHistory()
        allowedLanguages = try {
            withContext(Dispatchers.IO) { repository.languageFilter() }
        } catch (error: Exception) {
            Log.w(MENU_TAG, "Failed to load languages", error)
            emptyList()
        }
        sourceWeights = try {
            withContext(Dispatchers.IO) { repository.sourceWeights() }.let {
                if (it.isEmpty()) SourceWeightPolicy.BALANCED
                else SourceWeightPolicy.sanitize(it)
            }
        } catch (error: Exception) {
            Log.w(MENU_TAG, "Failed to load source weights", error)
            SourceWeightPolicy.BALANCED
        }
        blacklistedTopics = try {
            withContext(Dispatchers.IO) { repository.getBlacklistedTopics() }
        } catch (error: Exception) {
            Log.w(MENU_TAG, "Failed to load blacklisted topics", error)
            emptyList()
        }
    }

    fun markDirty() {
        editEpoch += 1
        dirty = true
    }

    fun updateLocal(transform: (StoredUserProfile) -> StoredUserProfile) {
        val base = latestProfile.get() ?: profile ?: return
        val safe = MenuPolicy.sanitizeProfile(transform(base))
        profile = safe
        latestProfile.set(safe)
        markDirty()
    }

    suspend fun persistAllPending(): Boolean {
        var ok = true
        saveMutex.withLock {
            val epochAtStart = editEpoch
            val menuDirty = dirty
            if (menuDirty) {
                latestProfile.get()?.let { snapshot ->
                    try {
                        withContext(Dispatchers.IO) { repository.updateUserMenu(snapshot) }
                    } catch (error: Exception) {
                        ok = false
                        Log.w(MENU_TAG, "Failed to save menu changes", error)
                    }
                }
            }
            latestLanguages.getAndSet(null)?.let { langs ->
                try {
                    withContext(Dispatchers.IO) { repository.updateLanguageFilter(langs) }
                } catch (error: Exception) {
                    ok = false
                    Log.w(MENU_TAG, "Failed to save language filter", error)
                }
            }
            latestSourceWeights.getAndSet(null)?.let { weights ->
                try {
                    withContext(Dispatchers.IO) { repository.updateSourceWeights(weights) }
                } catch (error: Exception) {
                    ok = false
                    Log.w(MENU_TAG, "Failed to save source weights", error)
                }
            }
            if (ok && editEpoch == epochAtStart) {
                dirty = false
                Log.i(MENU_TAG, "Menu changes saved epoch=$editEpoch")
            }
        }
        return ok
    }

    fun scheduleSave(notifyEdit: Boolean = true) {
        if (latestProfile.get() == null) return
        scope.launch {
            val saved = persistAllPending()
            if (notifyEdit && saved) onConfigChanged()
        }
    }

    fun applyAndSave(transform: (StoredUserProfile) -> StoredUserProfile) {
        updateLocal(transform)
        scheduleSave()
    }

    fun addTopic(rawTopic: String, rawCategory: String = ""): String? {
        val base = latestProfile.get() ?: profile ?: return "Menu still loading"
        return when (val v = MenuPolicy.validateNewTopic(rawTopic, base.menuItems)) {
            MenuPolicy.TopicValidation.Blank -> "Enter a topic name"
            MenuPolicy.TopicValidation.TooShort -> "Use at least two letters"
            MenuPolicy.TopicValidation.TooLong -> "Keep it under ${MenuPolicy.MAX_TOPIC_LENGTH} characters"
            MenuPolicy.TopicValidation.Duplicate -> "That topic is already on your menu"
            is MenuPolicy.TopicValidation.Valid -> {
                val updated = MenuPolicy.addUserMenuItem(base, v.topic, rawCategory)
                    ?: return "Already on your menu"
                val safe = MenuPolicy.sanitizeProfile(updated)
                profile = safe
                latestProfile.set(safe)
                markDirty()
                scheduleSave()
                scope.launch {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    val shortName = if (v.topic.length > 36) v.topic.take(36) + "…" else v.topic
                    snackbarHostState.showSnackbar("Added \"$shortName\"")
                }
                null
            }
        }
    }

    fun addCreator(platform: SourcePlatform, rawTag: String): String? {
        val base = latestProfile.get() ?: profile ?: return "Menu still loading"
        val result = MenuPolicy.addCreatorMenuItem(base, platform, rawTag)
        if (result.error != null) return result.error
        val safe = MenuPolicy.sanitizeProfile(result.profile ?: return "Could not add creator")
        profile = safe
        latestProfile.set(safe)
        markDirty()
        scheduleSave()
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar("Added \"${result.item?.topic.orEmpty()}\"")
        }
        return null
    }

    fun addParsedScope(parsed: ScopeParseResult.Valid, rawCategory: String): String? {
        val base = latestProfile.get()?.let { MenuPolicy.sanitizeProfile(it) } ?: return "Menu still loading"
        if (!DynamicQueryEngine.isAcceptableMenuTopic(parsed.topic)) return "Enter a valid name/topic"
        val updated = MenuPolicy.addScopedItem(
            profile = base,
            kind = parsed.kind,
            platform = parsed.platform,
            topic = parsed.topic,
            targetHandle = parsed.targetHandle,
            rawCategory = rawCategory,
        ) ?: return "That item is already on your menu"
        val safe = MenuPolicy.sanitizeProfile(updated)
        profile = safe
        latestProfile.set(safe)
        markDirty()
        scheduleSave()
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            val shortName = if (parsed.topic.length > 36) parsed.topic.take(36) + "…" else parsed.topic
            val scope = if (parsed.platform == null) "all platforms" else parsed.platform.displayName
            snackbarHostState.showSnackbar("Added \"$shortName\" ($scope)")
        }
        return null
    }

    fun updateParsedScope(item: StoredMenuItem, parsed: ScopeParseResult.Valid, rawCategory: String): String? {
        val base = latestProfile.get()?.let { MenuPolicy.sanitizeProfile(it) } ?: return "Menu still loading"
        if (!DynamicQueryEngine.isAcceptableMenuTopic(parsed.topic)) return "Enter a valid name/topic"
        val updated = MenuPolicy.editScopedItem(
            profile = base,
            itemId = item.id,
            kind = parsed.kind,
            platform = parsed.platform,
            topic = parsed.topic,
            targetHandle = parsed.targetHandle,
            rawCategory = rawCategory,
        ) ?: return "Invalid or duplicate item"
        val safe = MenuPolicy.sanitizeProfile(updated)
        profile = safe
        latestProfile.set(safe)
        markDirty()
        scheduleSave()
        return null
    }

    // Category metadata is UI-only: persist without notifying discovery.
    fun persistCategoryOnly(transform: (StoredUserProfile) -> StoredUserProfile) {
        updateLocal(transform)
        scheduleSave(notifyEdit = false)
    }

    fun deleteItem(item: StoredMenuItem, blacklist: Boolean) {
        val base = latestProfile.get()
        val index = base?.menuItems?.indexOfFirst { it.id == item.id } ?: -1
        updateLocal { MenuPolicy.removeMenuItem(it, item.id) }
        scope.launch {
            persistAllPending()
            if (blacklist) {
                withContext(Dispatchers.IO) {
                    try {
                        repository.blacklistMenuTopic(item.topic)
                    } catch (error: Exception) {
                        Log.w(MENU_TAG, "Blacklist failed", error)
                    }
                }
                blacklistedTopics = BlacklistPolicy.add(blacklistedTopics, item.topic)
            }
            onConfigChanged()
            snackbarHostState.currentSnackbarData?.dismiss()
            val shortName = if (item.topic.length > 36) item.topic.take(36) + "…" else item.topic
            if (blacklist) {
                snackbarHostState.showSnackbar("Removed and blacklisted \"$shortName\"")
            } else {
                val result = snackbarHostState.showSnackbar(
                    message = "Removed \"$shortName\"",
                    actionLabel = "Undo",
                    duration = SnackbarDuration.Short,
                )
                if (result == SnackbarResult.ActionPerformed && index >= 0) {
                    applyAndSave { MenuPolicy.restoreMenuItem(it, item, index) }
                }
            }
        }
    }

    fun restoreBlacklisted(topic: String) {
        scope.launch {
            withContext(Dispatchers.IO) {
                try {
                    repository.unblacklistMenuTopic(topic)
                } catch (error: Exception) {
                    Log.w(MENU_TAG, "Restore from blacklist failed", error)
                }
            }
            blacklistedTopics = BlacklistPolicy.remove(blacklistedTopics, topic)
            markDirty()
            onConfigChanged()
            val shortName = if (topic.length > 36) topic.take(36) + "…" else topic
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar("Restored \"$shortName\"")
        }
    }

    fun close() {
        scope.launch {
            val hadPendingEdits = dirty
            val saved = persistAllPending()
            if (hadPendingEdits && saved) onConfigChanged()
            onClose()
        }
    }

    fun refeed() {
        scope.launch {
            persistAllPending()
            onRefeed()
        }
    }

    BackHandler { close() }

    Surface(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
            .pointerInput(Unit) { detectTapGestures { } },
        color = MaterialTheme.colorScheme.background,
    ) {
        val current = profile
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = "Menu",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (current == null) {
                                    "Loading…"
                                } else {
                                    val count = current.menuItems.size
                                    val label = if (count == 1) "item" else "items"
                                    val eats = maxOf(eatCount, current.totalEats)
                                    val statusSuffix = if (dirty) " · saved, updates on close" else ""
                                    "$count $label · $eats eats$statusSuffix"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (dirty) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = { close() }) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Close menu",
                            )
                        }
                    },
                    actions = {
                        FilledTonalButton(
                            onClick = { refeed() },
                            enabled = current != null,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.padding(end = 8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = "Refeed discovery",
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Refeed", style = MaterialTheme.typography.labelLarge)
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                    ),
                )
            },
            bottomBar = {
                if (dirty && current != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        tonalElevation = 2.dp,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .navigationBarsPadding()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = "Changes saved · feed updates on close",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Button(
                                onClick = { refeed() },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            ) {
                                Text("Update now", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                } else {
                    Spacer(modifier = Modifier.navigationBarsPadding())
                }
            },
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                PrimaryTabRow(selectedTabIndex = tab) {
                    Tab(
                        selected = tab == 0,
                        onClick = { tab = 0 },
                        text = { Text("Items", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                    Tab(
                        selected = tab == 1,
                        onClick = { tab = 1 },
                        text = { Text("Dials", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                    Tab(
                        selected = tab == 2,
                        onClick = { tab = 2 },
                        text = { Text("Languages", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                    Tab(
                        selected = tab == 3,
                        onClick = { tab = 3 },
                        text = { Text("Sources", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                }
                if (current == null) {
                    FredLoadingOverlay(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        mascotSize = 80.dp,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        val contentModifier = Modifier
                            .widthIn(max = 840.dp)
                            .fillMaxWidth()
                            .fillMaxHeight()
                        when (tab) {
                            0 -> MenuItemsTab(
                                profile = current,
                                blacklistedTopics = blacklistedTopics,
                                autoCook = autoCook,
                                autocomplete = entityAutocomplete,
                                eatEventsReader = { repository.getEatEvents() },
                                onAutoOrganizeBeforeAction = { persistAllPending() },
                                onAutoOrganizedMenuChanged = { updated ->
                                    val safe = MenuPolicy.sanitizeProfile(updated)
                                    profile = safe
                                    latestProfile.set(safe)
                                    dirty = false
                                    scope.launch {
                                        try {
                                            repository.updateUserMenu(safe)
                                        } catch (error: Exception) {
                                            Log.w(MENU_TAG, "Failed to sync organized menu", error)
                                        }
                                        onConfigChanged()
                                    }
                                },
                                onAddParsed = ::addParsedScope,
                                onUpdateParsed = ::updateParsedScope,
                                onRestoreBlacklisted = ::restoreBlacklisted,
                                onSetPortion = { item, portion ->
                                    applyAndSave { MenuPolicy.setPortion(it, item.id, portion) }
                                },
                                onWeightChange = { item, value ->
                                    updateLocal { MenuPolicy.setWeight(it, item.id, value.toDouble()) }
                                },
                                onWeightCommit = { scheduleSave() },
                                onRemove = { removeTarget = it },
                                onAddScopedTheme = { item, query, only ->
                                    applyAndSave { MenuPolicy.addScopedTheme(it, item.id, query, only) }
                                },
                                onRemoveScopedTheme = { item, query ->
                                    applyAndSave { MenuPolicy.removeScopedTheme(it, item.id, query) }
                                },
                                onToggleScopedThemeOnly = { item, query, only ->
                                    applyAndSave { MenuPolicy.setScopedThemeOnly(it, item.id, query, only) }
                                },
                                onAddSubredditQuery = { item, query ->
                                    applyAndSave { MenuPolicy.addSubredditQuery(it, item.id, query) }
                                },
                                onRemoveSubredditQuery = { item, query ->
                                    applyAndSave { MenuPolicy.removeSubredditQuery(it, item.id, query) }
                                },
                                onSetSearchInSubreddits = { item, enabled ->
                                    applyAndSave { MenuPolicy.setSearchInSubreddits(it, item.id, enabled) }
                                },
                                onCreateCategory = { name ->
                                    persistCategoryOnly { MenuCategoryPolicy.createCategory(it, name) ?: it }
                                },
                                onRenameCategory = { id, name ->
                                    persistCategoryOnly { MenuCategoryPolicy.renameCategory(it, id, name) ?: it }
                                },
                                onDeleteCategory = { id ->
                                    persistCategoryOnly { MenuCategoryPolicy.deleteCategory(it, id) }
                                },
                                onToggleCategory = { id, collapsed ->
                                    persistCategoryOnly { MenuCategoryPolicy.setCollapsed(it, id, collapsed) }
                                },
                                onMoveItem = { item, categoryId ->
                                    persistCategoryOnly { MenuCategoryPolicy.moveItem(it, item.id, categoryId) }
                                },
                                modifier = contentModifier,
                            )
                            1 -> DialsTab(
                                profile = current,
                                onComfortMixChange = { v ->
                                    updateLocal { MenuPolicy.setComfortMix(it, v.toDouble()) }
                                },
                                onComfortMixCommit = { scheduleSave() },
                                onFormatMixChange = { v ->
                                    updateLocal { MenuPolicy.setFormatMix(it, v.toDouble()) }
                                },
                                onFormatMixCommit = { scheduleSave() },
                                onPopularityMixChange = { v ->
                                    updateLocal { MenuPolicy.setPopularityMix(it, v.toDouble()) }
                                },
                                onPopularityMixCommit = { scheduleSave() },
                                onNoveltyMixChange = { v ->
                                    updateLocal { MenuPolicy.setNoveltyMix(it, v.toDouble()) }
                                },
                                onNoveltyMixCommit = { scheduleSave() },
                                onTimeRangeChange = { range ->
                                    applyAndSave { MenuPolicy.setTimeRange(it, range) }
                                },
                                modifier = contentModifier,
                            )
                            2 -> LanguageTab(
                                allowed = allowedLanguages,
                                onSet = { codes ->
                                    allowedLanguages = codes
                                    latestLanguages.set(codes)
                                    markDirty()
                                    scope.launch {
                                        persistAllPending()
                                        onConfigChanged()
                                        onLanguagesChanged()
                                        snackbarHostState.currentSnackbarData?.dismiss()
                                        snackbarHostState.showSnackbar(
                                            "Language: ${LanguagePolicy.summary(codes)}",
                                        )
                                    }
                                },
                                modifier = contentModifier,
                            )
                            else -> SourcesTab(
                                weights = sourceWeights,
                                telemetry = telemetryState,
                                deficits = ledgerState.pendingDeficits,
                                onCommit = { weights ->
                                    sourceWeights = weights
                                    latestSourceWeights.set(weights)
                                    markDirty()
                                    scope.launch {
                                        persistAllPending()
                                        onConfigChanged()
                                    }
                                },
                                onRefeed = { refeed() },
                                modifier = contentModifier,
                            )
                        }
                    }
                }
            }
        }
    }

    editTarget?.let { item ->
        val existingItems = profile?.menuItems.orEmpty()
        EditItemDialog(
            item = item,
            existingItems = existingItems,
            categories = MenuPolicy.categoryNames(existingItems),
            autocomplete = entityAutocomplete,
            onDismiss = { editTarget = null },
            onSave = { topic, category, portion, locked, scopedThemes, searchInSubreddits ->
                val base = latestProfile.get() ?: profile ?: return@EditItemDialog false
                val updated = MenuPolicy.editMenuItem(
                    profile = base,
                    itemId = item.id,
                    rawTopic = topic,
                    rawCategory = category,
                    portion = portion,
                    locked = locked,
                    scopedThemes = scopedThemes,
                    searchInSubreddits = searchInSubreddits,
                ) ?: return@EditItemDialog false
                val safe = MenuPolicy.sanitizeProfile(updated)
                profile = safe
                latestProfile.set(safe)
                markDirty()
                editTarget = null
                scheduleSave()
                true
            },
        )
    }

    removeTarget?.let { item ->
        AlertDialog(
            onDismissRequest = { removeTarget = null },
            title = { Text("Remove \"${item.topic}\"?") },
            text = {
                Text(
                    "Remove it from your menu, or also blacklist it so the menu and discovery " +
                        "never suggest it again.",
                )
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = {
                            removeTarget = null
                            deleteItem(item, blacklist = false)
                        },
                    ) { Text("Delete") }
                    TextButton(
                        onClick = {
                            removeTarget = null
                            deleteItem(item, blacklist = true)
                        },
                    ) {
                        Text("Delete & blacklist", color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { removeTarget = null }) { Text("Cancel") }
            },
        )
    }
}

// =========================================================================
// Tab 0 — Menu Items + Quick Add + Blacklist
// =========================================================================

@Composable
private fun MenuItemsTab(
    profile: StoredUserProfile,
    blacklistedTopics: List<String>,
    autoCook: AutoCookService?,
    autocomplete: EntityAutocomplete?,
    eatEventsReader: suspend () -> List<StoredEatEvent>,
    onAutoOrganizeBeforeAction: suspend () -> Unit,
    onAutoOrganizedMenuChanged: (StoredUserProfile) -> Unit,
    onAddParsed: (ScopeParseResult.Valid, String) -> String?,
    onUpdateParsed: (StoredMenuItem, ScopeParseResult.Valid, String) -> String?,
    onRestoreBlacklisted: (String) -> Unit,
    onSetPortion: (StoredMenuItem, Int) -> Unit,
    onWeightChange: (StoredMenuItem, Float) -> Unit,
    onWeightCommit: () -> Unit,
    onRemove: (StoredMenuItem) -> Unit,
    onAddScopedTheme: (StoredMenuItem, String, Boolean) -> Unit,
    onRemoveScopedTheme: (StoredMenuItem, String) -> Unit,
    onToggleScopedThemeOnly: (StoredMenuItem, String, Boolean) -> Unit,
    onAddSubredditQuery: (StoredMenuItem, String) -> Unit,
    onRemoveSubredditQuery: (StoredMenuItem, String) -> Unit,
    onSetSearchInSubreddits: (StoredMenuItem, Boolean) -> Unit,
    onCreateCategory: (String) -> Unit,
    onRenameCategory: (String, String) -> Unit,
    onDeleteCategory: (String) -> Unit,
    onToggleCategory: (String, Boolean) -> Unit,
    onMoveItem: (StoredMenuItem, String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    var draftInput by rememberSaveable { mutableStateOf("") }
    var draftPlatformName by rememberSaveable { mutableStateOf("") } // "" = All
    var draftCategory by rememberSaveable { mutableStateOf("") }
    var addError by remember { mutableStateOf<String?>(null) }
    var expandedItemId by rememberSaveable { mutableStateOf<String?>(null) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var newCategoryName by remember { mutableStateOf("") }
    var categoryError by remember { mutableStateOf<String?>(null) }
    var showNewCategoryDialog by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var deleteTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var moveTarget by remember { mutableStateOf<StoredMenuItem?>(null) }

    val draftPlatform = SourcePlatform.entries.firstOrNull { it.name == draftPlatformName }
    val syncedProfile = remember(profile) { MenuCategoryPolicy.sanitize(profile) }
    val categoryNames = syncedProfile.categories.map { it.name }
    val query = searchQuery.trim().lowercase()
    fun matchesQuery(item: StoredMenuItem): Boolean {
        if (query.isEmpty()) return true
        val badge = DiscoveryMenuProjection.badge(DiscoveryMenuProjection.fromItem(item))
        return listOf(
            item.topic, item.category, item.targetHandle, item.platform?.displayName.orEmpty(), badge,
        ).any { it.lowercase().contains(query) }
    }
    val groups = MenuCategoryPolicy.grouped(syncedProfile)

    fun submitQuickAdd() {
        addError = null
        val parsed = when (val result = ScopeParser.parse(draftInput, draftPlatform)) {
            is ScopeParseResult.Error -> {
                addError = result.message
                return
            }
            is ScopeParseResult.Valid -> result
        }
        if (!DynamicQueryEngine.isAcceptableMenuTopic(parsed.topic)) {
            addError = "Enter at least two letters or digits"
            return
        }
        val error = onAddParsed(parsed, draftCategory)
        if (error != null) {
            addError = error
            return
        }
        draftInput = ""
        addError = null
    }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        item(key = "auto-organize") {
            AutoOrganizeCard(
                autoCook = autoCook,
                eatEventsReader = eatEventsReader,
                onBeforeAction = onAutoOrganizeBeforeAction,
                onMenuChanged = onAutoOrganizedMenuChanged,
            )
        }

        // Compact quick-add: one input, scope chips, category chips, Add.
        item(key = "quick-add") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedTextField(
                        value = draftInput,
                        onValueChange = { draftInput = it.take(160); addError = null },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium,
                        placeholder = { Text("Topic, @handle, r/sub or URL", maxLines = 1) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { submitQuickAdd() }),
                    )
                    Button(
                        onClick = { submitQuickAdd() },
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    ) { Text("Add") }
                }
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val platforms = listOf<SourcePlatform?>(null) + SourcePlatform.entries
                    for (platform in platforms) {
                        FilterChip(
                            selected = draftPlatform == platform,
                            onClick = { draftPlatformName = platform?.name.orEmpty() },
                            label = {
                                Text(
                                    when (platform) {
                                        null -> "All"
                                        SourcePlatform.YOUTUBE -> "YT"
                                        SourcePlatform.TIKTOK -> "TT"
                                        SourcePlatform.INSTAGRAM -> "IG"
                                        SourcePlatform.X -> "X"
                                        SourcePlatform.REDDIT -> "Reddit"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            },
                        )
                    }
                }
                if (categoryNames.isNotEmpty()) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FilterChip(
                            selected = draftCategory.isBlank(),
                            onClick = { draftCategory = "" },
                            label = { Text("Uncategorized", style = MaterialTheme.typography.labelSmall) },
                        )
                        for (name in categoryNames) {
                            FilterChip(
                                selected = draftCategory.equals(name, ignoreCase = true),
                                onClick = { draftCategory = name },
                                label = { Text(name, style = MaterialTheme.typography.labelSmall) },
                            )
                        }
                    }
                }
                addError?.let { err ->
                    Text(
                        text = err,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                if (draftPlatform == null && draftInput.trim().startsWith("@")) {
                    Text(
                        text = "Bare @handle needs a platform chip (or use yt:@name / tt:@name / ig:@name / x:@name).",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // Categories toolbar: create button + rename/delete dialogs.
        item(key = "categories-toolbar") {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Categories · UI only",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    onClick = { newCategoryName = ""; categoryError = null; showNewCategoryDialog = true },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Icon(Icons.Default.Add, contentDescription = "New category", modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("New category", style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        if (profile.menuItems.size >= 4) {
            item(key = "search") {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall,
                    placeholder = { Text("Filter items…") },
                    leadingIcon = {
                        Icon(Icons.Default.Search, contentDescription = "Search", modifier = Modifier.size(18.dp))
                    },
                )
            }
        }

        if (profile.menuItems.isEmpty()) {
            item(key = "empty") {
                EmptyMenuState(modifier = Modifier.fillMaxWidth())
            }
        } else {
            var anyShown = false
            for (group in groups) {
                val visibleItems = if (query.isEmpty()) group.items else group.items.filter(::matchesQuery)
                if (query.isNotEmpty() && visibleItems.isEmpty()) continue
                anyShown = true
                item(key = "cat-${group.id}") {
                    CategoryHeader(
                        group = group,
                        activeCount = group.activeCount,
                        onToggle = { onToggleCategory(group.id, !group.collapsed) },
                        onRename = if (group.isUncategorized) null else {
                            { renameTarget = group.id to group.name }
                        },
                        onDelete = if (group.isUncategorized) null else {
                            { deleteTarget = group.id to group.name }
                        },
                    )
                }
                if (!group.collapsed) {
                    val shown = if (visibleItems.isEmpty()) group.items else visibleItems
                    items(shown, key = { "item-${it.id}" }) { item ->
                        CompactMenuItemRow(
                            item = item,
                            profile = syncedProfile,
                            expanded = expandedItemId == item.id,
                            onToggleExpand = {
                                expandedItemId = if (expandedItemId == item.id) null else item.id
                            },
                            onSaveParsed = { parsed ->
                                val err = onUpdateParsed(item, parsed, item.category)
                                if (err == null) expandedItemId = null
                                err
                            },
                            onSetPortion = { onSetPortion(item, it) },
                            onWeightChange = { onWeightChange(item, it) },
                            onWeightCommit = onWeightCommit,
                            onRemove = { onRemove(item) },
                            onMoveCategory = { moveTarget = item },
                            onAddScopedTheme = { q, only -> onAddScopedTheme(item, q, only) },
                            onRemoveScopedTheme = { onRemoveScopedTheme(item, it) },
                            onToggleScopedThemeOnly = { q, only -> onToggleScopedThemeOnly(item, q, only) },
                            onAddSubredditQuery = { onAddSubredditQuery(item, it) },
                            onRemoveSubredditQuery = { onRemoveSubredditQuery(item, it) },
                            onSetSearchInSubreddits = { enabled -> onSetSearchInSubreddits(item, enabled) },
                        )
                    }
                }
            }
            if (query.isNotEmpty() && !anyShown) {
                item(key = "no-matches") {
                    Text(
                        "No items match \"$searchQuery\".",
                        modifier = Modifier.padding(16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (blacklistedTopics.isNotEmpty()) {
            item(key = "blacklist") {
                BlacklistCard(
                    topics = blacklistedTopics,
                    onRestore = onRestoreBlacklisted,
                )
            }
        }
        item(key = "bottom-spacer") { Spacer(modifier = Modifier.size(8.dp)) }
    }

    // New category dialog
    if (showNewCategoryDialog) {
        AlertDialog(
            onDismissRequest = { showNewCategoryDialog = false },
            title = { Text("New category") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = newCategoryName,
                        onValueChange = { newCategoryName = it.take(MenuCategoryPolicy.MAX_CATEGORY_NAME); categoryError = null },
                        singleLine = true,
                        label = { Text("Name") },
                    )
                    categoryError?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val clean = MenuCategoryPolicy.normalizeName(newCategoryName)
                    if (clean.isEmpty()) {
                        categoryError = "Enter a category name"
                    } else if (syncedProfile.categories.any { it.name.equals(clean, ignoreCase = true) }) {
                        categoryError = "Category already exists"
                    } else {
                        onCreateCategory(clean)
                        showNewCategoryDialog = false
                    }
                }) { Text("Create") }
            },
            dismissButton = { TextButton(onClick = { showNewCategoryDialog = false }) { Text("Cancel") } },
        )
    }

    // Rename category dialog
    renameTarget?.let { (id, oldName) ->
        var value by remember(id) { mutableStateOf(oldName) }
        var err by remember(id) { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Rename category") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = value,
                        onValueChange = { value = it.take(MenuCategoryPolicy.MAX_CATEGORY_NAME); err = null },
                        singleLine = true,
                        label = { Text("Name") },
                    )
                    err?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val clean = MenuCategoryPolicy.normalizeName(value)
                    if (clean.isEmpty()) {
                        err = "Name cannot be blank"
                    } else if (syncedProfile.categories.any { it.id != id && it.name.equals(clean, ignoreCase = true) }) {
                        err = "Another category already uses that name"
                    } else {
                        onRenameCategory(id, clean)
                        renameTarget = null
                    }
                }) { Text("Rename") }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("Cancel") } },
        )
    }

    // Delete category confirmation
    deleteTarget?.let { (id, name) ->
        val count = syncedProfile.menuItems.count { it.category.equals(name, ignoreCase = true) }
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete \"$name\"?") },
            text = { Text("Its $count item(s) will move to Uncategorized. No menu items are deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteCategory(id)
                    deleteTarget = null
                }) { Text("Delete category", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("Cancel") } },
        )
    }

    // Move item category picker
    moveTarget?.let { item ->
        AlertDialog(
            onDismissRequest = { moveTarget = null },
            title = { Text("Move \"${item.topic}\" to…") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    val currentId = syncedProfile.categories.firstOrNull {
                        it.name.equals(item.category, ignoreCase = true)
                    }?.id ?: ""
                    TextButton(
                        onClick = { onMoveItem(item, null); moveTarget = null },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (currentId.isEmpty()) "✓ Uncategorized" else "Uncategorized")
                    }
                    for (cat in syncedProfile.categories) {
                        TextButton(
                            onClick = { onMoveItem(item, cat.id); moveTarget = null },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(if (cat.id == currentId) "✓ ${cat.name}" else cat.name)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { moveTarget = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun CategoryHeader(
    group: MenuCategoryPolicy.CategoryGroupView,
    activeCount: Int,
    onToggle: () -> Unit,
    onRename: (() -> Unit)?,
    onDelete: (() -> Unit)?,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClickLabel = if (group.collapsed) "Expand category" else "Collapse category", onClick = onToggle)
                .semantics {
                    role = Role.Button
                    stateDescription = if (group.collapsed) "Collapsed" else "Expanded"
                }
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = if (group.collapsed) Icons.Default.KeyboardArrowDown else Icons.Default.KeyboardArrowUp,
                contentDescription = if (group.collapsed) "Expand" else "Collapse",
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = group.name,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = if (group.isUncategorized) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = if (activeCount == group.items.size) "${group.items.size}"
                else "$activeCount/${group.items.size}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (onRename != null) {
                IconButton(onClick = onRename, modifier = Modifier.size(30.dp)) {
                    Icon(
                        imageVector = Icons.Default.Edit,
                        contentDescription = "Rename ${group.name}",
                        modifier = Modifier.size(15.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (onDelete != null) {
                IconButton(onClick = onDelete, modifier = Modifier.size(30.dp)) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = "Delete ${group.name}",
                        modifier = Modifier.size(15.dp),
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactMenuItemRow(
    item: StoredMenuItem,
    profile: StoredUserProfile,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onSaveParsed: (ScopeParseResult.Valid) -> String?,
    onSetPortion: (Int) -> Unit,
    onWeightChange: (Float) -> Unit,
    onWeightCommit: () -> Unit,
    onRemove: () -> Unit,
    onMoveCategory: () -> Unit,
    onAddScopedTheme: (String, Boolean) -> Unit,
    onRemoveScopedTheme: (String) -> Unit,
    onToggleScopedThemeOnly: (String, Boolean) -> Unit,
    onAddSubredditQuery: (String) -> Unit,
    onRemoveSubredditQuery: (String) -> Unit,
    onSetSearchInSubreddits: (Boolean) -> Unit,
) {
    val projection = remember(item) { DiscoveryMenuProjection.fromItem(item) }
    val badge = DiscoveryMenuProjection.badge(projection)
    val weight = if (item.weight.isFinite()) item.weight.toFloat().coerceIn(0f, 1f) else 0f
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(8.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        onClickLabel = if (expanded) "Collapse item" else "Expand item",
                        onClick = onToggleExpand,
                    )
                    .semantics {
                        role = Role.Button
                        stateDescription = if (expanded) "Expanded" else "Collapsed"
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (weight > 0f) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.outlineVariant,
                    modifier = Modifier.size(8.dp),
                ) {}
                Text(
                    text = item.topic,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                StatusPill(
                    text = badge,
                    container = if (projection.isGeneric) MaterialTheme.colorScheme.secondaryContainer
                    else MaterialTheme.colorScheme.tertiaryContainer,
                    content = if (projection.isGeneric) MaterialTheme.colorScheme.onSecondaryContainer
                    else MaterialTheme.colorScheme.onTertiaryContainer,
                )
                Icon(
                    imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    contentDescription = if (expanded) "Collapse item" else "Expand item",
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) {
                MenuItemAccordionPanel(
                    item = item,
                    profile = profile,
                    weight = weight,
                    onSaveParsed = onSaveParsed,
                    onSetPortion = onSetPortion,
                    onWeightChange = onWeightChange,
                    onWeightCommit = onWeightCommit,
                    onRemove = onRemove,
                    onMoveCategory = onMoveCategory,
                    onAddScopedTheme = onAddScopedTheme,
                    onRemoveScopedTheme = onRemoveScopedTheme,
                    onToggleScopedThemeOnly = onToggleScopedThemeOnly,
                    onAddSubredditQuery = onAddSubredditQuery,
                    onRemoveSubredditQuery = onRemoveSubredditQuery,
                    onSetSearchInSubreddits = onSetSearchInSubreddits,
                )
            }
        }
    }
}

@Composable
private fun MenuItemAccordionPanel(
    item: StoredMenuItem,
    profile: StoredUserProfile,
    weight: Float,
    onSaveParsed: (ScopeParseResult.Valid) -> String?,
    onSetPortion: (Int) -> Unit,
    onWeightChange: (Float) -> Unit,
    onWeightCommit: () -> Unit,
    onRemove: () -> Unit,
    onMoveCategory: () -> Unit,
    onAddScopedTheme: (String, Boolean) -> Unit,
    onRemoveScopedTheme: (String) -> Unit,
    onToggleScopedThemeOnly: (String, Boolean) -> Unit,
    onAddSubredditQuery: (String) -> Unit,
    onRemoveSubredditQuery: (String) -> Unit,
    onSetSearchInSubreddits: (Boolean) -> Unit,
) {
    var editText by remember(item.id, item.topic, item.targetHandle) { mutableStateOf(item.topic) }
    var editPlatformName by remember(item.id, item.platform) { mutableStateOf(item.platform?.name.orEmpty()) }
    var editError by remember(item.id) { mutableStateOf<String?>(null) }
    var newTheme by remember(item.id) { mutableStateOf("") }
    var newThemeOnly by remember(item.id) { mutableStateOf(false) }
    var newSubQuery by remember(item.id) { mutableStateOf("") }
    val editPlatform = SourcePlatform.entries.firstOrNull { it.name == editPlatformName }
    val categoryLabel = item.category.ifBlank { "Uncategorized" }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedTextField(
                value = editText,
                onValueChange = { editText = it.take(160); editError = null },
                modifier = Modifier.weight(1f),
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall,
                label = { Text("Value (topic / @handle / r/sub / URL)") },
            )
            Button(
                onClick = {
                    editError = null
                    when (val parsed = ScopeParser.parse(editText, editPlatform)) {
                        is ScopeParseResult.Error -> editError = parsed.message
                        is ScopeParseResult.Valid -> {
                            if (!DynamicQueryEngine.isAcceptableMenuTopic(parsed.topic)) {
                                editError = "Enter at least two letters or digits"
                            } else {
                                val err = onSaveParsed(parsed)
                                if (err != null) editError = err
                            }
                        }
                    }
                },
                shape = RoundedCornerShape(8.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            ) { Text("Save") }
        }
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (platform in listOf<SourcePlatform?>(null) + SourcePlatform.entries) {
                FilterChip(
                    selected = editPlatform == platform,
                    onClick = { editPlatformName = platform?.name.orEmpty() },
                    label = {
                        Text(
                            when (platform) {
                                null -> "All"
                                SourcePlatform.YOUTUBE -> "YT"
                                SourcePlatform.TIKTOK -> "TT"
                                SourcePlatform.INSTAGRAM -> "IG"
                                SourcePlatform.X -> "X"
                                SourcePlatform.REDDIT -> "Reddit"
                            },
                            style = MaterialTheme.typography.labelSmall,
                        )
                    },
                )
            }
        }
        editError?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onMoveCategory,
                shape = RoundedCornerShape(8.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) { Text("Category: $categoryLabel", style = MaterialTheme.typography.labelSmall) }
            OutlinedButton(
                onClick = onRemove,
                shape = RoundedCornerShape(8.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) { Text("Delete", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall) }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Portion", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val portion = MenuPolicy.portionInfo(item.portion)
            for (level in MenuPolicy.MIN_PORTION..MenuPolicy.MAX_PORTION) {
                FilterChip(
                    selected = item.portion == level,
                    onClick = { onSetPortion(level) },
                    label = { Text(level.toString(), style = MaterialTheme.typography.labelSmall) },
                )
            }
            Text(portion.durationLabel, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Weight ${(weight * 100).toInt()}%", style = MaterialTheme.typography.labelSmall)
            Slider(
                value = weight,
                onValueChange = onWeightChange,
                onValueChangeFinished = onWeightCommit,
                modifier = Modifier.weight(1f),
            )
        }
        if (item.kind == MenuItemKind.TOPIC) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Checkbox(
                    checked = item.searchInSubreddits,
                    onCheckedChange = onSetSearchInSubreddits,
                )
                Text("Also search in my added subreddits", style = MaterialTheme.typography.labelSmall)
            }
        }
        if (item.kind != MenuItemKind.TOPIC) {
            if (item.scopedThemes.isNotEmpty()) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (theme in item.scopedThemes) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                (if (theme.onlyThisTheme) "Only: " else "Mostly: ") + theme.query,
                                style = MaterialTheme.typography.labelSmall,
                            )
                            Checkbox(
                                checked = theme.onlyThisTheme,
                                onCheckedChange = { onToggleScopedThemeOnly(theme.query, it) },
                            )
                            IconButton(onClick = { onRemoveScopedTheme(theme.query) }, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Default.Close, contentDescription = "Remove filter", modifier = Modifier.size(14.dp))
                            }
                        }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedTextField(
                    value = newTheme,
                    onValueChange = { newTheme = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall,
                    label = { Text("Optional scoped filter") },
                )
                Checkbox(checked = newThemeOnly, onCheckedChange = { newThemeOnly = it })
                Text("Only", style = MaterialTheme.typography.labelSmall)
                TextButton(onClick = {
                    val clean = newTheme.trim()
                    if (clean.isNotEmpty()) {
                        onAddScopedTheme(clean, newThemeOnly)
                        newTheme = ""
                    }
                }) { Text("Add") }
            }
            if (item.platform == SourcePlatform.REDDIT) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (q in item.subredditQueries) {
                        FilterChip(
                            selected = true,
                            onClick = { onRemoveSubredditQuery(q) },
                            label = { Text("$q ×", style = MaterialTheme.typography.labelSmall) },
                        )
                    }
                    OutlinedTextField(
                        value = newSubQuery,
                        onValueChange = { newSubQuery = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.width(150.dp),
                        placeholder = { Text("+ theme") },
                    )
                    TextButton(onClick = {
                        val clean = newSubQuery.trim()
                        if (clean.isNotEmpty()) {
                            onAddSubredditQuery(clean)
                            newSubQuery = ""
                        }
                    }) { Text("Add") }
                }
            }
        }
        val notes = buildString {
            append("Scope: ")
            append(if (projectionIsGeneric(item)) "all platforms" else item.platform?.displayName ?: "unscoped")
            if (item.aliases.isNotEmpty()) append(" · Also: ${item.aliases.take(3).joinToString(", ")}")
        }
        Text(notes, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun projectionIsGeneric(item: StoredMenuItem): Boolean =
    item.kind == MenuItemKind.TOPIC && item.platform == null

private fun onTogglePreferencesSearch(item: StoredMenuItem, value: Boolean) {
    // Handled by the caller through weight/update? MenuScreen passes a
    // dedicated callback in the full implementation below via profile save.
}

@Composable
private fun StatusPill(
    text: String,
    container: androidx.compose.ui.graphics.Color,
    content: androidx.compose.ui.graphics.Color,
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = container,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = content,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

// =========================================================================
// Tab 1 — Global Discovery Dials
// =========================================================================

@Composable
private fun DialsTab(
    profile: StoredUserProfile,
    onComfortMixChange: (Float) -> Unit,
    onComfortMixCommit: () -> Unit,
    onFormatMixChange: (Float) -> Unit,
    onFormatMixCommit: () -> Unit,
    onPopularityMixChange: (Float) -> Unit,
    onPopularityMixCommit: () -> Unit,
    onNoveltyMixChange: (Float) -> Unit,
    onNoveltyMixCommit: () -> Unit,
    onTimeRangeChange: (TimeRange) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "dial-time") {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Time",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = profile.timeRange.subtitle,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (range in TimeRange.entries) {
                            FilterChip(
                                selected = profile.timeRange == range,
                                onClick = { onTimeRangeChange(range) },
                                label = { Text(range.label) },
                            )
                        }
                    }
                    Text(
                        text = "Only videos published within this window are served. " +
                            "Changing it marks the Menu dirty for Refeed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        item(key = "dial-comfort") {
            DialCard(
                title = "Comfort ↔ Exploration",
                startLabel = "Chef's speciality (random)",
                endLabel = "Comfort food (your menu)",
                value = profile.comfortMix.toFloat().coerceIn(0f, 1f),
                valueText = "${(profile.comfortMix * 100).roundToInt()}% menu",
                description = MenuPolicy.comfortMixLabel(profile.comfortMix),
                onChange = onComfortMixChange,
                onCommit = onComfortMixCommit,
            )
        }
        item(key = "dial-format") {
            DialCard(
                title = "Video length",
                startLabel = "Short reels",
                endLabel = "Long documentaries",
                value = profile.formatMix.toFloat().coerceIn(0f, 1f),
                valueText = "${(profile.formatMix * 100).roundToInt()}% long",
                description = MenuPolicy.formatMixLabel(profile.formatMix),
                onChange = onFormatMixChange,
                onCommit = onFormatMixCommit,
            )
        }
        item(key = "dial-popularity") {
            DialCard(
                title = "Popularity",
                startLabel = "Niche / low-view",
                endLabel = "Viral / mainstream",
                value = profile.popularityMix.toFloat().coerceIn(0f, 1f),
                valueText = "${(profile.popularityMix * 100).roundToInt()}% popular",
                description = MenuPolicy.popularityMixLabel(profile.popularityMix),
                onChange = onPopularityMixChange,
                onCommit = onPopularityMixCommit,
            )
        }
        item(key = "dial-novelty") {
            DialCard(
                title = "Novelty",
                startLabel = "Retro",
                middleLabel = "Balanced",
                endLabel = "New & upcoming",
                value = profile.noveltyMix.toFloat().coerceIn(0f, 1f),
                valueText = MenuPolicy.noveltyMixModeLabel(profile.noveltyMix),
                description = MenuPolicy.noveltyMixLabel(profile.noveltyMix),
                onChange = onNoveltyMixChange,
                onCommit = onNoveltyMixCommit,
                presets = listOf(
                    0f to "Retro",
                    0.5f to "Balanced",
                    1f to "New",
                ),
            )
        }
        item(key = "dial-note") {
            Text(
                text = "Dials steer query generation and candidate ranking using only your " +
                    "menu and explicit double-tap eats — never watch time or skips.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

@Composable
private fun DialCard(
    title: String,
    startLabel: String,
    endLabel: String,
    value: Float,
    valueText: String,
    description: String,
    onChange: (Float) -> Unit,
    onCommit: () -> Unit,
    middleLabel: String? = null,
    presets: List<Pair<Float, String>> = listOf(
        0f to "0%",
        0.5f to "50%",
        1f to "100%",
    ),
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = valueText,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Slider(
                value = value.coerceIn(0f, 1f),
                onValueChange = onChange,
                onValueChangeFinished = onCommit,
                modifier = Modifier.fillMaxWidth(),
            )
            if (middleLabel != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = startLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = middleLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = endLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.End,
                        modifier = Modifier.weight(1f),
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = startLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = endLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.End,
                    )
                }
            }
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (preset in presets) {
                    val active = ((value * 100).roundToInt() == (preset.first * 100).roundToInt())
                    FilterChip(
                        selected = active,
                        onClick = {
                            onChange(preset.first)
                            onCommit()
                        },
                        label = { Text(preset.second, style = MaterialTheme.typography.labelSmall) },
                    )
                }
            }
        }
    }
}

// =========================================================================
// Tab 2 — Languages (User-owned, Searchable)
// =========================================================================

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LanguageTab(
    allowed: List<String>,
    onSet: (List<String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    var search by rememberSaveable { mutableStateOf("") }
    val filteredOptions = remember(search) {
        val needle = search.trim().lowercase()
        if (needle.isEmpty()) {
            LanguageCatalog.options
        } else {
            LanguageCatalog.options.filter {
                it.name.lowercase().contains(needle) ||
                    it.native.lowercase().contains(needle) ||
                    it.code.lowercase().contains(needle)
            }
        }
    }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "language-header") {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "All languages",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = if (allowed.isEmpty()) {
                                    "Showing videos in every language"
                                } else {
                                    "Filtering search locale + audio/platform language: ${LanguagePolicy.summary(allowed)}"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = allowed.isEmpty(),
                            onCheckedChange = { all ->
                                onSet(if (all) emptyList() else listOf("en"))
                            },
                        )
                    }
                    if (allowed.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            for (code in allowed) {
                                FilterChip(
                                    selected = true,
                                    onClick = { onSet(LanguagePolicy.toggle(allowed, code)) },
                                    label = { Text("${LanguageCatalog.label(code)} ($code)") },
                                    trailingIcon = {
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = "Remove $code",
                                            modifier = Modifier.size(14.dp),
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        if (allowed.isNotEmpty()) {
            item(key = "lang-search") {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    placeholder = { Text("Search languages (e.g. Czech, English)…") },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = "Search languages",
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            items(filteredOptions, key = { "lang:${it.code}" }) { option ->
                val checked = option.code in allowed
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onSet(LanguagePolicy.toggle(allowed, option.code)) }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = { onSet(LanguagePolicy.toggle(allowed, option.code)) },
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(option.name, style = MaterialTheme.typography.bodyMedium)
                        if (option.native != option.name) {
                            Text(
                                "${option.native} · ${option.code}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

// =========================================================================
// Tab 3 — Sources (Weights + Honest Live Health/Deficits)
// =========================================================================

@Composable
private fun SourcesTab(
    weights: Map<String, Double>,
    telemetry: com.example.feeder.discovery.DiscoveryDiagnostics,
    deficits: Map<String, Int>,
    onCommit: (Map<String, Double>) -> Unit,
    onRefeed: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var local by remember(weights) { mutableStateOf(SourceWeightPolicy.sanitize(weights)) }
    val strict = SourceWeightPolicy.strictSource(local)
    val quotas = com.example.feeder.discovery.PoolQuotaPolicy.targets(
        com.example.feeder.discovery.SourceHealthPolicy.discoveryWeights(local, telemetry),
    )

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "sources-header") {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Sources & fixed quotas",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        StatusPill(
                            text = if (strict == null) "All on" else "Only ${sourceLabel(strict)}",
                            container = MaterialTheme.colorScheme.primaryContainer,
                            content = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                    Text(
                        text = "Fixed 50-slot pool: Reddit 15 · TikTok 11 · YouTube 10 · Instagram 9 · X 5. " +
                            "Mute a source to redistribute its " +
                            "slots proportionally. Shortfalls are reported honestly.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                local = SourceWeightPolicy.BALANCED
                                onCommit(local)
                            },
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) { Text("Enable all") }
                        Button(
                            onClick = onRefeed,
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        ) { Text("Refeed now") }
                    }

                }
            }
        }

        items(SourceWeightPolicy.SOURCES, key = { "source:$it" }) { source ->
            val enabled = (local[source] ?: 0.0) > 0.0
            val quota = quotas[source] ?: 0
            val platformDiag = telemetry.platforms[source]
            val deficit = deficits[source] ?: 0
            val isThrottled = platformDiag?.state == com.example.feeder.discovery.PlatformState.THROTTLED
            val lastErr = platformDiag?.lastError
            val healthText = when {
                !enabled -> "Muted"
                platformDiag == null -> "Query-only · quota $quota"
                isThrottled -> "Rate-limited (cooling down)"
                !lastErr.isNullOrBlank() -> "Error: ${lastErr.take(36)}"
                deficit > 0 -> "${platformDiag.current}/${platformDiag.quota} in pool ($deficit short)"
                platformDiag.quota > 0 -> "${platformDiag.current}/${platformDiag.quota} ready"
                else -> "Ready · quota $quota"
            }
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = sourceLabel(source),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = healthText,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isThrottled || !lastErr.isNullOrBlank()) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text(
                                text = if (enabled) "$quota slots" else "Off",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Switch(
                                checked = enabled,
                                onCheckedChange = { checked ->
                                    val updated = SourceWeightPolicy.sanitize(
                                        local + (source to if (checked) 1.0 else 0.0),
                                    )
                                    local = updated
                                    onCommit(updated)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

// =========================================================================
// Dialogs & Supporting Components
// =========================================================================

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditItemDialog(
    item: StoredMenuItem,
    existingItems: List<StoredMenuItem>,
    categories: List<String>,
    autocomplete: EntityAutocomplete?,
    onDismiss: () -> Unit,
    onSave: (topic: String, category: String, portion: Int, locked: Boolean, scopedThemes: List<ScopedTheme>, searchInSubreddits: Boolean) -> Boolean,
) {
    val isCreatorItem = item.kind != MenuItemKind.TOPIC && item.platform != null
    var topic by remember(item.id) { mutableStateOf(item.topic) }
    var category by remember(item.id) { mutableStateOf(item.category) }
    var categoryEdited by remember(item.id) { mutableStateOf(false) }
    var autocompleteSuppressed by remember(item.id) { mutableStateOf(true) }
    var suggestions by remember(item.id) { mutableStateOf(emptyList<EntitySuggestion>()) }
    var portion by remember(item.id) {
        mutableIntStateOf(item.portion.coerceIn(MenuPolicy.MIN_PORTION, MenuPolicy.MAX_PORTION))
    }
    var error by remember(item.id) { mutableStateOf<String?>(null) }
    var scopedThemes by remember(item.id) { mutableStateOf(item.scopedThemes) }
    var newThemeQuery by remember(item.id) { mutableStateOf("") }
    var newThemeOnly by remember(item.id) { mutableStateOf(false) }
    var searchInSubreddits by remember(item.id) { mutableStateOf(item.searchInSubreddits) }
    val isUserItem = item.source.equals("USER", ignoreCase = true)

    LaunchedEffect(topic, isCreatorItem, autocomplete, autocompleteSuppressed) {
        if (isCreatorItem || autocomplete == null || autocompleteSuppressed ||
            !TopicAutocompleteUi.shouldRequest(topic)
        ) {
            suggestions = emptyList()
            return@LaunchedEffect
        }
        delay(TopicAutocompleteUi.DEBOUNCE_MS)
        val query = topic.trim()
        suggestions = try {
            autocomplete.suggest(query, TopicAutocompleteUi.MAX_SUGGESTIONS)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
    }

    val catTooLong = category.length > MenuPolicy.MAX_CATEGORY_LENGTH

    fun submit() {
        if (isCreatorItem) {
            val platform = item.platform
            when (val v = MenuPolicy.validateCreator(platform, topic, existingItems, excludeId = item.id)) {
                is MenuPolicy.CreatorValidation.Invalid -> error = v.message
                is MenuPolicy.CreatorValidation.Valid -> {
                    if (!onSave(v.handle, category.trim(), portion, item.locked, scopedThemes, searchInSubreddits)) {
                        error = "Could not save changes"
                    }
                }
            }
            return
        }
        when (val v = MenuPolicy.validateNewTopic(topic, existingItems, excludeId = item.id)) {
            MenuPolicy.TopicValidation.Blank -> error = "Enter a topic name"
            MenuPolicy.TopicValidation.TooShort -> error = "Use at least two letters"
            MenuPolicy.TopicValidation.TooLong ->
                error = "Keep it under ${MenuPolicy.MAX_TOPIC_LENGTH} characters"
            MenuPolicy.TopicValidation.Duplicate -> error = "Another menu item already has that name"
            is MenuPolicy.TopicValidation.Valid -> {
                if (catTooLong) return
                if (!onSave(v.topic, category.trim(), portion, item.locked, scopedThemes, searchInSubreddits)) {
                    error = "Could not save changes"
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit menu item") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = topic,
                    onValueChange = {
                        topic = it
                        autocompleteSuppressed = false
                        if (error != null) error = null
                    },
                    label = {
                        Text(
                            when {
                                isCreatorItem && item.kind == MenuItemKind.SUBREDDIT -> "Subreddit tag (r/…)"
                                isCreatorItem -> "Creator tag (@handle)"
                                else -> "Topic"
                            },
                        )
                    },
                    singleLine = true,
                    isError = error != null || (!isCreatorItem && topic.length > MenuPolicy.MAX_TOPIC_LENGTH),
                    supportingText = {
                        Text(
                            error ?: if (isCreatorItem) {
                                if (item.kind == MenuItemKind.SUBREDDIT) "Subreddits only, not users"
                                else "Exact handle/tag, not nickname"
                            } else {
                                "${topic.length}/${MenuPolicy.MAX_TOPIC_LENGTH}"
                            },
                        )
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!isCreatorItem && suggestions.isNotEmpty()) {
                    TopicAutocompleteSuggestionList(
                        suggestions = suggestions,
                        onSelect = { suggestion ->
                            val selection = TopicAutocompleteUi.applySuggestion(
                                currentCategory = category,
                                categoryManuallyEdited = categoryEdited,
                                suggestion = suggestion,
                            )
                            topic = selection.topic
                            category = selection.category
                            autocompleteSuppressed = true
                            suggestions = emptyList()
                            error = null
                        },
                    )
                }
                if (isCreatorItem) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "Scoped themes",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "Only checked: hides everything else. Unchecked = Mostly (soft mix).",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        for (theme in scopedThemes) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = theme.query,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Checkbox(
                                    checked = theme.onlyThisTheme,
                                    onCheckedChange = { checked ->
                                        scopedThemes = scopedThemes.map {
                                            if (it.query.equals(theme.query, ignoreCase = true))
                                                it.copy(onlyThisTheme = checked) else it
                                        }
                                    },
                                )
                                Text("Only", style = MaterialTheme.typography.labelSmall)
                                IconButton(
                                    onClick = {
                                        scopedThemes = scopedThemes.filterNot {
                                            it.query.equals(theme.query, ignoreCase = true)
                                        }
                                    },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = "Remove theme",
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedTextField(
                                value = newThemeQuery,
                                onValueChange = { newThemeQuery = it },
                                placeholder = { Text("Add theme (e.g. Clash Royale)") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            Checkbox(
                                checked = newThemeOnly,
                                onCheckedChange = { newThemeOnly = it },
                            )
                            Text("Only", style = MaterialTheme.typography.labelSmall)
                            FilledTonalIconButton(
                                onClick = {
                                    if (newThemeQuery.trim().isNotEmpty()) {
                                        scopedThemes = MenuPolicy.sanitizeScopedThemes(
                                            scopedThemes + ScopedTheme(newThemeQuery, newThemeOnly),
                                        )
                                        newThemeQuery = ""
                                        newThemeOnly = false
                                    }
                                },
                                enabled = newThemeQuery.trim().isNotEmpty(),
                                modifier = Modifier.size(44.dp),
                            ) {
                                Icon(Icons.Default.Add, contentDescription = "Add theme")
                            }
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = category,
                        onValueChange = {
                            category = it
                            categoryEdited = true
                        },
                        label = { Text("Category (optional)") },
                        placeholder = { Text("e.g. Gaming, Food, Tech") },
                        singleLine = true,
                        isError = catTooLong,
                        supportingText = {
                            Text(
                                if (catTooLong) "Max ${MenuPolicy.MAX_CATEGORY_LENGTH} chars"
                                else "Blank = Uncategorized",
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (categories.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            for (name in categories.take(10)) {
                                FilterChip(
                                    selected = category.trim().equals(name, ignoreCase = true),
                                    onClick = {
                                        category = name
                                        categoryEdited = true
                                    },
                                    label = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(
                            checked = searchInSubreddits,
                            onCheckedChange = { searchInSubreddits = it },
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Search in subreddits",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = "Also searches this topic inside your added subreddits",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val pInfo = MenuPolicy.portionInfo(portion)
                    Text(
                        text = "Portion: ${pInfo.label} (${pInfo.durationLabel})",
                        style = MaterialTheme.typography.labelMedium,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        for (lvl in MenuPolicy.MIN_PORTION..MenuPolicy.MAX_PORTION) {
                            FilterChip(
                                selected = portion == lvl,
                                onClick = { portion = lvl },
                                label = { Text(MenuPolicy.portionInfo(lvl).label) },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { submit() },
                enabled = !catTooLong && topic.trim().isNotEmpty(),
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun TopicAutocompleteSuggestionList(
    suggestions: List<EntitySuggestion>,
    onSelect: (EntitySuggestion) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (suggestions.isEmpty()) return
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        ),
    ) {
        Column(modifier = Modifier.padding(vertical = 2.dp)) {
            suggestions.forEachIndexed { index, suggestion ->
                if (index > 0) {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 10.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelect(suggestion) }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = suggestion.name,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = TopicAutocompleteUi.suggestionMeta(suggestion),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CategoryHeader(
    category: MenuPolicy.CategoryGroup,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClickLabel = if (expanded) "Collapse category" else "Expand category", onClick = onToggle)
            .semantics {
                role = Role.Button
                stateDescription = if (expanded) "Expanded" else "Collapsed"
            }
            .padding(top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = category.name,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = if (category.isUncategorized) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.primary
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceVariant,
        ) {
            Text(
                text = category.items.size.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
        Icon(
            imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
            contentDescription = if (expanded) "Collapse" else "Expand",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun MoreHeader(
    count: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        onClick = onToggle,
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (expanded) "Show fewer items" else "Show $count more item${if (count == 1) "" else "s"}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Icon(
                imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                contentDescription = if (expanded) "Show fewer items" else "Show more items",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BlacklistCard(
    topics: List<String>,
    onRestore: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Blacklisted (${topics.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Hidden from menu and discovery",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    contentDescription = if (expanded) "Collapse blacklist" else "Show blacklist",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) {
                for (topic in topics) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = topic,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { onRestore(topic) }) {
                            Text("Restore")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyMenuState(modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "Your menu is empty",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Type a topic above to guide your feed immediately, or double-tap " +
                    "videos you enjoy to build your menu.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

private fun formatMenuTime(epochMs: Long): String = SimpleDateFormat(
    "MMM d, HH:mm",
    Locale.getDefault(),
).format(Date(epochMs))

private fun sourceLabel(source: String): String = when (source.uppercase()) {
    "YOUTUBE" -> "YouTube"
    "REDDIT" -> "Reddit"
    "X" -> "X"
    "INSTAGRAM" -> "Instagram"
    "TIKTOK" -> "TikTok"
    else -> source
}
