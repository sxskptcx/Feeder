package com.example.feeder.discovery.reddit

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * Single pooled offscreen Chromium WebView loaded on https://www.reddit.com/.
 *
 * All creation / navigation / JS evaluation / destruction happens on the main
 * thread. Reddit cookies live only in Android's WebView CookieManager; JS runs
 * same-origin fetch() so the real Chromium TLS/HTTP fingerprint and session
 * cookies are used (never copied into OkHttp).
 */
object ShredditWebViewPool {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pending = ConcurrentHashMap<String, Pending>()
    private val requestCounter = AtomicLong(0L)
    private val lock = Any()

    @Volatile
    private var webView: WebView? = null
    @Volatile
    private var appContext: Context? = null
    private val initing = AtomicBoolean(false)
    private val ready = AtomicBoolean(false)

    private class Pending(
        val continuation: kotlinx.coroutines.CancellableContinuation<ShredditHttpResponse>,
    )

    private class Bridge {
        @JavascriptInterface
        fun onResult(id: String, payload: String) {
            mainHandler.post {
                val p = pending.remove(id) ?: return@post
                if (!p.continuation.isActive) return@post
                val response = parsePayload(payload)
                p.continuation.resume(response)
            }
        }
    }

    private fun parsePayload(payload: String): ShredditHttpResponse {
        return runCatching {
            val obj = JSONObject(payload)
            val error = obj.optString("error", "")
            if (error.isNotBlank()) {
                return ShredditHttpResponse(
                    status = obj.optInt("status", 0),
                    finalUrl = obj.optString("url", ""),
                    body = "",
                    errorCode = "JS_ERROR",
                )
            }
            ShredditHttpResponse(
                status = obj.optInt("status", 0),
                finalUrl = obj.optString("url", ""),
                body = obj.optString("body", ""),
                retryAfterSec = obj.optString("retryAfter", "").trim().toDoubleOrNull()
                    ?.toLong()?.coerceAtLeast(0L) ?: 0L,
            )
        }.getOrElse {
            ShredditHttpResponse(errorCode = "PARSE_RESPONSE")
        }
    }

    fun executor(context: Context): ShredditWebExecutor = object : ShredditWebExecutor {
        override suspend fun fetch(
            url: String,
            accept: String,
            timeoutMs: Long,
        ): ShredditHttpResponse {
            appContext = context.applicationContext
            val ready = ensureReady(timeoutMs.coerceAtLeast(2_000L))
            if (ready == null) return ShredditHttpResponse(errorCode = "WEBVIEW_INIT_FAILED")
            return fetchInternal(url, accept, timeoutMs)
        }
    }

    private suspend fun ensureReady(timeoutMs: Long): WebView? {
        webView?.let { if (ready.get()) return it }
        if (!initing.compareAndSet(false, true)) {
            // Another caller is initializing; wait briefly for readiness.
            val waited = withTimeoutOrNull(timeoutMs.coerceAtLeast(2_000L)) {
                while (!ready.get()) {
                    withContext(Dispatchers.Main) { delay(100) }
                }
                true
            } ?: false
            return if (waited) webView else null
        }
        val context = appContext ?: run {
            initing.set(false)
            return null
        }
        val view = try {
            withContext(Dispatchers.Main.immediate) {
                createWebView(context)
            }
        } catch (cancelled: CancellationException) {
            initing.set(false)
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (view == null) {
            initing.set(false)
            return null
        }
        // Wait for the initial origin document to finish before evaluating JS.
        withTimeoutOrNull(timeoutMs.coerceAtLeast(3_000L)) {
            while (!ready.get()) {
                withContext(Dispatchers.Main) { delay(100) }
            }
        }
        initing.set(false)
        return if (ready.get()) view else {
            release()
            null
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context): WebView {
        val view = WebView(context)
        view.settings.javaScriptEnabled = true
        view.settings.domStorageEnabled = true
        view.settings.databaseEnabled = true
        view.settings.allowFileAccess = false
        view.settings.allowContentAccess = false
        view.settings.javaScriptCanOpenWindowsAutomatically = false
        // Standard Android Chromium WebView UA is kept untouched on purpose
        // (no curl/bot spoofing).
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(view, false)
        view.addJavascriptInterface(Bridge(), "FeederRedditBridge")
        view.webViewClient = object : WebViewClient() {
            override fun onPageFinished(v: WebView, url: String?) {
                if (url?.contains("reddit.com") == true) {
                    ready.set(true)
                }
            }
        }
        synchronized(lock) {
            webView = view
            ready.set(false)
        }
        view.loadUrl(ShredditProtocol.ORIGIN + "/")
        return view
    }

    private suspend fun fetchInternal(
        url: String,
        accept: String,
        timeoutMs: Long,
    ): ShredditHttpResponse {
        return try {
            withTimeoutOrNull(timeoutMs + 700L) {
                suspendCancellableCoroutine { cont ->
                    mainHandler.post {
                        val view = webView
                        if (view == null) {
                            if (cont.isActive) {
                                cont.resume(ShredditHttpResponse(errorCode = "NO_WEBVIEW"))
                            }
                            return@post
                        }
                        val id = "req_${requestCounter.incrementAndGet()}"
                        pending[id] = Pending(cont)
                        cont.invokeOnCancellation { pending.remove(id) }
                        val js = buildFetchJs(id, url, accept)
                        try {
                            view.evaluateJavascript(js, null)
                        } catch (error: Exception) {
                            pending.remove(id)
                            if (cont.isActive) {
                                cont.resume(ShredditHttpResponse(errorCode = "EVAL_FAILED"))
                            }
                        }
                    }
                }
            } ?: ShredditHttpResponse(errorCode = "TIMEOUT")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ShredditHttpResponse(errorCode = error.javaClass.simpleName)
        }
    }

    private fun buildFetchJs(id: String, url: String, accept: String): String {
        val idJs = JSONObject.quote(id)
        val urlJs = JSONObject.quote(url)
        val acceptJs = JSONObject.quote(accept)
        return """
            (function(){
              var id = $idJs;
              fetch($urlJs, {
                credentials: 'same-origin',
                headers: { 'Accept': $acceptJs }
              }).then(function(r){
                return r.text().then(function(text){
                  if (text.length > 1800000) text = text.slice(0, 1800000);
                  var retry = r.headers ? (r.headers.get('retry-after') || '') : '';
                  window.FeederRedditBridge.onResult(id, JSON.stringify({
                    status: r.status,
                    url: r.url || '',
                    body: text,
                    retryAfter: retry
                  }));
                });
              }).catch(function(e){
                window.FeederRedditBridge.onResult(id, JSON.stringify({
                  status: 0,
                  url: '',
                  error: String(e)
                }));
              });
            })();
        """.trimIndent()
    }

    /** Releases the pooled WebView (call on Disconnect / logout). */
    fun release() {
        val view = synchronized(lock) {
            ready.set(false)
            initing.set(false)
            val current = webView
            webView = null
            current
        }
        for ((id, p) in pending.entries.toList()) {
            pending.remove(id)
            if (p.continuation.isActive) {
                p.continuation.resume(ShredditHttpResponse(errorCode = "WEBVIEW_RELEASED"))
            }
        }
        if (view != null) {
            mainHandler.post {
                try {
                    view.removeJavascriptInterface("FeederRedditBridge")
                    view.stopLoading()
                    view.loadUrl("about:blank")
                    view.destroy()
                } catch (_: Exception) {
                    // Best-effort cleanup.
                }
            }
        }
    }
}
