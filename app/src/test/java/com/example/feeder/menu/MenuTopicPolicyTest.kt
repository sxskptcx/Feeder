package com.example.feeder.menu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuTopicPolicyTest {

    @Test
    fun stripsFormatSuffixes() {
        assertEquals(
            "Big Bang Theory",
            MenuTopicPolicy.canonicalize("Big Bang Theory bloopers and compilation scenes"),
        )
        assertEquals(
            "Kotlin",
            MenuTopicPolicy.canonicalize("Kotlin programming tutorial"),
        )
        assertEquals(
            "FL Studio trap beat",
            MenuTopicPolicy.canonicalize("FL Studio trap beat from scratch"),
        )
        assertEquals(
            "Minecraft parkour",
            MenuTopicPolicy.canonicalize("Minecraft parkour gameplay"),
        )
    }

    @Test
    fun keepsTheSubject() {
        assertEquals("Rain World", MenuTopicPolicy.canonicalize("Rain World"))
        assertEquals("Hippo & Tortoise", MenuTopicPolicy.canonicalize("Hippo & Tortoise"))
        assertEquals("TSMC vs Samsung", MenuTopicPolicy.canonicalize("TSMC vs Samsung"))
    }

    @Test
    fun neverReturnsBlankForRealInput() {
        assertEquals("clips", MenuTopicPolicy.canonicalize("clips"))
        assertEquals("", MenuTopicPolicy.canonicalize("   "))
        assertEquals("and", MenuTopicPolicy.canonicalize("and"))
    }

    @Test
    fun isIdempotent() {
        for (raw in listOf(
            "Big Bang Theory bloopers and compilation scenes",
            "Kotlin coroutines programming tutorial",
            "hippo-tortoise friendship animal tales",
            "  spaces   and   more  ",
        )) {
            val once = MenuTopicPolicy.canonicalize(raw)
            assertEquals(once, MenuTopicPolicy.canonicalize(once))
        }
    }

    @Test
    fun boundsLengthOnAWordBoundary() {
        val long = "supercalifragilisticexpialidocious donkey kong country"
        val result = MenuTopicPolicy.canonicalize(long)
        assertTrue(result.length <= MenuTopicPolicy.MAX_TOPIC_CHARS)
        assertFalse(result.endsWith(" "))
    }

    @Test
    fun sameInterestUsesWholeWords() {
        assertTrue(MenuTopicPolicy.sameInterest("Minecraft", "Minecraft parkour"))
        assertTrue(
            MenuTopicPolicy.sameInterest(
                "Big Bang Theory clips",
                "Big Bang Theory",
            ),
        )
        assertFalse(MenuTopicPolicy.sameInterest("car", "cartoon"))
        assertFalse(MenuTopicPolicy.sameInterest("", "Minecraft"))
        assertTrue(MenuTopicPolicy.sameInterest("Rain World", "rain world"))
    }

    @Test
    fun punctuationAndSpacingAreNormalized() {
        assertEquals(
            "Minecraft",
            MenuTopicPolicy.canonicalize("  Minecraft   "),
        )
        assertEquals(
            "Big Bang Theory",
            MenuTopicPolicy.canonicalize("Big Bang Theory: bloopers"),
        )
    }
}
