package com.example.feeder.discovery.instagram

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import androidx.datastore.preferences.core.edit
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class InstagramSessionState {
    LOGGED_OUT,
    CONNECTED,
    EXPIRED_OR_CHALLENGED,
}

data class InstagramSessionMetadata(
    val state: InstagramSessionState = InstagramSessionState.LOGGED_OUT,
    val lastErrorCode: String? = null,
    val updatedAtMs: Long = 0L,
)

@Serializable
private data class StoredInstagramSecrets(
    val jar: InstagramCookieJar = InstagramCookieJar(),
    val savedAtMs: Long = 0L,
)

private const val IG_SESSION_TAG = "InstagramSession"

private val Context.instagramSessionDataStore by preferencesDataStore(
    name = "instagram_session_status",
)

/**
 * Android Keystore AES-GCM wrapper for the captured cookie payload. No
 * deprecated EncryptedSharedPreferences/MasterKey is used.
 */
private object InstagramSecretCipher {
    private const val KEY_ALIAS = "feeder_instagram_session_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12

    private fun keyStore(): KeyStore =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun getOrCreateKey(): SecretKey {
        val store = keyStore()
        (store.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey?.let { return it }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore",
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv + ciphertext, Base64.NO_WRAP)
    }

    fun decrypt(encoded: String): String {
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        require(bytes.size > IV_BYTES) { "ciphertext too short" }
        val iv = bytes.copyOfRange(0, IV_BYTES)
        val ciphertext = bytes.copyOfRange(IV_BYTES, bytes.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }
}

/**
 * Opt-in Instagram session status + encrypted cookie jar in DataStore.
 * Cookies are never logged; logs contain only state/reason/redacted names.
 */
object InstagramSessionStore {
    private const val CURRENT_LIVENESS_VERSION = 2
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)
    private val sessionEpoch = AtomicLong(0L)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val _state = MutableStateFlow(InstagramSessionMetadata())
    val state: StateFlow<InstagramSessionMetadata> = _state.asStateFlow()

    @Volatile
    private var cookieJar: InstagramCookieJar = InstagramCookieJar()

    @Volatile
    private var appContext: Context? = null

    private val KEY_STATE = stringPreferencesKey("state")
    private val KEY_ERROR = stringPreferencesKey("last_error_code")
    private val KEY_UPDATED = stringPreferencesKey("updated_at_ms")
    private val KEY_SECRETS = stringPreferencesKey("encrypted_cookies")
    private val KEY_LIVENESS_VERSION = stringPreferencesKey("liveness_version")

