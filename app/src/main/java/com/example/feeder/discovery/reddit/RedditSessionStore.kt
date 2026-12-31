package com.example.feeder.discovery.reddit

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.feeder.discovery.PrefetchBufferStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

enum class RedditSessionHealth {
    CONNECTED,
    EXPIRED,
    CHALLENGED,
    DISCONNECTED,
}

/**
 * Non-secret Reddit session status metadata. Never stores cookies, passwords,
 * emails, or usernames: only connection flag, health, verification time and a
 * short error code. Cookies stay in Android's CookieManager only.
 */
data class RedditSessionMetadata(
    val isConnected: Boolean = false,
    val health: RedditSessionHealth = RedditSessionHealth.DISCONNECTED,
    val lastVerifiedAtMs: Long = 0L,
    val lastErrorCode: String? = null,
)

private val Context.redditSessionDataStore by preferencesDataStore(
    name = "reddit_session_status",
)

private const val SESSION_TAG = "RedditSession"
private const val AUTH_FAILURE_THRESHOLD = 3
private const val AUTH_FAILURE_WINDOW_MS = 180_000L

/**
 * Pure consecutive-failure gate for Reddit auth signals. A single per-target
 * 401/403/redirect/shell anomaly never flips the global session; repeated
 * explicit failures within a short window do.
 */
internal class RedditAuthFailureGate(
    private val threshold: Int = AUTH_FAILURE_THRESHOLD,
    private val windowMs: Long = AUTH_FAILURE_WINDOW_MS,
) {
    private var count: Int = 0
    private var firstAtMs: Long = 0L

    @Synchronized
    fun recordFailure(nowMs: Long): Boolean {
        if (firstAtMs == 0L || nowMs - firstAtMs > windowMs) {
            firstAtMs = nowMs
            count = 0
        }
        count += 1
        return count >= threshold
    }

    @Synchronized
    fun reset() {
        count = 0
        firstAtMs = 0L
    }

    @Synchronized
    fun count(): Int = count
}

/**
 * Jetpack DataStore-backed session status. The in-memory [state] mirrors
 * DataStore for synchronous worker/UI checks; DataStore remains the only
 * persisted store (never SharedPreferences).
 */
