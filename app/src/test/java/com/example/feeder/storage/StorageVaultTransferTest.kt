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
}
