package com.example.feeder.discovery

import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class GraphQueryProfilePolicyTest {

    @Test
    fun `samplingProfile forwards stored noveltyMix and popularityMix faithfully`() {
        for (novelty in listOf(0.0, 0.5, 1.0)) {
            val profile = StoredUserProfile(
                popularityMix = 0.3,
                noveltyMix = novelty,
            )
            val sampling = GraphQueryProfilePolicy.samplingProfile(
                profile = profile,
                referenceYear = 2031,
            )
            assertEquals(0.3, sampling.popularityMix, 0.0)
            assertEquals(novelty, sampling.noveltyMix, 0.0)
            assertEquals(2031, sampling.referenceYear)
            assertEquals(0.3, sampling.safePopularityMix, 0.0)
            assertEquals(novelty, sampling.safeNoveltyMix, 0.0)
        }
    }

    @Test
    fun `menu seeds exclude blacklist entries and preserve preferred kinds`() {
        val profile = StoredUserProfile(
            noveltyMix = 0.75,
            popularityMix = 0.4,
            menuItems = listOf(
                StoredMenuItem(id = "1", topic = "Dune", category = "Books & Words"),
                StoredMenuItem(id = "2", topic = "Dune Messiah", category = "Books & Words"),
                StoredMenuItem(id = "3", topic = "Blocked Topic", category = "Gaming"),
            ),
        )
        val seeds = GraphQueryProfilePolicy.menuSeedTopics(
            profile = profile,
            blacklist = listOf("dune messiah", "blocked"),
        )
        assertEquals(listOf("Dune"), seeds.map { it.topic })
        assertEquals("Books & Words", seeds.single().category)
        assertTrue(seeds.single().preferredKinds.isNotEmpty())
    }

    @Test
    fun `provider default uses profile noveltyMix and summary log reflects it`() = runBlocking {
        val profile = StoredUserProfile(
            popularityMix = 0.25,
            noveltyMix = 1.0,
        )
        val provider = GraphQueryProvider(openCore = { null })
        val pool = provider.planForProfile(
            profile = profile,
            referenceYear = 2032,
            nowMs = 1_000L,
            random = Random(7),
        )
        assertEquals("missing", pool.fallbackReason)
        assertEquals(0.25, pool.profile.popularityMix, 0.0)
        assertEquals(1.0, pool.profile.noveltyMix, 0.0)
        assertEquals(2032, pool.profile.referenceYear)

        val mix = QueryMixPolicy.mix(
            menu = emptyList(),
            comfort = 0.5,
            formatMix = 0.4,
            popularityMix = profile.popularityMix,
            graphPool = pool,
            random = Random(7),
        )
        val summary = GraphQuerySummary.from(mix = mix, pool = pool, elapsedMs = 0L)
        assertEquals(1.0, summary.noveltyMix, 0.0)
        assertTrue(summary.toLogLine().contains("noveltyMix=1.00"))
        assertTrue(summary.toLogLine().contains("popularityMix=0.25"))
    }
}
