package com.example.feeder.settings

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.feeder.discovery.reddit.RedditSessionHealth
import com.example.feeder.discovery.reddit.RedditSessionStore
import com.example.feeder.discovery.reddit.ShredditProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.SecureRandom

/**
 * Compact Settings row for the optional Reddit session. Feed stays identical
 * once connected; only this unobtrusive control reflects session status.
 */
@Composable
fun RedditConnectionCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val session by RedditSessionStore.state.collectAsState()
    var showConnect by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        runCatching { RedditSessionStore.refresh(context) }
    }
    val connected = session.isConnected && session.health == RedditSessionHealth.CONNECTED
    val warning = session.health == RedditSessionHealth.EXPIRED ||
        session.health == RedditSessionHealth.CHALLENGED
    val dotColor = when {
        connected -> MaterialTheme.colorScheme.primary
        warning -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.outline
    }
    val reason = session.lastErrorCode?.takeIf { it.isNotBlank() } ?: "unknown"
    val title = when {
        connected -> "Reddit: Connected"
        session.health == RedditSessionHealth.CHALLENGED -> "Reddit: Challenged — $reason"
        session.health == RedditSessionHealth.EXPIRED -> "Reddit: Challenged — expired ($reason)"
        else -> "Reddit: Logged out"
    }
    val subtitle = when {
        connected -> "Active mode: shreddit_auth (authenticated WebView) · real scoped search & browse"
        warning -> "Active mode: embed_fallback (zero-login) · session rejected: $reason"
        else -> "Active mode: embed_fallback (zero-login) · sign in for authenticated Shreddit"
    }
    Card(
        modifier = modifier
            .fillMaxWidth()
            .clickable { if (!connected) showConnect = true },
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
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
            }
            if (connected) {
                TextButton(onClick = { showConnect = true }) { Text("Reconnect") }
                TextButton(
                    onClick = {
                        scope.launch {
                            RedditSessionStore.disconnect(context)
                            Toast.makeText(context, "Reddit disconnected", Toast.LENGTH_SHORT).show()
                        }
                    },
                ) { Text("Disconnect") }
            } else if (warning) {
                TextButton(onClick = { showConnect = true }) { Text("Sign in again") }
                TextButton(
                    onClick = {
                        scope.launch {
                            RedditSessionStore.disconnect(context)
                            Toast.makeText(context, "Reddit disconnected", Toast.LENGTH_SHORT).show()
                        }
                    },
                ) { Text("Disconnect") }
            } else {
                TextButton(onClick = { showConnect = true }) { Text("Sign in") }
            }
        }
    }
    if (showConnect) {
        RedditConnectDialog(
            onClose = { showConnect = false },
            onConnected = { showConnect = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RedditConnectDialog(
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
        RedditConnectScreen(onClose = onClose, onConnected = onConnected)
    }
}

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun RedditConnectScreen(
    onClose: () -> Unit,
    onConnected: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var currentUrl by remember { mutableStateOf(ShredditProtocol.LOGIN_URL) }
    var isRegister by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var showAliasHelp by remember { mutableStateOf(false) }
    // Strictly in-memory generated burner credentials (never persisted/logged).
    var generatedUsername by remember { mutableStateOf("") }
    var generatedPassword by remember { mutableStateOf("") }
    var connectedHandled by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose {
            generatedUsername = ""
            generatedPassword = ""
        }
    }

    fun copyToClipboard(label: String, value: String) {
        if (value.isEmpty()) return
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        manager?.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(context, "$label copied", Toast.LENGTH_SHORT).show()
    }

    LaunchedEffect(Unit) {
        while (isActive) {
            if (!connectedHandled) {
                val cookie = withContext(Dispatchers.Main.immediate) {
                    runCatching {
                        val manager = CookieManager.getInstance()
                        manager.getCookie(ShredditProtocol.COOKIE_URL).orEmpty() + ";" +
                            manager.getCookie("https://reddit.com/").orEmpty()
                    }.getOrNull().orEmpty()
                }
                val onLoginOrRegister = ShredditProtocol.isLoginOrRegisterUrl(currentUrl) ||
                    currentUrl.contains("/challenge", ignoreCase = true)
                val hasSessionCookie = Regex(
                    """(?:^|;\s*)${Regex.escape(ShredditProtocol.SESSION_COOKIE_NAME)}=[^;\s]+""",
                ).containsMatchIn(cookie)
                if (hasSessionCookie && !onLoginOrRegister && currentUrl.isNotBlank()) {
                    connectedHandled = true
                    withContext(Dispatchers.Main.immediate) {
                        runCatching { CookieManager.getInstance().flush() }
                    }
                    RedditSessionStore.markConnected(context)
                    Toast.makeText(context, "Reddit connected", Toast.LENGTH_SHORT).show()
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
                    title = { Text("Connect Reddit") },
                    navigationIcon = {
                        IconButton(onClick = onClose) {
                            Icon(Icons.Default.Close, contentDescription = "Close Reddit login")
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
                // Slim Option A burner helper bar (accounts can sign in directly).
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "Tip: use a disposable/burner account. Stays on this device only.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Button(
                                onClick = {
                                    val generated = generateBurnerCredentials()
                                    generatedUsername = generated.first
                                    generatedPassword = generated.second
                                },
                            ) { Text("Generate") }
                            OutlinedButton(
                                onClick = { copyToClipboard("Username", generatedUsername) },
                                enabled = generatedUsername.isNotEmpty(),
                            ) { Text("Copy username") }
                            OutlinedButton(
                                onClick = { copyToClipboard("Password", generatedPassword) },
                                enabled = generatedPassword.isNotEmpty(),
                            ) { Text("Copy password") }
                            TextButton(onClick = { showAliasHelp = true }) { Text("Alias help") }
                        }
                        if (generatedUsername.isNotEmpty()) {
                            SelectionContainer {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = "Username: $generatedUsername",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                    Text(
                                        text = "Password: $generatedPassword",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                }
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = if (isRegister) "Registering new account" else "Signing in",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(
                        onClick = {
                            val target = if (isRegister) ShredditProtocol.LOGIN_URL else ShredditProtocol.REGISTER_URL
                            isRegister = !isRegister
                            webViewRef?.loadUrl(target)
                            currentUrl = target
                        },
                    ) {
                        Text(if (isRegister) "Use /login/" else "Use /register/")
                    }
                }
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
                            // Keep the standard Android Chromium WebView UA.
                            val cookies = CookieManager.getInstance()
                            cookies.setAcceptCookie(true)
                            cookies.setAcceptThirdPartyCookies(this, true)
                            webViewClient = object : WebViewClient() {
                                override fun onPageFinished(view: WebView, url: String?) {
                                    if (!url.isNullOrBlank()) {
                                        currentUrl = url
                                        isRegister = url.contains(ShredditProtocol.REGISTER_PATH)
                                    }
                                }

                                override fun doUpdateVisitedHistory(
                                    view: WebView,
                                    url: String?,
                                    isReload: Boolean,
                                ) {
                                    if (!url.isNullOrBlank()) {
                                        currentUrl = url
                                        isRegister = url.contains(ShredditProtocol.REGISTER_PATH)
                                    }
                                }
                            }
                            webViewRef = this
                            loadUrl(ShredditProtocol.LOGIN_URL)
                        }
                    },
                    onRelease = { view ->
                        mainHandler.post {
                            runCatching {
                                view.stopLoading()
                                view.loadUrl("about:blank")
                                view.destroy()
                            }
                        }
                    },
                )
            }
        }
    }

    if (showAliasHelp) {
        AlertDialog(
            onDismissRequest = { showAliasHelp = false },
            title = { Text("Email alias help") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Free, recoverable privacy aliases that avoid temp-mail blocks:",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    AliasLinkRow(
                        title = "DuckDuckGo Email Protection",
                        url = "https://duckduckgo.com/email/",
                    )
                    AliasLinkRow(
                        title = "SimpleLogin",
                        url = "https://simplelogin.io/",
                    )
                    AliasLinkRow(
                        title = "Addy.io",
                        url = "https://addy.io/",
                    )
                    Text(
                        text = "These aliases forward verification mail to your real inbox so the burner account stays recoverable.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showAliasHelp = false }) { Text("Close") }
            },
        )
    }
}

