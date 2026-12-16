package com.example.feeder.ai

import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.EvidencePolicy
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredUserProfile

/**
 * One scripted scenario: explicit eats in, a fake model's raw JSON out, and the
 * invariants the real validator/prompt builder must satisfy (2.9c).
 *
 * [profileTemplate] and [menuTemplate] may contain `__GENERATION__`, replaced
 * with the generation of the image built from [eats] - so fixtures do not
 * hardcode a number that changes when the scenario grows.
 */
data class EvalFixture(
    val name: String,
    val eats: List<StoredEatEvent>,
    val enrichment: Map<String, StoredEnrichmentEntry> = emptyMap(),
    val profileTemplate: String,
    val menuTemplate: String,
    val menu: StoredUserProfile = StoredUserProfile(),
    val expectedFacets: List<String> = emptyList(),
    val expectedMenuTopics: List<String> = emptyList(),
)

/** What one fixture produced, including why it failed (never an exception). */
data class EvalOutcome(
    val name: String,
    val passed: Boolean,
    val failures: List<String>,
    val profileUpdate: ProfileUpdateOutput? = null,
    val menuProposal: MenuProposalOutput? = null,
    val promptChars: Int = 0,
)

/**
 * Fake-model evaluation harness (2.9c).
 *
 * Runs the REAL pipeline pieces - heuristic image building, prompt projection
 * and budgeting, scripted generation, strict output validation - and checks the
 * result against fixture expectations. It is the regression net for prompt and
 * schema changes before any model is downloaded.
 */
class EvalHarness(private val fake: FakeAiRuntime = FakeAiRuntime()) {

    suspend fun run(fixtures: List<EvalFixture>): List<EvalOutcome> =
        fixtures.map { runOne(it) }

    private suspend fun runOne(fixture: EvalFixture): EvalOutcome {
        val failures = mutableListOf<String>()

        // 1. Build the real bounded image from explicit eats only.
        var image = UserImage()
        val heuristic = HeuristicProfileEngine()
        for (event in fixture.eats.sortedBy { it.timestamp }) {
            val evidence = EatEnrichmentPolicy.overlay(event, fixture.enrichment)
            image = UserImagePolicy.applyEat(
                image,
                heuristic.observe(event, evidence),
                event.timestamp.coerceAtLeast(0),
            )
        }
        image = UserImagePolicy.sanitize(image)

        // 2. Profile-update contract.
        val profileView = PromptViewBuilder.build(
            AiTask.ProfileUpdate,
            PromptContext(
                image = image,
                evidence = fixture.eats.map {
                    PromptEvidence.from(
                        it,
                        EatEnrichmentPolicy.overlay(it, fixture.enrichment),
                    )
                },
            ),
        )
        if (profileView.text.length > PromptRegistry.budgetChars(AiTask.ProfileUpdate)) {
            failures += "profile prompt exceeds budget"
        }
        if (!profileView.text.startsWith("PROFILE SUMMARY")) {
            failures += "profile prompt does not start with the summary"
        }

        fake.enqueue(
            AiTask.ProfileUpdate,
            render(fixture.profileTemplate, image.generation),
        )
        val profileResponse = fake.generate(request(profileView))
        val profileUpdate = when (
            val result = ModelOutputValidator.validate(
                AiTask.ProfileUpdate,
                profileResponse.text,
                expectedGeneration = image.generation,
            )
        ) {
            is ValidationResult.Accepted -> result.output as? ProfileUpdateOutput
            is ValidationResult.Rejected -> {
                failures += "profile rejected: ${result.reason}"
                null
            }
        }
        if (profileUpdate != null) {
            for (expected in fixture.expectedFacets) {
                if (profileUpdate.facets.none { it.label.equals(expected, ignoreCase = true) }) {
                    failures += "missing facet: $expected"
                }
            }
        }

        // 3. Menu-proposal contract.
        val menuView = PromptViewBuilder.build(
            AiTask.MenuProposal,
            PromptContext(image = image, menu = fixture.menu),
        )
        if (menuView.text.length > PromptRegistry.budgetChars(AiTask.MenuProposal)) {
            failures += "menu prompt exceeds budget"
        }
        fake.enqueue(
            AiTask.MenuProposal,
            render(fixture.menuTemplate, image.generation),
        )
        val menuResponse = fake.generate(request(menuView))
        val menuProposal = when (
            val result = ModelOutputValidator.validate(
                AiTask.MenuProposal,
                menuResponse.text,
                expectedGeneration = image.generation,
            )
        ) {
            is ValidationResult.Accepted -> result.output as? MenuProposalOutput
            is ValidationResult.Rejected -> {
                failures += "menu rejected: ${result.reason}"
                null
            }
        }
        if (menuProposal != null) {
            val addedTopics = menuProposal.operations
                .filterIsInstance<MenuOperation.Add>()
                .map { UserImagePolicy.canonicalLabel(it.topic) }
            for (expected in fixture.expectedMenuTopics) {
                if (UserImagePolicy.canonicalLabel(expected) !in addedTopics) {
                    failures += "missing menu topic: $expected"
                }
            }
        }

        return EvalOutcome(
            name = fixture.name,
            passed = failures.isEmpty(),
            failures = failures,
            profileUpdate = profileUpdate,
            menuProposal = menuProposal,
            promptChars = profileView.text.length + menuView.text.length,
        )
    }

