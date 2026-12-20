package com.example.feeder.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Importing backup ZIPs: round-trip, envelopes, safety rules, corrupt input. */
class BackupArchiveTest {

    private fun zip(entries: Map<String, ByteArray>): ByteArray =
        ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                for ((name, bytes) in entries) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
        }.toByteArray()

    private fun text(value: String) = value.toByteArray(Charsets.UTF_8)

    @Test
    fun `exported backup round-trips through import`() {
        val payloads = mapOf(
            StorageFiles.USER_MENU to """{"menuItems":[{"topic":"baobab"}]}""",
            StorageFiles.EAT_EVENTS to """{"items":[{"pageUrl":"https://example.com"}]}""",
            StorageFiles.CANDIDATES to """{"items":[]}""",
        )
        val export = ByteArrayOutputStream().also { out ->
            StorageVault.writeExportZip(out, payloads)
        }.toByteArray()
        val imported = BackupArchive.read(ByteArrayInputStream(export))
        assertNull(imported.error)
        assertEquals(payloads, imported.payloads)
        assertTrue(imported.skipped.isEmpty())
    }

    @Test
    fun `user settings blacklist round-trips through backup`() {
        val settings = """{"schema":2,"blacklistedTopics":["Spiders","Rain World"]}"""
        val payloads = mapOf(StorageFiles.APP_SETTINGS to settings)
        val export = ByteArrayOutputStream().also { out ->
            StorageVault.writeExportZip(out, payloads)
        }.toByteArray()
        val imported = BackupArchive.read(ByteArrayInputStream(export))
        assertNull(imported.error)
        assertEquals(settings, imported.payloads[StorageFiles.APP_SETTINGS])
        assertTrue(imported.payloads.getValue(StorageFiles.APP_SETTINGS).contains("blacklistedTopics"))
    }

    @Test
    fun `enveloped documents are imported as their payload`() {
        val envelope = StorageIntegrity.encode("""{"items":[1,2]}""", generation = 4)
        val imported = BackupArchive.read(
            ByteArrayInputStream(zip(mapOf(StorageFiles.SAVED_LINKS to text(envelope)))),
        )
        assertEquals("""{"items":[1,2]}""", imported.payloads[StorageFiles.SAVED_LINKS])
    }

    @Test
    fun `eat archive shards are importable data files`() {
        val imported = BackupArchive.read(
            ByteArrayInputStream(
                zip(mapOf("eat_archive-2025-11.json" to text("""{"items":[]}"""))),
            ),
        )
        assertTrue(imported.payloads.containsKey("eat_archive-2025-11.json"))
    }

    @Test
    fun `unknown manifest and traversal entries are skipped`() {
        val imported = BackupArchive.read(
            ByteArrayInputStream(
                zip(
                    mapOf(
                        "manifest.json" to text("""{"format":"feeder-export"}"""),
                        "foreign.json" to text("""{"x":1}"""),
                        "../user_menu.json" to text("""{"x":1}"""),
                        "nested/user_menu.json" to text("""{"x":1}"""),
                        StorageFiles.USER_MENU to text("""{"menuItems":[]}"""),
                    ),
                ),
            ),
        )
        assertEquals(setOf(StorageFiles.USER_MENU), imported.payloads.keys)
        assertTrue(imported.skipped.contains("../user_menu.json"))
        assertTrue(imported.skipped.contains("nested/user_menu.json"))
        assertTrue(imported.skipped.contains("foreign.json"))
    }

    @Test
    fun `corrupt entry is skipped but valid entries are kept`() {
        val imported = BackupArchive.read(
            ByteArrayInputStream(
                zip(
                    mapOf(
                        StorageFiles.USER_MENU to text("not json at all"),
                        StorageFiles.EAT_EVENTS to text("""{"items":[]}"""),
                    ),
                ),
            ),
        )
        assertEquals(setOf(StorageFiles.EAT_EVENTS), imported.payloads.keys)
        assertTrue(imported.skipped.any { it.startsWith(StorageFiles.USER_MENU) })
    }

    @Test
    fun `duplicate names keep the last entry`() {
        // Java's ZipOutputStream refuses duplicate names, but the ZIP format
        // (and a hand-made/malicious archive) allows them.
        val archive = rawZip(
            "user_menu.json" to text("""{"value":"first"}"""),
            "user_menu.json" to text("""{"value":"second"}"""),
        )
        val imported = BackupArchive.read(ByteArrayInputStream(archive))
        assertTrue(imported.payloads.getValue(StorageFiles.USER_MENU).contains("second"))
        assertTrue(imported.skipped.any { it.contains("duplicate") })
    }

    @Test
    fun `entry and total size caps reject oversized data`() {
        val big = text("""{"items":[""" + "x".repeat(2048) + "\"]}")
        val archive = zip(mapOf(StorageFiles.EAT_EVENTS to big))
        val perEntry = BackupArchive.read(ByteArrayInputStream(archive), maxEntryBytes = 1024)
        assertTrue(perEntry.payloads.isEmpty())
        assertTrue(perEntry.skipped.any { it.contains("too large") })

        val total = BackupArchive.read(
            ByteArrayInputStream(
                zip(
                    mapOf(
                        StorageFiles.EAT_EVENTS to text("""{"items":[]}"""),
                        StorageFiles.USER_MENU to text("""{"menuItems":[]}"""),
                    ),
                ),
            ),
            maxTotalBytes = 5,
        )
        assertNotNull(total.error)
    }

    @Test
    fun `garbage and empty archives fail safely`() {
        val garbage = BackupArchive.read(ByteArrayInputStream(text("this is not a zip")))
        assertNotNull(garbage.error)
        assertTrue(garbage.payloads.isEmpty())

        val emptyZip = zip(emptyMap())
        val empty = BackupArchive.read(ByteArrayInputStream(emptyZip))
        assertNotNull(empty.error)
        assertFalse(empty.hasData)
    }

    /** Minimal stored-entry ZIP writer so duplicate names can be tested. */
    private fun rawZip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        val central = ByteArrayOutputStream()
        var offset = 0
        fun ByteArrayOutputStream.le16(value: Int) {
            write(value and 0xFF); write((value ushr 8) and 0xFF)
        }
        fun ByteArrayOutputStream.le32(value: Long) {
            repeat(4) { write(((value ushr (8 * it)) and 0xFF).toInt()) }
        }
        fun crc(bytes: ByteArray): Long {
            val c = java.util.zip.CRC32()
            c.update(bytes)
            return c.value
        }
        for ((name, data) in entries) {
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            val checksum = crc(data)
            out.le32(0x04034b50L); out.le16(20); out.le16(0); out.le16(0)
            out.le16(0); out.le16(0); out.le32(checksum)
            out.le32(data.size.toLong()); out.le32(data.size.toLong())
            out.le16(nameBytes.size); out.le16(0); out.write(nameBytes); out.write(data)

            central.le32(0x02014b50L); central.le16(20); central.le16(20); central.le16(0)
            central.le16(0); central.le16(0); central.le16(0); central.le32(checksum)
            central.le32(data.size.toLong()); central.le32(data.size.toLong())
            central.le16(nameBytes.size); central.le16(0); central.le16(0)
            central.le16(0); central.le16(0); central.le32(0L)
            central.le32(offset.toLong()); central.write(nameBytes)
            offset += 30 + nameBytes.size + data.size
        }
        val centralBytes = central.toByteArray()
        out.write(centralBytes)
        out.le32(0x06054b50L); out.le16(0); out.le16(0)
        out.le16(entries.size); out.le16(entries.size)
        out.le32(centralBytes.size.toLong()); out.le32(offset.toLong()); out.le16(0)
        return out.toByteArray()
    }
}
