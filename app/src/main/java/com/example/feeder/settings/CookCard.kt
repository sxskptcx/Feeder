package com.example.feeder.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.feeder.ai.CookPolicy
import com.example.feeder.ai.CookService

/**
 * Phase 3.1c - the manual Cook entry point in Settings.
 *
 * A cook is deliberate: it reads every eaten video, can take minutes and
 * nothing is applied until the user reviews the result.
 */
@Composable
fun CookCard(
    status: CookService.Status,
    modelInstalled: Boolean,
    enabled: Boolean,
    onCook: () -> Unit,
    onCancel: () -> Unit,
    onReview: () -> Unit,
    onAcknowledge: (() -> Unit)? = null,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                "Cook",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "The on-device model reads your eaten videos and proposes a menu " +
                    "with categories. Nothing changes until you review and accept it. " +
                    "It never uses watch time.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!modelInstalled) {
                Text(
                    "Install a language model below to cook.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (status.running) {
                val progress = status.progress
                Text(
                    status.message.ifBlank { "Cooking…" },
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (progress != null) {
                    LinearProgressIndicator(
                        progress = { progress.percent / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "${progress.percent}% · ${progress.step}/${progress.totalSteps} steps",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            CookPolicy.formatEta(progress.etaMs),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Cancel cook") }
            } else {
                Button(
                    onClick = onCook,
                    enabled = enabled && modelInstalled,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Cook now") }
            }
            if (status.error.isNotBlank()) {
                Text(
                    status.error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (!status.running && status.message.isNotBlank()) {
                Text(
                    status.message,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (status.proposal != null) {
                val proposal = status.proposal
                OutlinedButton(
                    onClick = onReview,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (proposal.matchedSupport.isNotEmpty() && proposal.menuOutput == null) {
                            "Review cook result (${proposal.eats} eats, " +
                                "${proposal.matchedSupport.values.sum()} support updates)"
                        } else {
                            "Review cook result (${proposal.eats} eats, " +
                                "${proposal.menuOutput?.items?.size ?: 0} menu items)"
                        },
                    )
                }
            }
            if (!status.running && status.noOpCursor != null && onAcknowledge != null) {
                OutlinedButton(
                    onClick = onAcknowledge,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Mark these eats as seen (0 menu changes)") }
            }
            status.lastResult?.let {
                Text(
                    it.message,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
