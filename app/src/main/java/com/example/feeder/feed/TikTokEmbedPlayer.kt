package com.example.feeder.feed

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Commands into the embed player (via the injected feederSend relay). */
class TikTokEmbedHandle internal constructor(private val view: WebView) {
    fun send(type: String, seconds: Double? = null) {
        val js = TikTokEmbedPolicy.sendJs(type, seconds)
        if (js.isNotEmpty()) view.evaluateJavascript(js, null)
    }

    /** Navigates the same WebView to the next embed surface. */
    fun load(url: String) {
        if (url.isNotBlank()) view.loadUrl(url)
    }
}

/**
 * C5 - one lazy-mounted TikTok `player/v1` WebView for the active page.
 *
 * Only ever one instance exists (the page mounts it only while active), it is
 * destroyed on dispose, and it is paused on ON_STOP. The bridge callbacks are
 * dispatched on the main thread. The player is the TOP-LEVEL document (a
 * localhost iframe made its API answer 403 -> onPlayerError 2001) and the
 * relay is injected on every page finish.
 *
 * Nothing here learns: the reported position is handed to the caller, which
 * wires it to the scrub bar only.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun TikTokEmbedPlayer(
    postId: String,
    onReady: () -> Unit,
    onState: (Int) -> Unit,
    onTime: (positionMs: Long, durationMs: Long) -> Unit,
    onError: (code: Int, detail: String) -> Unit,
    onPageLoaded: (url: String) -> Unit,
    onHandle: (TikTokEmbedHandle?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val main = remember { Handler(Looper.getMainLooper()) }
    val currentOnReady by rememberUpdatedState(onReady)
    val currentOnState by rememberUpdatedState(onState)
    val currentOnTime by rememberUpdatedState(onTime)
    val currentOnError by rememberUpdatedState(onError)
    val currentOnPageLoaded by rememberUpdatedState(onPageLoaded)
    val currentOnHandle by rememberUpdatedState(onHandle)
    var webView by remember(postId) { mutableStateOf<WebView?>(null) }

    // Seed ttwid / tt_csrf_token once (blocking network call on IO) before the
    // player document is created.
    var primed by remember(postId) { mutableStateOf(false) }
    LaunchedEffect(postId) {
        withContext(Dispatchers.IO) { TikTokCookiePrimer.primeIfNeeded() }
        primed = true
    }

    if (primed) {
        AndroidView(
        factory = { context ->
            WebView(context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                setBackgroundColor(android.graphics.Color.BLACK)
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                // The user never taps the player itself (a Compose overlay owns
                // gestures), so autoplay must not require a gesture.
                settings.mediaPlaybackRequiresUserGesture = false
                settings.allowFileAccess = false
                // WebView's default UA carries the "wv" marker, which the
                // player's API treats as a bot. Present as plain Chrome.
                settings.userAgentString =
                    "Mozilla/5.0 (Linux; Android 14; SM-F956B) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
                // The player and its API share TikTok's cookie jar (primed with
                // ttwid / tt_csrf_token just before this WebView was created).
                android.webkit.CookieManager.getInstance()
                    .setAcceptThirdPartyCookies(this, true)
                webChromeClient = object : android.webkit.WebChromeClient() {
                    override fun onConsoleMessage(console: android.webkit.ConsoleMessage): Boolean {
                        // Only errors are surfaced: this player is a fallback
                        // and its failure must be diagnosable from logcat.
                        if (console.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR) {
                            android.util.Log.w(
                                "FeederEmbed",
                                "${console.message().take(240)} (${console.sourceId()}:${console.lineNumber()})",
                            )
                        }
                        return true
                    }
                }
                addJavascriptInterface(
                    object {
                        @JavascriptInterface
                        fun onEvent(raw: String) {
                            main.post {
                                val event = TikTokEmbedPolicy.parseEvent(raw) ?: return@post
                                if (event.type.contains("error", ignoreCase = true)) {
                                    currentOnError(event.errorCode, raw.take(300))
                                    return@post
                                }
                                // Any other player message proves the bridge
                                // works; ready is idempotent in the caller.
                                currentOnReady()
                                when {
                                    event.type.contains("state", ignoreCase = true) ->
                                        currentOnState(event.state)
                                    event.type.contains("time", ignoreCase = true) ->
                                        currentOnTime(event.positionMs, event.durationMs)
                                }
                            }
                        }
                    },
                    "FeederNative",
                )
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String?) {
                        // The relay must exist before the player posts its
                        // first event; it is idempotent, so re-injection (on
                        // redirects too) is harmless.
                        view.evaluateJavascript(TikTokEmbedPolicy.relayJs(), null)
                        currentOnPageLoaded(url.orEmpty())
                    }
                }
                loadUrl(TikTokEmbedPolicy.playerUrl(postId))
                webView = this
            }
        },
        onRelease = { view ->
            view.loadUrl("about:blank")
            view.destroy()
        },
        modifier = modifier,
    )
    }

    DisposableEffect(webView) {
        val view = webView
        currentOnHandle(view?.let { TikTokEmbedHandle(it) })
        onDispose { currentOnHandle(null) }
    }

    DisposableEffect(lifecycleOwner, webView) {
        val view = webView
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && view != null) {
                view.evaluateJavascript(TikTokEmbedPolicy.sendJs("pause"), null)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}
