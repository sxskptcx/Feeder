package com.example.feeder.settings

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.feeder.ai.FacetKind
import com.example.feeder.ai.FacetState
import com.example.feeder.ai.ProfileViewerPolicy
import com.example.feeder.ai.SuppressedFacet
import com.example.feeder.ai.UserFacet
import com.example.feeder.ai.UserImage
import com.example.feeder.ai.UserImagePolicy
import com.example.feeder.repository.FeedRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private const val VIEWER_TAG = "FeederProfileViewer"

/**
 * Phase 2.9d - the taste-profile viewer.
 *
 * Transparent read of user_image.json: the summary, every facet with its
 * weight and evidence, signatures, format/length/language distributions and
 * the hidden-topic veto list. The user can rename, hide ("not interested") or
 * delete a topic and undo any edit - each applied edit stores one bounded
 * revision. Only explicit actions change the profile; nothing here reads
 * watchtime.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileViewer(
    repository: FeedRepository,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var image by remember { mutableStateOf<UserImage?>(null) }
    var revisionCount by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var kindFilter by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<UserFacet?>(null) }
    var deleteTarget by remember { mutableStateOf<UserFacet?>(null) }
    var busy by remember { mutableStateOf(false) }

    suspend fun refresh() {
        image = withContext(Dispatchers.IO) {
            try {
                repository.getUserImage()
            } catch (error: Exception) {
                Log.w(VIEWER_TAG, "Could not read the taste profile", error)
                UserImage()
            }
        }
        revisionCount = withContext(Dispatchers.IO) {
            try {
                repository.getProfileRevisionCount()
            } catch (error: Exception) {
                Log.w(VIEWER_TAG, "Could not read the revision log", error)
                0
            }
        }
    }

    LaunchedEffect(Unit) { refresh() }

    fun notify(message: String) {
        scope.launch { snackbarHostState.showSnackbar(message) }
    }

    fun run(
        success: String? = null,
        action: suspend () -> ProfileViewerPolicy.EditResult,
    ) {
        if (busy) return
        scope.launch {
            busy = true
            try {
                when (val result = withContext(Dispatchers.IO) { action() }) {
                    is ProfileViewerPolicy.EditResult.Applied -> {
                        image = result.image
                        revisionCount = withContext(Dispatchers.IO) {
                            repository.getProfileRevisionCount()
                        }
                        if (success != null) notify(success)
                    }

                    is ProfileViewerPolicy.EditResult.Rejected -> notify(result.reason)
                }
            } catch (error: Exception) {
                Log.w(VIEWER_TAG, "Profile edit failed", error)
                notify("Could not update your profile")
            } finally {
                busy = false
            }
        }
    }

    fun undo() {
        if (busy) return
        scope.launch {
            busy = true
            try {
                val restored = withContext(Dispatchers.IO) {
                    repository.undoLastUserImageRevision()
                }
                if (restored == null) {
                    notify("Nothing to undo")
                } else {
                    image = restored
                    revisionCount = withContext(Dispatchers.IO) {
                        repository.getProfileRevisionCount()
                    }
                    notify("Last change undone")
                }
            } catch (error: Exception) {
                Log.w(VIEWER_TAG, "Undo failed", error)
                notify("Could not undo")
            } finally {
                busy = false
            }
        }
    }

    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text("Taste profile", style = MaterialTheme.typography.titleLarge)
                            Text(
                                "Learned from your eats, never from watch time",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onClose) {
                            Icon(Icons.Default.Close, contentDescription = "Close profile")
                        }
                    },
                    actions = {
                        TextButton(onClick = { undo() }, enabled = !busy && revisionCount > 0) {
                            Text(if (revisionCount > 0) "Undo ($revisionCount)" else "Undo")
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                    ),
                )
            },
        ) { padding ->
            val current = image
            if (current == null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding),
                    contentAlignment = Alignment.Center,
                ) { CircularProgressIndicator() }
            } else {
                ProfileContent(
                    image = current,
                    query = query,
                    kindFilter = kindFilter,
                    busy = busy,
                    onQueryChange = { query = it },
                    onKindChange = { kindFilter = it },
                    onRename = { renameTarget = it },
                    onHide = { facet, reason ->
                        run(
                            success = if (reason == ProfileViewerPolicy.REASON_NOT_INTERESTED) {
                                "Noted - \"${facet.label}\" won't be suggested again"
                            } else {
                                "Hidden \"${facet.label}\""
                            },
                        ) { repository.hideUserFacet(facet.id, reason) }
                    },
                    onDelete = { deleteTarget = it },
                    onRestore = { entry ->
                        run(success = "Restored \"${entry.label}\"") {
                            repository.restoreUserFacet(
                                entry.facetId.ifBlank { entry.label },
                            )
                        }
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .navigationBarsPadding(),
                )
                if (busy) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = padding.calculateTopPadding()),
                    )
                }
            }
        }
    }

    renameTarget?.let { facet ->
        val current = image
        if (current != null) {
            RenameFacetDialog(
                image = current,
                facet = facet,
                onDismiss = { renameTarget = null },
                onConfirm = { newLabel ->
                    renameTarget = null
                    run(success = "Renamed to \"$newLabel\"") {
                        repository.renameUserFacet(facet.id, newLabel)
                    }
                },
            )
        }
    }

    deleteTarget?.let { facet ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete \"${facet.label}\"?") },
            text = {
                Text(
                    "This removes the topic and its patterns now. It can be learned " +
                        "again from a future eat - use Hide to keep it away instead. " +
                        "You can undo this from the profile.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteTarget = null
                        run(success = "Deleted \"${facet.label}\"") {
                            repository.deleteUserFacet(facet.id)
                        }
                    },
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun ProfileContent(
    image: UserImage,
    query: String,
    kindFilter: String,
    busy: Boolean,
    onQueryChange: (String) -> Unit,
    onKindChange: (String) -> Unit,
    onRename: (UserFacet) -> Unit,
    onHide: (UserFacet, String) -> Unit,
    onDelete: (UserFacet) -> Unit,
    onRestore: (SuppressedFacet) -> Unit,
    modifier: Modifier = Modifier,
) {
    val rows = ProfileViewerPolicy.sortedFacets(image, query, kindFilter)
    val kinds = ProfileViewerPolicy.kindCounts(image)
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "summary") { ProfileSummaryCard(image) }
        item(key = "search") {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                label = { Text("Search topics") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (kinds.isNotEmpty()) {
            item(key = "kinds") {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item(key = "kind:all") {
                        FilterChip(
                            selected = kindFilter.isEmpty(),
                            onClick = { onKindChange("") },
                            label = { Text("All ${image.facets.size}") },
                        )
                    }
                    items(kinds, key = { "kind:${it.first}" }) { (kind, count) ->
                        FilterChip(
                            selected = kindFilter == kind,
                            onClick = {
                                onKindChange(if (kindFilter == kind) "" else kind)
                            },
                            label = {
                                Text("${ProfileViewerPolicy.kindLabel(kind)} $count")
                            },
                        )
                    }
                }
            }
        }
        if (rows.isEmpty()) {
            item(key = "empty") {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("No topics match", style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (image.facets.isEmpty()) {
                                "Eat a few videos and this profile builds itself."
                            } else {
                                "Try another search or filter."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        items(rows, key = { "facet:${it.id}" }) { facet ->
            FacetCard(
                facet = facet,
                busy = busy,
                onRename = { onRename(facet) },
                onHide = { onHide(facet, ProfileViewerPolicy.REASON_HIDDEN) },
                onNotInterested = {
                    onHide(facet, ProfileViewerPolicy.REASON_NOT_INTERESTED)
                },
                onDelete = { onDelete(facet) },
            )
        }
        if (image.suppressed.isNotEmpty()) {
            item(key = "hidden-header") {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                    Text(
                        "Hidden topics",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "These are vetoed: eats will not bring them back until you restore them.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(image.suppressed) { entry ->
                SuppressedRow(
                    entry = entry,
                    busy = busy,
                    onRestore = { onRestore(entry) },
                )
            }
        }
        item(key = "signals") { SignalsCard(image) }
        item(key = "bottom-spacer") { Spacer(Modifier.height(8.dp)) }
    }
}

@Composable
private fun ProfileSummaryCard(image: UserImage, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                image.summary.ifBlank { "No taste profile yet - eat videos to build one." },
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(2.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                SummaryStat("${image.facets.size}", "topics")
                SummaryStat("${image.signatures.size}", "patterns")
                SummaryStat("${image.builtFrom.eats}", "eats")
                SummaryStat("${image.suppressed.size}", "hidden")
            }
            Text(
                "Updated ${formatTimestamp(image.updatedAt)} · generation ${image.generation}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SummaryStat(value: String, label: String) {
    Column {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun FacetCard(
    facet: UserFacet,
    busy: Boolean,
    onRename: () -> Unit,
    onHide: () -> Unit,
    onNotInterested: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val weight = if (facet.weight.isFinite()) facet.weight.coerceIn(0.0, 1.0) else 0.0
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.Top) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        facet.label,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (facet.aliases.isNotEmpty()) {
                        Text(
                            "also: ${facet.aliases.joinToString()}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                KindBadge(facet.kind)
            }
            WeightBar(fraction = weight.toFloat())
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "${facet.eats} eat${if (facet.eats == 1) "" else "s"} · " +
                        "${(weight * 100).roundToInt()}% strength",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    when (facet.state) {
                        FacetState.DORMANT -> "dormant · ${formatTimestamp(facet.lastSeen)}"
                        FacetState.MERGED -> "merged"
                        else -> formatTimestamp(facet.lastSeen)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onRename, enabled = !busy) { Text("Rename") }
                TextButton(onClick = onHide, enabled = !busy) { Text("Hide") }
                TextButton(onClick = onNotInterested, enabled = !busy) {
                    Text("Not for me")
                }
                TextButton(onClick = onDelete, enabled = !busy) {
                    Text(
                        "Delete",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

@Composable
private fun SuppressedRow(
    entry: SuppressedFacet,
    busy: Boolean,
    onRestore: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    entry.label.ifBlank { entry.facetId },
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    buildString {
                        append(entry.reason.replace('_', ' ').ifBlank { "hidden" })
                        if (entry.until > 0) append(" · until ${formatTimestamp(entry.until)}")
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onRestore, enabled = !busy) { Text("Restore") }
        }
    }
}

@Composable
private fun SignalsCard(image: UserImage, modifier: Modifier = Modifier) {
    val signatures = ProfileViewerPolicy.topSignatures(image)
    val formats = image.formats.entries.sortedByDescending { it.value }.take(4)
    val hasBody = signatures.isNotEmpty() || formats.isNotEmpty() ||
        image.length.total > 0 || image.languages.isNotEmpty()
    if (!hasBody) return
    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                "Patterns the profile noticed",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            for ((label, signature) in signatures) {
                Text(
                    "• $label · ${signature.eats} eat${if (signature.eats == 1) "" else "s"}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (formats.isNotEmpty()) {
                Text(
                    "Formats: " + formats.joinToString { (key, value) ->
                        "${key.replace('_', ' ')} ${(value * 100).roundToInt()}%"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (image.length.total > 0) {
                Text(
                    "Typical length: ${formatDuration(image.length.averageSec)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (image.languages.isNotEmpty()) {
                Text(
                    "Languages: ${image.languages.keys.take(4).joinToString()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun KindBadge(kind: String) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Text(
            ProfileViewerPolicy.kindLabel(kind),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun WeightBar(fraction: Float, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(fraction.coerceIn(0f, 1f))
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.primary),
        )
    }
}

@Composable
private fun RenameFacetDialog(
    image: UserImage,
    facet: UserFacet,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember(facet.id) { mutableStateOf(facet.label) }
    val error = if (text == facet.label) {
        null
    } else {
        ProfileViewerPolicy.validateRename(image, facet.id, text)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename topic") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Name") },
                    singleLine = true,
                    isError = error != null,
                    supportingText = {
                        Text(error ?: "${text.length}/${UserImagePolicy.MAX_LABEL_CHARS}")
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "The old name stays as an alias, so future eats still match this topic.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(text.trim()) },
                enabled = error == null && text != facet.label,
            ) { Text("Rename") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

private fun formatTimestamp(epochMs: Long): String {
    if (epochMs <= 0) return "never"
    return try {
        SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(epochMs))
    } catch (_: Exception) {
        "unknown"
    }
}

private fun formatDuration(seconds: Double): String {
    val safe = if (seconds.isFinite()) seconds.coerceIn(0.0, 86_400.0) else 0.0
    val total = safe.roundToInt()
    return when {
        total < 60 -> "$total s"
        total < 3600 -> "${total / 60} min"
        else -> "${total / 3600}h ${(total % 3600) / 60}m"
    }
}
