package com.example.feeder.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.feeder.ai.TextGenerationService
import com.example.feeder.ui.components.FredLoadingMascot
import java.util.Locale

/**
 * Phase 3.1a - the Qwen3 smoke test in Settings.
 *
 * This card proves the runtime on device: load the installed GGUF, run one
 * bounded prompt with thinking on or off, and show the cleaned reply plus
 * tokens/second. It deliberately does not change the menu - cooking is the
 * separate Cook card. Unload frees the model and its KV cache.
 */
@Composable
fun TextModelCard(
    status: TextGenerationService.Status?,
    enabled: Boolean,
    running: Boolean,
    prompt: String,
    thinking: Boolean,
    result: TextGenerationService.Result?,
    onPromptChange: (String) -> Unit,
    onThinkingChange: (Boolean) -> Unit,
    onRun: () -> Unit,
    onCancel: () -> Unit,
    onUnload: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "Runs Qwen3 0.6B fully on this device with llama.cpp. The model only ever " +
                    "reads your explicit eats and menu - never watchtime. This is a runtime " +
                    "check: replies are not applied to your menu.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (status == null) {
                Text(
                    "Reading model state…",
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                Text(
                    buildString {
                        append(status.modelName)
                        append(
                            when {
                                !status.modelInstalled -> " · not installed"
                                status.loaded -> " · loaded"
                                else -> " · not loaded"
                            },
                        )
                        append(" · ${status.contextTokens} context")
                        if (status.threads > 0) append(" · ${status.threads} threads")
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                if (!status.modelInstalled) {
                    Text(
                        "Install it under AI models first. The runtime re-checks the file " +
                            "when you run, so this card stays usable after a download.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                    OutlinedTextField(
                        value = prompt,
                        onValueChange = onPromptChange,
                        label = { Text("Test prompt") },
                        minLines = 2,
                        maxLines = 4,
                        enabled = enabled && !running,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Switch(
                            checked = thinking,
                            onCheckedChange = onThinkingChange,
                            enabled = enabled && !running,
                        )
                        Text(
                            "Thinking (slower, shows reasoning)",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = onRun,
                            enabled = enabled && !running && prompt.isNotBlank(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (running) "Generating…" else "Run test")
                        }
                        if (running) {
                            OutlinedButton(onClick = onCancel) { Text("Cancel") }
                        } else if (status.loaded) {
                            OutlinedButton(onClick = onUnload) { Text("Unload") }
                        }
                    }
            }
            if (running) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FredLoadingMascot(
                        modifier = Modifier.padding(4.dp),
                        size = 24.dp,
                        color = LocalContentColor.current,
                    )
                    Text(
                        "First run loads ~400 MB of weights, then generates…",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            if (result != null && !running) {
                if (result.message.isNotBlank()) {
                    Text(
                        result.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    Text(
                        result.text.ifBlank { "(empty reply)" },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        buildString {
                            append("${result.outputTokens} output tokens")
                            append(" · ").append(String.format(Locale.US, "%.1f tok/s", result.tokensPerSecond))
                            append(" · ").append(String.format(Locale.US, "%.1f s", result.millis / 1000.0))
                            append(" · ${result.promptTokens} prompt tokens")
                            if (result.cancelled) append(" · cancelled")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                "The model stays loaded until you unload it or leave the app.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
