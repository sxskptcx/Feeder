package com.example.feeder.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Developer-only: run the model on the development computer instead of the
 * emulated CPU. The emulator reaches the host at 10.0.2.2, so a llama.cpp
 * server started with `llama-server -m model.gguf --port 8080` is enough.
 *
 * Hidden in release builds (the service also refuses the URL when the app is
 * not debuggable), so a stray preference can never send data off the device.
 */
@Composable
fun DevServerCard(
    currentUrl: String,
    busy: Boolean,
    ignoreThermal: Boolean,
    forceTikTokEmbed: Boolean,
    forceTikTokPage: Boolean,
    devOverlay: Boolean,
    onApply: (String) -> Unit,
    onClear: () -> Unit,
    onIgnoreThermal: (Boolean) -> Unit,
    onForceTikTokEmbed: (Boolean) -> Unit,
    onForceTikTokPage: (Boolean) -> Unit,
    onDevOverlay: (Boolean) -> Unit,
) {
    var url by remember(currentUrl) {
        mutableStateOf(currentUrl.ifBlank { "http://10.0.2.2:8080" })
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                "Developer: host model server",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Debug builds only. Runs the model on this computer through a " +
                    "llama.cpp server instead of the emulated CPU, so long AI tasks " +
                    "are fast. 10.0.2.2 is the host from inside the emulator.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (currentUrl.isNotBlank()) {
                Text(
                    "Connected: $currentUrl",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text("Server URL") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Bypass thermal guard",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        "Testing only. Automatic cooking ignores the phone temperature.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = ignoreThermal, onCheckedChange = onIgnoreThermal)
            }
            Row(
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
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
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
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
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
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
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { onApply(url.trim()) },
                    enabled = !busy && url.isNotBlank(),
                    modifier = Modifier.weight(1f),
                ) { Text("Use server") }
                OutlinedButton(
                    onClick = onClear,
                    enabled = !busy && currentUrl.isNotBlank(),
                    modifier = Modifier.weight(1f),
                ) { Text("Use on-device") }
            }
        }
    }
}
