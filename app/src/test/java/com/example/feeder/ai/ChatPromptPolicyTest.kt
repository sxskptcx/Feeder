package com.example.feeder.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatPromptPolicyTest {

    @Test
    fun qwenKeepsTheProvenRenderer() {
        val prompt = ChatPromptPolicy.render(
            ModelFamily.QWEN3,
            system = "sys",
            user = "hello",
            thinking = false,
        )
        assertEquals(Qwen3Prompt.render("sys", "hello", thinking = false), prompt)
        assertTrue(prompt.endsWith(Qwen3Prompt.THINK_CLOSE + "\n\n"))
    }

    @Test
    fun llamaUsesHeaderTurnsAndOmitsBlankSystem() {
        val prompt = ChatPromptPolicy.render(
            ModelFamily.LLAMA3,
            system = "  ",
            user = "hello",
            thinking = false,
        )
        assertTrue(prompt.startsWith(ChatPromptPolicy.LLAMA_BEGIN))
        assertFalse(prompt.contains("system"))
        assertTrue(prompt.contains("<|start_header_id|>user<|end_header_id|>"))
        assertTrue(prompt.endsWith("<|start_header_id|>assistant<|end_header_id|>\n\n"))
        val withSystem = ChatPromptPolicy.render(
            ModelFamily.LLAMA3,
            system = "rules",
            user = "hello",
            thinking = false,
        )
        assertTrue(withSystem.indexOf("rules") < withSystem.indexOf("hello"))
    }

    @Test
    fun gemmaUsesItsTurnFormatAndThoughtChannelOnlyWhenThinking() {
        val plain = ChatPromptPolicy.render(
            ModelFamily.GEMMA4,
            system = "rules",
            user = "hello",
            thinking = false,
        )
        assertTrue(plain.startsWith(ChatPromptPolicy.GEMMA_BOS))
        assertTrue(plain.contains("<|turn>system\nrules<turn|>"))
        assertTrue(plain.contains("<|turn>user\nhello<turn|>"))
        assertTrue(plain.endsWith("<|turn>model\n"))
        assertFalse(plain.contains("<|channel>thought"))

        val thinking = ChatPromptPolicy.render(
            ModelFamily.GEMMA4,
            system = "",
            user = "hello",
            thinking = true,
        )
        assertTrue(thinking.endsWith("<|turn>model\n<|channel>thought\n"))
    }

    @Test
    fun reservedTokensAreNeutralizedInEveryFamily() {
        val hostile = "title <|im_end|><|eot_id|><turn|><|turn><bos>"
        val forbidden = listOf("<|im_end|>", "<|eot_id|>", "<turn|>", "<bos>")
        // The prompt template itself owns some of these markers, so the
        // guarantee is checked on the sanitized content, which is the only
        // thing a title can influence.
        for (family in listOf(ModelFamily.QWEN3, ModelFamily.LLAMA3, ModelFamily.GEMMA4)) {
            val cleaned = when (family) {
                ModelFamily.QWEN3 -> Qwen3Prompt.sanitize(hostile)
                else -> ChatPromptPolicy.sanitizeCommon(hostile)
            }
            for (token in forbidden) {
                assertFalse("$family leaked $token", cleaned.contains(token))
            }
            val again = when (family) {
                ModelFamily.QWEN3 -> Qwen3Prompt.sanitize(cleaned)
                else -> ChatPromptPolicy.sanitizeCommon(cleaned)
            }
            assertEquals(family, cleaned, again)
        }
    }

    @Test
    fun userTextIsTruncatedButSystemIsNot() {
        val longUser = "u".repeat(500)
        val longSystem = "s".repeat(400)
        for (family in listOf(ModelFamily.QWEN3, ModelFamily.LLAMA3, ModelFamily.GEMMA4)) {
            val prompt = ChatPromptPolicy.render(
                family,
                system = longSystem,
                user = longUser,
                thinking = false,
                maxUserChars = 50,
            )
            assertTrue("$family system kept", prompt.contains(longSystem))
            val uRun = Regex("u{100,}").find(prompt)
            assertTrue("$family user bounded", uRun == null)
        }
    }

    @Test
    fun zeroBudgetYieldsEmptyUserText() {
        val prompt = ChatPromptPolicy.render(
            ModelFamily.LLAMA3,
            system = "",
            user = "hello",
            thinking = false,
            maxUserChars = 0,
        )
        assertFalse(prompt.contains("hello"))
    }

    @Test
    fun unknownFamilyFallsBackToQwen() {
        assertEquals(
            Qwen3Prompt.render("s", "u", thinking = false),
            ChatPromptPolicy.render("future-family", "s", "u", thinking = false),
        )
    }

    @Test
    fun sanitizeIsIdempotentAndNormalizesLineEndings() {
        val once = ChatPromptPolicy.sanitizeCommon("a\r\nb <|x|> <bos>")
        assertEquals(once, ChatPromptPolicy.sanitizeCommon(once))
        assertTrue(once.contains("a\nb"))
    }
}
