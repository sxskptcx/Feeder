package com.example.feeder.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileViewerPolicyTest {

    private fun facet(
        id: String,
        label: String,
        kind: String = FacetKind.TOPIC,
        eats: Int = 1,
        lastSeen: Long = 1_000,
        state: String = FacetState.ACTIVE,
        aliases: List<String> = emptyList(),
        weight: Double = eats / (eats + 2.0),
    ) = UserFacet(
        id = id,
        kind = kind,
        label = label,
        aliases = aliases,
        weight = weight,
        eats = eats,
        lastSeen = lastSeen,
        state = state,
    )

    private fun image(vararg facets: UserFacet) = UserImage(facets = facets.toList())

    @Test
    fun `sorted facets are active first, strongest first, and filter by text`() {
        val image = UserImage(
            facets = listOf(
                facet("f1", "Rain World", eats = 2),
                facet("f2", "speedrun", eats = 8),
                facet("f3", "old topic", eats = 9, state = FacetState.DORMANT),
                facet("f4", "Merged thing", eats = 9, state = FacetState.MERGED),
                facet("f5", "Rain World mods", kind = FacetKind.SUBJECT, eats = 3),
            ),
        )
        // Within one state the weight (saturation of eats) orders the rows.
        val sorted = ProfileViewerPolicy.sortedFacets(image)
        assertEquals(listOf("speedrun", "Rain World mods", "Rain World", "old topic", "Merged thing"),
            sorted.map { it.label })

        val rain = ProfileViewerPolicy.sortedFacets(image, query = "  RAIN ")
        assertEquals(listOf("Rain World mods", "Rain World"), rain.map { it.label })

        val subjects = ProfileViewerPolicy.sortedFacets(image, kind = FacetKind.SUBJECT)
        assertEquals(listOf("Rain World mods"), subjects.map { it.label })

        // Query + kind combine (AND).
        assertTrue(ProfileViewerPolicy.sortedFacets(image, "speed", FacetKind.SUBJECT).isEmpty())
        // Unknown kind and blank query are safe.
        assertTrue(ProfileViewerPolicy.sortedFacets(image, kind = "nope").isEmpty())
        assertEquals(5, ProfileViewerPolicy.sortedFacets(image, query = "").size)
    }

    @Test
    fun `aliases are searchable and kind counts are deterministic`() {
        val image = image(
            facet("f1", "Rain World", aliases = listOf("rainworld")),
            facet("f2", "Rain World mods", kind = FacetKind.SUBJECT),
            facet("f3", "Tutorial", kind = FacetKind.FORM),
        )
        assertEquals(
            listOf("Rain World"),
            ProfileViewerPolicy.sortedFacets(image, query = "rainworld").map { it.label },
        )
        assertEquals(
            listOf(FacetKind.FORM to 1, FacetKind.SUBJECT to 1, FacetKind.TOPIC to 1),
            ProfileViewerPolicy.kindCounts(image),
        )
        assertEquals("Subject", ProfileViewerPolicy.kindLabel(FacetKind.SUBJECT))
        assertEquals("Topic", ProfileViewerPolicy.kindLabel("something-else"))
    }

    @Test
    fun `rename keeps the old spelling as an alias when it differs`() {
        val base = image(facet("f1", "rain world"))
        val result = ProfileViewerPolicy.renameFacet(base, "f1", "  Rain   World  ")
        assertTrue(result is ProfileViewerPolicy.EditResult.Applied)
        // A case-only edit needs no alias: it canonicalizes to the same topic.
        assertEquals(
            emptyList<String>(),
            (result as ProfileViewerPolicy.EditResult.Applied).image.facets.single().aliases,
        )
        val renamed = ProfileViewerPolicy.renameFacet(base, "f1", "Rainworld")
        val facet = (renamed as ProfileViewerPolicy.EditResult.Applied).image.facets.single()
        assertEquals("Rainworld", facet.label)
        assertEquals(listOf("rain world"), facet.aliases)
    }

    @Test
    fun `rename rejects blank, long, duplicate and unknown targets`() {
        val base = image(
            facet("f1", "Rain World"),
            facet("f2", "speedrun", aliases = listOf("fast run")),
        )
        assertTrue(ProfileViewerPolicy.renameFacet(base, "f1", "   ") is
            ProfileViewerPolicy.EditResult.Rejected)
        assertTrue(ProfileViewerPolicy.renameFacet(base, "f1", "x".repeat(61)) is
            ProfileViewerPolicy.EditResult.Rejected)
        assertTrue(ProfileViewerPolicy.renameFacet(base, "f1", "SPEEDRUN") is
            ProfileViewerPolicy.EditResult.Rejected)
        // Another facet's alias is just as ambiguous as its label.
        assertTrue(ProfileViewerPolicy.renameFacet(base, "f1", "Fast Run") is
            ProfileViewerPolicy.EditResult.Rejected)
        assertTrue(ProfileViewerPolicy.renameFacet(base, "missing", "ok") is
            ProfileViewerPolicy.EditResult.Rejected)
        assertTrue(ProfileViewerPolicy.renameFacet(base, " ", "ok") is
            ProfileViewerPolicy.EditResult.Rejected)
        assertNull(ProfileViewerPolicy.validateRename(base, "f1", "Rain World 2"))
    }

    @Test
    fun `delete removes the facet and every signature that used it`() {
        val base = UserImage(
            facets = listOf(
                facet("f1", "Rain World"),
                facet("f2", "speedrun"),
                facet("f3", "documentary"),
            ),
            signatures = listOf(
                InterestSignature(facets = listOf("f1", "f2"), eats = 2, lastSeen = 1_000),
                InterestSignature(facets = listOf("f2", "f3"), eats = 1, lastSeen = 1_000),
            ),
        )
        val result = ProfileViewerPolicy.deleteFacet(base, "f1")
        val updated = (result as ProfileViewerPolicy.EditResult.Applied).image
        assertEquals(listOf("speedrun", "documentary"), updated.facets.map { it.label })
        assertEquals(1, updated.signatures.size)
        assertEquals(listOf("f2", "f3"), updated.signatures.single().facets)
        // Unknown / blank ids are rejected, not crashed.
        assertTrue(ProfileViewerPolicy.deleteFacet(base, "missing") is
            ProfileViewerPolicy.EditResult.Rejected)
        assertTrue(ProfileViewerPolicy.deleteFacet(base, "") is
            ProfileViewerPolicy.EditResult.Rejected)
    }

    @Test
    fun `hide vetoes a topic and restore lifts the veto`() {
        val base = image(facet("f1", "Rain World"), facet("f2", "speedrun"))
        val hidden = (ProfileViewerPolicy.hideFacet(base, "f1") as
            ProfileViewerPolicy.EditResult.Applied).image
        assertEquals(listOf("speedrun"), hidden.facets.map { it.label })
        assertEquals("Rain World", hidden.suppressed.single().label)
        assertEquals(ProfileViewerPolicy.REASON_HIDDEN, hidden.suppressed.single().reason)

        // A suppressed topic never comes back from an eat.
        val afterEat = UserImagePolicy.applyEat(
            hidden,
            EatObservation(
                observations = listOf(ProfileObservation("rain world")),
                exemplar = "e",
            ),
            2_000,
        )
        assertTrue(afterEat.facets.none { it.label == "Rain World" })

        // Restore by label: the veto is lifted, so a new eat can learn it again.
        val restored = (ProfileViewerPolicy.restoreSuppressed(hidden, "rain world") as
            ProfileViewerPolicy.EditResult.Applied).image
        assertTrue(restored.suppressed.isEmpty())
        val relearned = UserImagePolicy.applyEat(
            restored,
            EatObservation(
                observations = listOf(ProfileObservation("rain world")),
                exemplar = "e",
            ),
            3_000,
        )
        val rainFacet = relearned.facets.first {
            it.label.equals("rain world", ignoreCase = true)
        }
        val hiddenAgain = (ProfileViewerPolicy.hideFacet(
            relearned,
            rainFacet.id,
            ProfileViewerPolicy.REASON_NOT_INTERESTED,
        ) as ProfileViewerPolicy.EditResult.Applied).image
        assertEquals(
            ProfileViewerPolicy.REASON_NOT_INTERESTED,
            hiddenAgain.suppressed.single().reason,
        )
        // Restore by id this time.
        val finalImage = (ProfileViewerPolicy.restoreSuppressed(
            hiddenAgain,
            hiddenAgain.suppressed.single().facetId,
        ) as ProfileViewerPolicy.EditResult.Applied).image
        assertTrue(finalImage.suppressed.isEmpty())
    }

    @Test
    fun `hide and restore reject no-op targets`() {
        val base = image(facet("f1", "Rain World"))
        val hidden = (ProfileViewerPolicy.hideFacet(base, "f1") as
            ProfileViewerPolicy.EditResult.Applied).image
        assertTrue(ProfileViewerPolicy.hideFacet(hidden, "f1") is
            ProfileViewerPolicy.EditResult.Rejected)
        assertTrue(ProfileViewerPolicy.hideFacet(base, "missing") is
            ProfileViewerPolicy.EditResult.Rejected)
        assertTrue(ProfileViewerPolicy.restoreSuppressed(base, "Rain World") is
            ProfileViewerPolicy.EditResult.Rejected)
        assertTrue(ProfileViewerPolicy.restoreSuppressed(hidden, "  ") is
            ProfileViewerPolicy.EditResult.Rejected)
    }

    @Test
    fun `revision snapshots the image with a bounded reason and unique id`() {
        val first = image(facet("f1", "Rain World", eats = 3))
        val revision = ProfileViewerPolicy.revision(first, "user_renamed", 5_000)
        assertTrue(revision.id.startsWith("img_"))
        assertEquals(5_000, revision.at)
        assertEquals(1, revision.facetCount)
        assertEquals(first, revision.previous)
        assertEquals(
            revision,
            ProfileViewerPolicy.revision(first, "user_renamed", 5_000),
        )
        // Same millisecond and reason, different content -> different undo entry.
        val second = image(facet("f1", "Rain World", eats = 4))
        assertNotEquals(
            revision.id,
            ProfileViewerPolicy.revision(second, "user_renamed", 5_000).id,
        )
        val hostile = ProfileViewerPolicy.revision(first, "x".repeat(500), -10)
        assertEquals(0, hostile.at)
        assertTrue(hostile.reason.length <= 120)
    }

    @Test
    fun `edits refresh the summary and advance the generation`() {
        val base = UserImagePolicy.sanitize(
            UserImage(
                generation = 5,
                updatedAt = 100,
                facets = listOf(facet("f1", "Rain World"), facet("f2", "speedrun")),
            ),
        )
        val hidden = (ProfileViewerPolicy.hideFacet(base, "f1", nowMs = 2_000) as
            ProfileViewerPolicy.EditResult.Applied).image
        assertTrue("Rain World" !in hidden.summary)
        assertEquals(6, hidden.generation)
        assertEquals(2_000, hidden.updatedAt)
        assertEquals(UserImage.SUMMARY_HEURISTIC, hidden.summarySource)

        // A model-written summary is never overwritten by a user edit.
        val modelSummary = hidden.copy(
            summary = "model summary",
            summarySource = UserImage.SUMMARY_MODEL,
        )
        val renamed = (ProfileViewerPolicy.renameFacet(modelSummary, "f2", "Speedruns") as
            ProfileViewerPolicy.EditResult.Applied).image
        assertEquals("model summary", renamed.summary)
        assertEquals(UserImage.SUMMARY_MODEL, renamed.summarySource)
    }

    @Test
    fun `hostile data is repaired, not crashed`() {
        val hostile = UserImage(
            facets = listOf(
                facet("f1", "  ", eats = -5),
                facet("f1", "dup id", eats = 2),
                facet("", "no id", eats = 1),
                facet("f9", "#hashed", eats = 1),
            ),
            suppressed = listOf(
                SuppressedFacet(facetId = "", label = ""),
                SuppressedFacet(facetId = "s1", label = "Hidden"),
                SuppressedFacet(facetId = "s1", label = "Hidden"),
            ),
        )
        val renamed = ProfileViewerPolicy.renameFacet(hostile, "f1", "fixed label")
        assertTrue(renamed is ProfileViewerPolicy.EditResult.Applied)
        val updated = (renamed as ProfileViewerPolicy.EditResult.Applied).image
        assertTrue(updated.facets.all { it.label.isNotBlank() })
        assertTrue(updated.facets.all { it.eats >= 0 })
        assertEquals(updated.facets.map { it.id }.distinct().size, updated.facets.size)
        assertEquals(1, updated.suppressed.size)
    }

    @Test
    fun `signature labels and top signatures require two visible facets`() {
        val image = UserImage(
            facets = listOf(facet("f1", "Rain World"), facet("f2", "speedrun")),
            signatures = listOf(
                InterestSignature(facets = listOf("f1", "f2"), eats = 3, lastSeen = 1_000),
                InterestSignature(facets = listOf("f1", "gone"), eats = 9, lastSeen = 1_000),
            ),
        )
        assertEquals(
            listOf("Rain World + speedrun"),
            ProfileViewerPolicy.topSignatures(image).map { it.first },
        )
        assertEquals(
            listOf("Rain World + speedrun", "Rain World + gone")
                .take(1),
            ProfileViewerPolicy.topSignatures(image, max = 1).map { it.first },
        )
        assertEquals(
            "Rain World + speedrun",
            ProfileViewerPolicy.signatureLabel(image, image.signatures.first()),
        )
        assertTrue(ProfileViewerPolicy.topSignatures(UserImage()).isEmpty())
    }
}
