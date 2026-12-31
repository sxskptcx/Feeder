package com.example.feeder.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageIntegrityTest {

    private val json = """{"items":[{"id":1,"title":"hello"}]}"""

    @Test
    fun `encode and decode round trip keeps payload and generation`() {
        val envelope = StorageIntegrity.encode(json, generation = 7L, savedAt = 123L)
        val decoded = StorageIntegrity.decode(envelope)
        assertTrue(decoded is StorageIntegrity.Decoded.Current)
        val document = (decoded as StorageIntegrity.Decoded.Current).document
        assertEquals(json, document.payload)
        assertEquals(7L, document.generation)
        assertEquals(123L, document.savedAt)
        assertEquals(StorageIntegrity.SCHEMA, document.schema)
        assertEquals(StorageIntegrity.sha256(json), document.sha256)
    }

    @Test
    fun `tampered payload is detected as corrupt`() {
        val envelope = StorageIntegrity.encode(json, generation = 1L)
        val tampered = envelope.replace("hello", "hacked")
        assertTrue(StorageIntegrity.decode(tampered) is StorageIntegrity.Decoded.Corrupt)
    }

    @Test
    fun `truncated envelope is corrupt`() {
        val envelope = StorageIntegrity.encode(json, generation = 1L)
        assertTrue(
            StorageIntegrity.decode(envelope.take(envelope.length / 2)) is
                StorageIntegrity.Decoded.Corrupt,
        )
    }

    @Test
    fun `legacy raw json is accepted as legacy`() {
        val decoded = StorageIntegrity.decode(json)
        assertTrue(decoded is StorageIntegrity.Decoded.Legacy)
        assertEquals(json, (decoded as StorageIntegrity.Decoded.Legacy).payload)
        assertTrue(StorageIntegrity.isFeederDocument(json))
    }

    @Test
    fun `newer schema is refused instead of downgraded`() {
        val envelope = StorageIntegrity.encode(
            json,
            generation = 2L,
            schema = StorageIntegrity.SCHEMA + 1,
        )
        val decoded = StorageIntegrity.decode(envelope)
        assertTrue(decoded is StorageIntegrity.Decoded.NewerSchema)
        assertEquals(StorageIntegrity.SCHEMA + 1, (decoded as StorageIntegrity.Decoded.NewerSchema).schema)
        assertNull(StorageIntegrity.payloadOrNull(envelope))
    }

    @Test
    fun `blank and missing text is missing`() {
        assertTrue(StorageIntegrity.decode(null) is StorageIntegrity.Decoded.Missing)
        assertTrue(StorageIntegrity.decode("") is StorageIntegrity.Decoded.Missing)
        assertTrue(StorageIntegrity.decode("   ") is StorageIntegrity.Decoded.Missing)
    }

    @Test
    fun `invalid json is corrupt`() {
        assertTrue(StorageIntegrity.decode("{not json") is StorageIntegrity.Decoded.Corrupt)
        assertFalse(StorageIntegrity.isFeederDocument("{not json"))
    }

    @Test
    fun `checksum is stable and distinguishes content`() {
        assertEquals(StorageIntegrity.sha256(json), StorageIntegrity.sha256(json))
        assertTrue(StorageIntegrity.sha256(json) != StorageIntegrity.sha256(json + " "))
    }

    @Test
    fun `sanitizeUnicode repairs unpaired surrogates but keeps valid emoji pairs`() {
        val valid = "Cats \uD83D\uDE3A play"
        assertEquals(valid, StorageIntegrity.sanitizeUnicode(valid))
        val broken = "Trailing high\uD83D"
        assertEquals("Trailing high\uFFFD", StorageIntegrity.sanitizeUnicode(broken))
        val loneLow = "Bad \uDE3A low"
        assertEquals("Bad \uFFFD low", StorageIntegrity.sanitizeUnicode(loneLow))
        // Encoded envelope with repaired text verifies cleanly.
        val payload = StorageIntegrity.sanitizeUnicode(broken)
        val envelope = StorageIntegrity.encode(payload, 3L, 42L)
        val decoded = StorageIntegrity.decode(envelope) as StorageIntegrity.Decoded.Current
        assertEquals(payload, decoded.document.payload)
    }
}
