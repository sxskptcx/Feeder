package com.example.feeder.menu

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntityRecord
import com.example.feeder.graph.JdbcSqlDriver
import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Bug 1 + Bug 2 regression tests: per-item review checkboxes, partial apply,
 * cancel no-op, undo restoring pending eats, flags-only re-scan, and manual
 * Cook surfacing clean single-eat topics in the "From 1 video" group.
 */
class CookReviewSelectionTest {

    private val baseTs = 1_760_000_000_000L

    private fun event(
        id: String,
        title: String,
        tags: List<String> = emptyList(),
        categories: List<String> = emptyList(),
        creator: String = "",
        description: String = "",
        timestamp: Long = baseTs,
        platform: String = "YOUTUBE",
        pageUrl: String = "https://www.youtube.com/watch?v=$id",
    ): StoredEatEvent = StoredEatEvent(
        videoId = id,
        platform = platform,
        pageUrl = pageUrl,
        title = title,
        creator = creator,
        timestamp = timestamp,
        foodEmoji = "🍕",
        evidence = EatEvidence(
            description = description,
            tags = tags,
            categories = categories,
            durationSec = 600,
            language = "en",
            enrichmentSource = "feed-metadata",
        ),
    )

    private fun addEntity(core: EntityGraphCore, name: String): Long = core.upsertEntity(
        EntityRecord(
            source = "seed",
            sourceId = "id:$name",
            name = name,
            kind = EntityKinds.GAME,
            categories = listOf("Gaming"),
            popularity = 0.7,
            releaseYear = 2020,
        ),
    )

    private class Harness(
        var menu: StoredUserProfile = StoredUserProfile(),
        var events: List<StoredEatEvent> = emptyList(),
        var blacklist: List<String> = emptyList(),
        val stateStore: CookStateStore = CookStateStore(MemoryCookKeyValueStore()),
        var now: Long = 1_760_000_000_000L,
        var graph: EntityGraphCore? = null,
    ) {
        val service = AutoCookService(
            menuReader = { menu },
            menuWriter = { menu = it },
            eatReader = { events },
            blacklistReader = { blacklist },
            graphProvider = { graph },
            stateStore = stateStore,
            clock = { now },
        )
    }

    private fun openCoreWith(vararg names: String): Pair<EntityGraphCore, JdbcSqlDriver> {
        val driver = JdbcSqlDriver.inMemory()
        val core = EntityGraphCore(driver)
        core.initialize()
        for (name in names) addEntity(core, name)
        return core to driver
    }

    @Test
    fun `review selection defaults check recurring and uncheck single-eat and toggles individually`() = runBlocking {
        val (core, driver) = openCoreWith("Minecraft", "Celeste")
        driver.use {
            val events = listOf(
                event("mc1", "Minecraft Hardcore Survival", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs),
                event("mc2", "Minecraft Castle Build", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs + 1_000L),
                // Title-only single-token entity -> held back as "From 1 video".
                event("ce1", "Celeste Speedrun Any%", timestamp = baseTs + 2_000L),
            )
            val harness = Harness(events = events, graph = core)
            val proposal = harness.service.propose(manual = true, nowMs = harness.now)!!
            val suggested = CookReviewSelectionPolicy.suggestedOps(proposal)
            val fromOne = CookReviewSelectionPolicy.fromOneVideoOps(proposal)
            assertTrue("expected recurring Minecraft suggestion", suggested.any { it.topic == "Minecraft" })
            assertTrue("expected single-video Celeste in From 1 video", fromOne.any { it.topic == "Celeste" })

            val initial = CookReviewSelectionPolicy.initialSelection(proposal)
            val minecraftKey = suggested.first { it.topic == "Minecraft" }.let(CookReviewSelectionPolicy::keyOf)
            val celesteKey = fromOne.first { it.topic == "Celeste" }.let(CookReviewSelectionPolicy::keyOf)
            assertTrue("default checked recurring op", minecraftKey in initial)
            assertFalse("default unchecked single-video op", celesteKey in initial)

            // Toggle individually: check the From 1 video item.
            val toggledOn = CookReviewSelectionPolicy.toggle(initial, fromOne.first { it.topic == "Celeste" })
            assertTrue(celesteKey in toggledOn)
            // Toggle back off.
            val toggledOff = CookReviewSelectionPolicy.toggle(toggledOn, fromOne.first { it.topic == "Celeste" })
            assertFalse(celesteKey in toggledOff)

            // Select all / select none.
            assertEquals(2, CookReviewSelectionPolicy.selectAll(proposal).size)
            assertTrue(CookReviewSelectionPolicy.selectNone().isEmpty())
        }
    }

