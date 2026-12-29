package com.example.feeder.benchmark

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntitySeedImporter
import com.example.feeder.graph.JdbcSqlDriver
import com.example.feeder.graph.SeedImportResult
import com.example.feeder.menu.CookOpType
import com.example.feeder.menu.MenuPolicy
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/**
 * Phase 4.7 real-seed Before/After Cook benchmark.
 *
 * Reads `docs/benchmarks/cook_before.json` read-only, imports the 402k seed
 * once into a temporary host sqlite-jdbc database, executes the deterministic
 * Phase 4 graph pipeline (baseline legacy-migrated menu + clean empty menu) and
 * the no-graph YAKE!/TF-IDF fallback, asserts the benchmark invariants, and
 * (when `-Dfeeder.cookafter.out=...` is supplied) writes
 * `docs/benchmarks/cook_after.json`.
 */
class CookComparisonRealSeedTest {

    @Test
    fun `real seed Cook comparison verifies zero hallucinations determinism and 2s budget`() {
        val fixtureFile = fixtureFile()
        val fixtureBytesBefore = fixtureFile.readBytes()
        val fixture = CookComparisonHarness.loadFixture(fixtureFile)
        assertEquals(30, fixture.events.size)
        assertEquals(19, fixture.expectedEntities.size)
        assertEquals(5, fixture.duplicateGroups.size)
        assertEquals(listOf("fortnite", "gacha"), fixture.blacklist)
        assertEquals(3, fixture.legacyMenuRows.size)

        val report = CookComparisonHarness.runComparison(
            fixture = fixture,
            core = core,
            seedAssetSha256 = assetSha256,
            seedEntities = realEntities,
            seedRelations = realRelations,
            seedImportMs = seedImportMs,
        )

        printReport(report)

        val baseline = report.graphBaseline
        val empty = report.graphEmpty
        val fallback = report.fallback

        // ----- Proposal / pipeline basics ------------------------------------
        for (pass in listOf(baseline, empty, fallback)) {
            assertTrue("${pass.scenario}: expected proposal ops", pass.proposal.ops.isNotEmpty())
            assertEquals("${pass.scenario}: delta eats", 30, pass.proposal.diagnostics.deltaEatCount)
            assertEquals(
                "${pass.scenario}: graph availability",
                pass.useGraph,
                pass.proposal.diagnostics.graphAvailable,
            )
            assertEquals(
                "${pass.scenario}: merged duplicates diagnostics",
                pass.clusters.diagnostics.mergedDuplicates,
                pass.proposal.diagnostics.mergedDuplicates,
            )
            assertEquals(
                "${pass.scenario}: blacklist eats diagnostics",
                pass.clusters.diagnostics.filteredBlacklistEats,
                pass.proposal.diagnostics.filteredBlacklistEats,
            )
            assertEquals(
                "${pass.scenario}: tutorial diagnostics",
                pass.clusters.diagnostics.tutorialEatsTagged,
                pass.proposal.diagnostics.tutorialEatsTagged,
            )
            assertEquals(
                "${pass.scenario}: apply status",
                true,
                pass.applyResult.applied,
            )
            assertEquals(
                "${pass.scenario}: applied op count",
                pass.proposal.ops.size,
                pass.applyResult.opsApplied,
            )
        }
        assertEquals(3, baseline.clusters.diagnostics.filteredBlacklistEats)
        assertEquals(2, baseline.clusters.diagnostics.tutorialEatsTagged)
        assertEquals(5, baseline.clusters.diagnostics.mergedDuplicates)
        assertEquals(5, empty.clusters.diagnostics.mergedDuplicates)
        assertEquals(3, fallback.clusters.diagnostics.filteredBlacklistEats)
        assertEquals(2, fallback.clusters.diagnostics.tutorialEatsTagged)
        // Graph mode duplicate hints use shared linked entities; fallback (no graph)
        // still folds all 5 pairs into one cluster each, but the Signalis pair keeps
        // 2 residual units (their titles are not textually near-duplicate enough).
        assertEquals(4, fallback.clusters.diagnostics.mergedDuplicates)

        // ----- Zero hallucinations / grounding ------------------------------
        for (pass in listOf(baseline, empty, fallback)) {
            val audit = pass.audits.hallucination
            assertTrue(
                "${pass.scenario}: missing entity ids ${audit.missingEntityIds}",
                audit.missingEntityIds.isEmpty(),
            )
            assertTrue(
                "${pass.scenario}: unaligned spans ${audit.unalignedEntitySpans}",
                audit.unalignedEntitySpans.isEmpty(),
            )
            assertTrue(
                "${pass.scenario}: ungrounded cluster labels ${audit.ungroundedClusterLabels}",
                audit.ungroundedClusterLabels.isEmpty(),
            )
            assertTrue(
                "${pass.scenario}: ungrounded op labels ${audit.ungroundedOpLabels}",
                audit.ungroundedOpLabels.isEmpty(),
            )
            assertTrue("${pass.scenario}: hallucination audit passed", audit.passed)
        }
        assertTrue("graph baseline must emit matched entity ids", baseline.audits.hallucination.uniqueMatchedEntityIds > 0)
        assertEquals(0, fallback.audits.hallucination.uniqueMatchedEntityIds)

        // ----- Duplicate groups ---------------------------------------------
        assertEquals(5, report.duplicateGroups.size)
        for (group in report.duplicateGroups) {
            assertEquals(2, group.eatIds.size)
            assertTrue(
                "duplicate group $group must fold into one cluster",
                group.foldedIntoOneCluster,
            )
            assertNotNull(group.clusterTopic)
            assertNotNull(group.clusterSupport)
            assertTrue(
                "duplicate group $group must also fold in fallback cluster",
                group.fallbackFoldedIntoOneCluster,
            )
        }
        assertTrue(
            "fallback duplicate note expected Signalis residual support 2: " +
                report.duplicateGroups.map { it.fallbackClusterTopic to it.fallbackClusterSupport },
            report.duplicateGroups.any { it.fallbackClusterSupport == 2 },
        )

        // ----- Hierarchy, tutorials, junk -----------------------------------
        for (pass in listOf(baseline, empty, fallback)) {
            val hierarchy = pass.audits.hierarchy
            assertTrue("${pass.scenario}: invalid topics ${hierarchy.invalidTopicLabels}", hierarchy.invalidTopicLabels.isEmpty())
            assertTrue("${pass.scenario}: invalid categories ${hierarchy.invalidCategoryLabels}", hierarchy.invalidCategoryLabels.isEmpty())
            assertTrue("${pass.scenario}: invalid subcategories ${hierarchy.invalidSubcategoryLabels}", hierarchy.invalidSubcategoryLabels.isEmpty())
            assertTrue("${pass.scenario}: redundant hierarchy ${hierarchy.redundantTopicCategorySubcategory}", hierarchy.redundantTopicCategorySubcategory.isEmpty())
            assertTrue("${pass.scenario}: URL/domain junk ${hierarchy.urlDomainLabels}", hierarchy.urlDomainLabels.isEmpty())
            assertTrue("${pass.scenario}: stopword/edition junk ${hierarchy.stopwordOrEditionLabels}", hierarchy.stopwordOrEditionLabels.isEmpty())
            assertTrue("${pass.scenario}: tutorial junk ${hierarchy.tutorialJunkLabels}", hierarchy.tutorialJunkLabels.isEmpty())
            assertEquals("${pass.scenario}: tutorial eats tagged", 2, hierarchy.tutorialEatsTagged)
            assertEquals("${pass.scenario}: tutorial eat ids", listOf("eat_04", "eat_06"), hierarchy.tutorialEatIds)
            assertTrue(
                "${pass.scenario}: tutorial categories ${hierarchy.tutorialCategories}",
                hierarchy.tutorialCategories.values.all { it == "Gaming" },
            )
            assertTrue("${pass.scenario}: hierarchy audit passed", hierarchy.passed)
        }

        // ----- Blacklist ----------------------------------------------------
        for (pass in listOf(baseline, empty, fallback)) {
            val blacklist = pass.audits.blacklist
            assertTrue(
                "${pass.scenario}: blacklist cluster hits ${blacklist.clusterHits}",
                blacklist.clusterHits.isEmpty(),
            )
            assertTrue(
                "${pass.scenario}: blacklist op hits ${blacklist.opHits}",
                blacklist.opHits.isEmpty(),
            )
            assertTrue(
                "${pass.scenario}: blacklist unprotected post-apply hits ${blacklist.postApplyUnprotectedHits}",
                blacklist.postApplyUnprotectedHits.isEmpty(),
            )
            assertTrue("${pass.scenario}: generated blacklist clean", blacklist.cleanGenerated)
        }
        // Clean empty menu pass has zero blacklist hits anywhere in the post-apply menu.
        assertTrue(
            "empty menu post-apply menu must have zero blacklist hits: ${empty.audits.blacklist.postApplyMenuHits}",
            empty.audits.blacklist.postApplyMenuHits.isEmpty(),
        )
        // Legacy snapshot leakage is documented honestly and remains only on the
        // preserved protected legacy row.
        assertTrue(
            "cook_before legacy snapshot contains Fortnite subcategory leak",
            report.rawLegacyMenuBlacklistHits.isNotEmpty(),
        )
        assertTrue(
            "baseline post-apply menu blacklist hits should only be protected legacy rows: " +
                baseline.audits.blacklist.postApplyMenuHits,
            baseline.audits.blacklist.postApplyMenuHits.size ==
                baseline.audits.blacklist.postApplyProtectedHits.size,
        )
        assertEquals(
            report.rawLegacyMenuBlacklistHits.size,
            baseline.audits.blacklist.postApplyProtectedHits.size,
        )

        // ----- Protected rows / undo / cursor / second propose --------------
        for (pass in listOf(baseline, empty, fallback)) {
            val protected = pass.audits.protectedUndo
            assertEquals("${pass.scenario}: ops targeting protected", 0, protected.opsTargetingProtected)
            assertTrue("${pass.scenario}: protected preserved", protected.protectedPreservedAfterApply)
            assertTrue("${pass.scenario}: undo applied", protected.undoApplied)
            assertTrue("${pass.scenario}: undo exact menu items", protected.undoRestoredExactMenuItems)
            assertTrue(
                "${pass.scenario}: undo exact profile ignoring lastUpdated " +
                    "(pre=${pass.initialMenu} post=${pass.menuAfterUndo})",
                protected.undoRestoredProfileIgnoringLastUpdated,
            )
            assertTrue("${pass.scenario}: second undo no-op", protected.secondUndoWasNoOp)
            assertTrue("${pass.scenario}: pending cleared", protected.pendingClearedAfterApply)
            assertTrue("${pass.scenario}: checkpoint cleared", protected.checkpointClearedAfterApply)
            assertTrue("${pass.scenario}: protected audit passed", protected.passed)

            val cursor = pass.audits.cursor
            assertNull("${pass.scenario}: cursor unchanged after propose", pass.cursorAfterPropose)
            assertNotNull("${pass.scenario}: proposal pending after propose", pass.pendingAfterPropose)
            assertNotNull("${pass.scenario}: checkpoint after propose", pass.checkpointAfterPropose)
            assertEquals("${pass.scenario}: seen keys", 30, cursor.seenKeysCount)
            assertEquals("${pass.scenario}: expected keys", 30, cursor.expectedDeltaEatKeysCount)
            assertTrue("${pass.scenario}: covers all delta eats ${cursor.missingEatIds}", cursor.coversAllDeltaEats)
            assertTrue("${pass.scenario}: covers blacklisted rows", cursor.coversBlacklistedRows)
            assertTrue("${pass.scenario}: covers duplicate rows", cursor.coversDuplicateRows)
            assertTrue("${pass.scenario}: covers tutorial rows", cursor.coversTutorialRows)
            assertTrue("${pass.scenario}: proposed cursor committed", cursor.proposedCursorMatchesCommitted)
            assertTrue("${pass.scenario}: cursor unchanged during propose", cursor.cursorUnchangedDuringPropose)
            assertFalse("${pass.scenario}: second propose no-op", cursor.secondProposeProposalProduced)
            assertTrue(
                "${pass.scenario}: second propose message '${cursor.secondProposeMessage}'",
                cursor.secondProposeMessage.contains("No new eats", ignoreCase = true),
            )
            assertEquals("${pass.scenario}: second propose delta", 0, cursor.secondProposeUnprocessedDelta)
            assertTrue("${pass.scenario}: cursor restored after undo", cursor.afterUndoCursorRestored)
            assertTrue("${pass.scenario}: cursor audit passed", cursor.passed)
        }
        assertEquals(3, baseline.audits.protectedUndo.preApplyProtectedCount)
        assertEquals(3, baseline.audits.protectedUndo.migratedLegacyProtectedCount)
        assertEquals(3, fallback.audits.protectedUndo.preApplyProtectedCount)
        assertEquals(0, empty.audits.protectedUndo.preApplyProtectedCount)
        assertTrue(baseline.audits.protectedUndo.migratedLegacyAllProtected)

        // ----- Expected entities / precision & coverage ---------------------
        val expected = report.expectedEntities
        val present = expected.filter { it.seedEntityPresent }
        val absent = expected.filter { it.seedAbsent }
        println(
            "CookComparison: expected entities total=${expected.size} " +
                "seedPresent=${present.size} seedAbsent=${absent.size} " +
                "presentLinked=${present.count { it.linked }} " +
                "absentRecovered=${absent.count { it.recoveryLocations.isNotEmpty() || it.fallbackRecoveryLocations.isNotEmpty() }}",
        )
        assertEquals(13, present.size)
        assertEquals(6, absent.size)
        for (entry in present) {
            assertTrue(
                "seed-present expected entity '${entry.entity}' must be linked " +
                    "(matches=${entry.seedMatchNames})",
                entry.linked,
            )
            assertTrue(
                "seed-present expected entity '${entry.entity}' cluster category should match " +
                    "${entry.expectedCategory}, got ${entry.categoriesFound}",
                entry.categoryMatched,
            )
        }
        for (entry in absent) {
            assertTrue(
                "seed-absent expected entity '${entry.entity}' should be recovered via residual topic/subcategory, " +
                    "graph=${entry.recoveryLocations} fallback=${entry.fallbackRecoveryLocations}",
                entry.recoveryLocations.isNotEmpty(),
            )
            assertTrue(
                "seed-absent expected entity '${entry.entity}' category should match " +
                    "${entry.expectedCategory}, got ${entry.categoriesFound}",
                entry.categoryMatched,
            )
        }

        // ----- Determinism --------------------------------------------------
        for (det in listOf(
            report.graphBaselineDeterminism,
            report.graphEmptyDeterminism,
            report.fallbackDeterminism,
        )) {
            assertTrue("${det.scenario}: clusters differ", det.clustersEqual)
            assertTrue("${det.scenario}: ops differ", det.proposalOpsEqual)
            assertTrue("${det.scenario}: op order differs", det.proposalOpsOrderEqual)
            assertTrue("${det.scenario}: weights differ", det.weightsEqual)
            assertTrue("${det.scenario}: cursor differs", det.cursorEqual)
            assertTrue("${det.scenario}: applied menu differs", det.appliedMenuEqual)
            assertTrue("${det.scenario}: undo menu differs", det.undoMenuEqual)
            assertTrue("${det.scenario}: proposal differs", det.proposalEqualIgnoringElapsed)
            assertEquals("${det.scenario}: digest differs", det.digestRun1, det.digestRun2)
            assertTrue("${det.scenario}: determinism passed", det.passed)
        }

        // ----- Latency budget -----------------------------------------------
        assertEquals(
            "propose+apply+undo must equal totalPipelineMs",
            baseline.timings.proposeMs + baseline.timings.applyMs + baseline.timings.undoMs,
            baseline.timings.totalPipelineMs,
        )
        assertTrue(
            "graph baseline totalPipelineMs must be < 2000ms, got ${baseline.timings.totalPipelineMs}ms",
            baseline.timings.totalPipelineMs < 2_000L,
        )
        assertTrue(
            "graph empty totalPipelineMs must be < 2000ms, got ${empty.timings.totalPipelineMs}ms",
            empty.timings.totalPipelineMs < 2_000L,
        )
        assertTrue(
            "fallbackTotalMs must be < 2000ms, got ${fallback.timings.totalPipelineMs}ms",
            fallback.timings.totalPipelineMs < 2_000L,
        )
        assertTrue("seed import finished", report.seedImportMs > 0L)
        assertTrue("entityLinkMs under budget", baseline.timings.entityLinkMs < 2_000L)
        assertTrue("yakeMs under budget", baseline.timings.yakeMs < 200L)
        assertTrue("clusterMs under budget", baseline.timings.clusterMs < 2_000L)

        // ----- Fixture read-only check --------------------------------------
        assertTrue(
            "docs/benchmarks/cook_before.json must stay byte-identical",
            fixtureBytesBefore.contentEquals(fixtureFile.readBytes()),
        )

        // ----- Write cook_after.json when requested -------------------------
        val out = System.getProperty("feeder.cookafter.out").orEmpty()
        if (out.isNotBlank()) {
            val json = CookComparisonHarness.toJson(
                report = report,
                generatedAtUtc = generatedAtUtc(),
                sourceCommit = gitHead(projectRoot()),
            )
            val target = if (File(out).isAbsolute) File(out) else File(projectRoot(), out)
            target.parentFile?.mkdirs()
            target.writeText(json + "\n")
            println(
                "CookComparison: wrote ${target.relativeTo(projectRoot())} " +
                    "(${target.length()} bytes)",
            )
        }
    }

