package com.example.feeder.storage

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Crash/recovery behaviour of the Phase 2.8 append-only journal on a real file backend. */
class DocumentJournalTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun journal(): DocumentJournal =
        DocumentJournal(FileStorageBackend(temp.root), StorageFiles.CANDIDATES)

    private fun file(): File = File(temp.root, StorageFiles.CANDIDATES + DocumentJournal.SUFFIX)

    @Test
    fun `appended entries are read back in order`() = runBlocking {
        val journal = journal()
        journal.append(listOf("""{"op":1}""", """{"op":2}"""))
        journal.append("""{"op":3}""")
        val snapshot = journal.read()
        assertEquals(listOf("""{"op":1}""", """{"op":2}""", """{"op":3}"""), snapshot.entries)
        assertEquals(0, snapshot.invalidLines)
        assertTrue(snapshot.bytes > 0)
    }

    @Test
    fun `a torn last line is ignored but earlier entries survive`() = runBlocking {
        val journal = journal()
        journal.append("""{"op":1}""")
        journal.append("""{"op":2}""")
        // Simulate a crash mid-append: half a JSON line without checksum.
        file().appendText("""{"sha256":"deadbeef","pay""")
        val snapshot = journal.read()
        assertEquals(listOf("""{"op":1}""", """{"op":2}"""), snapshot.entries)
        assertEquals(1, snapshot.invalidLines)
    }

    @Test
    fun `a corrupted record is skipped without losing the next one`() = runBlocking {
        val journal = journal()
        journal.append("""{"op":1}""")
        journal.append("""{"op":2}""")
        // Flip the first line's checksum, keep the second intact.
        val lines = file().readLines()
        val broken = lines[0].replace("\"sha256\":\"", "\"sha256\":\"0")
        file().writeText((listOf(broken) + lines.drop(1)).joinToString("\n") + "\n")
        val snapshot = journal.read()
        assertEquals(listOf("""{"op":2}"""), snapshot.entries)
        assertEquals(1, snapshot.invalidLines)
    }

    @Test
    fun `clear removes the journal and reads as empty`() = runBlocking {
        val journal = journal()
        journal.append("""{"op":1}""")
        journal.clear()
        assertTrue(journal.read().entries.isEmpty())
        assertTrue(!file().exists())
    }

    @Test
    fun `empty append is a no-op`() = runBlocking {
        val journal = journal()
        journal.append(emptyList())
        assertTrue(journal.read().entries.isEmpty())
        assertTrue(!file().exists())
    }
}
