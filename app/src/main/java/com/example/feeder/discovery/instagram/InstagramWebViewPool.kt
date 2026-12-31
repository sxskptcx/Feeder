package com.example.feeder.discovery.instagram

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/** Response returned by the same-origin Instagram WebView fetch executor. */
data class InstagramWebResponse(
    val status: Int = 0,
    val finalUrl: String = "",
    val body: String = "",
    val retryAfterSec: Long = 0L,
    val errorCode: String? = null,
)

/** One API call observed while the real Instagram search page was open. */
data class InstagramCapturedCall(
    val url: String,
    val method: String = "GET",
    val status: Int = 0,
    val finalUrl: String = "",
    val body: String = "",
    val topLevelKeys: String = "",
    val errorCode: String? = null,
    val requestBody: String = "",
    val requestHeaders: Map<String, String> = emptyMap(),
    val bodyLength: Int = 0,
)

/** Result of opening Instagram's real search page and observing its calls. */
data class InstagramSearchPageCapture(
    val pageUrl: String = "",
    val calls: List<InstagramCapturedCall> = emptyList(),
    val errorCode: String? = null,
)

/** Same-origin authenticated fetch adapter (Android: pooled offscreen WebView). */
interface InstagramWebExecutor {
    suspend fun currentUrl(timeoutMs: Long): String
    suspend fun fetchSameOrigin(
        url: String,
        csrfToken: String,
        timeoutMs: Long,
    ): InstagramWebResponse

    /** Replays the real frontend request shape (e.g. GraphQL POST) same-origin. */
    suspend fun fetchCaptured(
        url: String,
        csrfToken: String,
        method: String,
        body: String?,
        headers: Map<String, String>,
        timeoutMs: Long,
    ): InstagramWebResponse = fetchSameOrigin(url, csrfToken, timeoutMs)

    suspend fun captureSearchPage(
        query: String,
        csrfToken: String,
        timeoutMs: Long,
    ): InstagramSearchPageCapture
}

/**
 * Single pooled offscreen Chromium WebView loaded on https://www.instagram.com/.
 *
 * All creation / navigation / JS evaluation / destruction happens on the main
 * thread. Instagram cookies stay only in Android's WebView CookieManager; JS
 * runs same-origin fetch() with credentials:'include' so the real Chromium
 * TLS/HTTP fingerprint and live session cookies are used (never copied into
 * raw HTTP or logged).
 *
 * For fallback discovery, a read-only document-start hook observes the real
 * search page's own fetch/XHR calls (URL, method, status, top-level JSON keys,
 * and response body only when it contains Reels/video media). It never logs
 * request headers, cookies, or response bodies.
 */
object InstagramWebViewPool {
    private const val TAG = "InstagramWebView"
    private const val ORIGIN = "https://www.instagram.com/"
    private const val SEARCH_PAGE = "https://www.instagram.com/explore/search/keyword/?q="
    private const val BRIDGE_NAME = "FeederInstagramBridge"
    private const val MAX_BODY_CHARS = 1_900_000
    private const val MAX_CAPTURED_EVENTS = 40
    private const val MAX_CAPTURED_MEDIA_BYTES = 8_000_000
    private const val MAX_KEPT_SMALL_BODY = 8_192
    private const val MAX_KEPT_REQUEST_BODY = 500_000

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pending = ConcurrentHashMap<String, Pending>()
    private val requestCounter = AtomicLong(0L)
    private val lock = Any()
    private val operationMutex = Mutex()
    private val capturingSearch = AtomicBoolean(false)
    private val pageFinishedCounter = AtomicLong(0L)
    private val capturedCalls = ArrayList<CapturedPayload>()
    private val capturedMediaBytes = AtomicInteger(0)

    @Volatile
    private var webView: WebView? = null
    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var currentPageUrl: String = ""
    private val initing = AtomicBoolean(false)
    private val ready = AtomicBoolean(false)

    private data class CapturedPayload(
        val method: String,
        val url: String,
        val status: Int,
        val body: String,
        val topLevelKeys: String,
        val bodyLength: Int,
        val requestBody: String,
        val requestHeaders: Map<String, String>,
        val hasMedia: Boolean,
    )

    private class Pending(
        val continuation: kotlinx.coroutines.CancellableContinuation<InstagramWebResponse>,
    )