    private fun printReport(report: CookComparisonHarness.ComparisonReport) {
        val baseline = report.graphBaseline
        println("CookComparison: seed import ${report.seedImportMs}ms " +
            "(${report.seedEntities} entities / ${report.seedRelations} relations)")
        for (pass in listOf(report.graphBaseline, report.graphEmpty, report.fallback)) {
            println(
                String.format(
                    Locale.US,
                    "CookComparison: scenario=%s graph=%s clusters=%d ops=%d delta=%d " +
                        "blacklistEats=%d blacklistTopics=%d duplicatesMerged=%d tutorials=%d " +
                        "timings[link=%d yake=%d cluster=%d propose=%d apply=%d undo=%d total=%d]ms " +
                        "secondPropose='%s' secondDelta=%d",
                    pass.scenario,
                    pass.useGraph,
                    pass.clusters.clusters.size,
                    pass.proposal.ops.size,
                    pass.proposal.diagnostics.deltaEatCount,
                    pass.clusters.diagnostics.filteredBlacklistEats,
                    pass.clusters.diagnostics.filteredBlacklistTopics,
                    pass.clusters.diagnostics.mergedDuplicates,
                    pass.clusters.diagnostics.tutorialEatsTagged,
                    pass.timings.entityLinkMs,
                    pass.timings.yakeMs,
                    pass.timings.clusterMs,
                    pass.timings.proposeMs,
                    pass.timings.applyMs,
                    pass.timings.undoMs,
                    pass.timings.totalPipelineMs,
                    pass.secondOutcome.message,
                    pass.secondStatus.unprocessedEats,
                ),
            )
            println("CookComparison: scenario=${pass.scenario} clusters:")
            for (cluster in pass.clusters.clusters) {
                println(
                    String.format(
                        Locale.US,
                        "  %s | cat=%s | sub=%s | support=%d | weight=%.3f | prov=%s | " +
                            "entities=%s | eats=%s | aliases=%s",
                        cluster.topic,
                        cluster.category,
                        cluster.subcategory ?: "-",
                        cluster.support,
                        cluster.weight,
                        cluster.provenance,
                        cluster.matchedEntityIds,
                        cluster.sourceEatIds,
                        cluster.aliases,
                    ),
                )
            }
            println("CookComparison: scenario=${pass.scenario} ops:")
            for (op in pass.proposal.ops) {
                println(
                    String.format(
                        Locale.US,
                        "  %s | %s | topic=%s | cat=%s | sub=%s | weight=%.3f | aliases=%s | eats=%s",
                        op.type,
                        op.itemId,
                        op.topic,
                        op.category,
                        op.subcategory,
                        op.weight,
                        op.aliases,
                        op.sourceEatIds,
                    ),
                )
            }
            println(
                "CookComparison: scenario=${pass.scenario} audits: " +
                    "hallucination=${pass.audits.hallucination.passed} " +
                    "blacklistGenerated=${pass.audits.blacklist.cleanGenerated} " +
                    "blacklistUnprotectedPost=${pass.audits.blacklist.cleanPostApplyUnprotected} " +
                    "hierarchy=${pass.audits.hierarchy.passed} " +
                    "protectedUndo=${pass.audits.protectedUndo.passed} " +
                    "cursor=${pass.audits.cursor.passed}",
            )
        }
        println("CookComparison: expected entity breakdown:")
        for (entry in report.expectedEntities) {
            println(
                "  ${entry.entity} [${entry.expectedCategory}] " +
                    "seedPresent=${entry.seedEntityPresent} exact=${entry.exactNormalizedNamePresent} " +
                    "linked=${entry.linked} linkedIds=${entry.linkedEntityIds} " +
                    "clusters=${entry.clusterTopics} cats=${entry.categoriesFound} " +
                    "recovery=${entry.recoveryLocations} fallback=${entry.fallbackRecoveryLocations}",
            )
        }
        println("CookComparison: duplicate groups:")
        for (group in report.duplicateGroups) {
            println(
                "  ${group.eatIds} -> folded=${group.foldedIntoOneCluster} " +
                    "cluster='${group.clusterTopic}' support=${group.clusterSupport} " +
                    "sources=${group.clusterSourceEatIds} | fallback='${group.fallbackClusterTopic}' " +
                    "fallbackSupport=${group.fallbackClusterSupport} " +
                    "fallbackFolded=${group.fallbackFoldedIntoOneCluster}",
            )
        }
        for (det in listOf(
            report.graphBaselineDeterminism,
            report.graphEmptyDeterminism,
            report.fallbackDeterminism,
        )) {
            println(
                "CookComparison: determinism=${det.scenario} passed=${det.passed} " +
                    "digest1=${det.digestRun1.take(16)} digest2=${det.digestRun2.take(16)}",
            )
        }
        println("CookComparison: raw legacy blacklist hits=${report.rawLegacyMenuBlacklistHits}")
    }

