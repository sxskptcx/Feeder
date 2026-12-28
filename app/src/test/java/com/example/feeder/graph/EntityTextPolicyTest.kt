package com.example.feeder.graph

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EntityTextPolicyTest {

    @Test
    fun `normalizeName is case diacritic and punctuation insensitive`() {
        assertEquals("signalis", EntityTextPolicy.normalizeName("  SIGNALIS!! "))
        assertEquals("pokemon", EntityTextPolicy.normalizeName("Pokémon"))
        assertEquals("king gizzard and the lizard wizard", EntityTextPolicy.normalizeName("King Gizzard & The Lizard Wizard"))
        assertEquals("", EntityTextPolicy.normalizeName("   "))
    }

    @Test
    fun `encode and decode lists round trip without separators`() {
        val encoded = EntityTextPolicy.encodeList(listOf("Indie\nGame", "Horror", "horror", "  Pixel   Art "))
        assertEquals(listOf("Indie Game", "Horror", "Pixel Art"), EntityTextPolicy.decodeList(encoded))
        assertEquals(emptyList<String>(), EntityTextPolicy.decodeList(""))
    }

    @Test
    fun `fts query sanitizes punctuation and builds prefix tokens`() {
        assertEquals("minecraft* speedrun*", EntityTextPolicy.ftsQuery("Minecraft: Speedrun!"))
        assertEquals("pokemon*", EntityTextPolicy.ftsQuery("Pokémon"))
        assertNull(EntityTextPolicy.ftsQuery("?!''"))
        assertEquals("a* b* c*", EntityTextPolicy.ftsQuery("a b c d e f g h i j", maxTokens = 3))
    }
}
