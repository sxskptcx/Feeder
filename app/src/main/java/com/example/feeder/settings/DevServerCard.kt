package com.example.feeder.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Developer-only toggles for TikTok resolution paths and the discovery
 * overlay. Hidden in release builds.
 */
@Composable
fun DevServerCard(
    forceTikTokEmbed: Boolean,
    forceTikTokPage: Boolean,
    devOverlay: Boolean,
    onForceTikTokEmbed: (Boolean) -> Unit,
    onForceTikTokPage: (Boolean) -> Unit,
    onDevOverlay: (Boolean) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                "Developer: discovery & TikTok toggles",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Debug builds only. Testing switches for the TikTok resolver " +
                    "and live discovery diagnostics.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Force TikTok embed player",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        "Testing only, applies on next launch. Every TikTok page uses " +
                            "the player/v1 WebView instead of the direct stream.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = forceTikTokEmbed, onCheckedChange = onForceTikTokEmbed)
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Force TikTok page resolver",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        "Testing only, applies immediately. Skips TikWM and resolves " +
                            "TikTok through the video page's own playAddr.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = forceTikTokPage, onCheckedChange = onForceTikTokPage)
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Show discovery overlay",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        "Debug builds only. Shows live per-platform fetch state, queries, " +
                            "language filtering, quarantine and skip reasons on the feed.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = devOverlay, onCheckedChange = onDevOverlay)
            }
        }
    }
}
