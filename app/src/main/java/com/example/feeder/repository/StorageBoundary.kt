package com.example.feeder.repository

import kotlinx.coroutines.CancellationException

/**
 * Phase 2.7.1 - the single error boundary for repository storage calls.
 *
 * A full disk, a revoked SAF grant or a corrupt document must never crash the
 * feed. Every repository method funnels its storage work through here: errors
 * are reported once (logged by the caller), a sensible fallback is returned,
 * and coroutine cancellation still propagates so scopes shut down correctly.
 *
 * Pure JVM so the propagation semantics are unit-tested.
 */
object StorageBoundary {

    suspend fun <T> run(
        fallback: T,
        onError: (Exception) -> Unit = {},
        block: suspend () -> T,
    ): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        onError(error)
        fallback
    }
}