    private class Bridge {
        @JavascriptInterface
        fun onResult(id: String, payload: String) {
            mainHandler.post {
                val p = pending.remove(id) ?: return@post
                if (!p.continuation.isActive) return@post
                p.continuation.resume(parsePayload(payload))
            }
        }

        @JavascriptInterface
        fun onCaptured(payload: String) {
            if (!capturingSearch.get()) return
            val call = parseCapturedPayload(payload) ?: return
            synchronized(capturedCalls) {
                if (capturedCalls.size < MAX_CAPTURED_EVENTS) capturedCalls.add(call)
            }
        }
    }

    private fun parsePayload(payload: String): InstagramWebResponse = runCatching {
        val obj = JSONObject(payload)
        InstagramWebResponse(
            status = obj.optInt("status", 0),
            finalUrl = obj.optString("url", ""),
            body = obj.optString("body", ""),
            retryAfterSec = obj.optString("retryAfter", "").trim().toDoubleOrNull()
                ?.toLong()?.coerceAtLeast(0L) ?: 0L,
            errorCode = obj.optString("error", "").takeIf { it.isNotBlank() },
        )
    }.getOrElse {
        InstagramWebResponse(errorCode = "PARSE_RESPONSE")
    }

    private fun parseCapturedPayload(payload: String): CapturedPayload? = runCatching {
        val obj = JSONObject(payload)
        val url = obj.optString("url", "").trim()
        if (!isCandidateApiUrl(url)) return null
        val method = obj.optString("method", "GET").uppercase().ifBlank { "GET" }
        val status = obj.optInt("status", 0)
        val rawBody = obj.optString("body", "")
        val rawRequestBody = obj.optString("requestBody", "")
        val headers = LinkedHashMap<String, String>()
        obj.optJSONObject("headers")?.let { hdr ->
            val keys = hdr.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = hdr.optString(key, "")
                if (key.isNotBlank() && value.isNotBlank()) headers[key] = value
            }
        }
        val bodyHasMedia = rawBody.contains("video_versions") ||
            rawBody.contains("media_type") ||
            rawBody.contains("\"media_type\"")
        val keepBody = bodyHasMedia || rawBody.length <= MAX_KEPT_SMALL_BODY
        var keptBody = if (keepBody) rawBody else ""
        if (keptBody.isNotEmpty() && bodyHasMedia &&
            capturedMediaBytes.addAndGet(keptBody.length) > MAX_CAPTURED_MEDIA_BYTES
        ) {
            capturedMediaBytes.addAndGet(-keptBody.length)
            keptBody = ""
        }
        CapturedPayload(
            method = method,
            url = url,
            status = status,
            body = keptBody,
            topLevelKeys = InstagramCookiePolicy.topLevelJsonKeys(rawBody),
            bodyLength = rawBody.length,
            requestBody = if (bodyHasMedia) {
                rawRequestBody.take(MAX_KEPT_REQUEST_BODY)
            } else {
                ""
            },
            requestHeaders = headers,
            hasMedia = bodyHasMedia,
        )
    }.getOrNull()

    fun executor(context: Context): InstagramWebExecutor = object : InstagramWebExecutor {
        override suspend fun currentUrl(timeoutMs: Long): String {
            appContext = context.applicationContext
            return operationMutex.withLock {
                if (ensureReady(timeoutMs) == null) return@withLock ""
                val raw = evaluateJavascript("window.location.href", timeoutMs)
                decodeJsString(raw).orEmpty().ifBlank { currentPageUrl }
            }
        }

        override suspend fun fetchSameOrigin(
            url: String,
            csrfToken: String,
            timeoutMs: Long,
        ): InstagramWebResponse {
            appContext = context.applicationContext
            return operationMutex.withLock {
                if (ensureReady(timeoutMs) == null) {
                    return@withLock InstagramWebResponse(errorCode = "WEBVIEW_INIT_FAILED")
                }
                fetchInternal(url, csrfToken, timeoutMs)
            }
        }

        override suspend fun fetchCaptured(
            url: String,
            csrfToken: String,
            method: String,
            body: String?,
            headers: Map<String, String>,
            timeoutMs: Long,
        ): InstagramWebResponse {
            appContext = context.applicationContext
            return operationMutex.withLock {
                if (ensureReady(timeoutMs) == null) {
                    return@withLock InstagramWebResponse(errorCode = "WEBVIEW_INIT_FAILED")
                }
                fetchInternal(
                    url = url,
                    csrfToken = csrfToken,
                    timeoutMs = timeoutMs,
                    method = method,
                    body = body,
                    extraHeaders = headers,
                )
            }
        }

        override suspend fun captureSearchPage(
            query: String,
            csrfToken: String,
            timeoutMs: Long,
        ): InstagramSearchPageCapture {
            appContext = context.applicationContext
            return operationMutex.withLock {
                if (ensureReady(timeoutMs) == null) {
                    return@withLock InstagramSearchPageCapture(errorCode = "WEBVIEW_INIT_FAILED")
                }
                captureSearchInternal(query, csrfToken, timeoutMs)
            }
        }
    }

    private suspend fun ensureReady(timeoutMs: Long): WebView? {
        webView?.let { if (ready.get()) return it }
        if (!initing.compareAndSet(false, true)) {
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
        // Keep Android's standard Chromium WebView UA untouched (no bot spoof).
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(view, true)
        view.addJavascriptInterface(Bridge(), BRIDGE_NAME)
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(
                    view,
                    IG_CAPTURE_HOOK_JS,
                    setOf("https://www.instagram.com"),
                )
            } else {
                Log.w(TAG, "DOCUMENT_START_SCRIPT unsupported; search page capture hook unavailable")
            }
        } catch (error: Exception) {
            Log.w(TAG, "capture hook install failed: ${error.javaClass.simpleName}")
        }
        view.webViewClient = object : WebViewClient() {
            override fun onPageStarted(v: WebView?, url: String?, favicon: Bitmap?) {
                if (!url.isNullOrBlank()) currentPageUrl = url
            }

            override fun onPageFinished(v: WebView?, url: String?) {
                if (!url.isNullOrBlank()) currentPageUrl = url
                if (url?.contains("instagram.com", ignoreCase = true) == true) {
                    runCatching { CookieManager.getInstance().flush() }
                    pageFinishedCounter.incrementAndGet()
                    ready.set(true)
                }
            }

            override fun doUpdateVisitedHistory(v: WebView?, url: String?, isReload: Boolean) {
                if (!url.isNullOrBlank()) currentPageUrl = url
            }
        }
        synchronized(lock) {
            webView = view
            ready.set(false)
            currentPageUrl = ""
        }
        view.loadUrl(ORIGIN)
        return view
    }

    private fun hasCapturedMedia(): Boolean = synchronized(capturedCalls) {
        capturedCalls.any { it.hasMedia }
    }

    private fun isCandidateApiUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.startsWith("https://www.instagram.com/")) return false
        if (lower.contains(".js") || lower.contains(".css") || lower.contains(".png") ||
            lower.contains(".jpg") || lower.contains(".jpeg") || lower.contains(".webp") ||
            lower.contains(".woff") || lower.contains(".svg") || lower.contains(".ico")
        ) {
            return false
        }
        return lower.contains("/api/") || lower.contains("/graphql") || lower.contains("/ajax/")
    }

    private suspend fun fetchInternal(
        url: String,
        csrfToken: String,
        timeoutMs: Long,
        method: String = "GET",
        body: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): InstagramWebResponse {
        if (!InstagramCookiePolicy.isSameOriginInstagramUrl(url)) {
            return InstagramWebResponse(errorCode = "NOT_SAME_ORIGIN")
        }
        return try {
            withTimeoutOrNull(timeoutMs + 700L) {
                suspendCancellableCoroutine { cont ->
                    mainHandler.post {
                        val view = webView
                        if (view == null) {
                            if (cont.isActive) {
                                cont.resume(InstagramWebResponse(errorCode = "NO_WEBVIEW"))
                            }
                            return@post
                        }
                        val id = "req_${requestCounter.incrementAndGet()}"
                        pending[id] = Pending(cont)
                        cont.invokeOnCancellation { pending.remove(id) }
                        val js = buildFetchJs(id, url, csrfToken, method, body, extraHeaders)
                        try {
                            view.evaluateJavascript(js, null)
                        } catch (error: Exception) {
                            pending.remove(id)
                            if (cont.isActive) {
                                cont.resume(
                                    InstagramWebResponse(errorCode = error.javaClass.simpleName),
                                )
                            }
                        }
                    }
                }
            } ?: InstagramWebResponse(errorCode = "TIMEOUT")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            InstagramWebResponse(errorCode = error.javaClass.simpleName)
        }
    }

    private fun buildFetchJs(
        id: String,
        url: String,
        csrfToken: String,
        method: String = "GET",
        body: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): String {
        val idJs = JSONObject.quote(id)
        val urlJs = JSONObject.quote(url)
        val csrfJs = JSONObject.quote(csrfToken)
        val methodJs = JSONObject.quote(method.uppercase().ifBlank { "GET" })
        val bodyJs = if (body != null) JSONObject.quote(body) else "null"
        val extraHeadersJson = JSONObject().apply {
            extraHeaders.forEach { (name, value) ->
                val lower = name.lowercase()
                val forbidden = lower == "cookie" || lower == "host" ||
                    lower == "content-length" || lower == "origin" ||
                    lower == "referer" || lower == "connection" ||
                    lower == "accept-encoding" || lower == "user-agent"
                if (!forbidden && name.isNotBlank() && value.isNotBlank()) put(name, value)
            }
        }.toString()
        val maxBodyJs = MAX_BODY_CHARS.toString()
        return """
            (function(){
              var id = $idJs;
              var loc = '';
              try { loc = String(window.location.href || ''); } catch (e) { loc = ''; }
              var lower = loc.toLowerCase();
              if (lower.indexOf('/accounts/login') >= 0 || lower.indexOf('/challenge') >= 0) {
                window.$BRIDGE_NAME.onResult(id, JSON.stringify({
                  status: 0, url: loc, body: '', error: 'LOGIN_OR_CHALLENGE_PAGE'
                }));
                return;
              }
              var csrf = $csrfJs;
              if (!csrf) {
                try {
                  var match = document.cookie.match(/(?:^|;\s*)csrftoken=([^;]*)/);
                  csrf = match ? decodeURIComponent(match[1]) : '';
                } catch (e) { csrf = ''; }
              }
              var claim = '0';
              try { claim = sessionStorage.getItem('www-claim-v2') || '0'; } catch (e) { claim = '0'; }
              var headers = {
                'X-IG-App-ID': '936619743392459',
                'X-IG-WWW-Claim': claim,
                'X-CSRFToken': csrf,
                'X-ASBD-ID': '129477',
                'X-Requested-With': 'XMLHttpRequest',
                'Accept': '*/*'
              };
              var extra = $extraHeadersJson;
              for (var k in extra) {
                if (Object.prototype.hasOwnProperty.call(extra, k)) headers[k] = extra[k];
              }
              var init = {
                method: $methodJs,
                credentials: 'include',
                headers: headers
              };
              var requestBody = $bodyJs;
              if (requestBody !== null) init.body = requestBody;
              fetch($urlJs, init).then(function(r){
                return r.text().then(function(text){
                  if (text.length > $maxBodyJs) text = text.slice(0, $maxBodyJs);
                  var retry = r.headers ? (r.headers.get('retry-after') || '') : '';
                  window.$BRIDGE_NAME.onResult(id, JSON.stringify({
                    status: r.status,
                    url: r.url || loc,
                    body: text,
                    retryAfter: retry
                  }));
                });
              }).catch(function(e){
                window.$BRIDGE_NAME.onResult(id, JSON.stringify({
                  status: 0,
                  url: loc,
                  body: '',
                  error: String(e)
                }));
              });
            })();
        """.trimIndent()
    }

    private suspend fun captureSearchInternal(
        query: String,
        @Suppress("UNUSED_PARAMETER") csrfToken: String,
        timeoutMs: Long,
    ): InstagramSearchPageCapture {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val searchUrl = SEARCH_PAGE + encoded
        val before = pageFinishedCounter.get()
        synchronized(capturedCalls) { capturedCalls.clear() }
        capturedMediaBytes.set(0)
        val startedAt = SystemClock.elapsedRealtime()
        val effectiveTimeout = timeoutMs.coerceIn(1_500L, 9_000L)
        val hardEnd = startedAt + effectiveTimeout
        capturingSearch.set(true)
        try {
            mainHandler.post {
                runCatching { webView?.loadUrl(searchUrl) }
            }
            val pageEnd = minOf(hardEnd, startedAt + 5_000L)
            while (SystemClock.elapsedRealtime() < pageEnd &&
                pageFinishedCounter.get() <= before &&
                !hasCapturedMedia()
            ) {
                delay(100)
            }
            // Stop as soon as a media-bearing frontend response is captured;
            // otherwise wait a bounded window for Instagram's own API calls.
            val mediaEnd = minOf(hardEnd, SystemClock.elapsedRealtime() + 4_500L)
            while (SystemClock.elapsedRealtime() < mediaEnd && !hasCapturedMedia()) {
                delay(150)
            }
            if (hasCapturedMedia()) delay(200)
        } finally {
            capturingSearch.set(false)
        }
        val pageUrl = decodeJsString(evaluateJavascript("window.location.href", 1_500L))
            .orEmpty()
            .ifBlank { currentPageUrl }
        val snapshot = synchronized(capturedCalls) { capturedCalls.toList() }
        val calls = snapshot.map { payload ->
            InstagramCapturedCall(
                url = payload.url,
                method = payload.method,
                status = payload.status,
                finalUrl = payload.url,
                body = payload.body,
                topLevelKeys = payload.topLevelKeys,
                requestBody = payload.requestBody,
                requestHeaders = payload.requestHeaders,
                bodyLength = payload.bodyLength,
            )
        }
        Log.i(TAG, "search page captured calls=${calls.size} page=${InstagramCookiePolicy.sanitizeUrlForLog(pageUrl)}")
        return InstagramSearchPageCapture(pageUrl = pageUrl, calls = calls)
    }

    private suspend fun evaluateJavascript(js: String, timeoutMs: Long): String? =
        try {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(500L)) {
                suspendCancellableCoroutine<String?> { cont ->
                    mainHandler.post {
                        val view = webView
                        if (view == null) {
                            if (cont.isActive) cont.resume(null)
                            return@post
                        }
                        try {
                            view.evaluateJavascript(js) { raw ->
                                if (cont.isActive) cont.resume(raw)
                            }
                        } catch (_: Exception) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }

    private fun decodeJsString(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return runCatching {
            val value = JSONTokener(raw).nextValue()
            (value as? String) ?: raw
        }.getOrDefault(raw)
    }

    /** Releases the pooled WebView (call on Disconnect / logout / fresh login). */
    fun release() {
        capturingSearch.set(false)
        synchronized(capturedCalls) { capturedCalls.clear() }
        capturedMediaBytes.set(0)
        val view = synchronized(lock) {
            ready.set(false)
            initing.set(false)
            currentPageUrl = ""
            val current = webView
            webView = null
            current
        }
        for ((id, p) in pending.entries.toList()) {
            pending.remove(id)
            if (p.continuation.isActive) {
                p.continuation.resume(InstagramWebResponse(errorCode = "WEBVIEW_RELEASED"))
            }
        }
        if (view != null) {
            mainHandler.post {
                try {
                    view.removeJavascriptInterface(BRIDGE_NAME)
                    view.stopLoading()
                    view.loadUrl("about:blank")
                    view.destroy()
                } catch (_: Exception) {
                    // Best-effort cleanup.
                }
            }
        }
    }

    private const val IG_CAPTURE_HOOK_JS = """
        (function(){
          try {
            if (window.__feederIgCaptureInstalled) return;
            window.__feederIgCaptureInstalled = true;
            var MAX = $MAX_BODY_CHARS;
            function absUrl(u) {
              try { return new URL(String(u || ''), location.href).href; }
              catch(e) { return String(u || ''); }
            }
            function safeHeaderKey(k) {
              var lower = String(k || '').toLowerCase();
              return lower.indexOf('cookie') < 0 && lower.indexOf('csrf') < 0 &&
                lower.indexOf('session') < 0 && lower.indexOf('token') < 0 &&
                lower.indexOf('auth') < 0 && lower.indexOf('pass') < 0 &&
                lower.indexOf('secret') < 0;
            }
            function cleanHeaders(h) {
              var out = {};
              try {
                if (!h) return out;
                if (typeof Headers !== 'undefined' && h instanceof Headers) {
                  h.forEach(function(v,k){ if (safeHeaderKey(k)) out[k] = String(v); });
                } else if (Array.isArray(h)) {
                  for (var i = 0; i < h.length; i++) {
                    if (h[i] && h[i].length >= 2 && safeHeaderKey(h[i][0])) out[h[i][0]] = String(h[i][1]);
                  }
                } else if (typeof h === 'object') {
                  for (var k in h) {
                    if (Object.prototype.hasOwnProperty.call(h, k) && safeHeaderKey(k)) out[k] = String(h[k]);
                  }
                }
              } catch(e) {}
              return out;
            }
            function send(method, url, status, body, reqBody, headers) {
              try {
                if (!window.FeederInstagramBridge || !window.FeederInstagramBridge.onCaptured) return;
                if (!url) return;
                var u = absUrl(url);
                if (u.indexOf('https://www.instagram.com/') !== 0) return;
                if (u.indexOf('/api/') < 0 && u.indexOf('/graphql') < 0 && u.indexOf('/ajax/') < 0) return;
                var text = body == null ? '' : String(body);
                if (text.length > MAX) text = text.slice(0, MAX);
                var req = reqBody == null ? '' : String(reqBody);
                if (req.length > MAX) req = req.slice(0, MAX);
                window.FeederInstagramBridge.onCaptured(JSON.stringify({
                  method: method || 'GET',
                  url: u,
                  status: status || 0,
                  body: text,
                  requestBody: req,
                  headers: headers || {}
                }));
              } catch(e) {}
            }
            var origFetch = window.fetch;
            if (typeof origFetch === 'function') {
              window.fetch = function(input, init) {
                var method = 'GET';
                var url = '';
                var reqBody = '';
                var headers = {};
                try {
                  if (init && init.method) method = String(init.method);
                  else if (input && input.method) method = String(input.method);
                  if (typeof input === 'string') url = input;
                  else if (input && input.url) url = input.url;
                  url = absUrl(url);
                  if (init) {
                    headers = cleanHeaders(init.headers);
                    if (typeof init.body === 'string') reqBody = init.body;
                    else if (typeof URLSearchParams !== 'undefined' && init.body instanceof URLSearchParams) reqBody = init.body.toString();
                  } else if (input && input.headers) {
                    headers = cleanHeaders(input.headers);
                  }
                } catch(e) {}
                var p = origFetch.apply(this, arguments);
                try {
                  p.then(function(r){
                    try {
                      var finalUrl = '';
                      try { finalUrl = r.url || url; } catch(e) { finalUrl = url; }
                      r.clone().text().then(function(text){
                        send(method, finalUrl, r.status, text, reqBody, headers);
                      }).catch(function(){
                        send(method, finalUrl, r.status, '', reqBody, headers);
                      });
                    } catch(e) {}
                  }).catch(function(){});
                } catch(e) {}
                return p;
              };
            }
            var XHR = window.XMLHttpRequest;
            if (XHR && XHR.prototype) {
              var origOpen = XHR.prototype.open;
              var origSend = XHR.prototype.send;
              var origSetHeader = XHR.prototype.setRequestHeader;
              XHR.prototype.open = function(method, url) {
                try {
                  this.__feederMethod = method;
                  this.__feederUrl = absUrl(url);
                  this.__feederHeaders = {};
                } catch(e) {}
                return origOpen.apply(this, arguments);
              };
              XHR.prototype.setRequestHeader = function(name, value) {
                try {
                  if (this.__feederHeaders && safeHeaderKey(name)) {
                    this.__feederHeaders[name] = String(value);
                  }
                } catch(e) {}
                return origSetHeader.apply(this, arguments);
              };
              XHR.prototype.send = function(body) {
                try {
                  var xhr = this;
                  var reqBody = (typeof body === 'string') ? body : '';
                  if (!reqBody && typeof URLSearchParams !== 'undefined' && body instanceof URLSearchParams) {
                    reqBody = body.toString();
                  }
                  xhr.addEventListener('loadend', function() {
                    try {
                      var text = '';
                      try {
                        var rt = xhr.responseType;
                        if (!rt || rt === 'text') text = xhr.responseText || '';
                      } catch(e) {}
                      var finalUrl = xhr.responseURL || xhr.__feederUrl || '';
                      send(xhr.__feederMethod || 'GET', finalUrl, xhr.status || 0, text, reqBody, xhr.__feederHeaders || {});
                    } catch(e) {}
                  });
                } catch(e) {}
                return origSend.apply(this, arguments);
              };
            }
          } catch(e) {}
        })();
    """
}
