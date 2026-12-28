package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.JdbcSqlDriver
import com.example.feeder.graph.SyncState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SyncCursorStoreTest {

    private fun tempDbFile(): File =
        File.createTempFile("feeder_cursor_test_", ".db").also { it.delete() }

    private fun deleteDb(file: File) {
        file.delete()
        File(file.path + "-wal").delete()
        File(file.path + "-shm").delete()
    }

    @Test
    fun `cursor validators counts success failure and reset round-trip against sqlite`() {
        val dbFile = tempDbFile()
        try {
            JdbcSqlDriver.file(dbFile).use { driver ->
                val core = EntityGraphCore(driver).also { it.initialize() }
                val store = SyncCursorStore(core, RateClock { 1_000L })

                assertNull(store.read("musicbrainz"))
                assertEquals("", store.loadOrEmpty("musicbrainz").cursor)

                val first = store.updateCursor(
                    source = "musicbrainz",
                    cursor = "offset=25",
                    etag = "\"etag-1\"",
                    lastModified = "Mon, 28 Dec 2026 12:00:00 GMT",
                    itemCount = 25,
                    totalCount = 200,
                )
                assertEquals("offset=25", first.cursor)
                assertEquals("\"etag-1\"", first.etag)
                assertEquals("Mon, 28 Dec 2026 12:00:00 GMT", first.lastModified)
                assertEquals(25, first.itemCount)
                assertEquals(200, first.totalCount)
                assertEquals(1_000L, first.updatedAt)

                val nextCursor = store.updateCursor(
                    source = "musicbrainz",
                    cursor = "offset=50",
                    nowMs = 2_000L,
                )
                assertEquals("offset=50", nextCursor.cursor)
                assertEquals("\"etag-1\"", nextCursor.etag)
                assertEquals(25, nextCursor.itemCount)

                val syncing = store.markSyncing("musicbrainz", nowMs = 2_100L)
                assertEquals(SyncStatus.SYNCING, syncing.status)

                val success = store.markSuccess(
                    source = "musicbrainz",
                    nowMs = 3_000L,
                    cursor = "offset=75",
                    etag = "\"etag-2\"",
                    lastModified = "Mon, 28 Dec 2026 13:00:00 GMT",
                    itemCount = 50,
                    totalCount = 200,
                )
                assertEquals(SyncStatus.OK, success.status)
                assertEquals("offset=75", success.cursor)
                assertEquals("\"etag-2\"", success.etag)
                assertEquals(50, success.itemCount)
                assertEquals(200, success.totalCount)
                assertEquals(3_000L, success.lastSuccessAt)
                assertEquals(0L, success.nextAllowedAt)
                assertEquals("", success.error)
                assertEquals(3_000L, success.updatedAt)
            }

            // Reopen the same SQLite file with a brand-new core/store.
            JdbcSqlDriver.file(dbFile).use { driver ->
                val core = EntityGraphCore(driver).also { it.initialize() }
                val store = SyncCursorStore(core, RateClock { 4_000L })
                val persisted = store.read("musicbrainz")
                assertTrue(persisted != null)
                assertEquals("offset=75", persisted!!.cursor)
                assertEquals("\"etag-2\"", persisted.etag)
                assertEquals("Mon, 28 Dec 2026 13:00:00 GMT", persisted.lastModified)
                assertEquals(3_000L, persisted.lastSuccessAt)
                assertEquals(50, persisted.itemCount)
                assertEquals(200, persisted.totalCount)

                val failed = store.markFailure(
                    source = "musicbrainz",
                    error = "<html>\n  server   busy  </html>",
                    nowMs = 5_000L,
                    retryAfterMs = 7_000L,
                )
                assertEquals(SyncStatus.ERROR, failed.status)
                assertEquals("server busy", failed.error)
                assertEquals(3_000L, failed.lastSuccessAt)
                assertEquals("offset=75", failed.cursor)
                assertEquals("\"etag-2\"", failed.etag)
                assertEquals(50, failed.itemCount)
                assertEquals(12_000L, failed.nextAllowedAt)
                assertEquals(5_000L, failed.updatedAt)

                assertEquals(6_000L, store.backoffRemainingMs("musicbrainz", 6_000L))
                assertTrue(store.isBackoffActive("musicbrainz", 11_999L))
                assertFalse(store.isBackoffActive("musicbrainz", 12_000L))

                val clearedError = store.markSuccess("musicbrainz", nowMs = 13_000L)
                assertEquals("", clearedError.error)
                assertEquals(0L, clearedError.nextAllowedAt)
                assertEquals(13_000L, clearedError.lastSuccessAt)
                assertEquals("offset=75", clearedError.cursor)

                store.updateValidator("musicbrainz", null, null, nowMs = 14_000L)
                val noValidators = store.read("musicbrainz")!!
                assertNull(noValidators.etag)
                assertNull(noValidators.lastModified)
                assertEquals("offset=75", noValidators.cursor)

                store.reset("musicbrainz")
                assertNull(store.read("musicbrainz"))
                assertEquals(0L, store.backoffRemainingMs("musicbrainz", 15_000L))
            }
        } finally {
            deleteDb(dbFile)
        }
    }

    @Test
    fun `legacy plain-text cursor remains compatible with typed helper`() {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver).also { it.initialize() }
            core.saveSyncState(
                SyncState(
                    source = "steam_store",
                    cursor = "page=3",
                    lastSyncedAt = 111L,
                    nextAllowedAt = 222L,
                    status = "ok",
                    error = "",
                    updatedAt = 333L,
                ),
            )
            val store = SyncCursorStore(core)
            val checkpoint = store.read("steam_store")
            assertTrue(checkpoint != null)
            assertEquals("page=3", checkpoint!!.cursor)
            assertNull(checkpoint.etag)
            assertNull(checkpoint.lastModified)
            assertEquals(111L, checkpoint.lastSuccessAt)
            assertEquals(222L, checkpoint.nextAllowedAt)
            assertEquals("ok", checkpoint.status)
            assertEquals(333L, checkpoint.updatedAt)
            assertEquals(0, checkpoint.itemCount)
            assertEquals(0, checkpoint.totalCount)
        }
    }
}
