package com.example.feeder.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.feeder.ai.ModelCatalog
import com.example.feeder.ai.ModelKind
import com.example.feeder.ai.ModelStorePolicy
import com.example.feeder.ai.TextGenerationService
import com.example.feeder.ui.components.FredLoadingMascot

/**
 * Phase 3.1c - which language model runs.
 *
 * The list is the catalog, but only installed text models can be chosen. The
 * app recommends one for the device RAM and falls back safely when the chosen
 * model is missing.
 */
@Composable
fun TextModelPickerCard(
    status: TextGenerationService.Status?,
    busy: String?,
    onSelect: (String) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                "Language model",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "The model used for cooking your menu. Discovery queries use the " +
                    "light abliterated 0.6B when installed. Only one runs at a time.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (status == null) {
                FredLoadingMascot(
                    modifier = Modifier.padding(vertical = 4.dp),
                    size = 28.dp,
                    color = LocalContentColor.current,
                )
                return@Column
            }
            if (status.deviceRamMb > 0) {
                val recommended = ModelCatalog.find(status.recommendedModelId)
                Text(
                    "This device: ${status.deviceRamMb / 1024} GB RAM" +
                        if (recommended == null) "" else " · recommended: ${recommended.displayName}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                status.selectionReason,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
            )
            if (status.queryModelName.isNotBlank()) {
                Text(
                    "Discovery queries: ${status.queryModelName}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            for (entry in ModelCatalog.byKind(ModelKind.TEXT_GENERATION)) {
                val installed = entry.id in status.installedModelIds
                val active = entry.id == status.activeModelId
                val selected = entry.id == status.selectedModelId
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            entry.displayName,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        )
                        Text(
                            ModelStorePolicy.formatBytes(entry.sizeBytes) +
                                " · ${entry.license} · needs ${entry.minRamMb / 1024} GB RAM",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    when {
                        active -> Text(
                            "In use",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        installed -> TextButton(
                            onClick = { onSelect(entry.id) },
                            enabled = busy == null,
                        ) { Text(if (selected) "Selected" else "Use") }
                        else -> Text(
                            "Not installed",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (status.selectedModelId.isNotEmpty()) {
                TextButton(
                    onClick = { onSelect("") },
                    enabled = busy == null,
                ) { Text("Let the app choose for this device") }
            }
        }
    }
}
