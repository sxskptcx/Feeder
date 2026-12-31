package com.example.feeder.menu

import androidx.sqlite.SQLiteException
import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntityRecord
import com.example.feeder.graph.JdbcSqlDriver
import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AutoCookServiceTest {

    private val baseTs = 1_760_000_000_000L

    private fun event(
        id: String,
        title: String,
        tags: List<String> = emptyList(),
        categories: List<String> = emptyList(),
        creator: String = "",
        description: String = "",
        timestamp: Long = baseTs,
        pageUrl: String = "https://www.youtube.com/watch?v=$id",
    ): StoredEatEvent = StoredEatEvent(
        videoId = id,
        platform = "YOUTUBE",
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

    private fun addEntity(
        core: EntityGraphCore,
        name: String,
        kind: String = EntityKinds.GAME,
        categories: List<String> = listOf("Gaming"),
    ): Long = core.upsertEntity(
        EntityRecord(
            source = "seed",
            sourceId = "id:$kind:$name",
            name = name,
            kind = kind,
            categories = categories,
            popularity = 0.7,
            releaseYear = 2020,
        ),
    )

    private fun openCoreWith(vararg names: String): Pair<EntityGraphCore, JdbcSqlDriver> {
        val driver = JdbcSqlDriver.inMemory()
        val core = EntityGraphCore(driver)
        core.initialize()
        for (name in names) addEntity(core, name)
        return core to driver
    }

    private fun batch(
        prefix: String,
        title: String,
        tags: List<String>,
        count: Int,
        startTs: Long = baseTs,
    ): List<StoredEatEvent> = (0 until count).map { index ->
        event(
            id = "${prefix}_${index + 1}",
            title = "$title ${index + 1}",
            tags = tags,
            categories = listOf("Gaming"),
            timestamp = startTs + index * 1_000L,
        )
    }

    private class Harness(
        var menu: StoredUserProfile = StoredUserProfile(),
        var events: List<StoredEatEvent> = emptyList(),
        var blacklist: List<String> = emptyList(),
        val stateStore: CookStateStore = CookStateStore(MemoryCookKeyValueStore()),
        var now: Long = 1_760_000_000_000L,
        var graph: EntityGraphCore? = null,
        var graphError: Throwable? = null,
    ) {
        var menuWrites = 0
        val service = AutoCookService(
            menuReader = { menu },
            menuWriter = {
                menu = it
                menuWrites++
            },
            eatReader = { events },
            blacklistReader = { blacklist },
            graphProvider = {
                graphError?.let { throw it }
                graph
            },
            stateStore = stateStore,
            clock = { now },
        )
    }

    private fun protectedMc(): StoredMenuItem = StoredMenuItem(
        id = "user_mc",
        topic = "Minecraft",
        weight = 0.9,
        source = "USER",
        aliases = listOf("My Blocks"),
        category = "My Games",
        categorySource = MenuPolicy.CATEGORY_SOURCE_USER,
        subcategory = "Sandbox",
        support = 4,
        locked = true,
    )

    private fun legacyProtectedElden(): StoredMenuItem = StoredMenuItem(
        id = "ai_legacy_elden",
        topic = "Elden Ring",
        weight = 0.8,
        source = "AI",
        locked = true,
        category = "My Souls",
        categorySource = MenuPolicy.CATEGORY_SOURCE_USER,
        subcategory = "Bosses",
        support = 2,
    )

    // ------------------------------------------------------------------
    // Trigger + delta + cursor
    // ------------------------------------------------------------------

    @Test
    fun `below threshold skips cleanly without touching menu cursor or pending`() = runBlocking {
        val harness = Harness(
            events = batch("mc", "Minecraft Survival", listOf("minecraft", "survival"), 9),
        )
        val outcome = harness.service.proposeDetailed(manual = false, nowMs = harness.now)

        assertTrue(outcome.decision is CookTriggerPolicy.Decision.Blocked)
        assertNull(outcome.proposal)
        assertEquals(0, harness.menuWrites)
        assertNull(harness.stateStore.readCursor())
        assertNull(harness.stateStore.readPendingProposal())
        assertNull(harness.stateStore.readCheckpoint())
        assertEquals(0L, harness.stateStore.readLastCookAt())
        assertEquals(StoredUserProfile(), harness.menu)
    }

    @Test
    fun `threshold reached triggers a persisted pending proposal without advancing cursor`() = runBlocking {
        val harness = Harness(
            events = batch("mc", "Minecraft Survival", listOf("minecraft", "survival"), 10),
        )
        val outcome = harness.service.proposeDetailed(manual = false, nowMs = harness.now)

        assertEquals(CookTriggerPolicy.Decision.Ready, outcome.decision)
        assertNotNull(outcome.proposal)
        val proposal = outcome.proposal!!
        assertEquals(10, proposal.diagnostics.deltaEatCount)
        assertEquals(0, proposal.diagnostics.skippedAlreadyProcessed)
        assertTrue(proposal.ops.isNotEmpty())
        assertNotNull(proposal.proposedCursor)
        assertEquals(0, harness.menuWrites)
        assertNull(harness.stateStore.readCursor())
        assertEquals(proposal, harness.stateStore.readPendingProposal())
        assertNotNull(harness.stateStore.readCheckpoint())
        assertEquals(harness.now, harness.stateStore.readLastCookAt())
    }

    @Test
    fun `manual bypasses threshold and cooldown`() = runBlocking {
        val harness = Harness(
            events = listOf(event("one", "Minecraft Survival", tags = listOf("minecraft"))),
        )
        val manual = harness.service.proposeDetailed(manual = true, nowMs = harness.now)
        assertEquals(CookTriggerPolicy.Decision.Ready, manual.decision)
        assertNotNull(manual.proposal)

        // Even with a fresh cooldown timestamp, manual still bypasses it once
        // the pending proposal is discarded.
        harness.service.discardPendingProposal()
        harness.stateStore.writeLastCookAt(harness.now - 1_000L)
        val again = harness.service.proposeDetailed(manual = true, nowMs = harness.now)
        assertEquals(CookTriggerPolicy.Decision.Ready, again.decision)
        assertNotNull(again.proposal)
    }

    @Test
    fun `cooldown is respected for automatic runs`() = runBlocking {
        val old = event("old", "Old Eat", timestamp = 1_000L)
        val harness = Harness(
            events = listOf(old) + batch(
                "new",
                "Minecraft Survival",
                listOf("minecraft", "survival"),
                10,
                startTs = baseTs,
            ),
        )
        harness.stateStore.writeCursor(CookTriggerPolicy.proposedCursor(listOf(old), null))
        harness.now = baseTs + 20_000L
        harness.stateStore.writeLastCookAt(harness.now - 1_000L)

        val blocked = harness.service.proposeDetailed(manual = false, nowMs = harness.now)
        assertTrue(blocked.decision is CookTriggerPolicy.Decision.Blocked)
        assertTrue((blocked.decision as CookTriggerPolicy.Decision.Blocked).reason.contains("Cooling"))
        assertNull(blocked.proposal)

        harness.stateStore.writeLastCookAt(harness.now - CookTriggerPolicy.COOLDOWN_MS)
        val ready = harness.service.proposeDetailed(manual = false, nowMs = harness.now)
        assertEquals(CookTriggerPolicy.Decision.Ready, ready.decision)
        assertNotNull(ready.proposal)
        val readyProposal = ready.proposal!!
        assertEquals(10, readyProposal.diagnostics.deltaEatCount)
        assertEquals(1, readyProposal.diagnostics.skippedAlreadyProcessed)
    }

    @Test
    fun `apply burns only checked ops eats plus junk so unchecked eats stay pending`() = runBlocking {
        val events = listOf(
            event("e1", "Minecraft Hardcore Survival", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs),
            event("e2", "Minecraft Hardcore Survival", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs + 1_000L),
            event("e3", "Minecraft Castle Build Timelapse", tags = listOf("minecraft", "castle"), categories = listOf("Gaming"), timestamp = baseTs + 2_000L),
            event("e4", "How to build a Minecraft castle tutorial", tags = listOf("minecraft", "tutorial"), categories = listOf("Gaming", "Howto & Style"), timestamp = baseTs + 3_000L),
            event("e5", "Elden Ring Malenia Guide: How To Beat Her Easily", tags = listOf("elden ring", "guide"), categories = listOf("Gaming"), timestamp = baseTs + 4_000L),
            event("e6", "Fortnite Chapter 6 Gameplay", tags = listOf("fortnite"), categories = listOf("Gaming"), timestamp = baseTs + 5_000L),
            event("e7", "Fortnite Victory Royale Highlights", tags = listOf("fortnite"), categories = listOf("Gaming"), timestamp = baseTs + 6_000L),
            event("e8", "Gacha Life 2 Storytime", tags = listOf("gacha"), categories = listOf("Gaming"), timestamp = baseTs + 7_000L),
            event("e9", "Minecraft Hardcore Survival Episode 1", tags = listOf("minecraft", "hardcore"), categories = listOf("Gaming"), timestamp = baseTs + 8_000L),
            event("e10", "Minecraft Hardcore Survival — Episode 1 (Full)", tags = listOf("minecraft", "hardcore"), categories = listOf("Gaming"), timestamp = baseTs + 9_000L),
        )
        val harness = Harness(events = events, blacklist = listOf("fortnite", "gacha"))
        val proposal = harness.service.propose(manual = false, nowMs = harness.now)
        assertNotNull(proposal)
        val cursor = proposal!!.proposedCursor!!
        val allKeys = events.map(CookTriggerPolicy::eventKey)
        assertTrue("proposed cursor must cover every inspected eat", cursor.seenKeys.containsAll(allKeys))
        assertTrue(CookTriggerPolicy.newEats(events, cursor).isEmpty())

        // Partial review: only the first op is checked; its eats plus the
        // blacklisted junk burn, everything else stays pending.
        val checked = proposal.ops.first { it.type != CookOpType.REMOVE_STALE }
        val review = CookReview(acceptedTopics = setOf(LabelPolicy.canonicalLabel(checked.topic)))
        val applied = harness.service.applyProposal(proposal, review, nowMs = harness.now + 1)
        assertTrue(applied.applied)
        val burned = harness.stateStore.readProcessedEatKeys()
        assertTrue(burned.isNotEmpty())
        assertTrue("checked op eats burned", burned.containsAll(events.filter { it.videoId in checked.sourceEatIds }.map(CookTriggerPolicy::eventKey)))
        assertTrue("blacklisted junk burned", burned.contains(CookTriggerPolicy.eventKey(events[5])))
        assertTrue("blacklisted junk burned", burned.contains(CookTriggerPolicy.eventKey(events[6])))
        assertTrue("blacklisted junk burned", burned.contains(CookTriggerPolicy.eventKey(events[7])))
        assertTrue("unproposed eat stays pending", burned.none { it == CookTriggerPolicy.eventKey(events[4]) })
        // Cursor stays put while unprocessed eats remain (Bug 1).
        assertNull(harness.stateStore.readCursor())
        assertNull(harness.stateStore.readPendingProposal())
        assertNull(harness.stateStore.readCheckpoint())

        val second = harness.service.proposeDetailed(manual = false, nowMs = harness.now + 2)
        // Held-back eats are pending again, so a fresh proposal can be made.
        assertTrue(second.proposal != null || second.decision is CookTriggerPolicy.Decision.Blocked)
    }

    @Test
    fun `cursor preserves previous same-timestamp seen keys`() = runBlocking {
        val previous = CookCursor(5_000L, "https://example.com/b", listOf("5000|https://example.com/a", "5000|https://example.com/b"))
        val newEat = event("c", "New Eat", timestamp = 5_000L, pageUrl = "https://example.com/c")
        val cursor = CookTriggerPolicy.proposedCursor(listOf(newEat), previous)!!
        assertEquals(5_000L, cursor.timestamp)
        assertTrue(cursor.seenKeys.contains("5000|https://example.com/a"))
        assertTrue(cursor.seenKeys.contains("5000|https://example.com/b"))
        assertTrue(cursor.seenKeys.contains("5000|https://example.com/c"))
        val all = listOf(
            event("a", "A", timestamp = 5_000L, pageUrl = "https://example.com/a"),
            event("b", "B", timestamp = 5_000L, pageUrl = "https://example.com/b"),
            newEat,
        )
        assertTrue(CookTriggerPolicy.newEats(all, cursor).isEmpty())
    }

    // ------------------------------------------------------------------
    // Proposal generation + protected rows + blacklist
    // ------------------------------------------------------------------

    @Test
    fun `proposal generates deterministic ADD UPDATE REINFORCE and MERGE ops`() = runBlocking {
        val (core, driver) = openCoreWith("Minecraft", "Celeste", "Hades II", "Balatro")
        driver.use {
            val menu = StoredUserProfile(
                menuItems = listOf(
                    StoredMenuItem(id = "mc1", topic = "Minecraft", source = "AI", category = "Gaming", support = 2),
                    StoredMenuItem(id = "cel1", topic = "Celeste", source = "AI", category = "", support = 1),
                    StoredMenuItem(id = "h1", topic = "Hades II", source = "AI", category = "Gaming", support = 1),
                    StoredMenuItem(id = "h2", topic = "Hades II", source = "AI", category = "Gaming", support = 1),
                ),
            )
            val events = listOf(
                event("mc_a", "Minecraft Hardcore Survival", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs),
                event("mc_b", "Minecraft Castle Build", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs + 1_000L),
                event("ce_a", "Celeste Speedrun Any%", tags = listOf("celeste"), categories = listOf("Gaming"), timestamp = baseTs + 2_000L),
                event("ha_a", "Hades II Early Access Gameplay", tags = listOf("hades ii"), categories = listOf("Gaming"), timestamp = baseTs + 3_000L),
                event("ba_a", "Balatro Endless Synergy Run", tags = listOf("balatro"), categories = listOf("Gaming"), timestamp = baseTs + 4_000L),
            )
            val harness = Harness(menu = menu, events = events, graph = core)
            val first = harness.service.preview(manual = true, nowMs = harness.now)!!
            val second = harness.service.preview(manual = true, nowMs = harness.now)!!
            assertEquals(
                first.copy(diagnostics = first.diagnostics.copy(elapsedMs = 0L)),
                second.copy(diagnostics = second.diagnostics.copy(elapsedMs = 0L)),
            )
            assertTrue(first.diagnostics.graphAvailable)
            val byType = first.ops.groupBy { it.type }
            assertTrue("expected ADD, got ${first.ops}", byType.containsKey(CookOpType.ADD))
            assertTrue("expected UPDATE, got ${first.ops}", byType.containsKey(CookOpType.UPDATE))
            assertTrue("expected REINFORCE_SUPPORT, got ${first.ops}", byType.containsKey(CookOpType.REINFORCE_SUPPORT))
            assertTrue("expected MERGE, got ${first.ops}", byType.containsKey(CookOpType.MERGE))
            val add = byType.getValue(CookOpType.ADD).single()
            assertEquals("Balatro", add.topic)
            assertTrue(byType.getValue(CookOpType.UPDATE).any { it.itemId == "cel1" })
            assertTrue(byType.getValue(CookOpType.REINFORCE_SUPPORT).any { it.itemId == "mc1" })
            assertTrue(byType.getValue(CookOpType.MERGE).any { it.itemId == "h1" && it.mergeIds.containsAll(listOf("h1", "h2")) })
        }
    }

    @Test
    fun `protected USER and legacy locked rows are never removed renamed or downgraded and zero blacklist leaks`() = runBlocking {
        val (core, driver) = openCoreWith("Minecraft", "Elden Ring", "Balatro", "Fortnite", "Gacha Life")
        driver.use {
            val protected = protectedMc()
            val legacy = legacyProtectedElden()
            val menu = StoredUserProfile(
                menuItems = listOf(
                    protected,
                    legacy,
                    // Non-protected stale blacklisted row + duplicate of protected.
                    StoredMenuItem(id = "stale_fortnite", topic = "Fortnite", source = "AI", category = "Gaming", support = 1),
                    StoredMenuItem(id = "dup_mc", topic = "Minecraft", source = "AI", category = "Gaming", support = 1),
                ),
            )
            val events = listOf(
                event("mc1", "Minecraft Hardcore Survival", tags = listOf("minecraft", "fortnite"), categories = listOf("Gaming"), timestamp = baseTs),
                event("mc2", "Minecraft Castle Build Timelapse", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs + 1_000L),
                event("el1", "Elden Ring Malenia Boss Fight", tags = listOf("elden ring"), categories = listOf("Gaming"), timestamp = baseTs + 2_000L),
                event("ba1", "Balatro Endless Synergy Run", tags = listOf("balatro"), categories = listOf("Gaming"), timestamp = baseTs + 3_000L),
                event("fo1", "Fortnite Chapter 6 Gameplay", tags = listOf("fortnite"), categories = listOf("Gaming"), timestamp = baseTs + 4_000L),
                event("ga1", "Gacha Life 2 Storytime", tags = listOf("gacha"), categories = listOf("Gaming"), timestamp = baseTs + 5_000L),
            )
            val harness = Harness(menu = menu, events = events, blacklist = listOf("fortnite", "gacha"), graph = core)
            val proposal = harness.service.preview(manual = true, nowMs = harness.now)!!
            assertTrue(proposal.ops.any { it.type == CookOpType.REMOVE_STALE && it.itemId == "stale_fortnite" })
            assertTrue(proposal.ops.any { it.type == CookOpType.REMOVE_STALE && it.itemId == "dup_mc" })
            val protectedIds = setOf(protected.id, legacy.id)
            for (op in proposal.ops) {
                assertFalse("op targets protected: $op", op.itemId in protectedIds)
                assertFalse("merge includes protected: $op", op.mergeIds.any { it in protectedIds })
                val labels = listOf(op.topic, op.category, op.subcategory) + op.aliases
                for (label in labels) {
                    val lower = label.lowercase()
                    assertFalse("blacklist leaked in $op", lower.contains("fortnite") || lower.contains("gacha"))
                }
            }
            val applied = harness.service.applyProposal(proposal, nowMs = harness.now + 1)
            assertTrue(applied.applied)
            val updated = harness.menu.menuItems
            assertEquals(protected, updated.single { it.id == protected.id })
            assertEquals(legacy, updated.single { it.id == legacy.id })
            assertTrue(updated.none { it.id == "stale_fortnite" || it.id == "dup_mc" })
            assertTrue(updated.none { it.topic.equals("Fortnite", true) || it.topic.contains("Gacha", true) })
            assertTrue(updated.any { it.topic == "Balatro" })
        }
    }

    // ------------------------------------------------------------------
    // Apply + conflict/double-apply + undo
    // ------------------------------------------------------------------

    @Test
    fun `apply rejects double apply stale proposal and protected tampering then undo restores exact menu and cursor`() = runBlocking {
        val (core, driver) = openCoreWith("Minecraft", "Balatro")
        driver.use {
            val protected = protectedMc()
            val initial = StoredUserProfile(
                menuItems = listOf(
                    protected,
                    StoredMenuItem(id = "mc1", topic = "Minecraft", source = "AI", category = "Gaming", support = 2),
                ),
            )
            val events = listOf(
                event("mc1", "Minecraft Hardcore Survival", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs),
                event("mc2", "Minecraft Castle Build", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs + 1_000L),
                event("ba1", "Balatro Endless Synergy Run", tags = listOf("balatro"), categories = listOf("Gaming"), timestamp = baseTs + 2_000L),
            )
            val harness = Harness(menu = initial, events = events, graph = core)
            val proposal = harness.service.propose(manual = true, nowMs = harness.now)!!
            assertEquals(initial, harness.menu)

            // Double-apply guard + stale guard.
            val staleMenu = harness.menu
            harness.menu = staleMenu.copy(menuItems = staleMenu.menuItems + StoredMenuItem(id = "user_new", topic = "New Topic", source = "USER"))
            val stale = harness.service.applyProposal(proposal, nowMs = harness.now + 1)
            assertEquals(CookApplyStatus.STALE, stale.status)
            assertFalse(stale.applied)
            harness.menu = staleMenu

            val invalidProposal = proposal.copy(
                ops = listOf(CookMenuOp(CookOpType.REMOVE_STALE, itemId = protected.id)),
            )
            val invalid = harness.service.applyProposal(invalidProposal, nowMs = harness.now + 2)
            assertEquals(CookApplyStatus.INVALID, invalid.status)
            assertEquals(initial, harness.menu)

            val applied = harness.service.applyProposal(proposal, nowMs = harness.now + 3)
            assertEquals(CookApplyStatus.APPLIED, applied.status)
            assertTrue(applied.applied)
            // Per-eat ledger (Bug 1): eats consumed by applied ops burn; eats
            // matched to the protected "Minecraft" row are still pending (the
            // protected row is never mutated), so the cursor does NOT advance
            // blanket-style anymore.
            val burnedKeys = harness.stateStore.readProcessedEatKeys()
            assertTrue("applied ops' eats burned", burnedKeys.isNotEmpty())
            val pending = events.count { CookTriggerPolicy.eventKey(it) !in burnedKeys }
            assertTrue("held/protected-matched eats stay pending", pending > 0)
            assertNull(harness.stateStore.readCursor())
            assertEquals(1, harness.service.menuChangeLog().items.size)
            assertNull(harness.stateStore.readPendingProposal())
            assertNull(harness.stateStore.readCheckpoint())
            assertTrue(harness.menu.menuItems.any { it.topic == "Balatro" })
            assertEquals(protected, harness.menu.menuItems.single { it.id == protected.id })
            val afterApply = harness.menu

            val duplicate = harness.service.applyProposal(proposal, nowMs = harness.now + 4)
            assertEquals(CookApplyStatus.ALREADY_APPLIED, duplicate.status)
            assertFalse(duplicate.applied)
            assertEquals(afterApply, harness.menu)

            val undone = harness.service.undoLastApply(nowMs = harness.now + 5)
            assertTrue(undone.undone)
            assertEquals(initial.menuItems, harness.menu.menuItems)
            assertNull(harness.stateStore.readCursor())
            // Undo restores the burned eats to pending (Bug 1).
            assertTrue(harness.stateStore.readProcessedEatKeys().isEmpty())
            assertTrue(harness.service.menuChangeLog().newestUndoableOrNull() == null)

            val again = harness.service.undoLastApply(nowMs = harness.now + 6)
            assertFalse(again.undone)
            assertEquals(initial.menuItems, harness.menu.menuItems)
            assertNull(harness.stateStore.readCursor())
        }
    }

    @Test
    fun `undo does not resurrect protected row manually deleted after apply`() = runBlocking {
        val (core, driver) = openCoreWith("Minecraft", "Balatro")
        driver.use {
            val protected = protectedMc()
            val initial = StoredUserProfile(
                menuItems = listOf(
                    protected,
                    StoredMenuItem(id = "mc1", topic = "Minecraft", source = "AI", category = "Gaming", support = 2),
                ),
            )
            val events = listOf(
                event("mc1", "Minecraft Hardcore Survival", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs),
                event("mc2", "Minecraft Castle Build", tags = listOf("minecraft"), categories = listOf("Gaming"), timestamp = baseTs + 1_000L),
                event("ba1", "Balatro Endless Synergy Run", tags = listOf("balatro"), categories = listOf("Gaming"), timestamp = baseTs + 2_000L),
            )
            val harness = Harness(menu = initial, events = events, graph = core)
            val proposal = harness.service.propose(manual = true, nowMs = harness.now)!!
            val applied = harness.service.applyProposal(proposal, nowMs = harness.now + 1)
            assertTrue(applied.applied)
            assertTrue(harness.menu.menuItems.any { it.id == protected.id })

            // Simulate a subsequent manual delete of the protected row.
            harness.menu = harness.menu.copy(
                menuItems = harness.menu.menuItems.filterNot { it.id == protected.id },
            )

            val undone = harness.service.undoLastApply(nowMs = harness.now + 2)
            assertTrue(undone.undone)
            assertTrue(
                "manually deleted protected row was resurrected by older undo snapshot",
                harness.menu.menuItems.none { it.id == protected.id },
            )
        }
    }

    @Test
    fun `undo preserves protected rows added after apply`() = runBlocking {
        val (core, driver) = openCoreWith("Balatro")
        driver.use {
            val initial = StoredUserProfile(
                menuItems = listOf(StoredMenuItem(id = "seed", topic = "Seeded", source = "AI", support = 1)),
            )
            val harness = Harness(
                menu = initial,
                events = listOf(event("b1", "Balatro Endless Synergy Run", tags = listOf("balatro"), categories = listOf("Gaming"))),
                graph = core,
            )
            val proposal = harness.service.propose(manual = true, nowMs = harness.now)!!
            assertTrue(harness.service.applyProposal(proposal, nowMs = harness.now + 1).applied)
            val addedProtected = StoredMenuItem(id = "user_after", topic = "User Added", source = "USER", locked = true)
            harness.menu = harness.menu.copy(menuItems = harness.menu.menuItems + addedProtected)
            val undone = harness.service.undoLastApply(nowMs = harness.now + 2)
            assertTrue(undone.undone)
            assertEquals(initial.menuItems, harness.menu.menuItems.filterNot { it.id == addedProtected.id })
            assertTrue(harness.menu.menuItems.any { it == addedProtected })
        }
    }

    // ------------------------------------------------------------------
    // Graceful fallback + cancellation
    // ------------------------------------------------------------------

    @Test
    fun `missing graph falls back to YAKE plus TF-IDF without crashing`() = runBlocking {
        val harness = Harness(
            events = listOf(
                event("s1", "Sourdough Bread Baking Crash Course", tags = listOf("sourdough", "baking"), categories = listOf("Food & Cooking"), timestamp = baseTs),
                event("s2", "Sourdough Bread Recipe at Home", tags = listOf("sourdough"), categories = listOf("Food & Cooking"), timestamp = baseTs + 1_000L),
            ),
            graph = null,
        )
        val proposal = harness.service.propose(manual = true, nowMs = harness.now)
        assertNotNull(proposal)
        assertFalse(proposal!!.diagnostics.graphAvailable)
        assertTrue(proposal.ops.isNotEmpty())
        assertEquals(proposal, harness.stateStore.readPendingProposal())
    }

    @Test
    fun `empty or SQLite throwing graph falls back cleanly`() = runBlocking {
        val emptyDriver = JdbcSqlDriver.inMemory()
        val emptyCore = EntityGraphCore(emptyDriver)
        emptyCore.initialize()
        val emptyHarness = Harness(
            events = listOf(event("s1", "Sourdough Bread Baking", tags = listOf("sourdough"))),
            graph = emptyCore,
        )
        val emptyResult = emptyHarness.service.preview(manual = true, nowMs = emptyHarness.now)
        assertNotNull(emptyResult)
        assertFalse(emptyResult!!.diagnostics.graphAvailable)
        emptyDriver.close()

        // A closed/unready connection must also fall back cleanly.
        val closedDriver = JdbcSqlDriver.inMemory()
        val closedCore = EntityGraphCore(closedDriver)
        closedCore.initialize()
        addEntity(closedCore, "Minecraft")
        closedDriver.close()
        val closedHarness = Harness(
            events = listOf(event("s1", "Sourdough Bread Baking", tags = listOf("sourdough"))),
            graph = closedCore,
        )
        val closedResult = closedHarness.service.preview(manual = true, nowMs = closedHarness.now)
        assertNotNull(closedResult)
        assertFalse(closedResult!!.diagnostics.graphAvailable)

        val throwingHarness = Harness(
            events = listOf(event("s1", "Sourdough Bread Baking", tags = listOf("sourdough"))),
            graphError = SQLiteException("boom"),
        )
        val throwingResult = throwingHarness.service.preview(manual = true, nowMs = throwingHarness.now)
        assertNotNull(throwingResult)
        assertFalse(throwingResult!!.diagnostics.graphAvailable)
    }

    @Test
    fun `cancellation exception rethrows without persisting state`() = runBlocking {
        val harness = Harness(
            events = listOf(event("s1", "Sourdough Bread Baking", tags = listOf("sourdough"))),
            graphError = CancellationException("cancelled"),
        )
        try {
            harness.service.proposeDetailed(manual = true, nowMs = harness.now)
            fail("expected CancellationException")
        } catch (cancelled: CancellationException) {
            assertEquals("cancelled", cancelled.message)
        }
        assertNull(harness.stateStore.readPendingProposal())
        assertNull(harness.stateStore.readCheckpoint())
        assertNull(harness.stateStore.readCursor())
    }

    private fun MenuChangeLog.newestUndoableOrNull(): MenuChange? = MenuChangeLogPolicy.newestUndoable(this)
}
