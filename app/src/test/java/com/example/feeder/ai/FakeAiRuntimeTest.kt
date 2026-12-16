package com.example.feeder.ai

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeAiRuntimeTest {

    @Test
    fun `scripts are consumed in order and requests are recorded`() = runBlocking {
        val fake = FakeAiRuntime()
        fake.enqueue(AiTask.ProfileUpdate, "one")
            .enqueue(AiTask.ProfileUpdate, "two")
        val request = AiRequest(AiTask.ProfileUpdate, PromptId("p", 1), "s", "u")
        assertEquals("one", fake.generate(request).text)
        assertEquals("two", fake.generate(request).text)
        assertEquals("""{"task":"unknown"}""", fake.generate(request).text)
        assertEquals(3, fake.requests.size)
        assertEquals("fake-model", fake.generate(request).modelId)
    }

    @Test
    fun `embeddings are deterministic with the requested dimension`() = runBlocking {
        val fake = FakeAiRuntime(dimension = 8)
        val first = fake.embed(listOf("rain world", "rain world"))
        assertEquals(listOf(8, 8), first.map { it.size })
        assertArrayEquals(first[0], fake.embed(listOf("rain world"))[0], 0f)
        assertTrue(first[0].any { it != 0f })
    }

    @Test
    fun `clear drops scripts and requests`() = runBlocking {
        val fake = FakeAiRuntime()
        fake.enqueue(AiTask.GenerateQueries, "x")
        val request = AiRequest(AiTask.GenerateQueries, PromptId("q", 1), "s", "u")
        fake.generate(request)
        fake.clear()
        assertTrue(fake.requests.isEmpty())
        assertEquals("""{"task":"unknown"}""", fake.generate(request).text)
    }
}