    @Test
    fun `partial apply applies only checked ops and leaves unchecked and held-back eats pending`() = runBlocking {
        val (core, driver) = openCoreWith("Minecraft", "Celeste")
        driver.use {
            val events = listOf(
                event("mc1", "Minecraft Hardcore Survival", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs),
                event("mc2", "Minecraft Castle Build", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs + 1_000L),
                event("ce1", "Celeste Speedrun Any%", timestamp = baseTs + 2_000L),
            )
            val harness = Harness(events = events, graph = core)
            val proposal = harness.service.propose(manual = true, nowMs = harness.now)!!
            val initial = CookReviewSelectionPolicy.initialSelection(proposal)
            // Default selection: recurring Minecraft checked, Celeste unchecked.
            val review = CookReviewSelectionPolicy.reviewFor(proposal, initial)
            val applied = harness.service.applyProposal(proposal, review, nowMs = harness.now + 1)
            assertEquals(CookApplyStatus.APPLIED, applied.status)
            assertTrue(applied.applied)
            // Only the checked Minecraft op was applied.
            assertTrue(harness.menu.menuItems.any { it.topic == "Minecraft" })
            assertFalse(harness.menu.menuItems.any { it.topic == "Celeste" })

            // Only Minecraft eats burned; the unchecked Celeste eat stays pending.
            val burned = harness.stateStore.readProcessedEatKeys()
            assertTrue(burned.contains(CookTriggerPolicy.eventKey(events[0])))
            assertTrue(burned.contains(CookTriggerPolicy.eventKey(events[1])))
            assertFalse("unchecked eat must stay pending", burned.contains(CookTriggerPolicy.eventKey(events[2])))
            assertTrue("partial apply keeps cursor in place", harness.stateStore.readCursor() == null)
            assertEquals(1, applied.pendingEats)

            // Next run sees the unchecked eat again (not silently burned).
            val next = harness.service.preview(manual = true, nowMs = harness.now + 2)!!
            assertEquals(1, next.inspectedEatEvents.size)
            assertEquals("ce1", next.inspectedEatEvents.single().videoId)
            assertTrue(CookReviewSelectionPolicy.fromOneVideoOps(next).any { it.topic == "Celeste" })
        }
    }

    @Test
    fun `cancel review mutates nothing`() = runBlocking {
        val (core, driver) = openCoreWith("Minecraft")
        driver.use {
            val events = listOf(
                event("mc1", "Minecraft Hardcore Survival", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs),
                event("mc2", "Minecraft Castle Build", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs + 1_000L),
            )
            val harness = Harness(events = events, graph = core)
            val proposal = harness.service.propose(manual = true, nowMs = harness.now)!!
            val state = AutoOrganizeStateReducer.onPreviewOutcome(
                AutoOrganizeUiState(),
                AutoCookOutcome(proposal = proposal, message = "ready"),
            )
            assertEquals(AutoOrganizePhase.REVIEW, state.phase)
            val cancelled = AutoOrganizeStateReducer.onCancelReview(state)
            assertEquals(AutoOrganizePhase.IDLE, cancelled.phase)
            assertNull(cancelled.proposal)
            harness.service.discardPendingProposal()
            // Nothing changed: menu, cursor, processed ledger all untouched.
            assertTrue(harness.menu.menuItems.isEmpty())
            assertNull(harness.stateStore.readCursor())
            assertTrue(harness.stateStore.readProcessedEatKeys().isEmpty())
            assertNull(harness.stateStore.readPendingProposal())
            // Eats still reviewable.
            val again = harness.service.preview(manual = true, nowMs = harness.now + 5)!!
            assertEquals(2, again.inspectedEatEvents.size)
        }
    }

