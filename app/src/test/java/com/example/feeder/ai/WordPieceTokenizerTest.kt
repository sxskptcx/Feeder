package com.example.feeder.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Golden ids come from the reference HuggingFace `BertTokenizer` used by
 * all-MiniLM-L6-v2 (`do_lower_case=true`, default accent stripping). Any
 * divergence means on-device embeddings would silently differ from the model's
 * training-time tokenization.
 */
class WordPieceTokenizerTest {

    private val tokenizer: WordPieceTokenizer by lazy { WordPieceTokenizer(vocabulary()) }

    private fun vocabularyFile(): File {
        val candidates = listOf(
            File("src/main/assets/ai/vocab.txt"),
            File("app/src/main/assets/ai/vocab.txt"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("vocab.txt not found - run the tests from the module directory")
    }

    private fun vocabulary(): Map<String, Int> =
        vocabularyFile().readLines().mapIndexed { index, line -> line to index }.toMap()

    private fun ids(text: String, maxLength: Int = 256): List<Int> =
        tokenizer.tokenIds(text, maxLength)

    @Test
    fun `vocabulary asset is the full bert uncased vocabulary`() {
        assertEquals(30_522, vocabulary().size)
        assertEquals(30_522, tokenizer.vocabularySize)
    }

    @Test
    fun `plain sentence matches the reference ids`() {
        assertEquals(listOf(101, 4542, 2088, 3177, 15532, 102), ids("rain world speedrun"))
    }

    @Test
    fun `punctuation is split into its own tokens`() {
        assertEquals(listOf(101, 7592, 1010, 2088, 999, 102), ids("Hello, World!"))
        assertEquals(listOf(101, 2123, 1005, 1056, 2644, 102), ids("don't stop"))
    }

    @Test
    fun `wordpiece continuation uses the double hash pieces`() {
        // "speedrun" -> "speed" + "##run" in the reference tokenizer.
        assertEquals(listOf(3177, 15532), ids("speedrun").drop(1).dropLast(1))
    }

    @Test
    fun `text is lowercased and accents stripped`() {
        assertEquals(ids("café déjà vu"), ids("CAFÉ DÉJÀ VU"))
        assertEquals(listOf(101, 7668, 2139, 3900, 24728, 102), ids("café déjà vu"))
    }

    @Test
    fun `cjk characters are split per character`() {
        assertEquals(listOf(101, 100, 100, 1745, 100, 102), ids("你好世界"))
    }

    @Test
    fun `supplementary characters survive cleaning and become unknown tokens`() {
        // The emoji is one code point and must not be turned into spaces by the
        // control-character cleanup (a Char loop would corrupt the surrogates).
        assertEquals(listOf(101, 7861, 29147, 2072, 100, 3231, 102), ids("emoji 😀 test"))
    }

    @Test
    fun `empty and blank input yield only special tokens`() {
        assertEquals(listOf(101, 102), ids(""))
        assertEquals(listOf(101, 102), ids("   \t\n "))
    }

    @Test
    fun `words longer than the wordpiece limit are unknown`() {
        assertEquals(listOf(101, 100, 102), ids("a".repeat(120)))
    }

    @Test
    fun `truncation keeps cls and sep and caps the length`() {
        val result = tokenizer.tokenize("word ".repeat(400), maxLength = 16)
        assertEquals(16, result.length)
        assertEquals(101L, result.ids.first())
        assertEquals(102L, result.ids.last())
        assertTrue(result.ids.drop(1).dropLast(1).all { it == 2773L })
    }

    @Test
    fun `minimum length is two tokens`() {
        assertEquals(listOf(101, 102), ids("rain world speedrun", maxLength = 2))
        assertThrows(IllegalArgumentException::class.java) {
            tokenizer.tokenize("rain", maxLength = 1)
        }
    }

    @Test
    fun `attention mask is all ones and matches the ids`() {
        val result = tokenizer.tokenize("rain world speedrun")
        assertEquals(result.ids.size, result.attentionMask.size)
        assertTrue(result.attentionMask.all { it == 1L })
    }

    @Test
    fun `a vocabulary without special tokens is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            WordPieceTokenizer(mapOf("hello" to 0))
        }
    }

    @Test
    fun `unused tokens in text are ordinary words`() {
        // "[unused1]" is not special in this tokenizer: brackets split off.
        assertEquals(listOf(101, 1031, 15171, 2487, 1033, 6881, 102), ids("[unused1] weird"))
    }
}
