package com.example.feeder.menu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BlacklistPolicyTest {

    @Test
    fun sanitizeTrimsCollapsesAndDedupesCaseInsensitively() {
        val result = BlacklistPolicy.sanitize(
            listOf("  Rain   World ", "", "rain world", "Minecraft", "\t"),
        )
        assertEquals(listOf("Rain World", "Minecraft"), result)
    }

    @Test
    fun addDoesNotDuplicateAndIgnoresBlank() {
        val base = listOf("Minecraft")
        assertEquals(listOf("Minecraft", "Kotlin"), BlacklistPolicy.add(base, "  Kotlin "))
        assertEquals(listOf("Minecraft"), BlacklistPolicy.add(base, "   "))
        assertEquals(listOf("Minecraft"), BlacklistPolicy.add(base, "minecraft"))
    }

    @Test
    fun migrateFoldsLegacySuppressedLabelsOnce() {
        val current = listOf("Kotlin")
        val legacy = listOf("Rain World", "  rain world ", "kOTLIN", "")
        val migrated = BlacklistPolicy.migrate(current, legacy)
        assertEquals(listOf("Kotlin", "Rain World"), migrated)
        // Re-running the migration with the same legacy data is idempotent.
        assertEquals(migrated, BlacklistPolicy.migrate(migrated, legacy))
    }

    @Test
    fun removeIsCaseInsensitiveAndBoundsLength() {
        assertEquals(
            listOf("Minecraft"),
            BlacklistPolicy.remove(listOf("Rain World", "Minecraft"), "  rain   world "),
        )
        val long = "x".repeat(500)
        assertEquals(BlacklistPolicy.MAX_LABEL_CHARS, BlacklistPolicy.sanitize(listOf(long)).single().length)
    }

    @Test
    fun sanitizeCapsTheList() {
        val many = (0 until BlacklistPolicy.MAX_TOPICS + 50).map { "topic $it" }
        assertEquals(BlacklistPolicy.MAX_TOPICS, BlacklistPolicy.sanitize(many).size)
    }

    @Test
    fun canonicalNormalizesForMatching() {
        assertEquals("rain world", BlacklistPolicy.canonical("  Rain   WORLD "))
        assertTrue(BlacklistPolicy.canonical("A  B") == "a b")
    }

    @Test
    fun extractLegacySuppressedLabelsParsesOnlyLabels() {
        val legacy = """
            {"format":"feeder-user-image","suppressed":[
              {"facetId":"f_1","label":"Rain World","reason":"hidden"},
              {"label":"  Spiders  "},
              {"label":42},
              null
            ]}
        """.trimIndent()
        assertEquals(
            listOf("Rain World", "  Spiders  "),
            BlacklistPolicy.extractLegacySuppressedLabels(legacy),
        )
        assertTrue(BlacklistPolicy.extractLegacySuppressedLabels(null).isEmpty())
        assertTrue(BlacklistPolicy.extractLegacySuppressedLabels("").isEmpty())
        assertTrue(BlacklistPolicy.extractLegacySuppressedLabels("not json").isEmpty())
        assertTrue(BlacklistPolicy.extractLegacySuppressedLabels("{}").isEmpty())
    }
}
