package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.JdbcSqlDriver
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger

class HostRateLimiterTest {

    private class FakeTime(startMs: Long = 0L) {
        var nowMs: Long = startMs
        val sleeps = ArrayList<Long>()
        val clock = RateClock { nowMs }
        val sleeper = RateSleeper { ms ->
            sleeps += ms
            nowMs += ms
        }
    }

    private inline fun <T> withCore(block: (EntityGraphCore) -> T): T =
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver)
            core.initialize()
            block(core)
        }

    private fun tempDbFile(): File =
        File.createTempFile("feeder_rate_test_", ".db").also { it.delete() }

    private fun deleteDb(file: File) {
        file.delete()
        File(file.path + "-wal").delete()
        File(file.path + "-shm").delete()
    }

    @Test
    fun `default policies match probe-derived limits and serial rules`() = runBlocking {
        withCore { core ->
            val limiter = HostRateLimiter(core)
            val mb = limiter.policyFor("musicbrainz.org")
            assertEquals(EntityRatePolicies.MUSICBRAINZ, mb.bucket)
            assertEquals(1, mb.maxRequests)
            assertEquals(1_000L, mb.windowMs)
            assertTrue(mb.serialConnections)

            val arxiv = limiter.policyFor("export.arxiv.org")
            assertEquals(EntityRatePolicies.ARXIV, arxiv.bucket)
            assertEquals(1, arxiv.maxRequests)
            assertEquals(3_000L, arxiv.windowMs)
            assertTrue(arxiv.serialConnections)

            val tvmaze = limiter.policyFor("api.tvmaze.com")
            assertEquals(20, tvmaze.maxRequests)
            assertEquals(10_000L, tvmaze.windowMs)
            assertFalse(tvmaze.serialConnections)

            val anilist = limiter.policyFor("graphql.anilist.co")
            assertEquals(30, anilist.maxRequests)
            assertEquals(60_000L, anilist.windowMs)

            val itunes = limiter.policyFor("itunes.apple.com")
            assertEquals(20, itunes.maxRequests)
            assertEquals(60_000L, itunes.windowMs)

            val sports = limiter.policyFor("www.thesportsdb.com")
            assertEquals(30, sports.maxRequests)
            assertEquals(60_000L, sports.windowMs)

            val openf1 = limiter.policyFor("api.openf1.org")
            assertEquals(30, openf1.maxRequests)
            assertEquals(60_000L, openf1.windowMs)

            for (host in listOf(
                "en.wikipedia.org",
                "commons.wikimedia.org",
                "www.wikidata.org",
                "openlibrary.org",
            )) {
                val policy = limiter.policyFor(host)
                assertEquals(30, policy.maxRequests)
                assertEquals(60_000L, policy.windowMs)
            }

            val steamspyDefault = limiter.policyFor("steamspy:default")
            assertEquals(1, steamspyDefault.maxRequests)
            assertEquals(1_000L, steamspyDefault.windowMs)
            val steamspyAll = limiter.policyFor("steamspy:all")
            assertEquals(1, steamspyAll.maxRequests)
            assertEquals(60_000L, steamspyAll.windowMs)
            assertEquals(EntityRatePolicies.STEAMSPY_DEFAULT, limiter.canonicalBucket("steamspy.com"))
            assertEquals(EntityRatePolicies.STEAMSPY_ALL, limiter.canonicalBucket("steamspy.com:all"))
            assertEquals(
                EntityRatePolicies.WIKIDATA_SPARQL,
                EntityRatePolicies.bucketForUrl("https://query.wikidata.org/sparql"),
            )
            assertEquals(EntityRatePolicies.OPEN_LIBRARY, limiter.policyFor("openlibrary.org").bucket)
        }
    }

    @Test
    fun `enforces per-bucket spacing and isolates same-host bucket keys`() = runBlocking {
        withCore { core ->
            val time = FakeTime(0L)
            val limiter = HostRateLimiter(core, time.clock, time.sleeper)

            limiter.withPermit("steamspy:default") {}
            assertEquals(0L, time.nowMs)
            limiter.withPermit("steamspy:default") {}
            assertEquals(1_000L, time.nowMs)

            // A separate bucket on the same host must not inherit the 1 s spacing.
            limiter.withPermit("steamspy:all") {}
            assertEquals(1_000L, time.nowMs)
            limiter.withPermit("steamspy:all") {}
            assertEquals(61_000L, time.nowMs)

            assertEquals(listOf(1_000L, 60_000L), time.sleeps)

            // Persisted sync_quotas rows exist for the canonical bucket keys.
            assertEquals(
                2_000L,
                core.loadQuota("steamspy:default", HostRateLimiter.WINDOW_NEXT_ALLOWED)?.resetAt,
            )
            assertEquals(
                121_000L,
                core.loadQuota("steamspy:all", HostRateLimiter.WINDOW_NEXT_ALLOWED)?.resetAt,
            )
        }
    }

    @Test
    fun `musicbrainz and arxiv allow only one in-flight connection under concurrency`() = runBlocking {
        for (bucket in listOf(EntityRatePolicies.MUSICBRAINZ, EntityRatePolicies.ARXIV)) {
            withCore { core ->
                val time = FakeTime(0L)
                val limiter = HostRateLimiter(core, time.clock, time.sleeper)
                val active = AtomicInteger(0)
                val maxActive = AtomicInteger(0)
                val jobs = List(4) {
                    async {
                        limiter.withPermit(bucket) {
                            val current = active.incrementAndGet()
                            maxActive.updateAndGet { previous -> maxOf(previous, current) }
                            repeat(5) { yield() }
                            active.decrementAndGet()
                        }
                    }
                }
                jobs.awaitAll()
                assertEquals("bucket $bucket must serialize", 1, maxActive.get())
                assertEquals("bucket $bucket spaced starts", 3, time.sleeps.size)
                assertTrue(time.sleeps.all { it > 0L })
            }
        }
    }

    @Test
    fun `recordBackoff persists across a brand new limiter over the same sqlite db`() = runBlocking {
        val dbFile = tempDbFile()
        try {
            val firstTime = FakeTime(10_000L)
            JdbcSqlDriver.file(dbFile).use { driver ->
                val core = EntityGraphCore(driver)
                core.initialize()
                val limiter = HostRateLimiter(core, firstTime.clock, firstTime.sleeper)
                val until = limiter.recordBackoff("musicbrainz", 5_000L)
                assertEquals(15_000L, until)
                // A shorter cooldown never shortens an existing one.
                assertEquals(15_000L, limiter.recordBackoff("musicbrainz", 1_000L))
                assertEquals(
                    15_000L,
                    core.loadQuota("musicbrainz", HostRateLimiter.WINDOW_BACKOFF)?.resetAt,
                )
                // Also persist a plain quota spacing timestamp for another bucket.
                limiter.withPermit("steamspy:default") {}
                assertEquals(0, firstTime.sleeps.size)
            }

            val secondTime = FakeTime(10_000L)
            JdbcSqlDriver.file(dbFile).use { driver ->
                val core = EntityGraphCore(driver)
                core.initialize()
                val limiter = HostRateLimiter(core, secondTime.clock, secondTime.sleeper)
                assertEquals(15_000L, limiter.backoffUntil("musicbrainz"))
                // The next_allowed quota timestamp survived the restart as well.
                limiter.withPermit("steamspy:default") {}
                assertEquals(11_000L, secondTime.nowMs)
                limiter.withPermit("musicbrainz") {}
                assertEquals(listOf(1_000L, 4_000L), secondTime.sleeps)
                assertEquals(15_000L, secondTime.nowMs)
            }
        } finally {
            deleteDb(dbFile)
        }
    }

    @Test
    fun `parses retry-after delta seconds http-date and malformed values`() {
        assertEquals(2_000L, RetryAfter.parseMs("2", 0L))
        assertEquals(0L, RetryAfter.parseMs("0", 0L))
        assertEquals(0L, RetryAfter.parseMs("-5", 0L))
        assertEquals(0L, RetryAfter.parseMs(null, 0L))
        assertEquals(0L, RetryAfter.parseMs("", 0L))
        assertEquals(0L, RetryAfter.parseMs("not-a-date", 0L))

        val target = Instant.parse("2026-12-28T12:00:05Z")
        val now = Instant.parse("2026-12-28T12:00:00Z").toEpochMilli()
        val rfc1123 = DateTimeFormatter.RFC_1123_DATE_TIME
            .format(target.atZone(ZoneOffset.UTC))
        assertEquals(5_000L, RetryAfter.parseMs(rfc1123, now))
        val past = DateTimeFormatter.RFC_1123_DATE_TIME
            .format(Instant.parse("2026-12-28T11:59:55Z").atZone(ZoneOffset.UTC))
        assertEquals(0L, RetryAfter.parseMs(past, now))

        val rfc850 = DateTimeFormatter.ofPattern("EEEE, dd-MMM-yy HH:mm:ss zzz", java.util.Locale.US)
            .format(target.atZone(ZoneOffset.UTC))
        assertEquals(5_000L, RetryAfter.parseMs(rfc850, now))

        val asctime = DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss yyyy", java.util.Locale.US)
            .format(target.atZone(ZoneOffset.UTC))
        assertEquals(5_000L, RetryAfter.parseMs(asctime, now))
    }
}
