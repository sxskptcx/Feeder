package com.example.feeder.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.feeder.graph.sync.EntityHydrationStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings "Knowledge database" card: live entity/relation counts, entity kinds,
 * seed/sync status with progress, expandable per-source breakdown and the two
 * explicit maintenance actions ("Update now" / "Reset & rebuild").
 */
@Composable
fun KnowledgeDatabaseCard(
    loader: KnowledgeDatabaseStateLoader?,
    hydrationStatus: EntityHydrationStatus,
    onUpdateNow: () -> Unit,
    onResetAndRebuild: suspend () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var state by remember(loader) { mutableStateOf(KnowledgeDatabaseUiState()) }
    var initialized by remember(loader) { mutableStateOf(false) }
    var sourcesExpanded by remember { mutableStateOf(false) }
    var queuedFeedback by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    var resetRunning by remember { mutableStateOf(false) }
    var resetError by remember { mutableStateOf<String?>(null) }

    val refreshKey: Any? = when (hydrationStatus) {
        is EntityHydrationStatus.Complete -> hydrationStatus.summary
        is EntityHydrationStatus.Error -> hydrationStatus
        else -> null
    }

    LaunchedEffect(loader, refreshKey) {
        if (!initialized || refreshKey != null) {
            initialized = true
            val loaded = loadKnowledgeDatabaseState(loader)
            state = loaded ?: state.copy(loading = false)
        }
    }

    LaunchedEffect(hydrationStatus) {
        when (hydrationStatus) {
            is EntityHydrationStatus.Syncing,
            is EntityHydrationStatus.Complete,
            is EntityHydrationStatus.Error,
            -> queuedFeedback = false
            else -> Unit
        }
    }

    val hydration = KnowledgeDatabaseFormat.present(hydrationStatus)
    val busy = hydration.busy || resetRunning
    val badgeLabel = if (resetRunning && !hydration.busy) "Rebuilding" else hydration.label

    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    if (state.loading) {
                        Text(
                            "Reading knowledge database…",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    } else {
                        Text(
                            "${KnowledgeDatabaseFormat.formatCount(state.totalEntities)} entities",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            "${KnowledgeDatabaseFormat.formatCount(state.totalRelations)} relations",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                StatusBadge(label = badgeLabel, isError = hydration.isError || resetError != null)
            }

            if (hydration.busy || resetRunning) {
                val progress = hydration.progress
                if (progress != null) {
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Text(
                    when {
                        resetRunning && !hydration.busy -> "Rebuilding catalog…"
                        else -> hydration.detail ?: "Working…"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (!hydration.detail.isNullOrBlank()) {
                Text(
                    hydration.detail,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (!state.loading) {
                Text(
                    seedSummary(state),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Last synced", style = MaterialTheme.typography.bodySmall)
                    Text(
                        state.lastSyncedLabel,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                    )
                }

                if (state.kinds.isNotEmpty()) {
                    HorizontalDivider()
                    Text(
                        "Entities by type",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    for (row in state.kinds) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(row.kind, style = MaterialTheme.typography.bodySmall)
                            Text(
                                KnowledgeDatabaseFormat.formatCount(row.count),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }

                HorizontalDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { sourcesExpanded = !sourcesExpanded }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Sources",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            "${state.sources.size} active · ${state.disabledSources.size} disabled",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        if (sourcesExpanded) "Hide" else "Show",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (sourcesExpanded) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (row in state.sources) SourceRow(row)
                        for (row in state.disabledSources) SourceRow(row)
                    }
                }
                if (state.attributions.isNotEmpty()) {
                    Text(
                        "Sources & licenses: " + state.attributions.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = if (sourcesExpanded) Int.MAX_VALUE else 3,
                        overflow = if (sourcesExpanded) TextOverflow.Clip else TextOverflow.Ellipsis,
                    )
                }
            }

            state.loadError?.let { error ->
                Text(
                    error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            resetError?.let { error ->
                Text(
                    error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        if (!busy && !queuedFeedback) {
                            queuedFeedback = true
                            onUpdateNow()
                        }
                    },
                    enabled = !busy && !queuedFeedback,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Update now")
                }
                OutlinedButton(
                    onClick = { confirmReset = true },
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text("Reset & rebuild")
                }
            }
            if (queuedFeedback && !hydration.busy) {
                Text(
                    "Update queued — sync starts when network and battery constraints allow.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("Reset & rebuild knowledge database?") },
            text = {
                Text(
                    "This clears the local knowledge catalog, resets sync cursors and " +
                        "re-imports the bundled seed. Saved videos, eats, menu and storage " +
                        "backups are not affected. This cannot be undone.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmReset = false
                        resetError = null
                        scope.launch {
                            resetRunning = true
                            try {
                                withContext(Dispatchers.IO) { onResetAndRebuild() }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                resetError = KnowledgeDatabaseFormat
                                    .sanitizeError(error.message ?: error.javaClass.simpleName)
                                    .ifBlank { "Reset failed" }
                            } finally {
                                resetRunning = false
                            }
                            loadKnowledgeDatabaseState(loader)?.let { state = it }
                        }
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text("Reset & rebuild")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun StatusBadge(label: String, isError: Boolean) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (isError) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.secondaryContainer
        },
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = if (isError) {
                MaterialTheme.colorScheme.onErrorContainer
            } else {
                MaterialTheme.colorScheme.onSecondaryContainer
            },
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun SourceRow(row: KnowledgeSourceRow) {
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                row.sourceId,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
            )
            Text(
                row.statusLabel,
                style = MaterialTheme.typography.labelSmall,
                color = if (row.enabled && row.statusLabel == "Error") {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        if (!row.enabled) {
            row.disabledReason?.let { reason ->
                Text(
                    reason,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            val details = buildList {
                row.lastSyncedLabel?.let { add("Last sync $it") }
                row.ingestedLabel?.let { add(it) }
                row.cooldownLabel?.let { add(it) }
            }.joinToString(" · ")
            if (details.isNotBlank()) {
                Text(
                    details,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            row.error?.let { error ->
                Text(
                    error,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

private fun seedSummary(state: KnowledgeDatabaseUiState): String = when (state.seedStatus) {
    KnowledgeSeedStatus.SEEDED -> buildString {
        append("Bundled seed")
        state.seedVersion?.let { append(" v$it") }
        append(" · ready")
    }
    KnowledgeSeedStatus.EMPTY -> "Bundled seed not imported yet"
    KnowledgeSeedStatus.IMPORTING -> "Importing bundled seed…"
    KnowledgeSeedStatus.ERROR -> "Seed import failed"
}

private suspend fun loadKnowledgeDatabaseState(
    loader: KnowledgeDatabaseStateLoader?,
): KnowledgeDatabaseUiState? {
    if (loader == null) return null
    return try {
        loader.load()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        KnowledgeDatabaseUiState(
            loading = false,
            loadError = KnowledgeDatabaseFormat
                .sanitizeError(error.message ?: error.javaClass.simpleName)
                .ifBlank { "Could not read knowledge database" },
        )
    }
}
