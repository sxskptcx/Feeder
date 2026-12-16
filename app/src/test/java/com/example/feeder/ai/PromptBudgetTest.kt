package com.example.feeder.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptBudgetTest {

    private fun section(id: String, text: String, required: Boolean = false) =
        PromptBudget.Section(id, text, required)

    @Test
    fun `all sections fit`() {
        val fitted = PromptBudget.fit(listOf(section("a", "aaa"), section("b", "bbb")), 100)
        assertEquals("aaa\n\nbbb", fitted.text)
        assertEquals(listOf("a", "b"), fitted.includedSections)
        assertFalse(fitted.truncated)
    }

    @Test
    fun `stops at the first optional section that does not fit`() {
        val fitted = PromptBudget.fit(
            listOf(
                section("a", "a".repeat(10)),
                section("b", "b".repeat(100)),
                section("c", "ccc"),
            ),
            30,
        )
        assertEquals(listOf("a"), fitted.includedSections)
        assertTrue(fitted.truncated)
        assertFalse(fitted.text.contains("ccc"))
    }

    @Test
    fun `truncates a required section`() {
        val fitted = PromptBudget.fit(
            listOf(
                section("s", "x".repeat(100), required = true),
                section("e", "e"),
            ),
            10,
        )
        assertEquals(listOf("s"), fitted.includedSections)
        assertEquals(10, fitted.text.length)
    }

    @Test
    fun `empty sections are skipped and a zero budget is empty`() {
        val fitted = PromptBudget.fit(
            listOf(section("a", " "), section("b", "b")),
            10,
        )
        assertEquals(listOf("b"), fitted.includedSections)
        assertEquals("", PromptBudget.fit(listOf(section("a", "aaa")), 0).text)
    }

    @Test
    fun `token estimate and surrogate truncation are safe`() {
        assertEquals(0, PromptBudget.estimateTokens(""))
        assertEquals(1, PromptBudget.estimateTokens("abc"))
        assertEquals(2, PromptBudget.estimateTokens("abcde"))

        val fitted = PromptBudget.fit(
            listOf(section("s", "a".repeat(9) + "\uD83D\uDE00", required = true)),
            10,
        )
        assertFalse(Character.isHighSurrogate(fitted.text.last()))
    }
}
