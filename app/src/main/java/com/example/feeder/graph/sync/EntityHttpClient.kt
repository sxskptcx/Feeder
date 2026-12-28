package com.example.feeder.graph.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.SocketTimeoutException
import java.net.URL
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.random.Random

/** Contactable User-Agent required by Wikimedia, MusicBrainz and Open Library. */
const val ENTITY_HTTP_USER_AGENT: String = "Feeder/1.0 (+https://github.com/sickskeptics/Feeder)"

/** Accept header accepting Apple's `text/javascript` JSON response type. */
const val ENTITY_HTTP_JSON_ACCEPT: String =
    "application/json, text/javascript;q=0.9, */*;q=0.1"

/** Parses `Retry-After` in delta-seconds or HTTP-date form. */
object RetryAfter {
    fun parseMs(raw: String?, nowMs: Long): Long {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return 0L
        val seconds = text.toLongOrNull()
        if (seconds != null) {
            if (seconds <= 0L) return 0L
            return if (seconds > Long.MAX_VALUE / 1_000L) Long.MAX_VALUE else seconds * 1_000L
        }
        val instantMs = parseHttpDateMs(text) ?: return 0L
        return (instantMs - nowMs).coerceAtLeast(0L)
    }

    private val RFC1123: DateTimeFormatter = DateTimeFormatter.RFC_1123_DATE_TIME
    private val RFC850: DateTimeFormatter =
        DateTimeFormatter.ofPattern("EEEE, dd-MMM-yy HH:mm:ss zzz", Locale.US)
    private val ASCTIME: DateTimeFormatter =
        DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss yyyy", Locale.US)

    private fun parseHttpDateMs(raw: String): Long? {
        val text = raw.replace(Regex("\\s+"), " ").trim()
        runCatching {
            ZonedDateTime.parse(text, RFC1123).toInstant().toEpochMilli()
        }.getOrNull()?.let { return it }
        runCatching {
            ZonedDateTime.parse(text, RFC850).toInstant().toEpochMilli()
        }.getOrNull()?.let { return it }
        runCatching {
            val parsed: java.time.LocalDateTime = LocalDateTime.parse(text, ASCTIME)
            parsed.toInstant(ZoneOffset.UTC).toEpochMilli()
        }.getOrNull()?.let { return it }
        runCatching {
            Instant.from(RFC1123.parse(text)).toEpochMilli()
        }.getOrNull()?.let { return it }
        return null
    }
}

private fun defaultRetryJitter(delayMs: Long): Long {
    val bound = (delayMs * 0.20).toLong().coerceAtLeast(1L)
    return Random.nextLong(-bound, bound + 1L)
}

/** Bounded exponential backoff with injectable deterministic jitter. */
data class RetryPolicy(
    val maxAttempts: Int = 3,
    val baseDelayMs: Long = 500L,
    val maxDelayMs: Long = 10_000L,
    val jitter: (attempt: Int, delayMs: Long) -> Long = { _, delay -> defaultRetryJitter(delay) },
) {
    fun delayMs(attempt: Int): Long {
        val exponent = (attempt - 1).coerceIn(0, 20)
        var delay = baseDelayMs.coerceAtLeast(0L)
        repeat(exponent) {
            delay = if (delay > Long.MAX_VALUE / 2L) Long.MAX_VALUE else delay * 2L
        }
        val bounded = delay.coerceAtMost(maxDelayMs.coerceAtLeast(0L))
        if (bounded <= 0L) return 0L
        val jittered = bounded + jitter(attempt.coerceAtLeast(1), bounded)
        return jittered.coerceIn(0L, maxDelayMs.coerceAtLeast(0L))
    }

    companion object {
        fun noRetry(): RetryPolicy = RetryPolicy(maxAttempts = 1, jitter = { _, _ -> 0L })
    }
}

data class EntityHttpPolicy(
    val userAgent: String = ENTITY_HTTP_USER_AGENT,
    val connectTimeoutMs: Int = 10_000,
    val readTimeoutMs: Int = 20_000,
    val maxBodyBytes: Int = 2 * 1024 * 1024,
    val maxRedirects: Int = 5,
    val retryPolicy: RetryPolicy = RetryPolicy(),
    /** Buckets whose requests must never retry automatically (Wikidata SPARQL timeouts). */
    val noRetryBuckets: Set<String> = setOf(EntityRatePolicies.WIKIDATA_SPARQL),
)

