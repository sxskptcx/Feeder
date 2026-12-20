package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class RedditQueryPolicyTest {

    @Test
    fun http422AbandonsTheQueryPhase() {
        assertTrue(RedditQueryPolicy.shouldAbandonQueryPhase(HttpStatusException(422, "u")))
    }

    @Test
    fun timeoutShapesAbandonTheQueryPhase() {
        assertTrue(RedditQueryPolicy.shouldAbandonQueryPhase(SocketTimeoutException("read timed out")))
        assertTrue(RedditQueryPolicy.shouldAbandonQueryPhase(IOException("request timed out")))
        assertTrue(RedditQueryPolicy.shouldAbandonQueryPhase(Exception("Timeout. Maybe slow down a bit")))
    }

    @Test
    fun ordinaryNetworkBlipsContinue() {
        assertFalse(RedditQueryPolicy.shouldAbandonQueryPhase(HttpStatusException(429, "u")))
        assertFalse(RedditQueryPolicy.shouldAbandonQueryPhase(HttpStatusException(503, "u")))
        assertFalse(RedditQueryPolicy.shouldAbandonQueryPhase(IOException("connection reset")))
        assertFalse(RedditQueryPolicy.shouldAbandonQueryPhase(IOException("Unable to resolve host")))
    }

    @Test
    fun queryAwareScopeSelectionMapsMenuTopicsToCommunities() {
        val minecraft = RedditQueryPolicy.scopesForQuery(
            queryText = "Minecraft tutorial",
            menuTopic = "Minecraft",
            limit = 2,
        )
        assertEquals(listOf("Minecraft", "Minecraftbuilds"), minecraft)
        val cooking = RedditQueryPolicy.scopesForQuery("easy recipe", "Cooking", limit = 2)
        assertEquals(listOf("Cooking", "recipes"), cooking)
        // Unmapped query still gets video-heavy scopes (never empty).
        val generic = RedditQueryPolicy.scopesForQuery("quantum nonsense phrase", "", limit = 2)
        assertEquals(2, generic.size)
    }

    @Test
    fun scopeFallbackIsOnlyForFreeShareNotMenuShare() {
        assertFalse(RedditQueryPolicy.allowsScopeFallback(QueryMixPolicy.REASON_MENU))
        assertTrue(RedditQueryPolicy.allowsScopeFallback(QueryMixPolicy.REASON_AI))
        assertTrue(RedditQueryPolicy.allowsScopeFallback(QueryMixPolicy.REASON_FALLBACK))
        assertTrue(RedditQueryPolicy.allowsScopeFallback(QueryMixPolicy.REASON_ADJACENT))
    }
}