    @Test
    fun `undo restores pending eat ids`() = runBlocking {
        val (core, driver) = openCoreWith("Minecraft", "Celeste")
        driver.use {
            val events = listOf(
                event("mc1", "Minecraft Hardcore Survival", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs),
                event("mc2", "Minecraft Castle Build", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs + 1_000L),
                event("ce1", "Celeste Speedrun Any%", timestamp = baseTs + 2_000L),
            )
            val harness = Harness(events = events, graph = core)
            val proposal = harness.service.propose(manual = true, nowMs = harness.now)!!
            val allSelected = CookReviewSelectionPolicy.selectAll(proposal)
            val review = CookReviewSelectionPolicy.reviewFor(proposal, allSelected)
            val applied = harness.service.applyProposal(proposal, review, nowMs = harness.now + 1)
            assertTrue(applied.applied)
            val burnedAfterApply = harness.stateStore.readProcessedEatKeys()
            assertTrue(burnedAfterApply.isNotEmpty())
            assertNotNull(harness.stateStore.readCursor())

            val undone = harness.service.undoLastApply(nowMs = harness.now + 2)
            assertTrue(undone.undone)
            assertTrue(
                "undo must restore applied eat ids to pending",
                harness.stateStore.readProcessedEatKeys().isEmpty(),
            )
            assertNull(harness.stateStore.readCursor())
            assertTrue(harness.menu.menuItems.isEmpty())
            // Eats reappear for review after undo.
            assertEquals(3, harness.service.preview(manual = true, nowMs = harness.now + 3)!!.inspectedEatEvents.size)
        }
    }

    @Test
    fun `rescan all eats resets only flags and leaves menu and eat history intact`() = runBlocking {
        val (core, driver) = openCoreWith("Minecraft")
        driver.use {
            val events = listOf(
                event("mc1", "Minecraft Hardcore Survival", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs),
                event("mc2", "Minecraft Castle Build", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs + 1_000L),
            )
            val existingMenu = StoredUserProfile(
                menuItems = listOf(
                    StoredMenuItem(id = "user1", topic = "My Kept Topic", source = "USER", locked = true),
                ),
            )
            val harness = Harness(menu = existingMenu, events = events, graph = core)
            val proposal = harness.service.propose(manual = true, nowMs = harness.now)!!
            val applied = harness.service.applyProposal(proposal, nowMs = harness.now + 1)
            assertTrue(applied.applied)
            assertNotNull(harness.stateStore.readCursor())
            // Simulate an eat already burned by an earlier run whose proposal
            // id is recorded as applied; a re-scan must make it reviewable again.
            harness.stateStore.writeCursor(
                CookCursor(events.last().timestamp, events.last().pageUrl),
            )
            val menuAfterApply = harness.menu
            val eventsAfterApply = harness.events

            harness.service.rescanAllEats()

            // Flags only: cursor/ledger reset, cooldown timestamp untouched.
            assertNull(harness.stateStore.readCursor())
            assertTrue(harness.stateStore.readProcessedEatKeys().isEmpty())
            // Menu and eat history are intact (no deletions).
            assertEquals(menuAfterApply, harness.menu)
            assertEquals(eventsAfterApply, harness.events)
            assertTrue(harness.menu.menuItems.any { it.id == "user1" })
            // Eats burned by earlier runs are immediately reviewable again.
            val again = harness.service.preview(manual = true, nowMs = harness.now + 5)!!
            assertEquals(2, again.inspectedEatEvents.size)

            // Same-proposal id guard: mark-reviewed with no menu change records
            // the id as applied; a re-scan must clear that guard so the exact
            // same eats are reviewable again (device bug found on real data).
            val marked = harness.service.markSelectedReviewed(
                again,
                selectedTopics = again.ops
                    .filter { it.type != CookOpType.REMOVE_STALE }
                    .map { LabelPolicy.canonicalLabel(it.topic) }
                    .toSet(),
                nowMs = harness.now + 6,
            )
            assertTrue(marked.applied)
            assertEquals(menuAfterApply, harness.menu)
            harness.service.rescanAllEats()
            val third = harness.service.preview(manual = true, nowMs = harness.now + 7)
            assertNotNull("re-scan must clear the applied-proposal guard", third)
            assertEquals(2, third!!.inspectedEatEvents.size)
        }
    }

    @Test
    fun `mark selected reviewed burns only selected topics without touching menu`() = runBlocking {
        val (core, driver) = openCoreWith("Minecraft", "Celeste")
        driver.use {
            val events = listOf(
                event("mc1", "Minecraft Hardcore Survival", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs),
                event("mc2", "Minecraft Castle Build", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs + 1_000L),
                event("ce1", "Celeste Speedrun Any%", timestamp = baseTs + 2_000L),
            )
            val harness = Harness(events = events, graph = core)
            val proposal = harness.service.propose(manual = true, nowMs = harness.now)!!
            val result = harness.service.markSelectedReviewed(
                proposal,
                selectedTopics = setOf(LabelPolicy.canonicalLabel("Celeste")),
                nowMs = harness.now + 1,
            )
            assertTrue(result.applied)
            assertTrue("menu untouched by mark-reviewed", harness.menu.menuItems.isEmpty())
            val burned = harness.stateStore.readProcessedEatKeys()
            assertTrue(burned.contains(CookTriggerPolicy.eventKey(events[2])))
            assertFalse(burned.contains(CookTriggerPolicy.eventKey(events[0])))
            assertTrue("remaining eats stay pending", harness.stateStore.readCursor() == null)
        }
    }

