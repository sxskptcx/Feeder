package com.example.feeder.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextGenerationPolicyTest {

    private val open = Qwen3Prompt.THINK_OPEN
    private val close = Qwen3Prompt.THINK_CLOSE

    private fun request(
        task: AiTask = AiTask.ProfileUpdate,
        temperature: Double = 0.0,
        maxOutputTokens: Int = task.maxOutputTokens,
    ) = AiRequest(
        task = task,
        promptId = task.promptId,
        system = "system",
        user = "user",
        maxOutputTokens = maxOutputTokens,
        temperature = temperature,
    )

    @Test
    fun `structured tasks never enable thinking`() {
        for (task in AiTask.all) {
            assertFalse(task.id, TextGenerationPolicy.thinkingFor(task))
        }
    }

    @Test
    fun `sampling repairs hostile temperature`() {
        assertEquals(0.7f, TextGenerationPolicy.samplingFor(request(temperature = 0.7), false).temperature)
        assertEquals(0f, TextGenerationPolicy.samplingFor(request(temperature = Double.NaN), false).temperature)
        assertEquals(0f, TextGenerationPolicy.samplingFor(request(temperature = -2.0), false).temperature)
        assertEquals(2f, TextGenerationPolicy.samplingFor(request(temperature = 9.0), false).temperature)
        assertEquals(2f, TextGenerationPolicy.samplingFor(request(temperature = Double.POSITIVE_INFINITY), false).temperature)
    }

    @Test
    fun `sampling clamps output tokens to the task cap`() {
        val task = AiTask.GenerateQueries
        assertEquals(task.maxOutputTokens, TextGenerationPolicy.samplingFor(request(task, maxOutputTokens = 0), false).maxTokens)
        assertEquals(task.maxOutputTokens, TextGenerationPolicy.samplingFor(request(task, maxOutputTokens = -5), false).maxTokens)
        assertEquals(task.maxOutputTokens, TextGenerationPolicy.samplingFor(request(task, maxOutputTokens = 99_999), false).maxTokens)
        assertEquals(10, TextGenerationPolicy.samplingFor(request(task, maxOutputTokens = 10), false).maxTokens)
    }

    @Test
    fun `thinking only changes the nucleus threshold`() {
        val think = TextGenerationPolicy.samplingFor(request(), thinking = true)
        val plain = TextGenerationPolicy.samplingFor(request(), thinking = false)
        assertEquals(0.95f, think.topP)
        assertEquals(0.8f, plain.topP)
        assertEquals(think.topK, plain.topK)
        assertEquals(think.repeatPenalty, plain.repeatPenalty)
        assertEquals(think.maxTokens, plain.maxTokens)
    }

    @Test
    fun `threads stay inside the phone budget`() {
        assertEquals(1, TextGenerationPolicy.threads(0))
        assertEquals(1, TextGenerationPolicy.threads(-3))
        assertEquals(1, TextGenerationPolicy.threads(1))
        assertEquals(2, TextGenerationPolicy.threads(2))
        assertEquals(4, TextGenerationPolicy.threads(8))
        assertEquals(4, TextGenerationPolicy.threads(64))
    }

    @Test
    fun `prompt budget reserves the response and safety margin`() {
        assertEquals(
            4096 - 768 - TextGenerationPolicy.CONTEXT_SAFETY_TOKENS,
            TextGenerationPolicy.promptTokenBudget(4096, 768),
        )
        assertEquals(64, TextGenerationPolicy.promptTokenBudget(128, 10_000))
        assertEquals(64, TextGenerationPolicy.promptTokenBudget(0, 1_000))
        assertEquals(4096 - 1 - TextGenerationPolicy.CONTEXT_SAFETY_TOKENS, TextGenerationPolicy.promptTokenBudget(4096, 0))
    }

    @Test
    fun `character budget is derived conservatively`() {
        assertEquals(TextGenerationPolicy.promptTokenBudget(4096, 256) * 3, TextGenerationPolicy.promptCharBudget(4096, 256))
    }

    @Test
    fun `token estimate rounds up`() {
        assertEquals(0, TextGenerationPolicy.estimateTokens(""))
        assertEquals(1, TextGenerationPolicy.estimateTokens("abc"))
        assertEquals(1, TextGenerationPolicy.estimateTokens("abcd"))
        assertEquals(2, TextGenerationPolicy.estimateTokens("abcde"))
    }

    @Test
    fun `clean output cuts at the first control token`() {
        assertEquals("hello", TextGenerationPolicy.cleanOutput("hello${Qwen3Prompt.IM_END}garbage", false))
        assertEquals("", TextGenerationPolicy.cleanOutput("${Qwen3Prompt.IM_START}x", false))
        assertEquals("a", TextGenerationPolicy.cleanOutput("a<|endoftext|>b", false))
        assertEquals("spaced", TextGenerationPolicy.cleanOutput("  spaced  ", true))
    }

    @Test
    fun `clean output removes thinking blocks outside thinking mode`() {
        assertEquals("answer", TextGenerationPolicy.cleanOutput("${open} a lot ${close} answer", false))
        val cleaned = TextGenerationPolicy.cleanOutput("prefix ${open}block${close} answer", false)
        assertTrue(cleaned.startsWith("prefix"))
        assertTrue(cleaned.endsWith("answer"))
        assertFalse(cleaned.contains("block"))
        assertEquals("", TextGenerationPolicy.cleanOutput("${open} unterminated reason", false))
        assertEquals("answer", TextGenerationPolicy.cleanOutput("${close}answer", false))
    }

    @Test
    fun `clean output keeps reasoning in thinking mode`() {
        val cleaned = TextGenerationPolicy.cleanOutput("${open} reason ${close} answer", true)
        assertTrue(cleaned.contains("reason"))
        assertTrue(cleaned.contains("answer"))
        assertTrue(cleaned.startsWith(open))
    }

    @Test
    fun `strip thinking handles multiple blocks and plain text`() {
        assertEquals("a  b  c", TextGenerationPolicy.stripThinking("a ${open} t1 ${close} b ${open} t2 ${close} c"))
        assertEquals("plain", TextGenerationPolicy.stripThinking("plain"))
        assertEquals("", TextGenerationPolicy.stripThinking(""))
        assertEquals("", TextGenerationPolicy.stripThinking("${open}only reasoning"))
    }

    @Test
    fun `fit text never exceeds the cap`() {
        val fitted = TextGenerationPolicy.fitText("x".repeat(100), 20)
        assertTrue(fitted.length <= 20)
        assertTrue(fitted.endsWith("…[truncated]"))
        assertEquals("short", TextGenerationPolicy.fitText("short", 20))
        assertEquals("", TextGenerationPolicy.fitText("short", 0))
    }

    @Test
    fun `sampling is deterministic for equal inputs`() {
        assertEquals(
            TextGenerationPolicy.samplingFor(request(temperature = 0.3), true),
            TextGenerationPolicy.samplingFor(request(temperature = 0.3), true),
        )
    }

    @Test
    fun `gemma thought channels are stripped outside thinking mode`() {
        val raw = "<|channel>thought\nhmm\n<channel|>The answer"
        assertEquals(
            "The answer",
            TextGenerationPolicy.cleanOutput(raw, thinking = false, family = ModelFamily.GEMMA4),
        )
        assertTrue(
            TextGenerationPolicy.cleanOutput(raw, thinking = true, family = ModelFamily.GEMMA4)
                .contains("hmm"),
        )
        assertEquals(
            "",
            TextGenerationPolicy.cleanOutput(
                "<|channel>thought\nhmm",
                thinking = false,
                family = ModelFamily.GEMMA4,
            ),
        )
    }

    @Test
    fun `llama turn token cuts the output`() {
        assertEquals(
            "hello",
            TextGenerationPolicy.cleanOutput(
                "hello<|eot_id|>junk",
                thinking = false,
                family = ModelFamily.LLAMA3,
            ),
        )
    }
}
