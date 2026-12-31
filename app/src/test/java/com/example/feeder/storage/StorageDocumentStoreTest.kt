package com.example.feeder.storage

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Crash/recovery behaviour of the document store, exercised on the real
 * [FileStorageBackend] against a temp directory (no Android needed).
 */
class StorageDocumentStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun store(): StorageDocumentStore =
        StorageDocumentStore(FileStorageBackend(temp.root))

    private fun file(name: String): File = File(temp.root, name)

    @Test
    fun `write then read returns the payload`() = runBlocking {
        val store = store()
        store.write(StorageFiles.USER_MENU, """{"menuItems":[]}""")
        val entry = store.read(StorageFiles.USER_MENU)
        assertNotNull(entry)
        assertEquals("""{"menuItems":[]}""", entry!!.payload)
        assertEquals(1L, entry.generation)
        assertFalse(entry.fromBackup)
    }

    @Test
    fun `corrupt current generation falls back to the backup`() = runBlocking {
        val store = store()
        store.write(StorageFiles.USER_MENU, """{"generation":1}""")
        store.write(StorageFiles.USER_MENU, """{"generation":2}""")
        // Simulate a crash during the last write: main is truncated garbage,
        // the backup slot still holds generation 1.
        file(StorageFiles.USER_MENU).writeText("""{"format":"feeder-storage","schema":1,"generation":2,"sha256":"deadbeef","payload":"trunc""")
        val entry = store.read(StorageFiles.USER_MENU)
        assertNotNull(entry)
        assertEquals("""{"generation":1}""", entry!!.payload)
        assertTrue(entry.fromBackup)
    }

    @Test
    fun `both generations corrupt returns null and preserves the bytes`() = runBlocking {
        val store = store()
        store.write(StorageFiles.EAT_EVENTS, """{"items":[]}""")
        file(StorageFiles.EAT_EVENTS).writeText("garbage-main")
        file(StorageFiles.EAT_EVENTS + StorageDocumentStore.BACKUP_SUFFIX).writeText("garbage-bak")
        assertNull(store.read(StorageFiles.EAT_EVENTS))
        assertTrue(file(StorageFiles.EAT_EVENTS + StorageDocumentStore.CORRUPT_SUFFIX).isFile)
    }

    @Test
    fun `legacy file is read then upgraded on next write`() = runBlocking {
        file(StorageFiles.EAT_ENRICHMENT).writeText("""[{"topic":"Vulkan"}]""")
        val store = store()
        assertEquals("""[{"topic":"Vulkan"}]""", store.read(StorageFiles.EAT_ENRICHMENT)!!.payload)
        store.write(StorageFiles.EAT_ENRICHMENT, """[{"topic":"Vulkan"},{"topic":"Compose"}]""")
        val text = file(StorageFiles.EAT_ENRICHMENT).readText()
        assertTrue(text.contains(StorageIntegrity.FORMAT))
        assertEquals(2, StorageIntegrity.payloadOrNull(text)!!.split("topic").size - 1)
    }

    @Test
    fun `newer schema is never overwritten`() = runBlocking {
        val newer = StorageIntegrity.encode(
            """{"menuItems":[]}""",
            generation = 9L,
            schema = StorageIntegrity.SCHEMA + 1,
        )
        file(StorageFiles.USER_MENU).writeText(newer)
        val store = store()
        assertNull(store.read(StorageFiles.USER_MENU))
        // A write from this (older) build must not downgrade the document:
        // it is refused loudly so callers cannot think it succeeded.
        try {
            store.write(StorageFiles.USER_MENU, """{"menuItems":[{"topic":"x"}]}""")
            org.junit.Assert.fail("write should have been refused")
        } catch (_: java.io.IOException) {
            // expected
        }
        assertEquals(newer, file(StorageFiles.USER_MENU).readText())
    }

    @Test
    fun `delete removes both slots`() = runBlocking {
        val store = store()
        store.write(StorageFiles.SAVED_LINKS, """{"items":[]}""")
        store.write(StorageFiles.SAVED_LINKS, """{"items":[{"pageUrl":"a"}]}""")
        assertTrue(file(StorageFiles.SAVED_LINKS).isFile)
        assertTrue(file(StorageFiles.SAVED_LINKS + StorageDocumentStore.BACKUP_SUFFIX).isFile)
        store.delete(StorageFiles.SAVED_LINKS)
        assertFalse(file(StorageFiles.SAVED_LINKS).exists())
        assertFalse(file(StorageFiles.SAVED_LINKS + StorageDocumentStore.BACKUP_SUFFIX).exists())
        assertNull(store.read(StorageFiles.SAVED_LINKS))
    }

    @Test
    fun `readAllPayloads only returns known data files`() = runBlocking {
        val store = store()
        store.write(StorageFiles.CANDIDATES, """{"items":[]}""")
        store.write(StorageFiles.USER_MENU, """{"menuItems":[]}""")
        store.write("eat_archive-2025-11.json", """{"items":[]}""")
        file("some_other_file.json").writeText("""{"whatever":true}""")
        file("feed_candidates.json.corrupt").writeText("junk")
        val payloads = store.readAllPayloads()
        assertEquals(
            setOf(StorageFiles.CANDIDATES, StorageFiles.USER_MENU, "eat_archive-2025-11.json"),
            payloads.keys,
        )
    }

    @Test
    fun `dataFilesIn lists known documents and archive shards only`() {
        val names = listOf(
            "user_menu.json",
            "feeder-snapshot-20261215-2015.zip",
            "eat_archive-2025-12.json",
            "eat_archive-2025-11.json",
            "foreign.json",
            "user_menu.json.bak",
        )
        assertEquals(
            listOf(
                StorageFiles.USER_MENU,
                "eat_archive-2025-11.json",
                "eat_archive-2025-12.json",
            ),
            StorageFiles.dataFilesIn(names),
        )
    }

    @Test
    fun `write sanitizes unpaired surrogate payload and verifies it`() = runBlocking {
        val store = store()
        val written = store.write("feed_candidates.json", "title \uD83D truncated")
        assertEquals("title \uFFFD truncated", written.payload)
        val read = store.read("feed_candidates.json")
        assertEquals("title \uFFFD truncated", read?.payload)
    }
}
