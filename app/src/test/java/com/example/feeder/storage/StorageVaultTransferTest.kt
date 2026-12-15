package com.example.feeder.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

/** Pure-JVM half of the vault: export archive layout + folder preview parsing. */
class StorageVaultTransferTest {

    @Test
    fun `export zip contains manifest and plain payload files`() {
        val payloads = mapOf(
            StorageFiles.USER_MENU to """{"menuItems":[{"topic":"baobab gardening"}]}""",
            StorageFiles.EAT_EVENTS to """{"items":[{"pageUrl":"https://example.com/v"}]}""",
        )
        val bytes = ByteArrayOutputStream().also { out ->
            StorageVault.writeExportZip(out, payloads)
        }.toByteArray()

        val entries = linkedMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertEquals(payloads.keys + "manifest.json", entries.keys)
        assertEquals(payloads[StorageFiles.USER_MENU], entries[StorageFiles.USER_MENU])
        assertEquals(payloads[StorageFiles.EAT_EVENTS], entries[StorageFiles.EAT_EVENTS])
        assertTrue(entries.getValue("manifest.json").contains("\"format\": \"feeder-export\""))
        assertTrue(entries.getValue("manifest.json").contains(StorageFiles.USER_MENU))
    }

    @Test
    fun `export of an empty store is still a valid archive`() {
        val bytes = ByteArrayOutputStream().also { out ->
            StorageVault.writeExportZip(out, emptyMap())
        }.toByteArray()
        val names = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                names += entry.name
            }
        }
        assertEquals(listOf("manifest.json"), names)
    }

    @Test
    fun `countArray handles wrapper roots arrays and garbage`() {
        assertEquals(3, StoragePreview.countArray("""{"items":[1,2,3]}""", "items"))
        assertEquals(2, StoragePreview.countArray("""[1,2]""", "items"))
        assertEquals(0, StoragePreview.countArray("""{"other":[]}""", "items"))
        assertEquals(0, StoragePreview.countArray("not json", "items"))
        assertEquals(0, StoragePreview.countArray("""{"items":"nope"}""", "items"))
    }

    @Test
    fun `parseCandidateFlags counts played and rejected only when true`() {
        val payload = """{"items":[
            {"id":1,"played":true,"rejected":false},
            {"id":2,"played":false,"rejected":true},
            {"id":3},
            {"id":4,"played":true,"rejected":true}
        ]}"""
        val flags = StoragePreview.parseCandidateFlags(payload)
        assertEquals(Triple(4, 2, 2), flags)
    }

    @Test
    fun `parseCandidateFlags tolerates missing and malformed documents`() {
        assertNull(StoragePreview.parseCandidateFlags("{}"))
        assertNull(StoragePreview.parseCandidateFlags("garbage"))
        assertEquals(
            Triple(0, 0, 0),
            StoragePreview.parseCandidateFlags("""{"items":[]}"""),
        )
    }

    @Test
    fun `summarize counts eats across hot log and archives`() {
        val preview = StoragePreview.summarize(
            label = "test",
            payloads = mapOf(
                StorageFiles.EAT_EVENTS to """{"items":[1,2]}""",
                "eat_archive-2025-11.json" to """{"items":[1,2,3]}""",
                "eat_archive-2025-10.json" to """{"items":[1]}""",
                StorageFiles.USER_MENU to """{"menuItems":[{"topic":"a"},{"topic":"b"}]}""",
                StorageFiles.SAVED_LINKS to """{"items":[1]}""",
                StorageFiles.CANDIDATES to """{"items":[
                    {"id":1,"played":true,"rejected":false},
                    {"id":2,"played":false,"rejected":true},
                    {"id":3}
                ]}""",
            ),
        )
        assertEquals(6, preview.eatCount)
        assertEquals(2, preview.menuItems)
        assertEquals(1, preview.savedLinks)
        assertEquals(3, preview.candidates)
        assertEquals(1, preview.played)
        assertEquals(1, preview.rejected)
        assertTrue(preview.canRestore)
    }

    @Test
    fun `summarize handles empty payloads and newer schemas`() {
        val empty = StoragePreview.summarize("empty", emptyMap())
        assertEquals(0, empty.eatCount)
        assertTrue(!empty.canRestore)
        val newer = StoragePreview.summarize("newer", mapOf(StorageFiles.USER_MENU to "{}"), newerSchema = true)
        assertTrue(!newer.canRestore)
    }
}
