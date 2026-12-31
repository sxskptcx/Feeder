package com.example.feeder.discovery.engine

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DynamicStoreConcurrencyTest {
    private class ThreadSafeStore : EngineKeyValueStore {
        private val map = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) { map[key] = value }
    }

    @Test
    fun `concurrent markUsed and topic memory writes never throw or corrupt`() {
        val store = ThreadSafeStore()
        val rotation = QueryRotationStore(store, maxEntries = 100)
        val memory = TopicMemoryStore(store)
        val pool = Executors.newFixedThreadPool(8)
        val error = AtomicReference<Throwable?>(null)
        val start = CountDownLatch(1)
        val done = CountDownLatch(8)
        repeat(8) { t ->
            pool.submit {
                try {
                    start.await()
                    repeat(150) { i ->
                        rotation.markUsed(listOf("YOUTUBE|item$t|q$i", "TIKTOK|item$t|q$i"), i.toLong())
                        rotation.lastUsed("YOUTUBE|item$t|q$i")
                        rotation.snapshot()
                        memory.recordSuggestions("topic$t", listOf("q$i'", "q$i"))
                        memory.snapshot("topic$t")
                    }
                } catch (e: Throwable) {
                    error.compareAndSet(null, e)
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertTrue(done.await(30, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertNull(error.get())
        assertTrue(rotation.snapshot().isNotEmpty())
    }
}