data class EntityHttpRequest(
    val url: String,
    val method: String = "GET",
    val body: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val bucket: String? = null,
    val accept: String = ENTITY_HTTP_JSON_ACCEPT,
    val contentType: String? = null,
    val ifNoneMatch: String? = null,
    val ifModifiedSince: String? = null,
    val connectTimeoutMs: Int? = null,
    val readTimeoutMs: Int? = null,
    val maxBodyBytes: Int? = null,
    val maxRedirects: Int? = null,
    val allowRetries: Boolean? = null,
    val retryPolicy: RetryPolicy? = null,
    val requireJsonResponse: Boolean = false,
    val followRedirects: Boolean = true,
)

object EntityContentTypes {
    private val JSON_TYPES = setOf(
        "application/json",
        "text/javascript",
        "application/javascript",
        "text/json",
    )

    fun isJson(contentType: String?): Boolean {
        val base = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            ?: return false
        if (base in JSON_TYPES) return true
        return base.endsWith("+json")
    }
}

/** Typed HTTP outcome; bodies are never included in failures/logs. */
sealed interface EntityHttpResult {
    val status: Int?
    val body: String
    val etag: String?
    val lastModified: String?
    val contentType: String?
    val finalUrl: String
    val retryAfterMs: Long
    val error: String?

    data class Success(
        override val status: Int,
        override val body: String,
        override val etag: String? = null,
        override val lastModified: String? = null,
        override val contentType: String? = null,
        override val finalUrl: String,
        override val retryAfterMs: Long = 0L,
    ) : EntityHttpResult {
        override val error: String? = null
    }

    data class NotModified(
        override val status: Int = 304,
        override val body: String = "",
        override val etag: String? = null,
        override val lastModified: String? = null,
        override val contentType: String? = null,
        override val finalUrl: String = "",
        override val retryAfterMs: Long = 0L,
    ) : EntityHttpResult {
        override val error: String? = null
    }

    data class Failure(
        override val status: Int? = null,
        override val error: String,
        override val body: String = "",
        override val etag: String? = null,
        override val lastModified: String? = null,
        override val contentType: String? = null,
        override val finalUrl: String = "",
        override val retryAfterMs: Long = 0L,
        val attempts: Int = 1,
        val retryable: Boolean = false,
    ) : EntityHttpResult
}

internal data class EntityHttpHop(
    val url: String,
    val method: String,
    val headers: Map<String, String>,
    val body: String?,
    val connectTimeoutMs: Int,
    val readTimeoutMs: Int,
    val maxBodyBytes: Int,
)

internal data class EntityHttpHopResponse(
    val status: Int,
    val body: String,
    val errorSnippet: String,
    val contentType: String?,
    val etag: String?,
    val lastModified: String?,
    val retryAfter: String?,
    val location: String?,
    val finalUrl: String,
)

internal class EntityResponseTooLargeException(val limitBytes: Int) :
    IOException("Response body exceeds $limitBytes bytes")

internal interface EntityHttpTransport {
    suspend fun send(hop: EntityHttpHop): EntityHttpHopResponse
}

