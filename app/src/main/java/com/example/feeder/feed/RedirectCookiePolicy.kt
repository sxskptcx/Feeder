package com.example.feeder.feed

/**
 * Decide which hosts may use the process-wide redirect cookie jar.
 *
 * The global cookie handler exists for media/CDN redirects. Google News RSS
 * responses set consent cookies that, if echoed back on the article request,
 * redirect the article to `consent.google.com` (883 KB page, no article
 * signature). Keeping Google News cookieless lets the article decode work.
 */
object RedirectCookiePolicy {

    private fun isNewsGoogleHost(host: String?): Boolean {
        val clean = host?.trim()?.trimEnd('.')?.lowercase().orEmpty()
        return clean == "news.google.com" || clean.endsWith(".news.google.com")
    }

    fun shouldSendCookies(host: String?): Boolean = !isNewsGoogleHost(host)

    fun shouldStoreCookies(host: String?): Boolean = !isNewsGoogleHost(host)
}