@Composable
private fun AliasLinkRow(title: String, url: String) {
    val context = LocalContext.current
    Text(
        text = title,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }
            }
            .padding(vertical = 4.dp),
    )
}

private fun generateBurnerCredentials(): Pair<String, String> {
    val random = SecureRandom()
    val adjectives = listOf(
        "amber", "brisk", "calm", "cobalt", "drifting", "ember", "fern", "golden",
        "harbor", "lunar", "misty", "nova", "quiet", "rustic", "sunny", "velvet",
    )
    val nouns = listOf(
        "badger", "comet", "falcon", "grove", "koala", "maple", "moth", "otter",
        "pixel", "raven", "reef", "spruce", "tide", "willow", "wren", "yarrow",
    )
    val adjective = adjectives[random.nextInt(adjectives.size)]
    val noun = nouns[random.nextInt(nouns.size)]
    val digits = 100 + random.nextInt(900)
    val username = "${adjective}_${noun}_$digits".take(20)
    val upper = "ABCDEFGHJKLMNPQRSTUVWXYZ"
    val lower = "abcdefghijkmnopqrstuvwxyz"
    val digit = "23456789"
    val symbol = "!@#%^&*-_=+"
    val all = upper + lower + digit + symbol
    val chars = ArrayList<Char>(18)
    chars += upper[random.nextInt(upper.length)]
    chars += lower[random.nextInt(lower.length)]
    chars += digit[random.nextInt(digit.length)]
    chars += symbol[random.nextInt(symbol.length)]
    while (chars.size < 18) {
        chars += all[random.nextInt(all.length)]
    }
    for (i in chars.indices.reversed()) {
        val j = random.nextInt(i + 1)
        val tmp = chars[i]
        chars[i] = chars[j]
        chars[j] = tmp
    }
    return username to chars.joinToString("")
}