/** Default transport on the JDK/Android [HttpURLConnection] stack already used by discovery. */
internal class UrlConnectionEntityHttpTransport : EntityHttpTransport {
    override suspend fun send(hop: EntityHttpHop): EntityHttpHopResponse =
        suspendCancellableCoroutine { cont ->
            val liveConnection = AtomicReference<HttpURLConnection?>(null)
            val future = httpExecutor.submit {
                var conn: HttpURLConnection? = null
                var healthy = false
                try {
                    conn = (URL(hop.url).openConnection() as HttpURLConnection).apply {
                        useCaches = false
                        instanceFollowRedirects = false
                        requestMethod = hop.method
                        connectTimeout = hop.connectTimeoutMs
                        readTimeout = hop.readTimeoutMs
                        for ((name, value) in hop.headers) setRequestProperty(name, value)
                    }
                    liveConnection.set(conn)
                    if (!cont.isActive) {
                        conn.disconnectQuietly()
                        return@submit
                    }
                    if (hop.body != null) {
                        conn.doOutput = true
                        conn.outputStream.use { it.write(hop.body.toByteArray(Charsets.UTF_8)) }
                    }
                    val status = conn.responseCode
                    val contentType = conn.getHeaderField("Content-Type")
                    val etag = conn.getHeaderField("ETag")
                    val lastModified = conn.getHeaderField("Last-Modified")
                    val retryAfter = conn.getHeaderField("Retry-After")
                    val location = conn.getHeaderField("Location")
                    val finalUrl = conn.url.toString()
                    val response = when {
                        status == 304 || status in 300..399 -> {
                            EntityHttpHopResponse(
                                status = status,
                                body = "",
                                errorSnippet = "",
                                contentType = contentType,
                                etag = etag,
                                lastModified = lastModified,
                                retryAfter = retryAfter,
                                location = location,
                                finalUrl = finalUrl,
                            )
                        }
                        status in 200..299 -> {
                            val contentLength = conn.contentLengthLong
                            if (contentLength > hop.maxBodyBytes.toLong()) {
                                throw EntityResponseTooLargeException(hop.maxBodyBytes)
                            }
                            val bytes = readBounded(conn.inputStream, hop.maxBodyBytes)
                            healthy = true
                            EntityHttpHopResponse(
                                status = status,
                                body = String(bytes, Charsets.UTF_8),
                                errorSnippet = "",
                                contentType = contentType,
                                etag = etag,
                                lastModified = lastModified,
                                retryAfter = retryAfter,
                                location = location,
                                finalUrl = finalUrl,
                            )
                        }
                        else -> {
                            val snippet = runCatching {
                                val stream = conn.errorStream ?: return@runCatching ""
                                val bytes = readBounded(
                                    stream,
                                    ERROR_SNIPPET_BYTES,
                                    allowTruncate = true,
                                )
                                String(bytes, Charsets.UTF_8)
                            }.getOrDefault("")
                            EntityHttpHopResponse(
                                status = status,
                                body = "",
                                errorSnippet = snippet,
                                contentType = contentType,
                                etag = etag,
                                lastModified = lastModified,
                                retryAfter = retryAfter,
                                location = location,
                                finalUrl = finalUrl,
                            )
                        }
                    }
                    if (cont.isActive) cont.resume(response) else conn.disconnectQuietly()
                } catch (error: Throwable) {
                    if (cont.isActive) cont.resumeWithException(error)
                } finally {
                    liveConnection.set(null)
                    if (!healthy) conn?.disconnectQuietly()
                }
            }
            cont.invokeOnCancellation {
                future.cancel(true)
                liveConnection.getAndSet(null)?.disconnectQuietly()
            }
        }

    private fun HttpURLConnection.disconnectQuietly() {
        try {
            disconnect()
        } catch (_: Exception) {
            // Best-effort cleanup.
        }
    }

    private fun readBounded(
        stream: InputStream,
        limitBytes: Int,
        allowTruncate: Boolean = false,
    ): ByteArray {
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                if (total + read > limitBytes) {
                    if (allowTruncate) {
                        val remaining = (limitBytes - total).coerceAtLeast(0)
                        if (remaining > 0) out.write(buffer, 0, remaining)
                        break
                    }
                    throw EntityResponseTooLargeException(limitBytes)
                }
                out.write(buffer, 0, read)
                total += read
            }
            return out.toByteArray()
        }
    }

    private companion object {
        const val ERROR_SNIPPET_BYTES = 512
        val httpExecutor = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "feeder-entity-http").apply { isDaemon = true }
        }
    }
}

/**
 * Entity sync HTTP policy on the existing [HttpURLConnection] stack:
 * contactable User-Agent, manual bounded redirects, conditional GET/304,
 * JSON (`application/json` + `text/javascript`) validation, `Retry-After`/429
 * cooldowns, bounded retries, timeouts, response-size cap and clean
 * cancellation propagation.
 */
