package com.example.feeder.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.feeder.ai.ModelCatalogEntry
import com.example.feeder.ai.ModelStatus
import com.example.feeder.ai.ModelStore
import com.example.feeder.ai.ModelStorePolicy

/**
 * Phase 3.0a - the model store in Settings.
 *
 * Pure display: every action is decided by [ModelStorePolicy] in the caller.
 * Model bytes are device-local and excluded from backups; the note under the
 * list explains why a restored backup may show "file missing".
 */
@Composable
fun ModelStoreCard(
    states: List<ModelStore.State>?,
    downloadingId: String?,
    progress: Float,
    progressLabel: String,
    enabled: Boolean,
    onDownload: (ModelStore.State) -> Unit,
    onDelete: (ModelStore.State) -> Unit,
    onVerify: (ModelStore.State) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "Models run entirely on this device. Downloads are checked against the " +
                    "checksum pinned in the app before they are installed.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (states == null) {
                Text("Reading installed models…", style = MaterialTheme.typography.bodySmall)
                return@Column
            }
            if (states.isEmpty()) {
                Text("No models in the catalog.", style = MaterialTheme.typography.bodySmall)
            }
            for (state in states) {
                ModelRow(
                    state = state,
                    downloading = downloadingId == state.id,
                    progress = progress,
                    progressLabel = progressLabel,
                    enabled = enabled && downloadingId == null,
                    onDownload = { onDownload(state) },
                    onDelete = { onDelete(state) },
                    onVerify = { onVerify(state) },
                )
            }
            Text(
                "Model files stay on this device and are not part of your backup. " +
                    "A restored backup keeps the list, and you can download a missing model again.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ModelRow(
    state: ModelStore.State,
    downloading: Boolean,
    progress: Float,
    progressLabel: String,
    enabled: Boolean,
    onDownload: () -> Unit,
    onDelete: () -> Unit,
    onVerify: () -> Unit,
) {
    val entry = state.entry
    val installed = state.installed
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    state.displayName.ifBlank { "Unknown model" },
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    modelMetaLine(entry, installed),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (entry != null && entry.minRamMb > 0) {
                Text(
                    "${entry.minRamMb} MB RAM",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            statusLabel(state),
            style = MaterialTheme.typography.bodySmall,
            color = statusColor(state.status),
        )
        if (downloading) {
            LinearProgressIndicator(
                progress = { progress.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                progressLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val actionLabel = downloadLabel(state)
                if (actionLabel != null) {
                    OutlinedButton(
                        onClick = onDownload,
                        enabled = enabled,
                    ) { Text(actionLabel) }
                }
                if (installed != null) {
                    TextButton(onClick = onDelete, enabled = enabled) { Text("Delete") }
                    if (state.filePresent) {
                        TextButton(onClick = onVerify, enabled = enabled) { Text("Verify") }
                    }
                }
                Spacer(Modifier.weight(1f))
            }
        }
    }
}

private fun modelMetaLine(entry: ModelCatalogEntry?, installed: com.example.feeder.ai.InstalledModel?): String {
    val parts = mutableListOf<String>()
    if (entry != null) {
        parts += entry.kind.label
        parts += "v${entry.version}"
        parts += ModelStorePolicy.formatBytes(entry.sizeBytes)
        if (entry.license.isNotBlank()) parts += entry.license
    } else if (installed != null) {
        parts += "v${installed.version}"
        parts += ModelStorePolicy.formatBytes(installed.sizeBytes)
        if (installed.license.isNotBlank()) parts += installed.license
    }
    return parts.joinToString(" · ")
}

private fun statusLabel(state: ModelStore.State): String {
    val entry = state.entry
    val installed = state.installed
    return when (state.status) {
        ModelStatus.INVALID -> "This catalog entry is invalid and cannot be installed."
        ModelStatus.NOT_INSTALLED -> "Not installed."
        ModelStatus.INSTALLED ->
            "Installed ${ModelStorePolicy.formatBytes(installed?.sizeBytes ?: 0)} · verified on download."
        ModelStatus.MISSING ->
            "File missing from this device. Download it again."
        ModelStatus.UPDATE_AVAILABLE ->
            "Update available · v${installed?.version} → v${entry?.version}."
        ModelStatus.NEWER_INSTALLED ->
            "Installed v${installed?.version} is newer than the catalog (v${entry?.version})."
        ModelStatus.CONFLICT ->
            "The catalog file changed for the same version. Reinstall to review it."
        ModelStatus.ORPHAN ->
            "Installed, but no longer in the catalog."
    }
}

private fun downloadLabel(state: ModelStore.State): String? {
    if (state.entry == null) return null
    return when (state.status) {
        ModelStatus.NOT_INSTALLED -> "Download"
        ModelStatus.UPDATE_AVAILABLE -> "Update"
        ModelStatus.MISSING -> "Download again"
        ModelStatus.CONFLICT -> "Reinstall…"
        ModelStatus.NEWER_INSTALLED -> "Downgrade…"
        ModelStatus.INVALID, ModelStatus.INSTALLED, ModelStatus.ORPHAN -> null
    }
}

@Composable
private fun statusColor(status: ModelStatus) = when (status) {
    ModelStatus.INVALID, ModelStatus.CONFLICT ->
        MaterialTheme.colorScheme.error
    ModelStatus.MISSING, ModelStatus.NEWER_INSTALLED ->
        MaterialTheme.colorScheme.tertiary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}