    private fun request(view: PromptView): AiRequest = AiRequest(
        task = view.task,
        promptId = view.promptId,
        system = PromptRegistry.system(view.task),
        user = view.text,
    )

    private fun render(template: String, generation: Long): String =
        template.replace("__GENERATION__", generation.toString())

    companion object {
        private fun eat(
            title: String,
            creator: String,
            timestamp: Long,
            tags: List<String> = emptyList(),
            durationSec: Int = 0,
        ) = StoredEatEvent(
            videoId = title.hashCode().toString(),
            platform = "YOUTUBE",
            pageUrl = "https://example.com/video/$timestamp",
            title = title,
            creator = creator,
            timestamp = timestamp,
            foodEmoji = "🍕",
            evidence = EatEvidence(
                tags = tags,
                durationSec = durationSec,
                platformId = timestamp.toString(),
                enrichmentSource = EvidencePolicy.SOURCE_RESOLVER_METADATA,
            ),
        )

        /** Two representative scenarios: niche gaming and documentary/music. */
        fun defaultFixtures(): List<EvalFixture> = listOf(
            EvalFixture(
                name = "rain world speedruns",
                eats = listOf(
                    eat("Rain World speedrun part 12", "Some Creator", 1_000, listOf("platformer")),
                    eat("Rain World modded run", "Other Creator", 2_000, listOf("modded")),
                    eat("Binding of Isaac run", "Isaac Fan", 3_000),
                ),
                profileTemplate = """
                    {"task":"profile_update","baseGeneration":__GENERATION__,
                     "summary":"Likes precise indie games and roguelike runs.",
                     "facets":[{"label":"rain world","kind":"subject","confidence":0.9},
                               {"label":"speedrun","kind":"modifier","confidence":0.7},
                               {"label":"binding of isaac","kind":"subject","confidence":0.7}],
                     "merges":[{"from":"binding isaac","into":"binding of isaac"}]}
                """.trimIndent(),
                menuTemplate = """
                    {"task":"menu_proposal","baseGeneration":__GENERATION__,
                     "operations":[{"op":"add","topic":"rain world","category":"Gaming",
                                    "portion":4,"weight":0.7,"reason":"repeated eats"},
                                   {"op":"add","topic":"binding of isaac","category":"Gaming",
                                    "portion":4,"weight":0.5,"reason":"repeated eats"}]}
                """.trimIndent(),
                expectedFacets = listOf("rain world", "speedrun", "binding of isaac"),
                expectedMenuTopics = listOf("rain world", "binding of isaac"),
            ),
            EvalFixture(
                name = "documentary and music",
                eats = listOf(
                    eat(
                        "Documentary about Bangladesh",
                        "Doc Channel",
                        1_000,
                        listOf("documentary"),
                        durationSec = 3_600,
                    ),
                    eat(
                        "Underground cloud rap mixtape",
                        "Rapper",
                        2_000,
                        listOf("cloud rap"),
                        durationSec = 1_800,
                    ),
                ),
                profileTemplate = """
                    {"task":"profile_update","baseGeneration":__GENERATION__,
                     "summary":"Enjoys long documentaries and underground music.",
                     "facets":[{"label":"bangladesh","kind":"subject","confidence":0.8},
                               {"label":"cloud rap","kind":"subject","confidence":0.8},
                               {"label":"documentary","kind":"form","confidence":0.7}],
                     "merges":[]}
                """.trimIndent(),
                menuTemplate = """
                    {"task":"menu_proposal","baseGeneration":__GENERATION__,
                     "operations":[{"op":"add","topic":"bangladesh documentaries",
                                    "category":"Documentaries","portion":5,"weight":0.6,
                                    "reason":"documentary eat"},
                                   {"op":"add","topic":"cloud rap","category":"Music",
                                    "portion":3,"weight":0.6,"reason":"music eat"}]}
                """.trimIndent(),
                expectedFacets = listOf("bangladesh", "cloud rap"),
                expectedMenuTopics = listOf("bangladesh documentaries", "cloud rap"),
            ),
        )
    }
}

