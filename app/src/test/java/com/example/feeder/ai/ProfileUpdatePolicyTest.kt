package com.example.feeder.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileUpdatePolicyTest {

    private val now = 10_000_000L

    private fun imageWithEats(vararg labels: String): UserImage {
        var image = UserImage()
        labels.forEachIndexed { index, label ->
            image = UserImagePolicy.applyEat(
                image,
                EatObservation(
                    observations = listOf(ProfileObservation(label)),
                    exemplar = "eat-$index",
                    timestamp = 1_000L + index,
                ),
                1_000L + index,
            )
        }
        return UserImagePolicy.sanitize(image)
    }

    private fun update(
        image: UserImage,
        summary: String = "",
        facets: List<ProfileFacetSuggestion> = emptyList(),
        merges: List<FacetMergeSuggestion> = emptyList(),
        generation: Long = image.generation,
    ) = ProfileUpdateOutput(
        baseGeneration = generation,
        summary = summary,
        facets = facets,
        merges = merges,
    )

    @Test
    fun addsFacetWithBoundedModelWeightAndBumpsGeneration() {
        val image = imageWithEats("rain world")
        val result = ProfileUpdatePolicy.apply(
            image,
            update(
                image,
                facets = listOf(
                    ProfileFacetSuggestion(
                        label = "speedrun",
                        kind = FacetKind.MODIFIER,
                        confidence = 0.8,
                    ),
                ),
            ),
            now,
        )
        assertTrue(result.changed)
        assertEquals(image.generation + 1, result.image.generation)
        val added = result.image.facets.first { it.label == "speedrun" }
        assertTrue(added.modelWeight > 0.0)
        assertTrue(added.modelWeight <= UserImagePolicy.MAX_MODEL_WEIGHT)
        assertTrue(added.weight > 0.0)
        assertEquals(FacetKind.MODIFIER, added.kind)
        assertEquals(listOf("model"), added.exemplars)
    }

    @Test
    fun refinesExistingFacetThroughAliasAndParent() {
        val image = imageWithEats("rain world")
        val parentResult = ProfileUpdatePolicy.apply(
            image,
            update(
                image,
                facets = listOf(
                    ProfileFacetSuggestion(label = "gaming", kind = FacetKind.DOMAIN),
                ),
            ),
            now,
        )
        val parent = parentResult.image.facets.first { it.label == "gaming" }
        val result = ProfileUpdatePolicy.apply(
            parentResult.image,
            update(
                parentResult.image,
                facets = listOf(
                    ProfileFacetSuggestion(
                        label = "Rain World",
                        kind = FacetKind.SUBJECT,
                        parentLabel = "gaming",
                        confidence = 0.9,
                        aliases = listOf("rainworld"),
                    ),
                ),
            ),
            now,
        )
        val facet = result.image.facets.first {
            UserImagePolicy.canonicalLabel(it.label) == "rain world"
        }
        assertEquals(parent.id, facet.parent)
        assertEquals(1, result.image.facets.count {
            UserImagePolicy.canonicalLabel(it.label) == "rain world"
        })
        assertTrue(facet.aliases.any { it.equals("rainworld", true) })
    }

    @Test
    fun mergeFoldsEvidenceAndRepointsSignature() {
        var image = UserImagePolicy.applyEat(
            UserImage(),
            EatObservation(
                observations = listOf(
                    ProfileObservation("rain world"),
                    ProfileObservation("speedrun"),
                ),
                exemplar = "eat-1",
                timestamp = 1_000,
            ),
            1_000,
        )
        image = UserImagePolicy.sanitize(image)
        assertTrue(image.signatures.any { it.facets.size == 2 })
        val source = image.facets.first { it.label == "speedrun" }
        val target = image.facets.first { it.label == "rain world" }
        val result = ProfileUpdatePolicy.apply(
            image,
            update(
                image,
                merges = listOf(FacetMergeSuggestion(from = "speedrun", into = "rain world")),
            ),
            now,
        )
        assertTrue(result.image.facets.none { it.id == source.id })
        val merged = result.image.facets.first { it.id == target.id }
        assertEquals(target.eats + source.eats, merged.eats)
        assertTrue(merged.aliases.any { it.equals("speedrun", true) })
        assertTrue(result.image.signatures.all { source.id !in it.facets })
    }

    @Test
    fun mergeIntoUnknownTargetRenamesInPlace() {
        val image = imageWithEats("rain world")
        val before = image.facets.first { it.label == "rain world" }
        val result = ProfileUpdatePolicy.apply(
            image,
            update(
                image,
                merges = listOf(
                    FacetMergeSuggestion(from = "rain world", into = "rain world mods"),
                ),
            ),
            now,
        )
        val after = result.image.facets.first { it.id == before.id }
        assertEquals("rain world mods", after.label)
        assertEquals(before.eats, after.eats)
        assertTrue(after.aliases.any { it.equals("rain world", true) })
    }

    @Test
    fun neverResurrectsSuppressedTopic() {
        val image = UserImagePolicy.suppress(
            imageWithEats("rain world"),
            "rain world",
            ProfileViewerPolicy.REASON_HIDDEN,
        )
        val result = ProfileUpdatePolicy.apply(
            image,
            update(
                image,
                facets = listOf(ProfileFacetSuggestion(label = "rain world", kind = FacetKind.SUBJECT, confidence = 1.0)),
                merges = listOf(FacetMergeSuggestion(from = "rain world", into = "gaming")),
            ),
            now,
        )
        assertEquals(image.facets.size, result.image.facets.size)
        assertFalse(result.changed)
        assertTrue(result.skipped.any { it.contains("hidden") })
    }

    @Test
    fun staleGenerationRejectsEverything() {
        val image = imageWithEats("rain world")
        val result = ProfileUpdatePolicy.apply(
            image,
            update(
                image,
                facets = listOf(ProfileFacetSuggestion(label = "speedrun", kind = FacetKind.MODIFIER, confidence = 0.9)),
                generation = image.generation + 5,
            ),
            now,
        )
        assertTrue(result.stale)
        assertFalse(result.changed)
        assertEquals(image, result.image)
    }

    @Test
    fun lowConfidenceAndBlankFacetsAreSkipped() {
        val image = imageWithEats("rain world")
        val result = ProfileUpdatePolicy.apply(
            image,
            update(
                image,
                facets = listOf(
                    ProfileFacetSuggestion(label = "   ", kind = FacetKind.TOPIC, confidence = 1.0),
                    ProfileFacetSuggestion(label = "maybe", kind = FacetKind.TOPIC, confidence = 0.01),
                ),
            ),
            now,
        )
        assertFalse(result.changed)
        assertEquals(2, result.skipped.size)
    }

    @Test
    fun summaryBecomesModelOwnedAndBounded() {
        val image = imageWithEats("rain world")
        val summary = "x".repeat(UserImagePolicy.MAX_SUMMARY_CHARS + 100)
        val result = ProfileUpdatePolicy.apply(image, update(image, summary = summary), now)
        assertTrue(result.changed)
        assertEquals(UserImage.SUMMARY_MODEL, result.image.summarySource)
        assertEquals(UserImagePolicy.MAX_SUMMARY_CHARS, result.image.summary.length)
    }

    @Test
    fun hostileValuesAreSanitized() {
        val image = imageWithEats("rain world")
        val result = ProfileUpdatePolicy.apply(
            image,
            update(
                image,
                facets = listOf(
                    ProfileFacetSuggestion(
                        label = "\u0000Rain\u0007 World\n\n",
                        kind = "not-a-kind",
                        confidence = Double.NaN,
                        parentLabel = "missing parent",
                    ),
                ),
            ),
            now,
        )
        // NaN confidence is treated as zero and skipped.
        assertFalse(result.changed)
        assertEquals(image.generation, result.image.generation)
    }

    @Test
    fun noChangesKeepsTheGeneration() {
        val image = imageWithEats("rain world")
        val result = ProfileUpdatePolicy.apply(image, update(image), now)
        assertFalse(result.changed)
        assertEquals(image.generation, result.image.generation)
        assertEquals(image, result.image)
    }

    @Test
    fun modelFacetCannotOutrankEatenFacet() {
        val image = imageWithEats("rain world", "rain world", "rain world")
        val result = ProfileUpdatePolicy.apply(
            image,
            update(
                image,
                facets = listOf(
                    ProfileFacetSuggestion(label = "obscure", kind = FacetKind.TOPIC, confidence = 1.0),
                ),
            ),
            now,
        )
        val eaten = result.image.facets.first { it.label == "rain world" }
        val modelOnly = result.image.facets.first { it.label == "obscure" }
        assertTrue(eaten.weight > modelOnly.weight)
    }

    @Test
    fun selfMergeIsSkipped() {
        val image = imageWithEats("rain world")
        val result = ProfileUpdatePolicy.apply(
            image,
            update(
                image,
                merges = listOf(
                    FacetMergeSuggestion(from = "rain world", into = "Rain World"),
                ),
            ),
            now,
        )
        assertFalse(result.changed)
    }
}