    private fun generatedAtUtc(): String {
        val formatter = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        formatter.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return formatter.format(java.util.Date())
    }

    private fun gitHead(root: File): String {
        return try {
            val process = ProcessBuilder("git", "rev-parse", "HEAD")
                .directory(root)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText().trim()
            if (process.waitFor() == 0 && output.isNotBlank()) output else "unknown"
        } catch (_: Exception) {
            "unknown"
        }
    }

    companion object {
        private lateinit var dbFile: File
        private lateinit var driver: JdbcSqlDriver
        private lateinit var core: EntityGraphCore
        private var realEntities: Long = 0L
        private var realRelations: Long = 0L
        private var seedImportMs: Long = 0L
        private var assetSha256: String = ""

        private fun projectRoot(): File {
            var root = File("").absoluteFile
            while (!File(root, "settings.gradle.kts").exists()) {
                val parent = root.parentFile ?: break
                root = parent
            }
            return root
        }

        private fun fixtureFile(): File =
            File(projectRoot(), CookComparisonHarness.FIXTURE_FILE)

        private fun assetFile(): File =
            File(projectRoot(), CookComparisonHarness.SEED_ASSET_FILE)

        private fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        @JvmStatic
        @BeforeClass
        fun importRealSeedOnce() {
            assetSha256 = sha256(assetFile())
            dbFile = File.createTempFile("feeder_cook_comparison_seed_", ".db")
            dbFile.delete()
            File(dbFile.path + "-wal").delete()
            File(dbFile.path + "-shm").delete()
            driver = JdbcSqlDriver.file(dbFile)
            core = EntityGraphCore(driver)
            core.initialize()
            val started = System.nanoTime()
            val result = EntitySeedImporter(core, driver).import(FileInputStream(assetFile()))
            seedImportMs = ((System.nanoTime() - started).coerceAtLeast(0L) / 1_000_000L)
            assertTrue("real seed import failed: $result", result is SeedImportResult.Imported)
            realEntities = core.countEntities()
            realRelations = core.countRelations()
            assertTrue(realEntities >= 380_000L)
            println(
                "CookComparisonRealSeedTest: imported $realEntities entities / " +
                    "$realRelations relations in ${seedImportMs}ms",
            )
        }

        @JvmStatic
        @AfterClass
        fun closeRealSeed() {
            if (::driver.isInitialized) driver.close()
            if (::dbFile.isInitialized) {
                dbFile.delete()
                File(dbFile.path + "-wal").delete()
                File(dbFile.path + "-shm").delete()
            }
        }
    }
}
