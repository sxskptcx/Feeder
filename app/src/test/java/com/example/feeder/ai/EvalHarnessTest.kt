package com.example.feeder.ai

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EvalHarnessTest {

    @Test
    fun `default fixtures pass every contract`() = runBlocking {
        val fake = FakeAiRuntime()
        val outcomes = EvalHarness(fake).run(EvalHarness.defaultFixtures())
        assertEquals(2, outcomes.size)
        outcomes.forEach { outcome ->
            assertTrue(outcome.failures.toString(), outcome.passed)
            assertNotNull(outcome.profileUpdate)
            assertNotNull(outcome.menuProposal)
        }
        assertEquals(
            listOf(
                AiTask.ProfileUpdate,
                AiTask.MenuProposal,
                AiTask.ProfileUpdate,
                AiTask.MenuProposal,
            ),
            fake.requests.map { it.task },
        )
        assertTrue(fake.requests.all { it.system.contains("JSON") })
        assertTrue(fake.requests.all { it.user.isNotBlank() })
    }

    @Test
    fun `malformed profile output is reported not thrown`() = runBlocking {
        val fixture = EvalHarness.defaultFixtures().first().copy(
            name = "malformed",
            profileTemplate = "not json",
        )
        val outcome = EvalHarness(FakeAiRuntime()).run(listOf(fixture)).single()
        assertFalse(outcome.passed)
        assertTrue(outcome.failures.any { it.contains("profile rejected") })
        assertNotNull(outcome.menuProposal)
    }

    @Test
    fun `stale generation is rejected`() = runBlocking {
        val fixture = EvalHarness.defaultFixtures().first().copy(
            name = "stale",
            profileTemplate = """
                {"task":"profile_update","baseGeneration":999,"summary":"x"}
            """.trimIndent(),
        )
        val outcome = EvalHarness(FakeAiRuntime()).run(listOf(fixture)).single()
        assertFalse(outcome.passed)
        assertTrue(outcome.failures.any { it.contains("stale") })
    }

    @Test
    fun `prompts stay within their combined budget`() = runBlocking {
        val outcomes = EvalHarness(FakeAiRuntime()).run(EvalHarness.defaultFixtures())
        val budget = PromptRegistry.budgetChars(AiTask.ProfileUpdate) +
            PromptRegistry.budgetChars(AiTask.MenuProposal)
        outcomes.forEach { assertTrue(it.promptChars <= budget) }
    }
}
