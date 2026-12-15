package com.example.feeder.ai

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RevisionLogPolicyTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun revision(
        id: String,
        at: Long,
        reason: String = "",
    ) = ProfileRevision(
        id = id,
        at = at,
        reason = reason,
        facetCount = 1,
        previous = UserImage(generation = at),
    )

    @Test
    fun `append is newest first deduplicated and capped`() {
        var items = emptyList<ProfileRevision>()
        for (index in 1..12) {
            items = RevisionLogPolicy.append(items, revision("r$index", index.toLong()))
        }
        assertEquals(RevisionLogPolicy.MAX_ENTRIES, items.size)
        assertEquals("r12", items.first().id)
        assertEquals("r3", items.last().id)

        val replaced = RevisionLogPolicy.append(items, revision("r12", 99, "new"))
        assertEquals(RevisionLogPolicy.MAX_ENTRIES, replaced.size)
        assertEquals(1, replaced.count { it.id == "r12" })
        assertEquals("new", replaced.first { it.id == "r12" }.reason)
    }

    @Test
    fun `append handles zero negative and blank revisions`() {
        assertTrue(
            RevisionLogPolicy.append(
                listOf(revision("a", 1)),
                revision("b", 2),
                maxEntries = 0,
            ).isEmpty(),
        )
        assertTrue(
            RevisionLogPolicy.append(
                listOf(revision("a", 1)),
                revision("b", 2),
                maxEntries = -3,
            ).isEmpty(),
        )
        assertEquals(
            listOf(revision("a", 1)),
            RevisionLogPolicy.append(listOf(revision("a", 1)), revision("", 5)),
        )
    }

    @Test
    fun `undo returns the newest entry and the rest`() {
        val items = listOf(revision("a", 1), revision("c", 3), revision("b", 2))
        val (newest, rest) = RevisionLogPolicy.undo(items)!!
        assertEquals("c", newest.id)
        assertEquals(listOf("a", "b"), rest.map { it.id })
        assertNull(RevisionLogPolicy.undo(emptyList()))
    }

    @Test
    fun `sanitize rejects blank ids and bounds fields`() {
        assertNull(RevisionLogPolicy.sanitize(ProfileRevision(id = " \u0000 ")))
        val clean = RevisionLogPolicy.sanitize(
            ProfileRevision(
                id = " r ",
                at = -5,
                reason = "x".repeat(1_000),
                facetCount = -1,
                previous = UserImage(
                    generation = -2,
                    summary = "s".repeat(5_000),
                    facets = (0 until 300).map {
                        UserFacet(id = "f$it", label = "T$it", eats = 1, lastSeen = 1_000)
                    },
                ),
            ),
        )
        assertEquals("r", clean?.id)
        assertEquals(0L, clean?.at)
        assertEquals(120, clean?.reason?.length)
        assertEquals(0, clean?.facetCount)
        assertEquals(0L, clean?.previous?.generation)
        assertEquals(UserImagePolicy.MAX_ACTIVE_FACETS, clean?.previous?.facets?.size)
        assertEquals(UserImagePolicy.MAX_SUMMARY_CHARS, clean?.previous?.summary?.length)
    }

    @Test
    fun `revision document round-trips through json`() {
        val document = StoredProfileRevisions(
            items = listOf(revision("a", 1), revision("b", 2)),
        )
        assertEquals(
            document,
            json.decodeFromString<StoredProfileRevisions>(json.encodeToString(document)),
        )
    }
}
