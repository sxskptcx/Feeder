package com.example.feeder.feed

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.feeder.discovery.DiscoveryDiagnostics
import com.example.feeder.discovery.DiscoveryDiagnosticsPolicy
import com.example.feeder.discovery.EndpointRegistry
import kotlinx.coroutines.launch

/**
 * Always-on debug-build top strip: how many fetched videos are in the pool
 * and how many each platform fetched on the last run. Instagram and TikTok are
 * always listed even at 0 so missing platforms are obvious immediately.
 * Tap the header to collapse/expand. Kept at the top (safe-inset aware) so
 * the bottom timebar/scrubber always remains unobstructed.
 */
@Composable
fun DebugFetchBottomBar(
    lines: List<String>,
    modifier: Modifier = Modifier,
) {
    var collapsed by remember { mutableStateOf(false) }
    Surface(
        color = Color.Black.copy(alpha = 0.82f),
        shape = RoundedCornerShape(bottomStart = 10.dp, bottomEnd = 10.dp),
        modifier = modifier
            .fillMaxWidth()
            .clickable { collapsed = !collapsed },
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "DEBUG · FETCHED VIDEOS",
                    color = Color.White.copy(alpha = 0.75f),
                    fontSize = 9.sp,
                )
                Text(
                    if (collapsed) "TAP TO EXPAND" else "TAP TO COLLAPSE",
                    color = Color.White.copy(alpha = 0.75f),
                    fontSize = 9.sp,
                )
            }
            if (!collapsed) {
                Text(
                    text = lines.joinToString("\n"),
                    color = Color.White,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.sp,
                    lineHeight = 12.sp,
                )
            }
        }
    }
}

/**
 * Compact debug-only feed overlay. It renders the shared [DiscoveryDiagnostics]
 * snapshot without touching the feed's zero-error UI: toggled from the Dev card
 * in Settings, hidden in release builds by the caller's debug flag.
 */
@Composable
fun DiscoveryDebugOverlay(
    diagnostics: DiscoveryDiagnostics,
    onHide: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refreshTick by remember { mutableIntStateOf(0) }
    val lines = remember(diagnostics, refreshTick) {
        DiscoveryDiagnosticsPolicy.overlayLines(diagnostics) +
            EndpointRegistry.overlayLines(context)
    }
    Surface(
        color = Color.Black.copy(alpha = 0.84f),
        shape = RoundedCornerShape(10.dp),
        modifier = modifier.widthIn(max = 360.dp),
    ) {
        Column(
            modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 2.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "Discovery diagnostics",
                    color = Color.White,
                    fontSize = 11.sp,
                )
                Row {
                    TextButton(onClick = {
                        try {
                            EndpointRegistry.resetAll(context)
                        } catch (_: Exception) {
                            // Best-effort reset.
                        }
                        refreshTick++
                    }) {
                        Text("Reset cooldowns", color = Color.White, fontSize = 11.sp)
                    }
                    TextButton(onClick = onHide) {
                        Text("Hide", color = Color.White, fontSize = 11.sp)
                    }
                }
            }
            Text(
                text = lines.joinToString("\n"),
                color = Color.White.copy(alpha = 0.92f),
                fontFamily = FontFamily.Monospace,
                fontSize = 9.sp,
                lineHeight = 12.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(end = 6.dp),
            )
        }
    }
}
