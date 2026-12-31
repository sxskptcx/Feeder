package com.example.feeder.menu

import com.example.feeder.discovery.AiContentFilterPolicy
import com.example.feeder.storage.MenuItemKind
import com.example.feeder.storage.SourcePlatform
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AutoOrganizeUiStateTest {

    private val baseTs = 1_760_000_000_000L

    private fun event(id: String, ts: Long = baseTs): StoredEatEvent = StoredEatEvent(
        videoId = id,
        platform = "YOUTUBE",
        pageUrl = "https://www.youtube.com/watch?v=$id",
        title = "Minecraft Survival $id",
        creator = "Creator",
        timestamp = ts,
        foodEmoji = "🍕",
    )

    private fun item(
        id: String,
        topic: String,
        source: String = "USER",
        locked: Boolean = false,
        categorySource: String = MenuPolicy.CATEGORY_SOURCE_USER,
        kind: MenuItemKind = MenuItemKind.TOPIC,
        platform: SourcePlatform? = null,
    ) = StoredMenuItem(
        id = id,
        topic = topic,
        source = source,
        locked = locked,
        category = "Gaming",
        categorySource = categorySource,
        kind = kind,
        platform = platform,
        support = 2,
    )

    private fun proposal(
        ops: List<CookMenuOp> = listOf(
            CookMenuOp(
                type = CookOpType.ADD,
                itemId = "auto_1",
                topic = "Minecraft",
                category = "Gaming",
                subcategory = "Sandbox",
                weight = 0.7,
                supportDelta = 3,
                reason = TopicClusterProvenance.GRAPH_ENTITY,
            ),
        ),
        graphAvailable: Boolean = true,
    ) = CookProposal(
        id = "proposal_1",
        trigger = "manual",
        createdAtMs = baseTs,
        ops = ops,
        summary = ops.map(AutoOrganizeFormat::opSummary),
        diagnostics = AutoCookDiagnostics(
            elapsedMs = 42,
            graphAvailable = graphAvailable,
            deltaEatCount = 5,
            skippedAlreadyProcessed = 2,
            filteredBlacklistEats = 1,
            filteredBlacklistTopics = 1,
            mergedDuplicates = 2,
            collapsedAliases = 1,
            tutorialEatsTagged = 1,
        ),
        baseMenuHash = "hash",
        baseMenu = StoredUserProfile(
            menuItems = listOf(item("user1", "Minecraft", locked = true)),
        ),
        proposedCursor = CookCursor(baseTs, "https://www.youtube.com/watch?v=e5"),
        protectedItemIds = listOf("user1"),
    )

    private fun assertHonest(text: String) {
        assertFalse(
            "Stale menu-organization term leaked in: $text",
            AutoOrganizeFormat.containsStaleTerm(text),
        )
    }

    @Test
    fun `provenance and op labels are honest with zero stale menu-org terms`() {
        assertEquals(
            "Knowledge graph",
            AutoOrganizeFormat.provenanceLabel(TopicClusterProvenance.GRAPH_ENTITY),
        )
        assertEquals(
            "Keyphrase",
            AutoOrganizeFormat.provenanceLabel(TopicClusterProvenance.YAKE_TFIDF),
        )
        assertEquals("Merged", AutoOrganizeFormat.provenanceLabel(TopicClusterProvenance.MERGED))
        assertEquals("Rules", AutoOrganizeFormat.provenanceLabel(""))

        assertEquals("Add", AutoOrganizeFormat.opLabel(CookOpType.ADD))
        assertEquals("Update", AutoOrganizeFormat.opLabel(CookOpType.UPDATE))
        assertEquals("Reinforce", AutoOrganizeFormat.opLabel(CookOpType.REINFORCE_SUPPORT))
        assertEquals("Merge", AutoOrganizeFormat.opLabel(CookOpType.MERGE))
        assertEquals("Remove stale", AutoOrganizeFormat.opLabel(CookOpType.REMOVE_STALE))

        val summary = proposal()
        val copy = listOf(
            AutoOrganizeLabels.TITLE,
            AutoOrganizeLabels.ACTION_ORGANIZE,
            AutoOrganizeLabels.ACTION_REVIEW,
            AutoOrganizeLabels.ACTION_APPLY,
            AutoOrganizeLabels.ACTION_CANCEL,
            AutoOrganizeLabels.ACTION_UNDO,
            AutoOrganizeLabels.MODE_ON_DEVICE,
            AutoOrganizeLabels.MODE_NO_AI,
            AutoOrganizeLabels.MODE_GRAPH,
            AutoOrganizeLabels.MODE_FALLBACK,
            AutoOrganizeLabels.FALLBACK_NOTICE,
            AutoOrganizeLabels.NOTHING_NEW,
            AutoOrganizeLabels.EMPTY_EATS,
            AutoOrganizeLabels.PENDING_WAITING,
            AutoOrganizeLabels.PROTECTED_NOTE,
            AutoOrganizeLabels.REVIEW_TITLE,
            AutoOrganizeLabels.BADGE_USER,
            AutoOrganizeLabels.BADGE_PROTECTED,
            AutoOrganizeLabels.BADGE_AUTO,
        ) + AutoOrganizeFormat.diagnosticsLines(summary) +
            summary.ops.flatMap {
                listOf(
                    AutoOrganizeFormat.opSummary(it),
                    AutoOrganizeFormat.opLabel(it.type),
                    AutoOrganizeFormat.opProvenance(it),
                )
            }

        for (line in copy) assertHonest(line)
        assertTrue(AutoOrganizeFormat.modeLabel(true).contains("Graph + keyword rules"))
        assertTrue(AutoOrganizeFormat.modeLabel(false).contains("YAKE! + TF-IDF fallback"))
        assertTrue(
            AutoOrganizeFormat.modeLabel(true).contains(AutoOrganizeLabels.MODE_NO_AI),
        )
        assertHonest(AutoOrganizeLabels.MODE_NO_AI)
        assertEquals("Deterministic · on-device", AutoOrganizeLabels.MODE_ON_DEVICE)
    }

    @Test
    fun `blocked and service messages map to honest copy`() {
        val blocked = listOf(
            "Eat some videos first",
            "No new eats since last cook",
            "No menu changes proposed (5 eat(s) inspected)",
            "A cook is already running",
            "A cook result is waiting for review",
            "This proposal was already applied",
            "The app is not open",
            "Cooling down between cooks",
            "2 more new eats needed",
        )
        for (raw in blocked) {
            val mapped = AutoOrganizeFormat.honestMessage(raw)
            assertTrue(mapped.isNotBlank())
            assertHonest(mapped)
        }
        assertEquals(
            AutoOrganizeLabels.NOTHING_NEW,
            AutoOrganizeFormat.honestMessage("No new eats since last cook"),
        )
        assertEquals(
            AutoOrganizeLabels.EMPTY_EATS,
            AutoOrganizeFormat.honestMessage("Eat some videos first"),
        )
    }

    @Test
    fun `menu row badges distinguish user protected and auto rows without AI labels`() {
        val user = AutoOrganizeRowBadges.badgeFor(item("u", "Minecraft", source = "USER"))
        assertEquals("USER", user.text)
        assertTrue(user.isProtected)
        assertFalse(user.isAutoOrganized)

        val migratedLegacy = AutoOrganizeRowBadges.badgeFor(
            item(
                id = "ai_legacy",
                topic = "Elden Ring",
                source = "USER",
                locked = true,
                categorySource = MenuPolicy.CATEGORY_SOURCE_USER,
            ),
        )
        assertEquals("PROTECTED", migratedLegacy.text)
        assertTrue(migratedLegacy.isProtected)
        assertFalse(migratedLegacy.isAutoOrganized)

        val legacyLocked = AutoOrganizeRowBadges.badgeFor(
            item("ai_locked", "Old", source = "AI", locked = true),
        )
        assertEquals("PROTECTED", legacyLocked.text)
        assertTrue(legacyLocked.isProtected)

        val auto = AutoOrganizeRowBadges.badgeFor(
            item(
                id = "auto_1",
                topic = "Minecraft",
                source = "AI",
                locked = false,
                categorySource = MenuPolicy.CATEGORY_SOURCE_AI,
            ),
        )
        assertEquals("AUTO-ORGANIZED", auto.text)
        assertFalse(auto.isProtected)
        assertTrue(auto.isAutoOrganized)

        val creator = AutoOrganizeRowBadges.badgeFor(
            item(
                id = "creator_1",
                topic = "@handle",
                kind = MenuItemKind.CREATOR,
                platform = SourcePlatform.YOUTUBE,
            ),
        )
        assertEquals("CREATOR · YouTube", creator.text)
        assertTrue(creator.isProtected)

        val subreddit = AutoOrganizeRowBadges.badgeFor(
            item(
                id = "sub_1",
                topic = "r/minecraft",
                kind = MenuItemKind.SUBREDDIT,
                platform = SourcePlatform.REDDIT,
            ),
        )
        assertEquals("SUBREDDIT · Reddit", subreddit.text)
        assertTrue(subreddit.isProtected)

        for (badge in listOf(user, migratedLegacy, legacyLocked, auto, creator, subreddit)) {
            assertHonest(badge.text)
        }
    }

    @Test
    fun `status reports unprocessed delta last organized and undoability`() {
        val cursor = CookCursor(baseTs, "https://www.youtube.com/watch?v=a")
        val events = listOf(
            event("a", baseTs),
            event("b", baseTs + 1_000L),
            event("c", baseTs + 2_000L),
        )
        val change = MenuChange(
            id = "chg_1",
            at = baseTs + 5_000L,
            trigger = "manual",
            summary = listOf("Added \"Minecraft\" (Gaming)"),
            previous = StoredUserProfile(),
        )
        val log = MenuChangeLog(items = listOf(change))

        val status = AutoOrganizeStateReducer.buildStatus(
            events = events,
            cursor = cursor,
            log = log,
            pendingProposal = null,
            graphReady = false,
        )
        assertEquals(2, status.unprocessedEats)
        assertEquals(3, status.totalEats)
        assertEquals(baseTs + 5_000L, status.lastOrganizedAt)
        assertFalse(status.graphReady)
        assertFalse(status.hasPending)
        assertNotNull(status.undoableChange)
        assertEquals(1, status.recentChanges.size)
        assertNotNull(AutoOrganizeFormat.fallbackNotice(status.graphReady))

        val fresh = AutoOrganizeStateReducer.buildStatus(
            events = events,
            cursor = null,
            log = MenuChangeLog(),
            pendingProposal = proposal(),
            graphReady = true,
        )
        assertEquals(3, fresh.unprocessedEats)
        assertNull(fresh.lastOrganizedAt)
        assertTrue(fresh.hasPending)
        assertNull(fresh.undoableChange)
        assertNull(AutoOrganizeFormat.fallbackNotice(true))
    }

    @Test
    fun `preview to review to apply transitions handle empty pending conflict and no-op`() {
        var state = AutoOrganizeUiState()
        state = AutoOrganizeStateReducer.previewStarted(state)
        assertEquals(AutoOrganizePhase.LOADING, state.phase)
        assertTrue(state.busy)

        // Empty / nothing new outcome.
        state = AutoOrganizeStateReducer.onPreviewOutcome(
            state,
            AutoCookOutcome(
                proposal = null,
                decision = CookTriggerPolicy.Decision.Blocked("No new eats since last cook"),
                message = "No new eats since last cook",
            ),
        )
        assertEquals(AutoOrganizePhase.EMPTY, state.phase)
        assertNull(state.proposal)
        assertEquals(AutoOrganizeLabels.NOTHING_NEW, state.message)
        assertHonest(state.message)

        // Proposal with ops -> review.
        val p = proposal()
        state = AutoOrganizeStateReducer.onPreviewOutcome(
            state,
            AutoCookOutcome(proposal = p, message = "Proposal ready"),
        )
        assertEquals(AutoOrganizePhase.REVIEW, state.phase)
        assertTrue(state.showReview)
        assertEquals(p, state.proposal)
        assertTrue(state.message.contains("1 proposed change"))
        assertHonest(state.message)

        // Apply success.
        val changedMenu = StoredUserProfile(
            menuItems = p.baseMenu.menuItems + item(
                id = "auto_1",
                topic = "Minecraft",
                source = "AI",
                categorySource = MenuPolicy.CATEGORY_SOURCE_AI,
            ),
        )
        val applied = AutoOrganizeStateReducer.onApplyResult(
            state.copy(busy = true),
            CookApplyResult(
                status = CookApplyStatus.APPLIED,
                applied = true,
                menu = changedMenu,
                change = MenuChange(id = "chg", at = baseTs, summary = listOf("Added")),
                message = "Applied 1 menu change(s)",
                opsApplied = 1,
                added = 1,
            ),
        )
        assertEquals(AutoOrganizePhase.APPLIED, applied.phase)
        assertNull(applied.proposal)
        assertEquals("Applied 1 menu change(s)", applied.message)
        assertFalse(applied.error)

        // Empty proposal still opens review with clear nothing-new wording.
        val emptyProposal = proposal(ops = emptyList())
        val emptyReview = AutoOrganizeStateReducer.onPreviewOutcome(
            AutoOrganizeUiState(),
            AutoCookOutcome(proposal = emptyProposal, message = "No menu changes proposed"),
        )
        assertEquals(AutoOrganizePhase.REVIEW, emptyReview.phase)
        assertEquals(AutoOrganizeLabels.NO_CLEAR_THEMES, emptyReview.message)

        // Pending proposal restoration.
        val pending = AutoOrganizeStateReducer.onPendingLoaded(
            AutoOrganizeUiState(),
            p,
            graphReady = false,
        )
        assertEquals(AutoOrganizePhase.REVIEW, pending.phase)
        assertEquals(AutoOrganizeLabels.PENDING_WAITING, pending.message)
        assertFalse(pending.status.graphReady)

        // Cancel clears review.
        val cancelled = AutoOrganizeStateReducer.onCancelReview(state)
        assertEquals(AutoOrganizePhase.IDLE, cancelled.phase)
        assertNull(cancelled.proposal)
        assertEquals("", cancelled.message)

        // Stale conflict keeps review open with conflict copy.
        val stale = AutoOrganizeStateReducer.onApplyResult(
            state.copy(busy = true),
            CookApplyResult(
                status = CookApplyStatus.STALE,
                message = "Menu changed since this proposal was prepared",
            ),
        )
        assertEquals(AutoOrganizePhase.REVIEW, stale.phase)
        assertTrue(stale.error)
        assertTrue(stale.message.contains("changed since this preview"))
        assertTrue(stale.showReview)
        assertHonest(stale.message)

        // Invalid and no-op statuses.
        val invalid = AutoOrganizeStateReducer.onApplyResult(
            state,
            CookApplyResult(status = CookApplyStatus.INVALID, message = "Operation targets a protected row"),
        )
        assertEquals(AutoOrganizePhase.REVIEW, invalid.phase)
        assertTrue(invalid.error)

        val noOp = AutoOrganizeStateReducer.onApplyResult(
            state,
            CookApplyResult(status = CookApplyStatus.NO_OP, message = "No menu changes to apply"),
        )
        assertEquals(AutoOrganizePhase.EMPTY, noOp.phase)
        assertEquals(AutoOrganizeLabels.NOTHING_NEW, noOp.message)

        val already = AutoOrganizeStateReducer.onApplyResult(
            state,
            CookApplyResult(status = CookApplyStatus.ALREADY_APPLIED),
        )
        assertEquals(AutoOrganizePhase.EMPTY, already.phase)
        assertNull(already.proposal)
        assertTrue(already.message.contains("already applied"))
    }

    @Test
    fun `undo success updates status and failure leaves menu honesty`() {
        val change = MenuChange(
            id = "chg_1",
            at = baseTs,
            trigger = "manual",
            summary = listOf("Added \"Minecraft\""),
        )
        val state = AutoOrganizeUiState(
            status = AutoOrganizeStatus(
                lastOrganizedAt = baseTs,
                undoableChange = change,
                recentChanges = listOf(change),
            ),
        )

        val undoneLog = MenuChangeLogPolicy.markUndone(
            MenuChangeLog(items = listOf(change)),
            change.id,
            baseTs + 1_000L,
        )
        val undone = AutoOrganizeStateReducer.onUndoResult(
            AutoOrganizeStateReducer.undoStarted(state),
            CookUndoResult(
                undone = true,
                menu = StoredUserProfile(),
                changeId = change.id,
                message = "Undid menu change",
            ),
            undoneLog,
        )
        assertFalse(undone.busy)
        assertNull(undone.status.undoableChange)
        assertTrue(undone.message.contains("Undid"))
        assertEquals(1, undone.status.recentChanges.size)
        assertTrue(undone.status.recentChanges.first().undone)

        val failedUndo = AutoOrganizeStateReducer.onUndoResult(
            state,
            CookUndoResult(undone = false, message = "Nothing to undo"),
            MenuChangeLog(items = listOf(change)),
        )
        assertEquals("Nothing to undo", failedUndo.message)
        assertFalse(failedUndo.error)
        assertNotNull(failedUndo.status.undoableChange)
    }

    @Test
    fun `diagnostics and review details surface safety and honest mode`() {
        val p = proposal()
        val lines = AutoOrganizeFormat.diagnosticsLines(p)
        assertTrue(lines.any { it.contains("Duplicates merged: 2") })
        assertTrue(lines.any { it.contains("Blacklist filtered: 1 eat(s) · 1 topic(s)") })
        assertTrue(lines.any { it.contains("Elapsed: 42 ms") })
        assertTrue(lines.any { it.contains("Graph + keyword rules · On-device · No AI") })
        assertEquals(1, AutoOrganizeFormat.protectedRowCount(p))
        val summary = AutoOrganizeFormat.opSummary(p.ops.first())
        assertEquals("Add \"Minecraft\" (Gaming / Sandbox)", summary)
        assertHonest(AutoOrganizeLabels.PROTECTED_NOTE)
    }

    @Test
    fun `feed AI filter strings remain intact and separate from auto-organize`() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "settings.gradle.kts").exists() }
            ?: error("project root not found")
        val settings = File(
            root,
            "app/src/main/java/com/example/feeder/settings/SettingsSheet.kt",
        ).readText()
        assertTrue(settings.contains("\"Hide AI-generated\""))
        assertTrue(settings.contains("AutoOrganizeCard"))
        val menu = File(
            root,
            "app/src/main/java/com/example/feeder/menu/MenuScreen.kt",
        ).readText()
        assertTrue(menu.contains("AutoOrganizeCard"))
        assertTrue(menu.contains("DiscoveryMenuProjection"))
        // AiContentFilterPolicy remains available and independent.
        assertNotNull(AiContentFilterPolicy)
        assertTrue(
            File(
                root,
                "app/src/main/java/com/example/feeder/discovery/AiContentFilterPolicy.kt",
            ).exists(),
        )
        val policySource = File(
            root,
            "app/src/main/java/com/example/feeder/discovery/AiContentFilterPolicy.kt",
        ).readText()
        assertTrue(policySource.contains("isAiGenerated"))
    }

    @Test
    fun `auto-organize hint documents automatic threshold and immediate manual suggestions`() {
        val hint = AutoOrganizeLabels.AUTO_RUN_HINT
        assertTrue(hint.contains(CookTriggerPolicy.MIN_NEW_EATS.toString()))
        assertTrue(hint.contains("From 1 video"))
        assertTrue(hint.contains("unchecked by default"))
        assertEquals("Skip selected (mark reviewed)", AutoOrganizeLabels.ACTION_MARK_REVIEWED)
        assertEquals("Discard preview", AutoOrganizeLabels.ACTION_DISCARD)
        assertEquals("Undo", AutoOrganizeLabels.ACTION_UNDO)
    }
}
