package com.example.feeder.discovery.instagram

import android.util.Log
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.net.URLEncoder
import kotlin.math.min

/**
 * Cookie-authenticated Instagram discovery through the same-origin
 * www.instagram.com WebView session.
 *
 * - Never called when the opt-in session is LOGGED_OUT/EXPIRED_OR_CHALLENGED.
 * - Uses same-origin fetch() inside the pooled offscreen WebView loaded on
 *   https://www.instagram.com/ (real Chromium cookies/TLS, credentials
 *   included, X-IG-WWW-Claim from sessionStorage, X-CSRFToken, X-IG-App-ID).
 * - Never probes accounts/current_user (which rejects logged-in web sessions).
 * - Confirms liveness via cookies (sessionid + ds_user_id), a non-login /
 *   non-challenge page URL, and an actual same-origin search response.
 * - Explicit login_required/challenge markers or redirects expire immediately;
 *   a single 401/403 does not poison the session (repeated failures do);
 *   429 is a cooldown, never expiry.
 * - Never logs cookie values or request headers.
 */
class InstagramAuthenticatedFetcher(
    private val sessionState: () -> InstagramSessionState = { InstagramSessionStore.current.state },
    private val cookieJar: () -> InstagramCookieJar = { InstagramSessionStore.currentJar() },
    private val onExpired: suspend (String) -> Unit = { reason ->
        InstagramSessionStore.markExpiredOrChallenged(reason)
    },
    private val executor: InstagramWebExecutor,
    private val pacingDelayMs: Long = DEFAULT_PACING_DELAY_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val sessionEpoch: () -> Long = { InstagramSessionStore.currentSessionEpoch() },
    private val authFailureThreshold: Int = InstagramAuthFailureGate.DEFAULT_THRESHOLD,
    private val authFailureWindowMs: Long = InstagramAuthFailureGate.DEFAULT_WINDOW_MS,
    private val debugStaleEndpointOnce: () -> Boolean = { false },
) {
    private val authFailureGate = InstagramAuthFailureGate(
        threshold = authFailureThreshold,
        windowMs = authFailureWindowMs,
    )

    @Volatile
    private var lastRequestAtMs: Long = 0L

    @Volatile
    private var cooldownUntilMs: Long = 0L

    @Volatile
    private var debugStalePending: Boolean = false

    fun cooldownRemainingMs(now: Long = clockMs()): Long =
        (cooldownUntilMs - now).coerceAtLeast(0L)

    private enum class TermEncoding { PLUS, PERCENT, RAW }

    private data class DiscoveredSearchEndpoint(
        val urlTemplate: String,
        val urlEncoding: TermEncoding,
        val method: String,
        val bodyTemplate: String?,
        val bodyEncoding: TermEncoding,
        val headers: Map<String, String>,
    )

    @Volatile
    private var discoveredEndpoint: DiscoveredSearchEndpoint? = null

    private var seenEpoch: Long = Long.MIN_VALUE

    private fun syncSessionEpoch() {
        val epoch = sessionEpoch()
        synchronized(this) {
            if (epoch != seenEpoch) {
                seenEpoch = epoch
                authFailureGate.reset()
                cooldownUntilMs = 0L
                discoveredEndpoint = null
            }
        }
    }

    /**
     * Local liveness guard: connected state + complete session cookies. The
     * WebView page URL and real search response are checked in [fetch].
     */
    suspend fun validate(): Boolean {
        syncSessionEpoch()
        val state = sessionState()
        if (!InstagramCookiePolicy.shouldFetch(state)) return false
        val jar = cookieJar()
        if (!InstagramCookiePolicy.isComplete(jar)) {
            logWarn("Instagram skip incomplete cookie jar")
            onExpired("COOKIES_MISSING")
            return false
        }
        return true
    }

    suspend fun fetch(
        queries: List<String>,
        limit: Int,
        deadlineAtMs: Long? = null,
    ): List<FeedItem> {
        syncSessionEpoch()
        val state = sessionState()
        if (!InstagramCookiePolicy.shouldFetch(state)) {
            logInfo("Instagram skip state=${state.name}")
            return emptyList()
        }
        val jar = cookieJar()
        if (!InstagramCookiePolicy.isComplete(jar)) {
            logWarn("Instagram skip incomplete cookie jar")
            onExpired("COOKIES_MISSING")
            return emptyList()
        }
        if (limit <= 0) return emptyList()
        val terms = queries.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .take(MAX_QUERIES_PER_FETCH)
            .toList()
        if (terms.isEmpty()) return emptyList()
        val csrf = InstagramCookiePolicy.csrfToken(jar)
        val maxItems = limit.coerceIn(1, MAX_ITEMS_PER_FETCH)
        // Fair per-term share so a multi-topic menu is not dominated by the
        // first term's 24-item top_serp response.
        val perTermCap = if (terms.size > 1) {
            ((maxItems + terms.size - 1) / terms.size).coerceAtLeast(4)
        } else {
            maxItems
        }
        if (debugStaleEndpointOnce()) {
            discoveredEndpoint = DiscoveredSearchEndpoint(
                urlTemplate = InstagramDebugHooks.STALE_GRAPHQL_URL,
                urlEncoding = TermEncoding.PLUS,
                method = "POST",
                bodyTemplate = "variables=%7B%22query%22%3A%22{query}%22%7D&doc_id=${InstagramDebugHooks.STALE_DOC_ID}",
                bodyEncoding = TermEncoding.PLUS,
                headers = mapOf("Content-Type" to "application/x-www-form-urlencoded"),
            )
            debugStalePending = true
            logWarn("Instagram DEBUG hook armed: forcing one stale GraphQL doc_id response")
        }
        val out = LinkedHashMap<String, FeedItem>()
        var requests = 0
        var discoveryAttempts = 0
        var authExpired = false
        var throttled = false

        fun deadlineReached(marginMs: Long = 300L): Boolean =
            deadlineAtMs != null && clockMs() >= deadlineAtMs - marginMs

        suspend fun waitForPacing(): Boolean {
            if (deadlineReached()) return false
            val now = clockMs()
            val since = now - lastRequestAtMs
            if (lastRequestAtMs > 0L && pacingDelayMs > 0L && since < pacingDelayMs) {
                val remaining = deadlineAtMs?.let { it - clockMs() } ?: Long.MAX_VALUE
                val pause = min(pacingDelayMs - since, (remaining - 200L).coerceAtLeast(0L))
                if (pause > 0L) delay(pause)
            }
            if (deadlineReached()) return false
            lastRequestAtMs = clockMs()
            return true
        }

        suspend fun tripIfRepeatedAuth(status: Int, url: String): Boolean {
            if (!InstagramCookiePolicy.isRepeatedAuthFailureStatus(status)) return false
            val tripped = authFailureGate.recordFailure(clockMs())
            logWarn(
                "Instagram auth signal status=$status count=${authFailureGate.count()} " +
                    "tripped=$tripped url=${InstagramCookiePolicy.sanitizeUrlForLog(url)}",
            )
            if (!tripped) return false
            val reason = if (status == 401) "HTTP_401" else "HTTP_403"
            authExpired = true
            onExpired(reason)
            return true
        }

        suspend fun performRequest(
            url: String,
            method: String = "GET",
            body: String? = null,
            headers: Map<String, String> = emptyMap(),
        ): InstagramWebResponse? {
            if (authExpired || throttled || requests >= MAX_REQUESTS_PER_RUN) return null
            if (clockMs() < cooldownUntilMs) {
                throttled = true
                logInfo("Instagram cooldown active remainingMs=${cooldownUntilMs - clockMs()}")
                return null
            }
            if (!waitForPacing()) return null
            val remaining = deadlineAtMs
                ?.let { (it - clockMs()).coerceAtLeast(500L) }
                ?: PER_FETCH_TIMEOUT_MS.toLong()
            val timeoutMs = min(PER_FETCH_TIMEOUT_MS.toLong(), remaining).toInt()
                .coerceAtLeast(500)
            requests++
            val response = if (debugStalePending &&
                InstagramDebugHooks.isStaleDebugRequest(url, method, body)
            ) {
                debugStalePending = false
                logWarn(
                    "Instagram DEBUG hook returning synthetic HTTP 200 data:null " +
                        "url=${InstagramCookiePolicy.sanitizeUrlForLog(url)}",
                )
                InstagramWebResponse(
                    status = 200,
                    finalUrl = url,
                    body = InstagramDebugHooks.forcedStaleResponseBody(),
                )
            } else try {
                if (method.equals("GET", ignoreCase = true) && body == null && headers.isEmpty()) {
                    executor.fetchSameOrigin(url, csrf, timeoutMs.toLong())
                } else {
                    executor.fetchCaptured(url, csrf, method, body, headers, timeoutMs.toLong())
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logWarn(
                    "Instagram same-origin fetch failed: ${error.javaClass.simpleName} " +
                        "method=$method url=${InstagramCookiePolicy.sanitizeUrlForLog(url)}",
                )
                return null
            }
            val finalUrl = response.finalUrl.ifBlank { url }
            if (!InstagramCookiePolicy.isSameOriginInstagramUrl(finalUrl)) {
                logWarn(
                    "Instagram fetch left www.instagram.com finalUrl=" +
                        InstagramCookiePolicy.sanitizeUrlForLog(finalUrl),
                )
                return null
            }
            val explicitReason = InstagramCookiePolicy.explicitAuthFailureReason(
                response.status,
                finalUrl,
                response.body,
            )
            if (explicitReason != null) {
                logWarn(
                    "Instagram auth failure reason=$explicitReason status=${response.status} " +
                        "url=${InstagramCookiePolicy.sanitizeUrlForLog(finalUrl)}",
                )
                authExpired = true
                onExpired(explicitReason)
                return null
            }
            if (!response.errorCode.isNullOrBlank()) {
                logWarn(
                    "Instagram same-origin error=${response.errorCode} " +
                        "url=${InstagramCookiePolicy.sanitizeUrlForLog(finalUrl)}",
                )
                return response
            }
            if (response.status == 429) {
                val retryMs = response.retryAfterSec.coerceAtLeast(0L) * 1_000L
                val backoff = retryMs.coerceIn(MIN_429_COOLDOWN_MS, MAX_429_COOLDOWN_MS)
                cooldownUntilMs = clockMs() + backoff
                throttled = true
                logWarn(
                    "Instagram throttled status=429 cooldownMs=$backoff " +
                        "url=${InstagramCookiePolicy.sanitizeUrlForLog(finalUrl)}",
                )
                return response
            }
            if (InstagramCookiePolicy.isRepeatedAuthFailureStatus(response.status)) {
                if (tripIfRepeatedAuth(response.status, finalUrl)) return null
                return response
            }
            if (response.status in 200..299) {
                authFailureGate.reset()
                logInfo(
                    "Instagram same-origin resp method=$method status=${response.status} " +
                        "len=${response.body.length} url=${InstagramCookiePolicy.sanitizeUrlForLog(finalUrl)}",
                )
            } else {
                logWarn(
                    "Instagram same-origin method=$method status=${response.status} " +
                        "keys=${InstagramCookiePolicy.topLevelJsonKeys(response.body)} " +
                        "url=${InstagramCookiePolicy.sanitizeUrlForLog(finalUrl)}",
                )
            }
            return response
        }

        suspend fun discoverSearchPage(
            term: String,
            wanted: Int,
        ): List<FeedItem> {
            if (discoveryAttempts >= MAX_DISCOVERY_ATTEMPTS) return emptyList()
            if (requests >= MAX_REQUESTS_PER_RUN) return emptyList()
            discoveryAttempts++
            val budget = deadlineAtMs
                ?.let { (it - clockMs()).coerceAtLeast(1_500L) }
                ?: SEARCH_PAGE_TIMEOUT_MS
            val timeoutMs = minOf(SEARCH_PAGE_TIMEOUT_MS, budget)
                .coerceIn(1_500L, SEARCH_PAGE_TIMEOUT_MS)
            val capture = try {
                executor.captureSearchPage(term, csrf, timeoutMs)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logWarn("Instagram search page capture failed: ${error.javaClass.simpleName}")
                return emptyList()
            }
            if (capture.pageUrl.isNotBlank()) {
                logInfo(
                    "Instagram search page url=" +
                        InstagramCookiePolicy.sanitizeUrlForLog(capture.pageUrl),
                )
                if (InstagramCookiePolicy.isLoginOrChallengeUrl(capture.pageUrl)) {
                    val reason = InstagramCookiePolicy.explicitAuthFailureReason(
                        0,
                        capture.pageUrl,
                        "",
                    ) ?: "LOGIN_REDIRECT"
                    logWarn(
                        "Instagram search page redirected reason=$reason url=" +
                            InstagramCookiePolicy.sanitizeUrlForLog(capture.pageUrl),
                    )
                    authExpired = true
                    onExpired(reason)
                    return emptyList()
                }
            }
            if (!capture.errorCode.isNullOrBlank()) {
                logWarn("Instagram search page capture error=${capture.errorCode}")
            }
            val found = ArrayList<FeedItem>()
            var endpointCandidate: DiscoveredSearchEndpoint? = null
            for (call in capture.calls) {
                val finalUrl = call.finalUrl.ifBlank { call.url }
                val explicit = InstagramCookiePolicy.explicitAuthFailureReason(
                    call.status,
                    finalUrl,
                    call.body,
                )
                if (explicit != null) {
                    logWarn(
                        "Instagram search API auth reason=$explicit status=${call.status} " +
                            "url=${InstagramCookiePolicy.sanitizeUrlForLog(call.url)}",
                    )
                    authExpired = true
                    onExpired(explicit)
                    return emptyList()
                }
                val keys = call.topLevelKeys.ifBlank {
                    InstagramCookiePolicy.topLevelJsonKeys(call.body)
                }
                val headerNames = call.requestHeaders.keys.sorted().joinToString(",")
                logInfo(
                    "Instagram search API url=${InstagramCookiePolicy.sanitizeUrlForLog(call.url)} " +
                        "method=${call.method} status=${call.status} keys=$keys " +
                        "len=${call.bodyLength.coerceAtLeast(call.body.length)} " +
                        "req=${InstagramCookiePolicy.describeRequestBodyForLog(call.requestBody)} " +
                        "reqHeaders=$headerNames error=${call.errorCode ?: "-"}",
                )
                if (call.status in 200..299) {
                    authFailureGate.reset()
                } else if (call.status == 401 || call.status == 403) {
                    if (tripIfRepeatedAuth(call.status, finalUrl)) return emptyList()
                }
                if (call.status in 200..299 && call.body.isNotBlank()) {
                    val parsed = InstagramCookiePolicy.parseWebSearchItems(
                        call.body,
                        term,
                        wanted,
                    )
                    logInfo(
                        "Instagram search capture parsed=${parsed.size} shape=" +
                            InstagramCookiePolicy.describePayloadShape(call.body),
                    )
                    if (parsed.isNotEmpty()) {
                        if (found.isEmpty()) found += parsed
                        if (endpointCandidate == null) {
                            endpointCandidate = buildDiscoveredEndpoint(call, term)
                        }
                    }
                }
            }
            endpointCandidate?.let { endpoint ->
                discoveredEndpoint = endpoint
                logInfo(
                    "Instagram discovered search endpoint url=" +
                        "${InstagramCookiePolicy.sanitizeUrlForLog(endpoint.urlTemplate)} " +
                        "method=${endpoint.method} bodyTemplate=${endpoint.bodyTemplate != null} " +
                        "headers=${endpoint.headers.keys.sorted().joinToString(",")}",
                )
            }
            return found.take(wanted)
        }

        // Confirm the authenticated WebView is on www.instagram.com and not
        // parked on a login/challenge page before issuing the first search.
        val pageCheckTimeout = deadlineAtMs
            ?.let { (it - clockMs()).coerceIn(1_000L, PAGE_CHECK_TIMEOUT_MS) }
            ?: PAGE_CHECK_TIMEOUT_MS
        val initialPage = try {
            executor.currentUrl(pageCheckTimeout)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logWarn("Instagram webview currentUrl failed: ${error.javaClass.simpleName}")
            ""
        }
        if (initialPage.isNotBlank()) {
            if (InstagramCookiePolicy.isLoginOrChallengeUrl(initialPage)) {
                val reason = InstagramCookiePolicy.explicitAuthFailureReason(
                    0,
                    initialPage,
                    "",
                ) ?: "LOGIN_REDIRECT"
                logWarn(
                    "Instagram webview login/challenge reason=$reason url=" +
                        InstagramCookiePolicy.sanitizeUrlForLog(initialPage),
                )
                onExpired(reason)
                return emptyList()
            }
            logInfo(
                "Instagram webview page=" +
                    InstagramCookiePolicy.sanitizeUrlForLog(initialPage),
            )
        } else {
            logWarn("Instagram webview page unavailable; trying same-origin fetch")
        }

        for (term in terms) {
            if (out.size >= maxItems || requests >= MAX_REQUESTS_PER_RUN) break
            if (deadlineReached()) break
            val endpoint = discoveredEndpoint
            val source: String
            val response: InstagramWebResponse?
            if (endpoint != null) {
                source = "discovered"
                val urlTerm = encodeTerm(term, endpoint.urlEncoding)
                val searchUrl = if (endpoint.urlTemplate.contains("{query}")) {
                    endpoint.urlTemplate.replace("{query}", urlTerm)
                } else {
                    endpoint.urlTemplate
                }
                val body = endpoint.bodyTemplate?.replace(
                    "{query}",
                    encodeTerm(term, endpoint.bodyEncoding),
                )
                response = performRequest(
                    url = searchUrl,
                    method = endpoint.method,
                    body = body,
                    headers = endpoint.headers,
                )
            } else {
                source = "fbsearch-web"
                response = performRequest(fbsearchWebUrl(term))
            }
            if (authExpired || throttled) break
            var items: List<FeedItem> = emptyList()
            if (response != null && response.status in 200..299) {
                items = InstagramCookiePolicy.parseWebSearchItems(
                    response.body,
                    term,
                    minOf(perTermCap, maxItems - out.size),
                )
                logInfo(
                    "Instagram web search term=\"${term.take(60)}\" source=$source " +
                        "items=${items.size} keys=${InstagramCookiePolicy.topLevelJsonKeys(response.body)} " +
                        "shape=${InstagramCookiePolicy.describePayloadShape(response.body)}",
                )
            }
            // Rotation resilience: a cached discovered endpoint (e.g. a
            // GraphQL doc_id) can rotate and return 200 {"data":null,"errors"}
            // or HTTP 400/404. Any failed or empty discovered response drops
            // the cached template immediately and recaptures the live endpoint.
            val discoveredEndpointForTerm = source == "discovered"
            val endpointInvalid = discoveredEndpointForTerm && (
                response == null ||
                    response.status !in 200..299 ||
                    items.isEmpty()
                )
            if (endpointInvalid) {
                discoveredEndpoint = null
                logWarn(
                    "Instagram discovered endpoint invalidated (status=" +
                        "${response?.status ?: 0} items=${items.size}); will recapture",
                )
            }
            if (items.isEmpty() && !authExpired && !throttled &&
                (response == null ||
                    endpointInvalid ||
                    InstagramCookiePolicy.needsSearchPageFallback(response.status, response.body)) &&
                discoveryAttempts < MAX_DISCOVERY_ATTEMPTS &&
                requests < MAX_REQUESTS_PER_RUN
            ) {
                val discovered = discoverSearchPage(term, minOf(perTermCap, maxItems - out.size))
                if (authExpired) break
                if (discovered.isNotEmpty()) items = discovered
            }
            for (item in items) {
                if (out.size >= maxItems) break
                out.putIfAbsent(item.pageUrl, item)
            }
        }
        if (authExpired) return emptyList()
        logInfo(
            "Instagram auth fetched=${out.size} queries=${terms.size} requests=$requests " +
                "discoveryAttempts=$discoveryAttempts " +
                "cookies=${InstagramCookiePolicy.redactedNames(jar)}",
        )
        return out.values.take(maxItems)
    }

    private fun encodeTerm(term: String, encoding: TermEncoding): String {
        val plus = URLEncoder.encode(term, "UTF-8")
        return when (encoding) {
            TermEncoding.PLUS -> plus
            TermEncoding.PERCENT -> plus.replace("+", "%20")
            TermEncoding.RAW -> term
        }
    }

    private fun templateText(
        text: String,
        term: String,
        queryOnly: Boolean,
    ): Pair<String, TermEncoding>? {
        val head: String
        val tail: String
        if (queryOnly) {
            val queryIndex = text.indexOf('?')
            if (queryIndex < 0) return null
            head = text.substring(0, queryIndex + 1)
            tail = text.substring(queryIndex + 1)
        } else {
            head = ""
            tail = text
        }
        val plus = URLEncoder.encode(term, "UTF-8")
        val candidates = listOf(
            plus to TermEncoding.PLUS,
            plus.replace("+", "%20") to TermEncoding.PERCENT,
            term.trim() to TermEncoding.RAW,
        ).filter { it.first.isNotBlank() }.distinctBy { it.first }
        for ((candidate, encoding) in candidates) {
            if (tail.contains(candidate)) {
                return (head + tail.replace(candidate, "{query}")) to encoding
            }
        }
        return null
    }

    private fun replayHeaders(headers: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((name, value) in headers) {
            val lower = name.lowercase()
            if (name.isBlank() || value.isBlank()) continue
            if (lower == "content-length" || lower == "host" || lower == "origin" ||
                lower == "referer" || lower == "connection" || lower == "accept-encoding" ||
                lower == "user-agent" || lower.contains("cookie") || lower.contains("csrf") ||
                lower.contains("session") || lower.contains("token") || lower.contains("auth")
            ) {
                continue
            }
            out[name] = value
        }
        return out
    }

    private fun buildDiscoveredEndpoint(
        call: InstagramCapturedCall,
        term: String,
    ): DiscoveredSearchEndpoint? {
        if (!InstagramCookiePolicy.isSameOriginInstagramUrl(call.url)) return null
        val method = call.method.uppercase().ifBlank { "GET" }
        val urlTemplated = templateText(call.url, term, queryOnly = true)
        val bodyTemplated = if (call.requestBody.isNotBlank() &&
            method != "GET" && method != "HEAD"
        ) {
            templateText(call.requestBody, term, queryOnly = false)
        } else {
            null
        }
        if (urlTemplated == null && bodyTemplated == null) return null
        val urlTemplate = urlTemplated?.first ?: call.url
        val urlEncoding = urlTemplated?.second ?: TermEncoding.PLUS
        val bodyTemplate = bodyTemplated?.first
        val bodyEncoding = bodyTemplated?.second ?: TermEncoding.PLUS
        return DiscoveredSearchEndpoint(
            urlTemplate = urlTemplate,
            urlEncoding = urlEncoding,
            method = method,
            bodyTemplate = bodyTemplate,
            bodyEncoding = bodyEncoding,
            headers = replayHeaders(call.requestHeaders),
        )
    }

    private fun fbsearchWebUrl(term: String): String {
        val encoded = URLEncoder.encode(term, "UTF-8")
        return "https://www.instagram.com/api/v1/fbsearch/web/top_serp/" +
            "?query=$encoded&search_surface=top_search_page"
    }

    private fun logInfo(message: String) {
        runCatching { Log.i(TAG, message) }
    }

    private fun logWarn(message: String) {
        runCatching { Log.w(TAG, message) }
    }

    companion object {
        private const val TAG = "InstagramAuth"
        const val MAX_QUERIES_PER_FETCH = 3
        const val MAX_REQUESTS_PER_RUN = 5
        const val MAX_ITEMS_PER_FETCH = 24
        const val DEFAULT_PACING_DELAY_MS = 800L
        const val PER_FETCH_TIMEOUT_MS = 6_000
        private const val PAGE_CHECK_TIMEOUT_MS = 6_000L
        private const val SEARCH_PAGE_TIMEOUT_MS = 9_000L
        private const val MAX_DISCOVERY_ATTEMPTS = 2
        private const val MIN_429_COOLDOWN_MS = 30_000L
        private const val MAX_429_COOLDOWN_MS = 5L * 60L * 1_000L
    }
}

object InstagramAuthenticatedSource {
    @Volatile
    private var fetcher: InstagramAuthenticatedFetcher? = null

    @Volatile
    private var fetcherContext: android.content.Context? = null

    private fun fetcherOrNull(): InstagramAuthenticatedFetcher? {
        val context = InstagramSessionStore.applicationContextOrNull()
            ?: return fetcher
        val existing = fetcher
        if (existing != null && fetcherContext === context) return existing
        return synchronized(this) {
            val current = fetcher
            if (current != null && fetcherContext === context) {
                current
            } else {
                fetcherContext = context
                InstagramAuthenticatedFetcher(
                    executor = InstagramWebViewPool.executor(context),
                    debugStaleEndpointOnce = {
                        InstagramDebugHooks.consumeForceStaleOnce(context)
                    },
                ).also { fetcher = it }
            }
        }
    }

    suspend fun fetch(
        queries: List<String>,
        limit: Int,
        deadlineAtMs: Long? = null,
    ): List<FeedItem> = fetcherOrNull()?.fetch(queries, limit, deadlineAtMs).orEmpty()

    suspend fun validate(): Boolean = fetcherOrNull()?.validate() ?: false

    fun cooldownRemainingMs(nowMs: Long = System.currentTimeMillis()): Long =
        fetcherOrNull()?.cooldownRemainingMs(nowMs) ?: 0L

    /** Clears any pooled WebView + in-memory state on fresh login/logout. */
    fun release() {
        InstagramWebViewPool.release()
    }
}
