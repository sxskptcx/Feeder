package com.example.feeder.feed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedirectCookiePolicyTest {

    @Test
    fun googleNewsStaysCookielessWhileRedirectHostsKeepCookies() {
        assertFalse(RedirectCookiePolicy.shouldSendCookies("news.google.com"))
        assertFalse(RedirectCookiePolicy.shouldStoreCookies("news.google.com"))
        assertFalse(RedirectCookiePolicy.shouldSendCookies("NEWS.GOOGLE.COM"))
        assertFalse(RedirectCookiePolicy.shouldStoreCookies("news.google.com."))
        assertTrue(RedirectCookiePolicy.shouldSendCookies(null))
        assertTrue(RedirectCookiePolicy.shouldSendCookies("cdn.example.com"))
        assertTrue(RedirectCookiePolicy.shouldStoreCookies("tiktok.com"))
        assertTrue(RedirectCookiePolicy.shouldSendCookies("google.com"))
        assertTrue(RedirectCookiePolicy.shouldSendCookies("googlevideo.com"))
    }
}