object RedditSessionStore {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)
    private val _state = MutableStateFlow(RedditSessionMetadata())
    val state: StateFlow<RedditSessionMetadata> = _state.asStateFlow()
    private val authFailureGate = RedditAuthFailureGate()

    @Volatile
    private var appContext: Context? = null

    private val KEY_CONNECTED = booleanPreferencesKey("is_connected")
    private val KEY_HEALTH = stringPreferencesKey("health")
    private val KEY_LAST_VERIFIED = longPreferencesKey("last_verified_at_ms")
    private val KEY_LAST_ERROR = stringPreferencesKey("last_error_code")

    fun init(context: Context) {
        appContext = context.applicationContext
        if (!started.compareAndSet(false, true)) return
        val ctx = context.applicationContext
        scope.launch {
            runCatching {
                ctx.redditSessionDataStore.data.collectLatest { prefs ->
                    val health = runCatching {
                        RedditSessionHealth.valueOf(
                            prefs[KEY_HEALTH] ?: RedditSessionHealth.DISCONNECTED.name,
                        )
                    }.getOrDefault(RedditSessionHealth.DISCONNECTED)
                    _state.value = RedditSessionMetadata(
                        isConnected = prefs[KEY_CONNECTED] ?: false,
                        health = health,
                        lastVerifiedAtMs = prefs[KEY_LAST_VERIFIED] ?: 0L,
                        lastErrorCode = prefs[KEY_LAST_ERROR]?.takeIf { it.isNotBlank() },
                    )
                }
            }
        }
    }

    /** Ensures DataStore has been read into memory (call once at worker/app start). */
    suspend fun refresh(context: Context) {
        init(context)
        val ctx = context.applicationContext
        runCatching {
            val prefs = ctx.redditSessionDataStore.data.first()
            val health = runCatching {
                RedditSessionHealth.valueOf(
                    prefs[KEY_HEALTH] ?: RedditSessionHealth.DISCONNECTED.name,
                )
            }.getOrDefault(RedditSessionHealth.DISCONNECTED)
            _state.value = RedditSessionMetadata(
                isConnected = prefs[KEY_CONNECTED] ?: false,
                health = health,
                lastVerifiedAtMs = prefs[KEY_LAST_VERIFIED] ?: 0L,
                lastErrorCode = prefs[KEY_LAST_ERROR]?.takeIf { it.isNotBlank() },
            )
        }.onFailure {
            Log.w(SESSION_TAG, "Reddit session DataStore read failed: ${it.javaClass.simpleName}")
        }
    }

    val current: RedditSessionMetadata get() = _state.value

    fun isConnectedNow(): Boolean {
        val meta = _state.value
        return meta.isConnected && meta.health == RedditSessionHealth.CONNECTED
    }

    suspend fun markConnected(context: Context) {
        init(context)
        authFailureGate.reset()
        val now = System.currentTimeMillis()
        val meta = RedditSessionMetadata(
            isConnected = true,
            health = RedditSessionHealth.CONNECTED,
            lastVerifiedAtMs = now,
            lastErrorCode = null,
        )
        _state.value = meta
        // Persist WebView cookies across app restarts before dropping the
        // login WebView. CookieManager.flush() must run on the main thread.
        withContext(Dispatchers.Main) {
            runCatching { CookieManager.getInstance().flush() }
        }
        runCatching { write(meta) }
            .onFailure { Log.w(SESSION_TAG, "Reddit session save failed: ${it.javaClass.simpleName}") }
        Log.i(SESSION_TAG, "Reddit session connected; activeSource=shreddit_auth")
    }

    suspend fun markHealthy(context: Context) {
        init(context)
        authFailureGate.reset()
        val now = System.currentTimeMillis()
        val previous = _state.value
        val meta = RedditSessionMetadata(
            isConnected = true,
            health = RedditSessionHealth.CONNECTED,
            lastVerifiedAtMs = now,
            lastErrorCode = null,
        )
        _state.value = meta
        if (!previous.isConnected || previous.health != RedditSessionHealth.CONNECTED ||
            now - previous.lastVerifiedAtMs >= 30_000L
        ) {
            runCatching { write(meta) }
                .onFailure { Log.w(SESSION_TAG, "Reddit session save failed: ${it.javaClass.simpleName}") }
        }
    }

    suspend fun markFailure(
        context: Context,
        outcome: RedditFetchOutcome,
        errorCode: String?,
    ) {
        init(context)
        if (outcome != RedditFetchOutcome.EXPIRED && outcome != RedditFetchOutcome.CHALLENGED) return
        val now = System.currentTimeMillis()
        val trip = authFailureGate.recordFailure(now)
        if (!trip) {
            Log.i(
                SESSION_TAG,
                "Reddit auth signal deferred count=${authFailureGate.count()} " +
                    "outcome=${outcome.name} reason=${errorCode?.take(48) ?: "-"}",
            )
            return
        }
        val health = if (outcome == RedditFetchOutcome.CHALLENGED) {
            RedditSessionHealth.CHALLENGED
        } else {
            RedditSessionHealth.EXPIRED
        }
        val previous = _state.value
        val meta = previous.copy(
            isConnected = false,
            health = health,
            lastErrorCode = errorCode?.take(48) ?: outcome.name,
        )
        _state.value = meta
        runCatching { write(meta) }
            .onFailure { Log.w(SESSION_TAG, "Reddit session save failed: ${it.javaClass.simpleName}") }
        Log.w(
            SESSION_TAG,
            "Reddit session degraded health=${health.name} reason=${meta.lastErrorCode ?: "-"} " +
                "activeSource=embed_fallback",
        )
    }

    suspend fun disconnect(context: Context) {
        init(context)
        clearRedditCookies()
        ShredditWebViewPool.release()
        val meta = RedditSessionMetadata(
            isConnected = false,
            health = RedditSessionHealth.DISCONNECTED,
            lastVerifiedAtMs = System.currentTimeMillis(),
            lastErrorCode = null,
        )
        _state.value = meta
        runCatching { write(meta) }
        runCatching { PrefetchBufferStore.invalidate(context.applicationContext, "reddit_disconnect") }
    }

    private suspend fun write(meta: RedditSessionMetadata) {
        val ctx = appContext ?: return
        ctx.redditSessionDataStore.edit { prefs ->
            prefs[KEY_CONNECTED] = meta.isConnected
            prefs[KEY_HEALTH] = meta.health.name
            prefs[KEY_LAST_VERIFIED] = meta.lastVerifiedAtMs
            val error = meta.lastErrorCode
            if (error.isNullOrBlank()) prefs.remove(KEY_LAST_ERROR) else prefs[KEY_LAST_ERROR] = error
        }
    }

    /** Expire every reddit.com cookie and flush the shared CookieManager. */
    suspend fun clearRedditCookies() {
        withContext(Dispatchers.Main) {
            runCatching {
                val manager = CookieManager.getInstance()
                manager.setAcceptCookie(true)
                val urls = listOf(
                    "https://www.reddit.com",
                    "https://www.reddit.com/",
                    "https://reddit.com",
                    "https://m.reddit.com",
                    "https://old.reddit.com",
                    "https://embed.reddit.com",
                )
                val names = LinkedHashSet<String>().apply {
                    addAll(
                        listOf(
                            "reddit_session", "token_v2", "csrf_token", "loid",
                            "session_tracker", "edgebucket", "csv", "over18",
                            "_options", "recent_srs", "modhash", "session",
                        ),
                    )
                    for (url in urls) {
                        val raw = manager.getCookie(url).orEmpty()
                        for (part in raw.split(';')) {
                            val name = part.substringBefore('=', "").trim()
                            if (name.isNotEmpty()) add(name)
                        }
                    }
                }
                val expired = "Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT"
                for (name in names) {
                    for (url in urls) {
                        manager.setCookie(url, "$name=; $expired; Path=/")
                        manager.setCookie(url, "$name=; $expired; Path=/; Domain=.reddit.com")
                    }
                }
                manager.flush()
            }
        }
    }
}
