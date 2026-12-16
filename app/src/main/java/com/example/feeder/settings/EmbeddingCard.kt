package com.example.feeder.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.feeder.ai.EmbeddingService
import java.text.DateFormat
import java.util.Date

/**
 * Phase 3.0b - the vector table in Settings.
 *
 * Read-only status plus one explicit "Update now": the same incremental
 * backfill also runs in the background at app start. Vectors are derived data
 * (recomputable from eats + menu), so there is deliberately no delete action.
 */
@Composable
fun EmbeddingCard(
    status: EmbeddingService.Status?,
    busy: Boolean,
    enabled: Boolean,
    onUpdate: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "Semantic vectors of your eats, menu topics and profile facets, computed " +
                    "on this device with the embedding model. They power paraphrase-tolerant " +
                    "matching in the feed. The algorithm still learns only from explicit " +
                    "eats - vectors are derived data.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (status == null) {
                Text("Reading vectors…", style = MaterialTheme.typography.bodySmall)
            } else if (!status.modelInstalled) {
                Text(
                    "Install ${status.modelName} under AI models to build vectors.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else if (status.vectors == 0) {
                Text(
                    "No vectors yet - they are built from your eats and menu.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else {
                Text(
                    buildString {
                        append("${status.vectors} vectors · ${status.videoVectors} videos · ")
                        append("${status.topicVectors} topics")
                        if (status.facetVectors > 0) append(" · ${status.facetVectors} facets")
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                if (status.interests > 0) {
                    Text(
                        buildString {
                            append("${status.interests} interests indexed")
                            if (status.interestLabels.isNotEmpty()) {
                                append(": ")
                                append(status.interestLabels.joinToString(", "))
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                val meta = buildString {
                    append("${status.dim} dimensions")
                    if (status.vectorModel.isNotBlank()) append(" · ").append(status.vectorModel)
                    if (status.lastUpdatedAt > 0) {
                        append(" · ")
                        append(
                            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                                .format(Date(status.lastUpdatedAt)),
                        )
                    }
                }
                Text(
                    meta,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Button(
                onClick = onUpdate,
                enabled = status?.modelInstalled == true && enabled && !busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (busy) "Embedding…" else "Update now")
            }
        }
    }
}
