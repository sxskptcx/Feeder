package com.example.feeder.menu

import android.util.Log
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.feeder.FeederApplication
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredUserProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val AUTO_ORGANIZE_TAG = "FeederAutoOrganize"

/**
 * Compact deterministic Auto-organize card shared by the Menu (Items tab) and
 * Settings. All proposal/apply/undo work runs on Dispatchers.IO inside
 * [AutoCookService]; this composable only renders [AutoOrganizeUiState].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AutoOrganizeCard(
    autoCook: AutoCookService?,
    eatEventsReader: suspend () -> List<StoredEatEvent>,
    onBeforeAction: suspend () -> Unit = {},
    onMenuChanged: (StoredUserProfile) -> Unit = {},
    compact: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val app = LocalContext.current.applicationContext as? FeederApplication
    val scope = rememberCoroutineScope()
    var uiState by remember { mutableStateOf(AutoOrganizeUiState()) }

    suspend fun loadStatus(): AutoOrganizeStatus {
        if (autoCook == null) {
            return AutoOrganizeStateReducer.buildStatus(
                events = emptyList(),
                cursor = null,
                log = MenuChangeLog(),
                pendingProposal = null,
                graphReady = false,
            )
        }
        return try {
            withContext(Dispatchers.IO) {
                val events = try {
                    eatEventsReader()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    emptyList()
                }
                val cursor = autoCook.committedCursor()
                val log = autoCook.menuChangeLog()
                val pending = autoCook.pendingProposal()
                val graphReady = try {
                    app?.entityGraph?.existingOrNull()?.core?.hasEntities() == true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                AutoOrganizeStateReducer.buildStatus(
                    events = events,
                    cursor = cursor,
                    log = log,
                    pendingProposal = pending,
                    graphReady = graphReady,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(AUTO_ORGANIZE_TAG, "Unable to read auto-organize status", error)
            AutoOrganizeStateReducer.buildStatus(
                events = emptyList(),
                cursor = null,
                log = MenuChangeLog(),
                pendingProposal = null,
                graphReady = false,
            )
        }
    }

    suspend fun refreshStatus() {
        val fresh = loadStatus()
        uiState = AutoOrganizeStateReducer.withStatus(uiState, fresh)
    }

    fun openPendingPreview() {
        val pending = uiState.status.pendingProposal ?: return
        uiState = AutoOrganizeStateReducer.onPendingLoaded(
            state = uiState,
            proposal = pending,
            graphReady = uiState.status.graphReady,
        )
    }

    fun runPreview() {
        if (uiState.busy) return
        val service = autoCook ?: run {
            uiState = AutoOrganizeStateReducer.onPreviewError(uiState)
            return
        }
        scope.launch {
            uiState = AutoOrganizeStateReducer.previewStarted(uiState)
            try {
                onBeforeAction()
                val outcome = service.proposeDetailed(manual = true)
                uiState = AutoOrganizeStateReducer.onPreviewOutcome(uiState, outcome)
                refreshStatus()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(AUTO_ORGANIZE_TAG, "Preview failed", error)
                uiState = AutoOrganizeStateReducer.onPreviewError(uiState)
                refreshStatus()
            }
        }
    }

    fun cancelReview() {
        if (uiState.busy) return
        val service = autoCook
        scope.launch {
            uiState = AutoOrganizeStateReducer.onCancelReview(uiState)
            if (service != null) {
                try {
                    withContext(Dispatchers.IO) { service.discardPendingProposal() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w(AUTO_ORGANIZE_TAG, "Discard preview failed", error)
                }
            }
            refreshStatus()
        }
    }

    fun discardPending() {
        if (uiState.busy) return
        val service = autoCook ?: return
        scope.launch {
            try {
                withContext(Dispatchers.IO) { service.discardPendingProposal() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(AUTO_ORGANIZE_TAG, "Discard saved preview failed", error)
            }
            refreshStatus()
        }
    }

    fun applyCurrent() {
        val proposal = uiState.proposal ?: return
        val service = autoCook ?: return
        if (uiState.busy) return
        scope.launch {
            uiState = AutoOrganizeStateReducer.applyStarted(uiState)
            try {
                val review = CookReviewSelectionPolicy.reviewFor(
                    proposal,
                    uiState.selection,
                )
                val result = service.applyProposal(proposal, review)
                uiState = AutoOrganizeStateReducer.onApplyResult(uiState, result)
                if (result.applied) {
                    result.menu?.let(onMenuChanged)
                }
                refreshStatus()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(AUTO_ORGANIZE_TAG, "Apply failed", error)
                uiState = AutoOrganizeStateReducer.onApplyError(uiState)
                refreshStatus()
            }
        }
    }

    /** Explicit "Skip selected / mark reviewed" — never implicit (Bug 1). */
    fun skipSelected() {
        val proposal = uiState.proposal ?: return
        val service = autoCook ?: return
        if (uiState.busy) return
        val selectedTopics = uiState.selection
            .map { key -> LabelPolicy.canonicalLabel(key.substringBefore("|")) }
            .toSet()
        if (selectedTopics.isEmpty()) return
        scope.launch {
            uiState = AutoOrganizeStateReducer.applyStarted(uiState)
            try {
                val result = service.markSelectedReviewed(proposal, selectedTopics)
                if (result.applied) {
                    uiState = AutoOrganizeStateReducer.onCancelReview(uiState).copy(
                        message = result.message,
                    )
                } else {
                    uiState = AutoOrganizeStateReducer.onApplyResult(uiState, result)
                }
                refreshStatus()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(AUTO_ORGANIZE_TAG, "Mark reviewed failed", error)
                uiState = AutoOrganizeStateReducer.onApplyError(uiState)
                refreshStatus()
            }
        }
    }

    /** "Re-scan all eats": flags-only reset, menu/history untouched (Bug 1). */
    fun rescanAllEats() {
        val service = autoCook ?: return
        if (uiState.busy) return
        scope.launch {
            uiState = uiState.copy(busy = true, error = false)
            try {
                withContext(Dispatchers.IO) { service.rescanAllEats() }
                val pending = service.pendingEatCount()
                uiState = AutoOrganizeStateReducer.onRescanDone(uiState, pending)
                refreshStatus()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(AUTO_ORGANIZE_TAG, "Re-scan failed", error)
                uiState = uiState.copy(
                    busy = false,
                    message = "Re-scan failed — try again",
                    error = true,
                )
            }
        }
    }

    fun runUndo() {
        val service = autoCook ?: return
        if (uiState.busy || !uiState.status.canUndo) return
        scope.launch {
            uiState = AutoOrganizeStateReducer.undoStarted(uiState)
            try {
                val result = service.undoLastApply()
                val log = service.menuChangeLog()
                uiState = AutoOrganizeStateReducer.onUndoResult(uiState, result, log)
                if (result.undone) {
                    result.menu?.let(onMenuChanged)
                }
                refreshStatus()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(AUTO_ORGANIZE_TAG, "Undo failed", error)
                uiState = AutoOrganizeStateReducer.onUndoError(uiState)
                refreshStatus()
            }
        }
    }

    LaunchedEffect(autoCook) {
        refreshStatus()
    }

    val status = uiState.status
    val lastOrganized = remember(status.lastOrganizedAt) {
        formatOrganizedTime(status.lastOrganizedAt)
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = AutoOrganizeLabels.TITLE,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = AutoOrganizeFormat.modeLabel(status.graphReady),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = AutoOrganizeLabels.MODE_ON_DEVICE,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = AutoOrganizeLabels.AUTO_RUN_HINT,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                AutoOrganizePill(
                    text = if (status.graphReady) {
                        AutoOrganizeLabels.MODE_GRAPH
                    } else {
                        AutoOrganizeLabels.MODE_FALLBACK
                    },
                    container = if (status.graphReady) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    },
                    content = if (status.graphReady) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    },
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Unprocessed eats",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "${status.unprocessedEats} eat(s)",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Last organized",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = lastOrganized,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            AutoOrganizeFormat.fallbackNotice(status.graphReady)?.let { notice ->
                Text(
                    text = notice,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (status.hasPending && uiState.phase == AutoOrganizePhase.IDLE) {
                Text(
                    text = AutoOrganizeLabels.PENDING_WAITING,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium,
                )
            }

            if (uiState.message.isNotBlank() && !uiState.showReview) {
                Text(
                    text = uiState.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (uiState.error) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (uiState.busy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (status.hasPending && uiState.phase == AutoOrganizePhase.IDLE) {
                    Button(
                        onClick = { openPendingPreview() },
                        enabled = !uiState.busy,
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text(AutoOrganizeLabels.ACTION_REVIEW)
                    }
                    OutlinedButton(
                        onClick = { discardPending() },
                        enabled = !uiState.busy,
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text(AutoOrganizeLabels.ACTION_DISCARD)
                    }
                } else {
                    Button(
                        onClick = { runPreview() },
                        enabled = !uiState.busy && autoCook != null,
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text(AutoOrganizeLabels.ACTION_ORGANIZE)
                    }
                }
                if (autoCook != null) {
                    OutlinedButton(
                        onClick = { rescanAllEats() },
                        enabled = !uiState.busy,
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text(AutoOrganizeLabels.ACTION_RESCAN)
                    }
                }
                if (status.canUndo) {
                    OutlinedButton(
                        onClick = { runUndo() },
                        enabled = !uiState.busy,
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text(AutoOrganizeLabels.ACTION_UNDO)
                    }
                }
            }

            if (status.recentChanges.isNotEmpty()) {
                HorizontalDivider()
                Text(
                    text = "Recent changes",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                val shown = status.recentChanges.take(if (compact) 1 else 2)
                for (change in shown) {
                    val firstLine = change.summary.firstOrNull() ?: "Menu updated"
                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            text = if (change.undone) "$firstLine · undone" else firstLine,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (change.summary.size > 1) {
                            Text(
                                text = "+${change.summary.size - 1} more change(s)",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }

    if (uiState.showReview) {
        val proposal = uiState.proposal ?: return@AutoOrganizeCard
        AutoOrganizeReviewDialog(
            proposal = proposal,
            busy = uiState.busy,
            message = uiState.message,
            isError = uiState.error,
            selection = uiState.selection,
            onSelectionChange = { next ->
                uiState = AutoOrganizeStateReducer.onSelectionChange(uiState, next)
            },
            onApply = { applyCurrent() },
            onSkipSelected = { skipSelected() },
            onCancel = { cancelReview() },
        )
    }
}

@Composable
private fun AutoOrganizePill(
    text: String,
    container: androidx.compose.ui.graphics.Color,
    content: androidx.compose.ui.graphics.Color,
) {
    Surface(shape = RoundedCornerShape(6.dp), color = container) {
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

@Composable
private fun AutoOrganizeReviewDialog(
    proposal: CookProposal,
    busy: Boolean,
    message: String,
    isError: Boolean,
    selection: Set<String>,
    onSelectionChange: (Set<String>) -> Unit,
    onApply: () -> Unit,
    onSkipSelected: () -> Unit,
    onCancel: () -> Unit,
) {
    val suggested = CookReviewSelectionPolicy.suggestedOps(proposal)
    val fromOneVideo = CookReviewSelectionPolicy.fromOneVideoOps(proposal)
    val staleOps = proposal.ops.filter { it.type == CookOpType.REMOVE_STALE }
    AlertDialog(
        onDismissRequest = { if (!busy) onCancel() },
        title = { Text(AutoOrganizeLabels.REVIEW_TITLE) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (proposal.ops.isEmpty()) {
                    Text(
                        text = AutoOrganizeLabels.NO_CLEAR_THEMES,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "${suggested.size + fromOneVideo.size} suggestion(s)" +
                                if (staleOps.isNotEmpty()) " · ${staleOps.size} stale row(s)" else "",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = {
                                onSelectionChange(CookReviewSelectionPolicy.selectAll(proposal))
                            },
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 6.dp),
                        ) {
                            Text(AutoOrganizeLabels.ACTION_SELECT_ALL, maxLines = 1)
                        }
                        TextButton(
                            onClick = { onSelectionChange(CookReviewSelectionPolicy.selectNone()) },
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 6.dp),
                        ) {
                            Text(AutoOrganizeLabels.ACTION_SELECT_NONE, maxLines = 1)
                        }
                    }
                    if (suggested.isNotEmpty()) {
                        Text(
                            text = AutoOrganizeLabels.GROUP_SUGGESTED,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        for (op in suggested) {
                            ReviewOpRow(
                                op = op,
                                proposal = proposal,
                                checked = CookReviewSelectionPolicy.keyOf(op) in selection,
                                enabled = !busy,
                                onCheckedChange = {
                                    onSelectionChange(
                                        CookReviewSelectionPolicy.toggle(selection, op),
                                    )
                                },
                            )
                        }
                    }
                    if (fromOneVideo.isNotEmpty()) {
                        Text(
                            text = AutoOrganizeLabels.GROUP_FROM_ONE,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                        for (op in fromOneVideo) {
                            ReviewOpRow(
                                op = op,
                                proposal = proposal,
                                checked = CookReviewSelectionPolicy.keyOf(op) in selection,
                                enabled = !busy,
                                onCheckedChange = {
                                    onSelectionChange(
                                        CookReviewSelectionPolicy.toggle(selection, op),
                                    )
                                },
                            )
                        }
                    }
                    if (staleOps.isNotEmpty()) {
                        for (op in staleOps) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = AutoOrganizeFormat.opSummary(op),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    CookReviewSelectionPolicy.filteredLine(proposal)?.let { line ->
                        Text(
                            text = line,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (isError && message.isNotBlank()) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                HorizontalDivider()
                Text(
                    text = AutoOrganizeLabels.PROTECTED_NOTE,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                for (line in AutoOrganizeFormat.diagnosticsLines(proposal)) {
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onApply,
                enabled = !busy,
            ) {
                Text(
                    if (busy) "Applying…" else AutoOrganizeLabels.ACTION_APPLY,
                )
            }
        },
        dismissButton = {
            Row {
                TextButton(
                    onClick = onSkipSelected,
                    enabled = !busy && selection.isNotEmpty(),
                ) {
                    Text(AutoOrganizeLabels.ACTION_MARK_REVIEWED, maxLines = 2)
                }
                TextButton(
                    onClick = onCancel,
                    enabled = !busy,
                ) {
                    Text(AutoOrganizeLabels.ACTION_CANCEL)
                }
            }
        },
    )
}

@Composable
private fun ReviewOpRow(
    op: CookMenuOp,
    proposal: CookProposal,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                enabled = enabled,
                onClickLabel = if (checked) "Unselect suggestion" else "Select suggestion",
            ) { onCheckedChange() }
            .semantics {
                role = Role.Checkbox
                stateDescription = if (checked) "Selected" else "Not selected"
            },
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = { if (enabled) onCheckedChange() },
            enabled = enabled,
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = AutoOrganizeFormat.opSummary(op),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = "${AutoOrganizeFormat.opLabel(op.type)} · " +
                    AutoOrganizeFormat.opProvenance(op),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val titles = CookReviewSelectionPolicy.sourceVideoTitles(op, proposal)
            if (titles.isNotEmpty()) {
                Text(
                    text = "${AutoOrganizeLabels.SOURCE_VIDEO_LABEL} " +
                        titles.joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun formatOrganizedTime(epochMs: Long?): String {
    if (epochMs == null || epochMs <= 0L) return AutoOrganizeLabels.LAST_NEVER
    return try {
        SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(epochMs))
    } catch (_: Exception) {
        AutoOrganizeLabels.LAST_NEVER
    }
}
