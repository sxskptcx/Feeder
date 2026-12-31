package com.example.feeder.settings

import android.annotation.SuppressLint
import android.content.Context
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.feeder.discovery.DiscoveryDiagnosticsPolicy
import com.example.feeder.discovery.DiscoveryTelemetry
import com.example.feeder.discovery.DiscoveryWorker
import com.example.feeder.discovery.instagram.InstagramAuthenticatedSource
import com.example.feeder.discovery.instagram.InstagramCookieJar
import com.example.feeder.discovery.instagram.InstagramCookiePolicy
import com.example.feeder.discovery.instagram.InstagramSessionMetadata
import com.example.feeder.discovery.instagram.InstagramSessionState
import com.example.feeder.discovery.instagram.InstagramSessionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val IG_LOGIN_URL = "https://www.instagram.com/accounts/login/"

@Composable
fun InstagramConnectionCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val session by InstagramSessionStore.state.collectAsState()
    val diagnostics by DiscoveryTelemetry.state.collectAsState()
    var showConnect by remember { mutableStateOf(false) }
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        runCatching { InstagramSessionStore.refresh(context) }
    }
    val diagCooldown = DiscoveryDiagnosticsPolicy.instagramCooldownRemainingMs(diagnostics, nowMs)
    val liveCooldown = InstagramAuthenticatedSource.cooldownRemainingMs(nowMs)
    val cooldownMs = maxOf(diagCooldown, liveCooldown)
    val cooldownActive = cooldownMs > 0L
    LaunchedEffect(cooldownActive, session.state) {
        while (isActive) {
            nowMs = System.currentTimeMillis()
            val remaining = maxOf(
                DiscoveryDiagnosticsPolicy.instagramCooldownRemainingMs(diagnostics, nowMs),
                InstagramAuthenticatedSource.cooldownRemainingMs(nowMs),
            )
            if (remaining <= 0L) break
            delay(1_000)
        }
    }
    val connected = session.state == InstagramSessionState.CONNECTED
    val expired = session.state == InstagramSessionState.EXPIRED_OR_CHALLENGED
    val dotColor = when {
        connected && !cooldownActive -> MaterialTheme.colorScheme.primary
        connected && cooldownActive -> MaterialTheme.colorScheme.tertiary
        expired -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.outline
    }
    val title = when {
        connected && cooldownActive -> "Instagram: Connected — cooling down"
        connected -> "Instagram: Connected"
        expired -> "Instagram: Session needs attention"
        else -> "Instagram: Logged out"
    }
    val statusLine = DiscoveryDiagnosticsPolicy.instagramStatusLine(
        sessionState = session.state.name,
        lastErrorCode = session.lastErrorCode,
        cooldownRemainingMs = cooldownMs,
    )
    val subtitle = when {
        cooldownActive -> statusLine
        connected -> "Active mode: instagram_auth (opt-in WebView cookies)"
        expired -> statusLine
        else -> "Active mode: skipped (opt-in burner login required)"
    }
    val errorCode = session.lastErrorCode?.takeIf { it.isNotBlank() }
    Card(
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = !connected && !cooldownActive) { showConnect = true },
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (expired && errorCode != null) {
                        Text(
                            text = "Reason: $errorCode",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                if (connected) {
                    TextButton(
                        onClick = {
                            scope.launch {
                                InstagramSessionStore.disconnect(context)
                                Toast.makeText(context, "Instagram session cleared", Toast.LENGTH_SHORT).show()
                            }
                        },
                    ) { Text("Disconnect") }
                } else {
                    if (expired) {
                        TextButton(onClick = { showConnect = true }) {
                            Text("Reconnect")
                        }
                    } else {
                        TextButton(onClick = { showConnect = true }) {
                            Text("Sign in")
                        }
                    }
                }
            }
            if (!connected) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (expired) {
                        TextButton(
                            onClick = {
                                scope.launch {
                                    DiscoveryTelemetry.requestInstagramProbe(context)
                                    runCatching { InstagramSessionStore.refresh(context) }
                                    DiscoveryWorker.enqueueImmediate(context)
                                    Toast.makeText(
                                        context,
                                        "Refreshed status. Reconnect if still expired.",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            },
                        ) { Text("Retry probe") }
                    }
                    if (expired) {
                        TextButton(
                            onClick = {
                                scope.launch {
                                    InstagramSessionStore.disconnect(context)
                                    Toast.makeText(
                                        context,
                                        "Instagram session cleared — sign in again to reconnect",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            },
                        ) { Text("Clear expired session") }
                    }
                }
            }
            if (expired) {
                Text(
                    text = "No background network requests are made while logged out or expired. " +
                        "Use Reconnect to sign in again in the WebView.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (connected && cooldownActive) {
                Text(
                    text = "Instagram returned HTTP 429. Requests are paused until the timer " +
                        "reaches zero; no reconnect is needed.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    if (showConnect) {
        InstagramConnectDialog(
            onClose = { showConnect = false },
            onConnected = { showConnect = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InstagramConnectDialog(
    onClose: () -> Unit,
    onConnected: () -> Unit,
) {
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        InstagramConnectScreen(onClose = onClose, onConnected = onConnected)
    }
}

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InstagramConnectScreen(
    onClose: () -> Unit,
    onConnected: () -> Unit,
) {
    val context = LocalContext.current
    var currentUrl by remember { mutableStateOf(IG_LOGIN_URL) }
    var connectedHandled by remember { mutableStateOf(false) }

    fun captureJar(): InstagramCookieJar {
        val manager = CookieManager.getInstance()
        val www = manager.getCookie("https://www.instagram.com/").orEmpty()
        val api = manager.getCookie("https://i.instagram.com/").orEmpty()
        return InstagramCookiePolicy.buildJar(
            mapOf(
                ".instagram.com" to www,
                "www.instagram.com" to www,
                "i.instagram.com" to api,
            ),
        )
    }

    LaunchedEffect(Unit) {
        while (isActive) {
            if (!connectedHandled) {
                val jar = withContext(Dispatchers.Main.immediate) {
                    runCatching { captureJar() }.getOrDefault(InstagramCookieJar())
                }
                val lowerUrl = currentUrl.lowercase()
                val onLoginOrChallenge = lowerUrl.isBlank() ||
                    lowerUrl.contains("/accounts/login") ||
                    lowerUrl.contains("/challenge")
                if (InstagramCookiePolicy.isComplete(jar) && !onLoginOrChallenge) {
                    connectedHandled = true
                    withContext(Dispatchers.Main.immediate) {
                        runCatching { CookieManager.getInstance().flush() }
                    }
                    InstagramSessionStore.markConnected(context, jar)
                    Toast.makeText(context, "Instagram connected", Toast.LENGTH_SHORT).show()
                    onConnected()
                    break
                }
            }
            delay(700)
        }
    }

    BackHandler { onClose() }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Connect Instagram") },
                    navigationIcon = {
                        IconButton(onClick = onClose) {
                            Icon(Icons.Default.Close, contentDescription = "Close Instagram login")
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                    ),
                )
            },
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
            ) {
                Text(
                    text = "Recommended: sign in with a burner account. " +
                        "Cookies stay on this device (encrypted) and are used only " +
                        "for authenticated Instagram discovery/playback.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
                AndroidView(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.databaseEnabled = true
                            settings.allowFileAccess = false
                            val cookies = CookieManager.getInstance()
                            cookies.setAcceptCookie(true)
                            cookies.setAcceptThirdPartyCookies(this, true)
                            webViewClient = object : WebViewClient() {
                                override fun onPageFinished(view: WebView, url: String?) {
                                    if (!url.isNullOrBlank()) currentUrl = url
                                }

                                override fun doUpdateVisitedHistory(
                                    view: WebView,
                                    url: String?,
                                    isReload: Boolean,
                                ) {
                                    if (!url.isNullOrBlank()) currentUrl = url
                                }
                            }
                            loadUrl(IG_LOGIN_URL)
                        }
                    },
                    onRelease = { view ->
                        runCatching {
                            view.stopLoading()
                            view.loadUrl("about:blank")
                            view.destroy()
                        }
                    },
                )
            }
        }
    }
}