    private data class DecodedSession(
        val metadata: InstagramSessionMetadata,
        val jar: InstagramCookieJar,
        val migrateLivenessVersion: Boolean,
        val recoveredFromExpired: Boolean,
    )

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            runCatching {
                app.instagramSessionDataStore.data.collectLatest { prefs ->
                    val decoded = decodePrefs(prefs)
                    cookieJar = decoded.jar
                    _state.value = decoded.metadata
                    persistLivenessMigration(app, decoded)
                }
            }.onFailure {
                Log.w(IG_SESSION_TAG, "Instagram session read failed: ${it.javaClass.simpleName}")
            }
        }
    }

    suspend fun refresh(context: Context) {
        init(context)
        val app = context.applicationContext
        runCatching {
            val decoded = decodePrefs(app.instagramSessionDataStore.data.first())
            cookieJar = decoded.jar
            _state.value = decoded.metadata
            persistLivenessMigration(app, decoded)
        }.onFailure {
            Log.w(IG_SESSION_TAG, "Instagram session refresh failed: ${it.javaClass.simpleName}")
        }
    }

    private fun decodePrefs(
        prefs: androidx.datastore.preferences.core.Preferences,
    ): DecodedSession {
        val parsedState = runCatching {
            InstagramSessionState.valueOf(
                prefs[KEY_STATE] ?: InstagramSessionState.LOGGED_OUT.name,
            )
        }.getOrDefault(InstagramSessionState.LOGGED_OUT)
        var jar = InstagramCookieJar()
        val encrypted = prefs[KEY_SECRETS]
        if (!encrypted.isNullOrBlank()) {
            runCatching {
                val plain = InstagramSecretCipher.decrypt(encrypted)
                jar = json.decodeFromString<StoredInstagramSecrets>(plain).jar
            }.onFailure {
                Log.w(IG_SESSION_TAG, "Instagram cookie decrypt failed: ${it.javaClass.simpleName}")
            }
        }
        val cookiesOk = InstagramCookiePolicy.isComplete(jar)
        var effectiveState = parsedState
        var error = prefs[KEY_ERROR]?.takeIf { it.isNotBlank() }
        var updated = prefs[KEY_UPDATED]?.toLongOrNull() ?: 0L
        if (parsedState == InstagramSessionState.CONNECTED && !cookiesOk) {
            effectiveState = InstagramSessionState.EXPIRED_OR_CHALLENGED
            error = "COOKIES_MISSING"
        }
        val livenessVersion = prefs[KEY_LIVENESS_VERSION]?.toIntOrNull() ?: 0
        val migrate = livenessVersion < CURRENT_LIVENESS_VERSION
        // One-time reset of stale EXPIRED_OR_CHALLENGED state written by the
        // retired current_user poison probe. The next same-origin WebView
        // search re-checks real liveness and can expire again immediately.
        var recovered = false
        if (migrate && parsedState == InstagramSessionState.EXPIRED_OR_CHALLENGED &&
            cookiesOk && effectiveState == InstagramSessionState.EXPIRED_OR_CHALLENGED
        ) {
            effectiveState = InstagramSessionState.CONNECTED
            error = null
            updated = System.currentTimeMillis()
            recovered = true
        }
        return DecodedSession(
            metadata = InstagramSessionMetadata(effectiveState, error, updated),
            jar = jar,
            migrateLivenessVersion = migrate,
            recoveredFromExpired = recovered,
        ).also {
            if (recovered) {
                Log.i(
                    IG_SESSION_TAG,
                    "Instagram stale expiry reset for live WebView recheck version=$CURRENT_LIVENESS_VERSION",
                )
            }
        }
    }

    private suspend fun persistLivenessMigration(
        app: Context,
        decoded: DecodedSession,
    ) {
        if (!decoded.migrateLivenessVersion) return
        val recovered = decoded.recoveredFromExpired
        if (recovered) {
            sessionEpoch.incrementAndGet()
            InstagramWebViewPool.release()
        }
        runCatching {
            app.instagramSessionDataStore.edit { prefs ->
                prefs[KEY_LIVENESS_VERSION] = CURRENT_LIVENESS_VERSION.toString()
                if (recovered) {
                    prefs[KEY_STATE] = InstagramSessionState.CONNECTED.name
                    prefs.remove(KEY_ERROR)
                    prefs[KEY_UPDATED] = decoded.metadata.updatedAtMs.toString()
                }
            }
        }.onFailure {
            Log.w(IG_SESSION_TAG, "Instagram liveness migration save failed: ${it.javaClass.simpleName}")
        }
    }

    val current: InstagramSessionMetadata get() = _state.value
    fun currentJar(): InstagramCookieJar = cookieJar
    fun currentSessionEpoch(): Long = sessionEpoch.get()
    fun applicationContextOrNull(): Context? = appContext
    fun isConnectedNow(): Boolean =
        _state.value.state == InstagramSessionState.CONNECTED

    suspend fun markConnected(context: Context, jar: InstagramCookieJar) {
        init(context)
        if (!InstagramCookiePolicy.isComplete(jar)) {
            Log.w(IG_SESSION_TAG, "Instagram connect rejected: incomplete cookie jar")
            return
        }
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        val encrypted = runCatching {
            InstagramSecretCipher.encrypt(
                json.encodeToString(StoredInstagramSecrets(jar = jar, savedAtMs = now)),
            )
        }.onFailure {
            Log.w(IG_SESSION_TAG, "Instagram cookie encrypt failed: ${it.javaClass.simpleName}")
        }.getOrNull()
        cookieJar = jar
        sessionEpoch.incrementAndGet()
        val meta = InstagramSessionMetadata(
            state = InstagramSessionState.CONNECTED,
            lastErrorCode = null,
            updatedAtMs = now,
        )
        _state.value = meta
        InstagramWebViewPool.release()
        withContext(Dispatchers.Main) {
            runCatching { CookieManager.getInstance().flush() }
        }
        runCatching {
            app.instagramSessionDataStore.edit { prefs ->
                prefs[KEY_STATE] = meta.state.name
                prefs.remove(KEY_ERROR)
                prefs[KEY_UPDATED] = now.toString()
                prefs[KEY_LIVENESS_VERSION] = CURRENT_LIVENESS_VERSION.toString()
                if (encrypted != null) prefs[KEY_SECRETS] = encrypted
            }
        }.onFailure {
            Log.w(IG_SESSION_TAG, "Instagram session save failed: ${it.javaClass.simpleName}")
        }
        Log.i(
            IG_SESSION_TAG,
            "Instagram session connected names=${InstagramCookiePolicy.redactedNames(jar)}",
        )
    }

    suspend fun markExpiredOrChallenged(reason: String) {
        val ctx = appContext ?: return
        markExpiredOrChallenged(ctx, reason)
    }

    suspend fun markExpiredOrChallenged(context: Context, reason: String) {
        init(context)
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        val meta = InstagramSessionMetadata(
            state = InstagramSessionState.EXPIRED_OR_CHALLENGED,
            lastErrorCode = reason.take(48).ifBlank { "EXPIRED" },
            updatedAtMs = now,
        )
        _state.value = meta
        runCatching {
            app.instagramSessionDataStore.edit { prefs ->
                prefs[KEY_STATE] = meta.state.name
                prefs[KEY_ERROR] = meta.lastErrorCode.orEmpty()
                prefs[KEY_UPDATED] = now.toString()
            }
        }.onFailure {
            Log.w(IG_SESSION_TAG, "Instagram session expiry save failed: ${it.javaClass.simpleName}")
        }
        Log.w(
            IG_SESSION_TAG,
            "Instagram session expired_or_challenged reason=${meta.lastErrorCode}",
        )
    }

    suspend fun disconnect(context: Context) {
        init(context)
        val app = context.applicationContext
        sessionEpoch.incrementAndGet()
        InstagramWebViewPool.release()
        clearInstagramCookies()
        cookieJar = InstagramCookieJar()
        val now = System.currentTimeMillis()
        val meta = InstagramSessionMetadata(
            state = InstagramSessionState.LOGGED_OUT,
            lastErrorCode = null,
            updatedAtMs = now,
        )
        _state.value = meta
        runCatching {
            app.instagramSessionDataStore.edit { prefs ->
                prefs[KEY_STATE] = meta.state.name
                prefs.remove(KEY_ERROR)
                prefs[KEY_UPDATED] = now.toString()
                prefs.remove(KEY_SECRETS)
                prefs[KEY_LIVENESS_VERSION] = CURRENT_LIVENESS_VERSION.toString()
            }
        }.onFailure {
            Log.w(IG_SESSION_TAG, "Instagram disconnect save failed: ${it.javaClass.simpleName}")
        }
        runCatching { PrefetchBufferStore.invalidate(app, "instagram_disconnect") }
        Log.i(IG_SESSION_TAG, "Instagram session disconnected; state=LOGGED_OUT")
    }

    /** Expires Instagram cookies only (never Reddit's shared WebView cookies). */
    private suspend fun clearInstagramCookies() {
        withContext(Dispatchers.Main) {
            runCatching {
                val manager = CookieManager.getInstance()
                manager.setAcceptCookie(true)
                val urls = listOf(
                    "https://www.instagram.com",
                    "https://www.instagram.com/",
                    "https://instagram.com",
                    "https://instagram.com/",
                    "https://i.instagram.com",
                    "https://i.instagram.com/",
                    "https://m.instagram.com",
                )
                val names = LinkedHashSet<String>().apply {
                    addAll(InstagramCookiePolicy.ESSENTIAL_NAMES)
                    addAll(cookieJar.essential.keys)
                    cookieJar.domainCookies.values.forEach { addAll(it.keys) }
                    for (url in urls) {
                        val raw = manager.getCookie(url).orEmpty()
                        for ((name, _) in InstagramCookiePolicy.parseCookieHeader(raw)) add(name)
                    }
                }
                val expired = "Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT"
                for (name in names) {
                    if (name.isBlank()) continue
                    for (url in urls) {
                        manager.setCookie(url, "$name=; $expired; Path=/")
                        manager.setCookie(url, "$name=; $expired; Path=/; Domain=.instagram.com")
                    }
                }
                manager.flush()
            }
        }
    }
}