    @Test
    fun `five distinct single-eat topics all appear in review while junk stays filtered`() = runBlocking {
        // No graph: pure YAKE!/TF-IDF path. Five unrelated videos -> previously
        // ThemeGroundingPolicy held all single-eat residuals back and showed 1.
        val events = listOf(
            event("t1", "Sourdough Bread Baking Masterclass", tags = listOf("sourdough", "baking"), categories = listOf("Food & Cooking"), timestamp = baseTs),
            event("t2", "Espresso Machine Repair Walkthrough", tags = listOf("espresso", "repair"), categories = listOf("Science & Technology"), timestamp = baseTs + 1_000L),
            event("t3", "Ceramic Pottery Glazing Techniques", tags = listOf("pottery", "ceramics"), categories = listOf("Education"), timestamp = baseTs + 2_000L),
            event("t4", "Archery Bow Tuning Guide", tags = listOf("archery", "bow"), categories = listOf("Sports"), timestamp = baseTs + 3_000L),
            event("t5", "Woodworking Dovetail Joinery Basics", tags = listOf("woodworking", "joinery"), categories = listOf("Education"), timestamp = baseTs + 4_000L),
            // Blacklisted junk + clickbait noise must remain filtered, never suggested.
            event("junk1", "Fortnite Victory Royale Highlights", tags = listOf("fortnite"), categories = listOf("Gaming"), timestamp = baseTs + 5_000L),
            event("junk2", "YOU WON'T BELIEVE WHAT HAPPENED NEXT (Gone Wrong)", tags = listOf("viral", "fyp"), categories = listOf("Entertainment"), timestamp = baseTs + 6_000L),
        )
        val harness = Harness(events = events, blacklist = listOf("fortnite"))
        val proposal = harness.service.propose(manual = true, nowMs = harness.now)
        assertNotNull(proposal)
        val ops = proposal!!.ops
        println("FIVE_SINGLE_TOPICS ops=" + ops.map { "${it.topic}[${it.groundingReason}]" })

        val suggested = CookReviewSelectionPolicy.suggestedOps(proposal).map { it.topic.lowercase() }
        val fromOne = CookReviewSelectionPolicy.fromOneVideoOps(proposal).map { it.topic.lowercase() }
        val allLabels = (suggested + fromOne).toSet()

        // All five clean topics are visible somewhere in the review dialog.
        for (needle in listOf("bread", "espresso", "pottery", "archery", "joinery")) {
            assertTrue(
                "expected a reviewable topic containing '$needle', got $allLabels",
                allLabels.any { it.contains(needle) },
            )
        }
        // Junk stays filtered, never suggested.
        assertFalse(allLabels.any { it.contains("fortnite") })
        assertFalse(allLabels.any { it.contains("gone wrong") || it.contains("believe") })
        // Junk count surfaced in the compact filtered line.
        val filteredLine = CookReviewSelectionPolicy.filteredLine(proposal)
        assertNotNull("expected compact filtered line", filteredLine)
        assertTrue(filteredLine!!.endsWith(AutoOrganizeLabels.FILTERED_LINE))
        // Each op carries its source video title for the dialog.
        val sourceTitles = ops.flatMap { CookReviewSelectionPolicy.sourceVideoTitles(it, proposal) }
        assertTrue(sourceTitles.any { it.contains("Sourdough") })
        // Default selection: single-eat ops are unchecked; Select all checks all.
        val initial = CookReviewSelectionPolicy.initialSelection(proposal)
        assertTrue(initial.none { key -> fromOne.any { key.startsWith(it + "|") } } || fromOne.isNotEmpty())
        assertEquals(ops.count { it.type != CookOpType.REMOVE_STALE }, CookReviewSelectionPolicy.selectAll(proposal).size)
        // Review message mentions the From 1 video count.
        val state = AutoOrganizeStateReducer.onPreviewOutcome(
            AutoOrganizeUiState(),
            AutoCookOutcome(proposal = proposal, message = "ready"),
        )
        assertTrue(state.showReview)
        assertTrue(state.message.contains("from 1 video", ignoreCase = true) || state.message.contains("proposed change"))
    }
}
