package com.example.feeder.feed

import android.webkit.CookieManager
import java.net.HttpURLConnection
import java.net.URL

/**
 * C5 - seeds the WebView cookie jar for TikTok before the embed player loads.
 *
 * The old `passport/web/get_ttwid/` endpoint is gone (it answers an internal
 * server error now), but one plain GET of the home page still sets
 * `ttwid`, `tt_csrf_token` and `tt_chain_token`. Best-effort and once per
 * process: a failure just skips priming.
 */
internal object TikTokCookiePrimer {

    private const val PRIME_URL = "https://www.tiktok.com/"
    private const val PRIME_UA =
        "Mozilla/5.0 (Linux; Android 14; SM-F956B) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"

    @Volatile
    private var primed = false

    /** Blocking network call: run on an IO dispatcher. */
    fun primeIfNeeded() {
        if (primed) return
        primed = true
        try {
            val conn = (URL(PRIME_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", PRIME_UA)
                setRequestProperty("Accept", "text/html")
            }
            try {
                if (conn.responseCode !in 200..299) return
                val cookies = conn.headerFields
                    ?.filterKeys { it?.equals("Set-Cookie", ignoreCase = true) == true }
                    ?.values
                    ?.flatten()
                    .orEmpty()
                if (cookies.isEmpty()) return
                val manager = CookieManager.getInstance()
                manager.setAcceptCookie(true)
                for (cookie in cookies) {
                    val pair = cookie.substringBefore(';').trim()
                    if (pair.contains('=')) manager.setCookie("https://www.tiktok.com", pair)
                }
                manager.flush()
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            // Priming is optional: the player still gets its chance.
        }
    }
}