class EntityHttpClient(
    private val rateLimiter: HostRateLimiter,
    private val policy: EntityHttpPolicy = EntityHttpPolicy(),
    private val clock: RateClock = RateClock { System.currentTimeMillis() },
) {
    internal var transport: EntityHttpTransport = UrlConnectionEntityHttpTransport()

    internal constructor(
        rateLimiter: HostRateLimiter,
        policy: EntityHttpPolicy,
        clock: RateClock,
        transport: EntityHttpTransport,
    ) : this(rateLimiter, policy, clock) {
        this.transport = transport
    }

    suspend fun execute(request: EntityHttpRequest): EntityHttpResult {
        val bucket = rateLimiter.canonicalBucket(
            request.bucket ?: EntityRatePolicies.bucketForUrl(request.url),
        )
        val retry = resolveRetryPolicy(bucket, request)
        val maxAttempts = retry.maxAttempts.coerceAtLeast(1)
        var lastFailure: EntityHttpResult.Failure? = null
        var attempt = 1
        while (attempt <= maxAttempts) {
            val result = rateLimiter.withPermit(bucket) {
                performWithRedirects(request, attempt)
            }
            when (result) {
                is EntityHttpResult.Success,
                is EntityHttpResult.NotModified,
                -> return result
                is EntityHttpResult.Failure -> {
                    val failure = if (result.attempts == attempt) {
                        result
                    } else {
                        result.copy(attempts = attempt)
                    }
                    val status = failure.status
                    if (status == 429 || status == 503) {
                        val delay = maxOf(
                            failure.retryAfterMs.coerceAtLeast(0L),
                            retry.delayMs(attempt),
                        )
                        rateLimiter.recordBackoff(bucket, delay)
                    } else if (failure.retryable && attempt < maxAttempts) {
                        rateLimiter.recordBackoff(bucket, retry.delayMs(attempt))
                    }
                    lastFailure = failure
                    if (!failure.retryable || attempt >= maxAttempts) return failure
                }
            }
            attempt += 1
        }
        return lastFailure ?: EntityHttpResult.Failure(
            error = "Request failed",
            finalUrl = request.url,
            attempts = attempt,
        )
    }

    /** Remaining persisted 429/503 backoff for [bucket]; adapters forward it as [EntitySyncResult.RateLimited]. */
    suspend fun cooldownRemainingMs(bucket: String): Long {
        val until = rateLimiter.backoffUntil(bucket)
        return (until - clock.nowMs().coerceAtLeast(0L)).coerceAtLeast(0L)
    }

    suspend fun get(
        url: String,
        bucket: String? = null,
        accept: String = ENTITY_HTTP_JSON_ACCEPT,
        headers: Map<String, String> = emptyMap(),
        ifNoneMatch: String? = null,
        ifModifiedSince: String? = null,
        connectTimeoutMs: Int? = null,
        readTimeoutMs: Int? = null,
        maxBodyBytes: Int? = null,
        maxRedirects: Int? = null,
        allowRetries: Boolean? = null,
        retryPolicy: RetryPolicy? = null,
        requireJsonResponse: Boolean = false,
        followRedirects: Boolean = true,
    ): EntityHttpResult = execute(
        EntityHttpRequest(
            url = url,
            bucket = bucket,
            accept = accept,
            headers = headers,
            ifNoneMatch = ifNoneMatch,
            ifModifiedSince = ifModifiedSince,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
            maxBodyBytes = maxBodyBytes,
            maxRedirects = maxRedirects,
            allowRetries = allowRetries,
            retryPolicy = retryPolicy,
            requireJsonResponse = requireJsonResponse,
            followRedirects = followRedirects,
        ),
    )

    suspend fun getJson(
        url: String,
        bucket: String? = null,
        headers: Map<String, String> = emptyMap(),
        ifNoneMatch: String? = null,
        ifModifiedSince: String? = null,
        connectTimeoutMs: Int? = null,
        readTimeoutMs: Int? = null,
        maxBodyBytes: Int? = null,
        maxRedirects: Int? = null,
        allowRetries: Boolean? = null,
        retryPolicy: RetryPolicy? = null,
        followRedirects: Boolean = true,
    ): EntityHttpResult = get(
        url = url,
        bucket = bucket,
        accept = ENTITY_HTTP_JSON_ACCEPT,
        headers = headers,
        ifNoneMatch = ifNoneMatch,
        ifModifiedSince = ifModifiedSince,
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = readTimeoutMs,
        maxBodyBytes = maxBodyBytes,
        maxRedirects = maxRedirects,
        allowRetries = allowRetries,
        retryPolicy = retryPolicy,
        requireJsonResponse = true,
        followRedirects = followRedirects,
    )

    suspend fun postJson(
        url: String,
        jsonBody: String,
        bucket: String? = null,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int? = null,
        readTimeoutMs: Int? = null,
        maxBodyBytes: Int? = null,
        maxRedirects: Int? = null,
        allowRetries: Boolean? = null,
        retryPolicy: RetryPolicy? = null,
        requireJsonResponse: Boolean = true,
        followRedirects: Boolean = true,
    ): EntityHttpResult = execute(
        EntityHttpRequest(
            url = url,
            method = "POST",
            body = jsonBody,
            bucket = bucket,
            headers = headers,
            accept = ENTITY_HTTP_JSON_ACCEPT,
            contentType = "application/json; charset=UTF-8",
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
            maxBodyBytes = maxBodyBytes,
            maxRedirects = maxRedirects,
            allowRetries = allowRetries,
            retryPolicy = retryPolicy,
            requireJsonResponse = requireJsonResponse,
            followRedirects = followRedirects,
        ),
    )

    private suspend fun performWithRedirects(
        request: EntityHttpRequest,
        attempt: Int,
    ): EntityHttpResult {
        val connectTimeout = request.connectTimeoutMs ?: policy.connectTimeoutMs
        val readTimeout = request.readTimeoutMs ?: policy.readTimeoutMs
        val maxBodyBytes = request.maxBodyBytes ?: policy.maxBodyBytes
        val maxRedirects = (request.maxRedirects ?: policy.maxRedirects).coerceAtLeast(0)
        var currentUrl = request.url
        var method = request.method.trim().uppercase(Locale.ROOT).ifBlank { "GET" }
        var body = request.body
        var contentType = request.contentType
        var redirects = 0
        while (true) {
            val headers = LinkedHashMap<String, String>()
            headers["User-Agent"] = policy.userAgent
            headers["Accept"] = request.accept
            headers["Accept-Language"] = "en-US,en;q=0.9"
            headers["Accept-Encoding"] = "identity"
            for ((name, value) in request.headers) {
                val existing = headers.keys.firstOrNull { it.equals(name, ignoreCase = true) }
                if (existing != null) headers.remove(existing)
                headers[name] = value
            }
            if (!request.ifNoneMatch.isNullOrBlank() &&
                headers.keys.none { it.equals("If-None-Match", ignoreCase = true) }
            ) {
                headers["If-None-Match"] = request.ifNoneMatch
            }
            if (!request.ifModifiedSince.isNullOrBlank() &&
                headers.keys.none { it.equals("If-Modified-Since", ignoreCase = true) }
            ) {
                headers["If-Modified-Since"] = request.ifModifiedSince
            }
            if (!contentType.isNullOrBlank() &&
                headers.keys.none { it.equals("Content-Type", ignoreCase = true) }
            ) {
                headers["Content-Type"] = contentType
            }
            val raw = try {
                transport.send(
                    EntityHttpHop(
                        url = currentUrl,
                        method = method,
                        headers = headers,
                        body = body,
                        connectTimeoutMs = connectTimeout,
                        readTimeoutMs = readTimeout,
                        maxBodyBytes = maxBodyBytes,
                    ),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: EntityResponseTooLargeException) {
                return EntityHttpResult.Failure(
                    status = null,
                    error = "Response body exceeded ${error.limitBytes} bytes",
                    finalUrl = currentUrl,
                    attempts = attempt,
                    retryable = false,
                )
            } catch (error: SocketTimeoutException) {
                return EntityHttpResult.Failure(
                    status = null,
                    error = "Request timed out",
                    finalUrl = currentUrl,
                    attempts = attempt,
                    retryable = true,
                )
            } catch (error: IOException) {
                val timedOut = error.message?.contains("timed out", ignoreCase = true) == true
                return EntityHttpResult.Failure(
                    status = null,
                    error = if (timedOut) "Request timed out" else conciseError(error.message ?: "Network error"),
                    finalUrl = currentUrl,
                    attempts = attempt,
                    retryable = true,
                )
            }
            val status = raw.status
            if (status == 304) {
                return EntityHttpResult.NotModified(
                    etag = raw.etag,
                    lastModified = raw.lastModified,
                    contentType = raw.contentType,
                    finalUrl = raw.finalUrl,
                )
            }
            if (status in 300..399) {
                if (!request.followRedirects) {
                    return EntityHttpResult.Failure(
                        status = status,
                        error = "HTTP $status redirect not followed",
                        etag = raw.etag,
                        lastModified = raw.lastModified,
                        contentType = raw.contentType,
                        finalUrl = raw.finalUrl,
                        attempts = attempt,
                        retryable = false,
                    )
                }
                val location = raw.location?.trim().orEmpty()
                if (location.isEmpty()) {
                    return EntityHttpResult.Failure(
                        status = status,
                        error = "HTTP $status without Location",
                        etag = raw.etag,
                        lastModified = raw.lastModified,
                        contentType = raw.contentType,
                        finalUrl = raw.finalUrl,
                        attempts = attempt,
                        retryable = false,
                    )
                }
                if (redirects >= maxRedirects) {
                    return EntityHttpResult.Failure(
                        status = status,
                        error = "Too many redirects (max $maxRedirects)",
                        etag = raw.etag,
                        lastModified = raw.lastModified,
                        contentType = raw.contentType,
                        finalUrl = raw.finalUrl,
                        attempts = attempt,
                        retryable = false,
                    )
                }
                val nextUrl = resolveUrl(currentUrl, location)
                if (nextUrl == null) {
                    return EntityHttpResult.Failure(
                        status = status,
                        error = "Invalid redirect Location",
                        etag = raw.etag,
                        lastModified = raw.lastModified,
                        contentType = raw.contentType,
                        finalUrl = raw.finalUrl,
                        attempts = attempt,
                        retryable = false,
                    )
                }
                if (status == 303 || ((status == 301 || status == 302) && method == "POST")) {
                    method = "GET"
                    body = null
                    contentType = null
                }
                currentUrl = nextUrl
                redirects += 1
                continue
            }
            if (status in 200..299) {
                if (request.requireJsonResponse && !EntityContentTypes.isJson(raw.contentType)) {
                    return EntityHttpResult.Failure(
                        status = status,
                        error = "Unexpected content-type: ${raw.contentType?.take(80) ?: "(none)"}",
                        etag = raw.etag,
                        lastModified = raw.lastModified,
                        contentType = raw.contentType,
                        finalUrl = raw.finalUrl,
                        attempts = attempt,
                        retryable = false,
                    )
                }
                return EntityHttpResult.Success(
                    status = status,
                    body = raw.body,
                    etag = raw.etag,
                    lastModified = raw.lastModified,
                    contentType = raw.contentType,
                    finalUrl = raw.finalUrl,
                )
            }
            val retryAfterMs = RetryAfter.parseMs(raw.retryAfter, clock.nowMs())
            return EntityHttpResult.Failure(
                status = status,
                error = buildErrorSummary(status, raw.errorSnippet),
                etag = raw.etag,
                lastModified = raw.lastModified,
                contentType = raw.contentType,
                finalUrl = raw.finalUrl,
                retryAfterMs = retryAfterMs,
                attempts = attempt,
                retryable = isRetryableStatus(status),
            )
        }
    }

    private fun resolveRetryPolicy(bucket: String, request: EntityHttpRequest): RetryPolicy {
        if (request.allowRetries == false) return RetryPolicy.noRetry()
        val noRetry = policy.noRetryBuckets.any { rateLimiter.canonicalBucket(it) == bucket }
        if (noRetry) return RetryPolicy.noRetry()
        return request.retryPolicy ?: policy.retryPolicy
    }

    private fun isRetryableStatus(status: Int): Boolean =
        status == 429 || status == 502 || status == 503 || status == 504

    private fun resolveUrl(currentUrl: String, location: String): String? {
        return try {
            val next = URL(URL(currentUrl), location).toString()
            if (!next.startsWith("http://", ignoreCase = true) &&
                !next.startsWith("https://", ignoreCase = true)
            ) {
                null
            } else {
                next
            }
        } catch (_: MalformedURLException) {
            null
        }
    }

    private fun buildErrorSummary(status: Int, snippet: String): String {
        val withoutTags = snippet.replace(Regex("(?s)<[^>]*>"), " ")
        val clean = withoutTags.replace(Regex("\\s+"), " ").trim().take(160)
        return if (clean.isEmpty()) "HTTP $status" else "HTTP $status: $clean"
    }

    private fun conciseError(raw: String): String =
        raw.replace(Regex("\\s+"), " ").trim().take(160).ifBlank { "Network error" }
}
