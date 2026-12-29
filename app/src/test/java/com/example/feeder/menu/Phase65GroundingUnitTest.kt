package com.example.feeder.menu

import com.example.feeder.graph.EntityKinds
import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase65GroundingUnitTest {

    private fun event(
        title: String,
        description: String = "",
        tags: List<String> = emptyList(),
        categories: List<String> = emptyList(),
        chapters: List<String> = emptyList(),
        transcript: String = "",
        platform: String = "YOUTUBE",
        context: String = "",
        url: String = "https://www.youtube.com/watch?v=test65",
    ) = StoredEatEvent(
        videoId = "test65",
        platform = platform,
        pageUrl = url,
        title = title,
        creator = "Creator",
        timestamp = 1_790_000_000_000L,
        foodEmoji = "🍕",
        evidence = EatEvidence(
            description = description,
            tags = tags,
            categories = categories,
            chapters = chapters,
            transcriptSnippet = transcript,
            platformContext = context,
            language = "en",
            enrichmentSource = "resolver-metadata",
        ),
    )

    @Test
    fun `yake eat extraction filters hashtag spam slang clickbait and meta subreddits`() {
        val extractor = YakeKeyphraseExtractor(YakeKeyphraseConfig(topN = 20))
        val tiktok = extractor.extractFromEat(
            event(
                title = "POV: you finally beat the boss \uD83D\uDC80 #gaming #fyp #foryou",
                description = "wait for it... no cap #gaming #fyp #foryou #bossfight",
                tags = listOf("gaming", "fyp", "foryou", "bossfight"),
                platform = "TIKTOK",
            ),
        )
        assertTrue(
            "spam/slang phrases leaked: $tiktok",
            tiktok.none { kp ->
                kp.normalizedPhrase.split(' ').any {
                    it in setOf("fyp", "foryou", "pov", "gaming", "shorts", "slay", "fr")
                }
            },
        )
        val til = extractor.extractFromEat(
            event(
                title = "TIL that a group of flamingos is called a flamboyance",
                context = "r/todayilearned",
                platform = "REDDIT",
                url = "https://www.reddit.com/r/todayilearned/comments/x/til/",
            ),
        )
        assertFalse("meta subreddit leaked: $til", til.any { it.normalizedPhrase.contains("todayilearned") })
        assertFalse("TIL leaked: $til", til.any { it.normalizedPhrase == "til" })

        val clickbait = extractor.extractFromEat(
            event(
                title = "THIS CHANGES EVERYTHING (Not Clickbait) #tech #ai #crypto #giveaway",
                description = "Check pinned comment for free crypto giveaway #ad",
                tags = listOf("tech", "ai", "crypto", "giveaway", "ad"),
            ),
        )
        assertFalse(
            "clickbait phrase leaked: $clickbait",
            clickbait.any { it.normalizedPhrase.contains("changes everything") },
        )
    }

    @Test
    fun `yake eat extraction includes chapters and transcript ahead of raw tags`() {
        val extractor = YakeKeyphraseExtractor(YakeKeyphraseConfig(topN = 20))
        val keyphrases = extractor.extractFromEat(
            event(
                title = "Episode 42",
                description = "",
                tags = listOf("fyp", "viral", "shorts"),
                chapters = listOf("Intro", "Rust Ownership", "Borrow Checker"),
                transcript = "Welcome back to the channel! Today we examine lifetimes and borrowing.",
            ),
        )
        val phrases = keyphrases.map { it.normalizedPhrase }
        assertTrue("expected chapter keyphrase, got $phrases", phrases.any { it.contains("rust ownership") || it.contains("borrow checker") })
        assertTrue("expected transcript keyphrase, got $phrases", phrases.any { it.contains("lifetime") || it.contains("borrow") })
        assertTrue(phrases.none { it.contains("fyp") || it.contains("viral") || it.contains("shorts") })
    }

    private fun cluster(
        topic: String,
        support: Int = 1,
        residual: Boolean = false,
        titleSpecific: Boolean = false,
        domainConflict: Boolean = false,
        signals: List<String> = emptyList(),
    ) = TopicClusterResult(
        topic = topic,
        normalizedTopic = topic.lowercase(),
        category = "Gaming",
        subcategory = null,
        support = support,
        weight = 0.7,
        matchedEntityIds = if (residual) emptyList() else listOf(1L),
        aliases = emptyList(),
        sourceEatIds = listOf("e1"),
        provenance = if (residual) TopicClusterProvenance.YAKE_TFIDF else TopicClusterProvenance.GRAPH_ENTITY,
        protectedMatch = false,
        evidenceSignals = signals,
        entityKinds = if (residual) emptyList() else listOf(EntityKinds.GAME),
        specificMultiWordTitle = titleSpecific,
        domainConflict = domainConflict,
    )

    @Test
    fun `grounding policy exposes exact kept and skipped reasons`() {
        assertEquals(
            ThemeGroundingPolicy.SKIPPED_SINGLE_EAT_RESIDUAL,
            ThemeGroundingPolicy.evaluate(cluster("Sourdough Bread", residual = true, signals = listOf("title"))).reason,
        )
        assertEquals(
            ThemeGroundingPolicy.SKIPPED_GENERIC_PHRASE,
            ThemeGroundingPolicy.evaluate(cluster("Elevator", residual = true, signals = listOf("title"))).reason,
        )
        assertEquals(
            ThemeGroundingPolicy.MULTI_EAT,
            ThemeGroundingPolicy.evaluate(cluster("Risk of Rain", support = 2, residual = true)).reason,
        )
        assertEquals(
            ThemeGroundingPolicy.MULTI_FIELD_CORROBORATED,
            ThemeGroundingPolicy.evaluate(cluster("Queen", signals = listOf("title", "creator"))).reason,
        )
        assertEquals(
            ThemeGroundingPolicy.SPECIFIC_MULTIWORD_TITLE,
            ThemeGroundingPolicy.evaluate(
                cluster("Elden Ring", titleSpecific = true, signals = listOf("title")),
            ).reason,
        )
        assertEquals(
            ThemeGroundingPolicy.SKIPPED_DESCRIPTION_ONLY,
            ThemeGroundingPolicy.evaluate(cluster("Systems Programming Language", signals = listOf("description"))).reason,
        )
        assertEquals(
            ThemeGroundingPolicy.SKIPPED_TAG_ONLY,
            ThemeGroundingPolicy.evaluate(cluster("post-rock", signals = listOf("tags"))).reason,
        )
        assertEquals(
            ThemeGroundingPolicy.SKIPPED_GENERIC_PHRASE,
            ThemeGroundingPolicy.evaluate(cluster("This Changes Everything", signals = listOf("title"))).reason,
        )
        assertEquals(
            ThemeGroundingPolicy.SKIPPED_UNCORROBORATED_SINGLE_TOKEN,
            ThemeGroundingPolicy.evaluate(cluster("Legend", signals = listOf("title"))).reason,
        )
        assertTrue(ThemeGroundingPolicy.isKeptReason(ThemeGroundingPolicy.MULTI_EAT))
        assertTrue(ThemeGroundingPolicy.isSkipReason(ThemeGroundingPolicy.SKIPPED_TAG_ONLY))
    }
}
