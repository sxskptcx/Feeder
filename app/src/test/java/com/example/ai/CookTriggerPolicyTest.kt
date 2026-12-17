package com.example.ai

import com.example.feeder.ai.CookTriggerPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CookTriggerPolicyTest {

    private fun input(
        newEats: Int = 30,
        running: Boolean = false,
        foreground: Boolean = true,
        model: Boolean = true,
        embedding: Boolean = true,
        thermal: Int = 0,
        temp: Double = 30.0,
        lastCookAt: Long = 0,
        now: Long = 1_000_000,
    ) = CookTriggerPolicy.Input(
        newEats, running, foreground, model, embedding, thermal, temp, lastCookAt, now,
    )

    @Test
    fun readyWhenEverythingHolds() {
        assertEquals(CookTriggerPolicy.Decision.Ready, CookTriggerPolicy.decide(input()))
    }

    @Test
    fun needsEnoughNewEats() {
        assertTrue(CookTriggerPolicy.decide(input(newEats = 24)) is CookTriggerPolicy.Decision.Blocked)
        assertEquals(
            CookTriggerPolicy.Decision.Ready,
            CookTriggerPolicy.decide(input(newEats = CookTriggerPolicy.MIN_NEW_EATS)),
        )
    }

    @Test
    fun onlyWhileTheAppIsOpen() {
        assertTrue(CookTriggerPolicy.decide(input(foreground = false)) is CookTriggerPolicy.Decision.Blocked)
    }

    @Test
    fun needsBothModels() {
        assertTrue(CookTriggerPolicy.decide(input(model = false)) is CookTriggerPolicy.Decision.Blocked)
        assertTrue(CookTriggerPolicy.decide(input(embedding = false)) is CookTriggerPolicy.Decision.Blocked)
    }

    @Test
    fun neverRunsTwice() {
        assertTrue(CookTriggerPolicy.decide(input(running = true)) is CookTriggerPolicy.Decision.Blocked)
    }

    @Test
    fun thermalAndBatteryGuards() {
        assertTrue(CookTriggerPolicy.decide(input(thermal = 2)) is CookTriggerPolicy.Decision.Blocked)
        assertTrue(CookTriggerPolicy.decide(input(thermal = 5)) is CookTriggerPolicy.Decision.Blocked)
        assertEquals(CookTriggerPolicy.Decision.Ready, CookTriggerPolicy.decide(input(thermal = 1)))
        assertTrue(CookTriggerPolicy.decide(input(temp = 38.0)) is CookTriggerPolicy.Decision.Blocked)
        assertEquals(CookTriggerPolicy.Decision.Ready, CookTriggerPolicy.decide(input(temp = 37.9)))
        assertEquals(CookTriggerPolicy.Decision.Ready, CookTriggerPolicy.decide(input(temp = Double.NaN)))
    }

    @Test
    fun cooldownBetweenCooks() {
        val recent = input(lastCookAt = 1_000_000 - 60_000, now = 1_000_000)
        assertTrue(CookTriggerPolicy.decide(recent) is CookTriggerPolicy.Decision.Blocked)
        val old = input(lastCookAt = 1_000_000 - CookTriggerPolicy.COOLDOWN_MS, now = 1_000_000)
        assertEquals(CookTriggerPolicy.Decision.Ready, CookTriggerPolicy.decide(old))
    }

    @Test
    fun newEatsUsesTheCursorSafely() {
        val events = (1..10).map {
            com.example.feeder.storage.StoredEatEvent(
                videoId = "$it",
                platform = "YOUTUBE",
                pageUrl = "https://example.com/$it",
                title = "t$it",
                creator = "c",
                timestamp = it.toLong(),
                foodEmoji = "🍕",
            )
        }
        assertEquals(10, CookTriggerPolicy.newEats(events, 0).size)
        assertEquals(4, CookTriggerPolicy.newEats(events, 6).size)
        assertEquals("t7", CookTriggerPolicy.newEats(events, 6).first().title)
        // A shrunken log (reset/restore) starts over instead of skipping.
        assertEquals(10, CookTriggerPolicy.newEats(events, 99).size)
        assertTrue(CookTriggerPolicy.newEats(emptyList(), 5).isEmpty())
    }
}
