package com.example.feeder.menu

import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.feeder.repository.FeedRepository
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

private const val MENU_TAG = "FeederMenu"

/**
 * Phase 2.6 — User Menu UI (UI-only layer).
 *
 * The menu shows the model-generated items (auto topics learned from eats and
 * user-added items), grouped by model-assigned categories. Every control here
 * persists into [StoredUserProfile] so the future local LLM can consume it:
 *  - topic weight: per-item content frequency slider (0..1)
 *  - portion: 1..5, tap item to increase (maps to target video length)
 *  - comfortMix: Chef's Speciality (random) ↔ Comfort Food (preferred)
 *  - formatMix: Short Reels ↔ Long Documentaries
 *
 * Swipe right-to-left on the feed to slide this screen in.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MenuScreen(
    repository: FeedRepository,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var profile by remember { mutableStateOf<StoredUserProfile?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }

    // Serializes saves and always writes the newest state, so dragging a
    // slider or tapping quickly can never persist an older snapshot last.
    val latestProfile = remember { AtomicReference<StoredUserProfile?>(null) }
    val saveMutex = remember { Mutex() }

    LaunchedEffect(Unit) {
        val loaded = try {
            withContext(Dispatchers.IO) { repository.getUserProfile() }
        } catch (error: Exception) {
            Log.w(MENU_TAG, "Failed to load menu profile; starting empty", error)
            StoredUserProfile()
        }
        val safe = MenuPolicy.sanitizeProfile(loaded)
        profile = safe
        latestProfile.set(safe)
    }

    fun updateLocal(transform: (StoredUserProfile) -> StoredUserProfile) {
        val base = latestProfile.get() ?: profile ?: return
        val safe = MenuPolicy.sanitizeProfile(transform(base))
        profile = safe
        latestProfile.set(safe)
    }

    fun scheduleSave() {
        if (latestProfile.get() == null) return
        scope.launch {
            saveMutex.withLock {
                val snapshot = latestProfile.get() ?: return@withLock
                try {
                    repository.updateUserMenu(snapshot)
                } catch (error: Exception) {
                    Log.w(MENU_TAG, "Failed to save menu changes", error)
                }
            }
        }
    }

    fun applyAndSave(transform: (StoredUserProfile) -> StoredUserProfile) {
        updateLocal(transform)
        scheduleSave()
    }

    fun close() {
        // Flush the latest slider value in case a drag ended right as the
        // menu was dismissed.
        scheduleSave()
        onClose()
    }

    BackHandler { close() }

    Surface(
        modifier = modifier
            .fillMaxSize()
            // Become the hit target so touches on empty space can never fall
            // through to the video feed underneath.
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
                                text = "Your menu",
                                style = MaterialTheme.typography.titleLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (current == null) {
                                    "Loading…"
                                } else {
                                    val items = current.menuItems.size
                                    val itemLabel = if (items == 1) "item" else "items"
                                    "$items $itemLabel · ${current.totalEats} eats"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                    ),
                )
            },
            bottomBar = {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    tonalElevation = 3.dp,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                    ) {
                        Button(
                            onClick = { showAddDialog = true },
                            enabled = current != null,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 56.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = null,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Add your own item",
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }
                    }
                }
            },
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        ) { innerPadding ->
            if (current == null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    MenuList(
                        profile = current,
                        onComfortMixChange = { value ->
                            updateLocal { MenuPolicy.setComfortMix(it, value.toDouble()) }
                        },
                        onComfortMixCommit = { scheduleSave() },
                        onFormatMixChange = { value ->
                            updateLocal { MenuPolicy.setFormatMix(it, value.toDouble()) }
                        },
                        onFormatMixCommit = { scheduleSave() },
                        onIncreasePortion = { item ->
                            applyAndSave { MenuPolicy.incrementPortion(it, item.id) }
                        },
                        onWeightChange = { item, value ->
                            updateLocal { MenuPolicy.setWeight(it, item.id, value.toDouble()) }
                        },
                        onWeightCommit = { scheduleSave() },
                        onRemove = { item ->
                            val base = latestProfile.get()
                            val index = base?.menuItems?.indexOfFirst { it.id == item.id } ?: -1
                            applyAndSave { MenuPolicy.removeMenuItem(it, item.id) }
                            if (index >= 0) {
                                scope.launch {
                                    snackbarHostState.currentSnackbarData?.dismiss()
                                    val shortName = if (item.topic.length > 40) {
                                        item.topic.take(40) + "…"
                                    } else {
                                        item.topic
                                    }
                                    val result = snackbarHostState.showSnackbar(
                                        message = "Removed \"$shortName\"",
                                        actionLabel = "Undo",
                                        duration = SnackbarDuration.Short,
                                    )
                                    if (result == SnackbarResult.ActionPerformed) {
                                        applyAndSave {
                                            MenuPolicy.restoreMenuItem(it, item, index)
                                        }
                                    }
                                }
                            }
                        },
                        modifier = Modifier
                            .widthIn(max = 840.dp)
                            .fillMaxWidth()
                            .fillMaxHeight(),
                    )
                }
            }
        }
    }

    if (showAddDialog && profile != null) {
        AddItemDialog(
            existingItems = profile?.menuItems.orEmpty(),
            onDismiss = { showAddDialog = false },
            onAdd = { rawTopic ->
                val base = latestProfile.get()
                val updated = base?.let { MenuPolicy.addUserMenuItem(it, rawTopic) }
                if (updated == null) {
                    false
                } else {
                    val addedTopic = updated.menuItems.lastOrNull()?.topic ?: rawTopic
                    val safe = MenuPolicy.sanitizeProfile(updated)
                    profile = safe
                    latestProfile.set(safe)
                    scheduleSave()
                    showAddDialog = false
                    scope.launch {
                        snackbarHostState.currentSnackbarData?.dismiss()
                        val shortName = if (addedTopic.length > 40) {
                            addedTopic.take(40) + "…"
                        } else {
                            addedTopic
                        }
                        snackbarHostState.showSnackbar("Added \"$shortName\"")
                    }
                    true
                }
            },
        )
    }
}

@Composable
private fun MenuList(
    profile: StoredUserProfile,
    onComfortMixChange: (Float) -> Unit,
    onComfortMixCommit: () -> Unit,
    onFormatMixChange: (Float) -> Unit,
    onFormatMixCommit: () -> Unit,
    onIncreasePortion: (StoredMenuItem) -> Unit,
    onWeightChange: (StoredMenuItem, Float) -> Unit,
    onWeightCommit: () -> Unit,
    onRemove: (StoredMenuItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val categories = remember(profile.menuItems) {
        MenuPolicy.groupByCategory(profile.menuItems)
    }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "taste-controls") {
            TasteControlsCard(
                profile = profile,
                onComfortMixChange = onComfortMixChange,
                onComfortMixCommit = onComfortMixCommit,
                onFormatMixChange = onFormatMixChange,
                onFormatMixCommit = onFormatMixCommit,
            )
        }

        if (profile.menuItems.isEmpty()) {
            item(key = "empty-menu") {
                EmptyMenuState()
            }
        } else {
            categories.forEach { category ->
                item(key = "category:${category.name}") {
                    CategoryHeader(category = category)
                }
                items(
                    items = category.items,
                    key = { item -> "item:${item.id}" },
                ) { item ->
                    MenuItemCard(
                        item = item,
                        onIncreasePortion = { onIncreasePortion(item) },
                        onWeightChange = { value -> onWeightChange(item, value) },
                        onWeightCommit = onWeightCommit,
                        onRemove = { onRemove(item) },
                    )
                }
            }
        }

        item(key = "bottom-spacer") {
            Spacer(modifier = Modifier.size(4.dp))
        }
    }
}

@Composable
private fun TasteControlsCard(
    profile: StoredUserProfile,
    onComfortMixChange: (Float) -> Unit,
    onComfortMixCommit: () -> Unit,
    onFormatMixChange: (Float) -> Unit,
    onFormatMixCommit: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "Taste controls",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Guide what the on-device model serves next. It learns only " +
                    "from explicit eats — never watch time.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.size(2.dp))
            DialSlider(
                title = "Comfort food ↔ Chef's speciality",
                startLabel = "Chef's speciality",
                endLabel = "Comfort food",
                valueText = "${(profile.comfortMix * 100).roundToInt()}% comfort",
                description = MenuPolicy.comfortMixLabel(profile.comfortMix),
                value = profile.comfortMix.toFloat().coerceIn(0f, 1f),
                onValueChange = onComfortMixChange,
                onValueChangeFinished = onComfortMixCommit,
            )
            HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
            DialSlider(
                title = "Format",
                startLabel = "Short reels",
                endLabel = "Long documentaries",
                valueText = "${(profile.formatMix * 100).roundToInt()}% long-form",
                description = MenuPolicy.formatMixLabel(profile.formatMix),
                value = profile.formatMix.toFloat().coerceIn(0f, 1f),
                onValueChange = onFormatMixChange,
                onValueChangeFinished = onFormatMixCommit,
            )
        }
    }
}

@Composable
private fun DialSlider(
    title: String,
    startLabel: String,
    endLabel: String,
    valueText: String,
    description: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Slider(
            value = value.coerceIn(0f, 1f),
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = startLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = endLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.End,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CategoryHeader(
    category: MenuPolicy.CategoryGroup,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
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
            maxLines = 2,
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
    }
}

@Composable
private fun MenuItemCard(
    item: StoredMenuItem,
    onIncreasePortion: () -> Unit,
    onWeightChange: (Float) -> Unit,
    onWeightCommit: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val portion = MenuPolicy.portionInfo(item.portion)
    val weight = if (item.weight.isFinite()) {
        item.weight.toFloat().coerceIn(0f, 1f)
    } else {
        0f
    }
    val isUserItem = item.source.equals("USER", ignoreCase = true)

    Card(
        onClick = onIncreasePortion,
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = item.topic,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    SourceBadge(isUser = isUserItem)
                }
                IconButton(
                    onClick = onRemove,
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = "Remove ${item.topic}",
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Portion",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "${portion.label} · ${portion.durationLabel}",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                PortionDots(level = portion.level)
            }
            Text(
                text = "Tap item to increase portion",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Frequency",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${(weight * 100).roundToInt()}%",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                )
            }
            Slider(
                value = weight,
                onValueChange = onWeightChange,
                onValueChangeFinished = onWeightCommit,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun PortionDots(level: Int) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (step in MenuPolicy.MIN_PORTION..MenuPolicy.MAX_PORTION) {
            val active = step <= level
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(
                        if (active) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        },
                    ),
            )
        }
    }
}

@Composable
private fun SourceBadge(isUser: Boolean) {
    val container = if (isUser) {
        MaterialTheme.colorScheme.tertiaryContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val content = if (isUser) {
        MaterialTheme.colorScheme.onTertiaryContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = container,
    ) {
        Text(
            text = if (isUser) "USER" else "AUTO",
            style = MaterialTheme.typography.labelSmall,
            color = content,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun EmptyMenuState(modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "🍽️",
                style = MaterialTheme.typography.displaySmall,
            )
            Text(
                text = "Your menu is empty",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Double-tap videos you like to eat them. Topics you eat most " +
                    "will appear here automatically, sorted into categories by the model.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun AddItemDialog(
    existingItems: List<StoredMenuItem>,
    onDismiss: () -> Unit,
    onAdd: (String) -> Boolean,
) {
    var topic by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    val liveTooLong = topic.length > MenuPolicy.MAX_TOPIC_LENGTH
    val supportingText = when {
        error != null -> error.orEmpty()
        liveTooLong -> "Keep it under ${MenuPolicy.MAX_TOPIC_LENGTH} characters"
        else -> "${topic.length}/${MenuPolicy.MAX_TOPIC_LENGTH}"
    }

    fun submit() {
        when (val result = MenuPolicy.validateNewTopic(topic, existingItems)) {
            is MenuPolicy.TopicValidation.Valid -> {
                if (!onAdd(result.topic)) {
                    error = "That item is already on your menu"
                }
            }
            MenuPolicy.TopicValidation.Blank -> error = "Enter a topic name"
            MenuPolicy.TopicValidation.TooLong ->
                error = "Keep it under ${MenuPolicy.MAX_TOPIC_LENGTH} characters"
            MenuPolicy.TopicValidation.Duplicate -> error = "That item is already on your menu"
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add your own item") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = topic,
                    onValueChange = { value ->
                        topic = value
                        if (error != null) error = null
                    },
                    label = { Text("Topic") },
                    placeholder = { Text("e.g. Vulkan graphics, baobab gardening") },
                    singleLine = true,
                    isError = error != null || liveTooLong,
                    supportingText = { Text(supportingText) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "Your item starts under Uncategorized until the model sorts " +
                        "it into a category.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { submit() }) {
                Text("Add")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
