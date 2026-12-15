package com.example.feeder.ai

import com.example.feeder.storage.StorageFiles
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UserImagePolicyTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun observation(
        vararg labels: String,
        kind: String = FacetKind.TOPIC,
    ) = EatObservation(
        observations = labels.map { ProfileObservation(it, kind) },
        exemplar = "e1",
        timestamp = 1_000,
    )

    @Test
    fun `labels and ids are canonical and stable`() {
        assertEquals("rain world", UserImagePolicy.canonicalLabel("  Rain   World "))
        assertEquals("rain world", UserImagePolicy.canonicalLabel("#Rain World"))
        assertEquals(
            UserImagePolicy.facetId(FacetKind.SUBJECT, "Rain World"),
            UserImagePolicy.facetId(FacetKind.SUBJECT, "rain world"),
        )
        assertNotEquals(
            UserImagePolicy.facetId(FacetKind.SUBJECT, "Rain World"),
            UserImagePolicy.facetId(FacetKind.FORM, "Rain World"),
        )
        assertTrue(
            UserImagePolicy.facetId(FacetKind.SUBJECT, "Rain World")
                .matches(Regex("^f_[0-9a-f]{12}$")),
        )
    }

    @Test
    fun `applyEat creates then increments facets and signatures`() {
        val eat = EatObservation(
            observations = listOf(
                ProfileObservation("Rain World", FacetKind.SUBJECT),
                ProfileObservation("speedrun", FacetKind.TOPIC),
            ),
            exemplar = "e1",
            timestamp = 1_000,
            format = "lets_play",
            durationSec = 900,
            language = "en",
            platform = "YOUTUBE",
        )
        var image = UserImagePolicy.applyEat(UserImage(), eat, 1_000)

        assertEquals(2, image.facets.size)
        val rain = image.facets.first { it.label == "Rain World" }
        assertEquals(1, rain.eats)
        assertEquals(listOf("e1"), rain.exemplars)
        assertEquals(1, image.signatures.size)
        assertEquals(1, image.builtFrom.eats)
        assertEquals(1.0, image.formats["lets_play"]!!, 1e-9)
        assertEquals(900.0, image.length.averageSec, 1e-9)
        assertEquals(1.0, image.languages["en"]!!, 1e-9)
        assertEquals(1.0, image.platforms["YOUTUBE"]!!, 1e-9)
        assertTrue(image.summary.contains("Rain World"))

        image = UserImagePolicy.applyEat(image, eat.copy(exemplar = "e2"), 2_000)
        val updated = image.facets.first { it.label == "Rain World" }
        assertEquals(2, updated.eats)
        assertEquals(listOf("e2", "e1"), updated.exemplars)
        assertEquals(2, image.signatures.single().eats)
        assertEquals(2, image.builtFrom.eats)
    }

    @Test
    fun `one eat never increments the same facet twice`() {
        val image = UserImagePolicy.applyEat(
            UserImage(),
            EatObservation(
                observations = listOf(
                    ProfileObservation("Blender", FacetKind.TOPIC),
                    ProfileObservation("Blender", FacetKind.CREATOR),
                ),
                exemplar = "e",
                timestamp = 1_000,
            ),
            1_000,
        )
        assertEquals(1, image.facets.size)
        assertEquals(1, image.facets.single().eats)
    }

    @Test
    fun `aliases resolve to the same facet`() {
        val seeded = UserImage(
            facets = listOf(
                UserFacet(
                    id = "f1",
                    kind = FacetKind.SUBJECT,
                    label = "Rain World",
                    aliases = listOf("rainworld"),
                    eats = 1,
                    lastSeen = 1_000,
                ),
            ),
        )
        val image = UserImagePolicy.applyEat(
            seeded,
            EatObservation(listOf(ProfileObservation("rainworld")), exemplar = "e"),
            2_000,
        )
        assertEquals(1, image.facets.size)
        assertEquals(2, image.facets.single().eats)
        assertEquals("Rain World", image.facets.single().label)
    }

    @Test
    fun `suppression blocks learning until it expires or is removed`() {
        var image = UserImagePolicy.applyEat(
            UserImage(),
            observation("Rain World"),
            1_000,
        )
        image = UserImagePolicy.suppress(image, "Rain World", until = 5_000)
        assertTrue(image.facets.isEmpty())
        assertTrue(image.suppressed.isNotEmpty())

        image = UserImagePolicy.applyEat(image, observation("Rain World"), 2_000)
        assertTrue(image.facets.isEmpty())

        image = UserImagePolicy.applyEat(image, observation("Rain World"), 6_000)
        assertTrue(image.facets.any { it.label == "Rain World" })
        assertTrue(image.suppressed.isEmpty())
    }

    @Test
    fun `indefinite suppression only ends when the user removes it`() {
        var image = UserImagePolicy.suppress(UserImage(), "Rain World")
        image = UserImagePolicy.applyEat(image, observation("Rain World"), 999_999)
        assertTrue(image.facets.isEmpty())

        image = UserImagePolicy.unsuppress(image, "Rain World")
        image = UserImagePolicy.applyEat(image, observation("Rain World"), 1_000_000)
        assertTrue(image.facets.any { it.label == "Rain World" })
    }

    @Test
    fun `weights saturate and decay with age`() {
        val now = 2_000_000_000_000L
        val day = 24L * 60L * 60L * 1000L
        assertTrue(
            UserImagePolicy.weightOf(10, now, now) >
                UserImagePolicy.weightOf(1, now, now),
        )
        assertTrue(
            UserImagePolicy.weightOf(10, now - 365 * day, now) <
                UserImagePolicy.weightOf(10, now, now),
        )
        assertEquals(0.0, UserImagePolicy.weightOf(0, now, now), 0.0)
        assertEquals(1.0, UserImagePolicy.recency(0, now), 0.0)
        assertTrue(UserImagePolicy.confidenceOf(100) <= 1.0)
        assertTrue(
            UserImagePolicy.confidenceOf(100) > UserImagePolicy.confidenceOf(1),
        )
    }

    @Test
    fun `sanitize repairs hostile duplicate and cyclic data`() {
        val image = UserImage(
            generation = -2,
            builtFrom = ProfileCursor(-1, -1),
            summary = "s".repeat(5_000),
            summarySource = "bogus",
            facets = listOf(
                UserFacet(id = "dup", label = "One", eats = 5, lastSeen = 1_000),
                UserFacet(id = "dup", label = "Two", eats = 1, lastSeen = 1_000),
                UserFacet(id = "other", label = "one", eats = 10, lastSeen = 1_000),
                UserFacet(
                    id = "nan",
                    label = "NaN",
                    eats = -5,
                    weight = Double.NaN,
                    lastSeen = -1,
                    kind = "bogus",
                    aliases = List(50) { "" },
                ),
                UserFacet(id = "", label = "  ", eats = 1),
                UserFacet(id = "a", label = "A", parent = "b", eats = 1),
                UserFacet(id = "b", label = "B", parent = "a", eats = 1),
            ),
            signatures = listOf(
                InterestSignature(facets = listOf("dup")),
                InterestSignature(facets = listOf("dup", "other", "ghost")),
                InterestSignature(facets = listOf("other", "nan"), eats = 3, lastSeen = 1_000),
                InterestSignature(facets = listOf("nan", "other"), eats = 2, lastSeen = 2_000),
            ),
            formats = mapOf(
                "" to 1.0,
                "ok" to Double.NaN,
                "x" to Double.POSITIVE_INFINITY,
                "y" to -1.0,
                "z" to 2.0,
            ),
            length = LengthProfile(
                total = -1,
                averageSec = Double.NaN,
                buckets = mapOf("bogus" to 5, "long" to -2),
            ),
            suppressed = listOf(
                SuppressedFacet(label = ""),
                SuppressedFacet(label = "Rain", facetId = "x"),
                SuppressedFacet(label = "rain", facetId = "x"),
                SuppressedFacet(facetId = "y"),
            ),
            updatedAt = -1,
        )

        val clean = UserImagePolicy.sanitize(image)
        assertEquals(UserImagePolicy.FORMAT, clean.format)
        assertEquals(0L, clean.generation)
        assertEquals(0, clean.builtFrom.eats)
        assertEquals(0L, clean.updatedAt)
        assertEquals(UserImagePolicy.MAX_SUMMARY_CHARS, clean.summary.length)
        assertEquals(UserImage.SUMMARY_HEURISTIC, clean.summarySource)
        assertTrue(
            clean.facets.all {
                it.weight.isFinite() && it.weight in 0.0..1.0 &&
                    it.eats >= 0 && it.lastSeen >= 0
            },
        )
        assertEquals(clean.facets.size, clean.facets.map { it.id }.distinct().size)
        assertEquals(
            clean.facets.size,
            clean.facets.map { UserImagePolicy.canonicalLabel(it.label) }.distinct().size,
        )
        assertEquals("", clean.facets.first { it.id == "a" }.parent)
        assertEquals(1, clean.formats.size)
        assertEquals(1.0, clean.formats["z"]!!, 1e-9)
        assertEquals(0, clean.length.total)
        assertEquals(0.0, clean.length.averageSec, 0.0)
        assertTrue(clean.length.buckets.isEmpty())
        assertEquals(2, clean.suppressed.size)
        assertEquals(1, clean.signatures.size)
        assertEquals(listOf("nan", "other"), clean.signatures.single().facets)
        assertEquals(5, clean.signatures.single().eats)
        assertEquals(clean, UserImagePolicy.sanitize(clean))
    }

    @Test
    fun `sanitize caps domains facets and signatures`() {
        val topics = (0 until 300).map {
            UserFacet(id = "f$it", label = "Topic $it", eats = 1, lastSeen = 1_000)
        }
        val domains = (0 until 30).map {
            UserFacet(
                id = "d$it",
                kind = FacetKind.DOMAIN,
                label = "Domain $it",
                eats = 10,
                lastSeen = 1_000,
            )
        }
        val signatures = (0 until 200).map {
            InterestSignature(
                facets = listOf("f${it % 300}", "f${(it + 1) % 300}"),
                eats = 1,
                lastSeen = 1_000,
            )
        }
        val clean = UserImagePolicy.sanitize(
            UserImage(facets = topics + domains, signatures = signatures, updatedAt = 1_000),
        )
        assertEquals(UserImagePolicy.MAX_ACTIVE_FACETS, clean.facets.size)
        assertEquals(UserImagePolicy.MAX_DOMAINS, clean.facets.count { it.kind == FacetKind.DOMAIN })
        assertEquals(
            UserImagePolicy.MAX_ACTIVE_FACETS - UserImagePolicy.MAX_DOMAINS,
            clean.facets.count { it.kind != FacetKind.DOMAIN },
        )
        assertEquals(UserImagePolicy.MAX_SIGNATURES, clean.signatures.size)
    }

    @Test
    fun `hierarchy clears cycles and over-deep chains`() {
        val chain = ('a'..'f').mapIndexed { index, c ->
            UserFacet(
                id = c.toString(),
                label = c.uppercase(),
                parent = if (index + 1 < 6) ('a' + index + 1).toString() else "",
                eats = 1,
                lastSeen = 1_000,
            )
        }
        val clean = UserImagePolicy.sanitize(UserImage(facets = chain, updatedAt = 1_000))
        assertEquals("", clean.facets.first { it.id == "a" }.parent)
        assertEquals("c", clean.facets.first { it.id == "b" }.parent)

        val missing = UserImagePolicy.sanitize(
            UserImage(
                facets = listOf(
                    UserFacet(id = "x", label = "X", parent = "nope", eats = 1, lastSeen = 1_000),
                ),
                updatedAt = 1_000,
            ),
        )
        assertEquals("", missing.facets.single().parent)
    }

    @Test
    fun `distributions and length stay bounded and normalized`() {
        var distribution = emptyMap<String, Double>()
        distribution = UserImagePolicy.bumpDistribution(distribution, "tutorial")
        assertEquals(1.0, distribution["tutorial"]!!, 1e-9)

        distribution = UserImagePolicy.bumpDistribution(distribution, "tutorial", alpha = 1.0)
        assertEquals(1.0, distribution["tutorial"]!!, 1e-9)

        distribution = UserImagePolicy.bumpDistribution(distribution, "review", alpha = 0.5)
        assertEquals(0.5, distribution["tutorial"]!!, 1e-9)
        assertEquals(0.5, distribution["review"]!!, 1e-9)
        assertEquals(distribution, UserImagePolicy.bumpDistribution(distribution, ""))

        repeat(100) { distribution = UserImagePolicy.bumpDistribution(distribution, "k$it", 0.5) }
        assertTrue(distribution.size <= UserImagePolicy.MAX_DISTRIBUTION_KEYS)
        assertEquals(1.0, distribution.values.sum(), 1e-6)

        assertEquals("", UserImagePolicy.lengthBucket(0))
        assertEquals(LengthBuckets.BITE, UserImagePolicy.lengthBucket(59))
        assertEquals(LengthBuckets.SMALL, UserImagePolicy.lengthBucket(60))
        assertEquals(LengthBuckets.MEDIUM, UserImagePolicy.lengthBucket(5 * 60))
        assertEquals(LengthBuckets.LONG, UserImagePolicy.lengthBucket(20 * 60))
        assertEquals(LengthBuckets.FEAST, UserImagePolicy.lengthBucket(60 * 60))

        var length = LengthProfile()
        length = UserImagePolicy.applyLength(length, 120)
        assertEquals(1, length.total)
        assertEquals(120.0, length.averageSec, 1e-9)
        length = UserImagePolicy.applyLength(length, 240)
        assertEquals(2, length.total)
        assertEquals(180.0, length.averageSec, 1e-9)
        assertEquals(2, length.buckets.values.sum())
        assertEquals(length, UserImagePolicy.applyLength(length, 0))
        assertEquals(length, UserImagePolicy.applyLength(length, -5))
    }

    @Test
    fun `summary is useful and bounded`() {
        assertTrue(
            UserImagePolicy.summarize(UserImage()).startsWith("No taste profile"),
        )
        val image = UserImagePolicy.applyEat(
            UserImage(),
            EatObservation(
                observations = listOf(
                    ProfileObservation("Rain World", FacetKind.SUBJECT),
                    ProfileObservation("speedrun", FacetKind.TOPIC),
                ),
                exemplar = "e",
                timestamp = 1_000,
                format = "lets_play",
                durationSec = 900,
            ),
            1_000,
        )
        val summary = UserImagePolicy.summarize(image)
        assertTrue(summary.contains("Rain World"))
        assertTrue(summary.length <= UserImagePolicy.MAX_SUMMARY_CHARS)
    }

    @Test
    fun `user image round-trips through json`() {
        val image = UserImagePolicy.applyEat(
            UserImage(),
            EatObservation(
                observations = listOf(
                    ProfileObservation("Rain World", FacetKind.SUBJECT),
                    ProfileObservation("speedrun", FacetKind.TOPIC),
                ),
                exemplar = "e",
                timestamp = 1_000,
                format = "lets_play",
                durationSec = 900,
                language = "en",
                platform = "YOUTUBE",
            ),
            1_000,
        )
        val decoded = json.decodeFromString<UserImage>(json.encodeToString(image))
        assertEquals(image, decoded)
        assertTrue(StorageFiles.USER_IMAGE in StorageFiles.all)
        assertTrue(StorageFiles.AI_REVISIONS in StorageFiles.all)
        assertTrue(StorageFiles.isDataFile(StorageFiles.USER_IMAGE))
        assertTrue(StorageFiles.isDataFile(StorageFiles.AI_REVISIONS))
    }
}
