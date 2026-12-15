package com.example.feeder.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** The repository error boundary: fallbacks, error reporting, cancellation. */
class StorageBoundaryTest {

    @Test
    fun `successful block returns its value`() = runBlocking {
        assertEquals(42, StorageBoundary.run(fallback = 0) { 42 })
    }

    @Test
    fun `failure returns the fallback and reports the error once`() = runBlocking {
        var reported: Exception? = null
        val result = StorageBoundary.run(
            fallback = "fallback",
            onError = { reported = it },
        ) {
            throw IOException("disk full")
        }
        assertEquals("fallback", result)
        assertTrue(reported is IOException)
        assertEquals("disk full", reported?.message)
    }

    @Test
    fun `nullable fallbacks work`() = runBlocking {
        assertNull(StorageBoundary.run<String?>(fallback = null) { throw IllegalStateException("bad") })
    }

    @Test
    fun `cancellation is never swallowed`() = runBlocking {
        var reported = false
        try {
            StorageBoundary.run(
                fallback = Unit,
                onError = { reported = true },
            ) {
                throw CancellationException("scope closed")
            }
            org.junit.Assert.fail("CancellationException should propagate")
        } catch (_: CancellationException) {
            // expected
        }
        assertEquals(false, reported)
    }
}
