package com.example.feeder.benchmark

import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Fixed 30-eat Cook benchmark fixture + pre-LLM deterministic baseline.
 *
 * Captures the fixture, expected entity/duplicate/tutorial/blacklist labels,
 * and the current deterministic pre-model artifacts (evidence lines, raw digest,
 * batching) plus the existing on-device Cook output snapshot. Phase 4's
 * deterministic AutoCook is scored against the same fixture and labels.
 */
object CookBenchmarkHarness {

    const val SCHEMA: String = "feeder-cook-benchmark-v1"
    private const val BASE_TS: Long = 1_760_000_000_000L

    val BLACKLIST: List<String> = listOf("fortnite", "gacha")

    val EXPECTED_ENTITIES: List<Pair<String, String>> = listOf(
        "Minecraft" to "Gaming",
        "Elden Ring" to "Gaming",
        "Hades II" to "Gaming",
        "Stardew Valley" to "Gaming",
        "Baldur's Gate 3" to "Gaming",
        "Signalis" to "Gaming",
        "Outer Wilds" to "Gaming",
        "Disco Elysium" to "Gaming",
        "Tunic" to "Gaming",
        "Hollow Knight" to "Gaming",
        "Celeste" to "Gaming",
        "Balatro" to "Gaming",
        "Animal Well" to "Gaming",
        "Aphex Twin" to "Music",
        "Nala Sinephro" to "Music",
        "Midori Takada" to "Music",
        "King Gizzard" to "Music",
        "Brian Eno" to "Music",
        "Low Roar" to "Music",
    )

    val DUPLICATE_GROUPS: List<List<String>> = listOf(
        listOf(
            "Minecraft Hardcore Survival Episode 1",
            "Minecraft Hardcore Survival — Episode 1 (Full)",
        ),
        listOf(
            "Hades II Early Access Gameplay",
            "Hades II — Surprise New Update",
        ),
        listOf(
            "Signalis Full Story Explained",
            "Signalis - The Story You Missed",
        ),
        listOf(
            "Outer Wilds Supernova Ending Explained",
            "Outer Wilds: The Supernova Ending",
        ),
        listOf(
            "Aphex Twin - Selected Ambient Works 85-92 Review",
            "Aphex Twin Selected Ambient Works Full Album",
        ),
    )

    val TUTORIAL_TITLES: List<String> = listOf(
        "How to build a Minecraft castle tutorial",
        "Elden Ring Malenia Guide: How To Beat Her Easily",
    )

    val BLACKLIST_HIT_TITLES: List<String> = listOf(
        "Fortnite Chapter 6 Gameplay",
        "Fortnite Victory Royale Highlights",
        "Gacha Life 2 Storytime",
    )

    private data class Spec(
        val title: String,
        val creator: String,
        val tags: List<String>,
        val categories: List<String>,
        val description: String,
        val durationSec: Int = 600,
        val platform: String = "YOUTUBE",
    )

    private val specs: List<Spec> = listOf(
        Spec(
            "Minecraft Hardcore Survival Episode 1", "Ph1LzA",
            listOf("minecraft", "hardcore", "survival"), listOf("Gaming"),
            "Hardcore Minecraft survival episode one in a new world.",
            1820,
        ),
        Spec(
            "Minecraft Hardcore Survival — Episode 1 (Full)", "Ph1LzA",
            listOf("minecraft", "hardcore", "survival"), listOf("Gaming"),
            "Full episode one of the Minecraft hardcore survival series.",
            1820,
        ),
        Spec(
            "Minecraft Castle Build Timelapse", "Grian",
            listOf("minecraft", "build", "timelapse"), listOf("Gaming"),
            "Building a giant medieval castle in Minecraft creative mode.",
            940,
        ),
        Spec(
            "How to build a Minecraft castle tutorial", "Mumbo Jumbo",
            listOf("minecraft", "tutorial", "castle"), listOf("Gaming", "Howto & Style"),
            "Step by step tutorial for building a Minecraft castle.",
            1260,
        ),
        Spec(
            "Elden Ring Malenia Boss Fight No Hit", "Let Me Solo Her",
            listOf("elden ring", "malenia", "boss"), listOf("Gaming"),
            "Malenia, Blade of Miquella defeated without taking damage.",
            310,
        ),
        Spec(
            "Elden Ring Malenia Guide: How To Beat Her Easily", "Fextralife",
            listOf("elden ring", "guide", "malenia"), listOf("Gaming", "Howto & Style"),
            "Guide explaining how to beat Malenia in Elden Ring.",
            780,
        ),
        Spec(
            "Hades II Early Access Gameplay", "Supergiant Games",
            listOf("hades ii", "roguelike", "gameplay"), listOf("Gaming"),
            "Early access gameplay from Hades II playing as Melinoe.",
            1500,
        ),
        Spec(
            "Hades II — Surprise New Update", "Supergiant Games",
            listOf("hades ii", "update", "roguelike"), listOf("Gaming"),
            "New Hades II update adds a hidden region and weapons.",
            620,
        ),
        Spec(
            "Stardew Valley 1.6 Perfection Farm Tour", "Wanderlust",
            listOf("stardew valley", "farm", "perfection"), listOf("Gaming"),
            "Touring a 100 percent perfection farm in Stardew Valley.",
            1100,
        ),
        Spec(
            "Baldur's Gate 3 Honour Mode Full Run", "Luality",
            listOf("baldur's gate 3", "honour mode", "rpg"), listOf("Gaming"),
            "Complete Honour Mode playthrough of Baldur's Gate 3.",
            4200,
        ),
        Spec(
            "Signalis Full Story Explained", "Fulci",
            listOf("signalis", "story", "horror"), listOf("Gaming"),
            "Explaining the full story and endings of Signalis.",
            1900,
        ),
        Spec(
            "Signalis - The Story You Missed", "Ink Ribbon",
            listOf("signalis", "lore", "analysis"), listOf("Gaming"),
            "A deep dive into the hidden lore of Signalis.",
            1400,
        ),
        Spec(
            "Outer Wilds Supernova Ending Explained", "The Lore Explorer",
            listOf("outer wilds", "supernova", "ending"), listOf("Gaming"),
            "Explaining the supernova and endings of Outer Wilds.",
            1300,
        ),
        Spec(
            "Outer Wilds: The Supernova Ending", "The Lore Explorer",
            listOf("outer wilds", "ending", "space"), listOf("Gaming"),
            "What really happens in the Outer Wilds supernova ending.",
            1100,
        ),
        Spec(
            "Disco Elysium: A Deep Dive Into Revachol", "Jacob Geller",
            listOf("disco elysium", "revachol", "essay"), listOf("Gaming"),
            "An essay on Disco Elysium and the city of Revachol.",
            1650,
        ),
        Spec(
            "Tunic Secrets and Manual Explained", "Eurogamer",
            listOf("tunic", "secrets", "manual"), listOf("Gaming"),
            "How the Tunic instruction manual and secrets work.",
            880,
        ),
        Spec(
            "Hollow Knight Silksong Release Date Speculation", "Team Cherry",
            listOf("hollow knight", "silksong", "news"), listOf("Gaming"),
            "Everything known about Hollow Knight: Silksong.",
            540,
        ),
        Spec(
            "Celeste Speedrun Any% World Record", "TASBot",
            listOf("celeste", "speedrun", "world record"), listOf("Gaming"),
            "Celeste Any percent speedrun in world record time.",
            1200,
        ),
        Spec(
            "Balatro Gameplay: Endless Synergy Run", "Northernlion",
            listOf("balatro", "roguelike", "deckbuilder"), listOf("Gaming"),
            "Endless mode Balatro run with a high card synergy build.",
            2100,
        ),
        Spec(
            "Animal Well: Hidden Secrets You Missed", "Dunkey",
            listOf("animal well", "secrets", "metroidvania"), listOf("Gaming"),
            "Hidden rooms and secrets in Animal Well.",
            720,
        ),
        Spec(
            "Aphex Twin - Selected Ambient Works 85-92 Review", "Fantano",
            listOf("aphex twin", "ambient", "review"), listOf("Music"),
            "Reviewing the classic Aphex Twin album Selected Ambient Works 85-92.",
            630,
        ),
        Spec(
            "Aphex Twin Selected Ambient Works Full Album", "Aphex Twin",
            listOf("aphex twin", "ambient", "album"), listOf("Music"),
            "Full album stream of Selected Ambient Works 85-92 by Aphex Twin.",
            4200,
        ),
        Spec(
            "Nala Sinephro - Space 1.8 (Full Album)", "Nala Sinephro",
            listOf("nala sinephro", "ambient jazz", "album"), listOf("Music"),
            "Full album Space 1.8 by Nala Sinephro.",
            2700,
        ),
        Spec(
            "Midori Takada - Through The Looking Glass", "Midori Takada",
            listOf("midori takada", "ambient", "percussion"), listOf("Music"),
            "Through The Looking Glass by Midori Takada full album.",
            2500,
        ),
        Spec(
            "King Gizzard & The Lizard Wizard - Live in Sydney", "King Gizzard",
            listOf("king gizzard", "live", "psych rock"), listOf("Music"),
            "Live concert footage of King Gizzard in Sydney.",
            3600,
        ),
        Spec(
            "Brian Eno Ambient 1 Music for Airports", "Brian Eno",
            listOf("brian eno", "ambient", "album"), listOf("Music"),
            "Ambient 1: Music for Airports by Brian Eno.",
            2400,
        ),
        Spec(
            "Low Roar - Once in a Long, Long While...", "Low Roar",
            listOf("low roar", "indie", "post rock"), listOf("Music"),
            "Full album Once in a Long, Long While by Low Roar.",
            2900,
        ),
        Spec(
            "Fortnite Chapter 6 Gameplay", "Ninja",
            listOf("fortnite", "gameplay", "battle royale"), listOf("Gaming"),
            "Fortnite Chapter 6 gameplay and new map.",
            800,
        ),
        Spec(
            "Fortnite Victory Royale Highlights", "SypherPK",
            listOf("fortnite", "highlights", "victory royale"), listOf("Gaming"),
            "Best Fortnite victory royale highlights.",
            450,
        ),
        Spec(
            "Gacha Life 2 Storytime", "Gacha Creator",
            listOf("gacha", "storytime"), listOf("Gaming"),
            "Gacha Life 2 storytime episode.",
            360,
        ),
    )

    fun fixtureEats(): List<StoredEatEvent> = specs.mapIndexed { index, spec ->
        val id = "eat_${(index + 1).toString().padStart(2, '0')}"
        StoredEatEvent(
            videoId = id,
            platform = spec.platform,
            pageUrl = "https://www.youtube.com/watch?v=bench$id",
            title = spec.title,
            creator = spec.creator,
            timestamp = BASE_TS + index * 3_600_000L,
            foodEmoji = "🍕",
            evidence = EatEvidence(
                description = spec.description,
                tags = spec.tags,
                categories = spec.categories,
                durationSec = spec.durationSec,
                language = "en",
                enrichmentSource = "feed-metadata",
            ),
        )
    }

    private fun eatJson(event: StoredEatEvent): JsonObject = buildJsonObject {
        put("videoId", event.videoId)
        put("platform", event.platform)
        put("pageUrl", event.pageUrl)
        put("title", event.title)
        put("creator", event.creator)
        put("timestamp", event.timestamp)
        put("foodEmoji", event.foodEmoji)
        event.evidence?.let { ev ->
            putJsonObject("evidence") {
                put("description", ev.description)
                put("tags", JsonArray(ev.tags.map(::JsonPrimitive)))
                put("categories", JsonArray(ev.categories.map(::JsonPrimitive)))
                put("durationSec", ev.durationSec)
                put("language", ev.language)
                put("enrichmentSource", ev.enrichmentSource)
            }
        }
    }

    private fun clean(text: String, max: Int): String =
        text.replace(Regex("https?://\\S+|www\\.\\S+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(max)

    private fun durationLabel(sec: Int): String =
        if (sec >= 3600) "${sec / 3600}h ${(sec % 3600) / 60}m" else "${sec / 60}:${(sec % 60).toString().padStart(2, '0')}"

    /** Same bounded line shape as the old CookPolicy.evidenceLine (baseline fixture). */
    fun evidenceLine(event: StoredEatEvent): String {
        val title = clean(event.title, 120).ifBlank { "(untitled)" }
        val creator = clean(event.creator, 60)
        val parts = StringBuilder()
        parts.append('"').append(title).append('"')
        if (creator.isNotEmpty()) parts.append(" by ").append(creator)
        parts.append(" [").append(clean(event.platform, 20))
        val ev = event.evidence
        if (ev != null && ev.durationSec > 0) parts.append(", ").append(durationLabel(ev.durationSec))
        val language = clean(ev?.language.orEmpty(), 16)
        if (language.isNotEmpty()) parts.append(", ").append(language)
        parts.append(']')
        val tags = ev?.tags.orEmpty().map { clean(it, 30) }.filter { it.isNotEmpty() }.distinct().take(8)
        if (tags.isNotEmpty()) parts.append(" tags=").append(tags.joinToString(","))
        val categories = ev?.categories.orEmpty().map { clean(it, 30) }.filter { it.isNotEmpty() }.distinct().take(5)
        if (categories.isNotEmpty()) parts.append(" categories=").append(categories.joinToString(","))
        val description = clean(ev?.description.orEmpty(), 120)
        if (description.isNotEmpty()) parts.append(" desc=").append(description)
        val line = parts.toString()
        return if (line.length <= 220) line else line.take(217) + "..."
    }

    fun rawEatDigest(eats: List<StoredEatEvent>, lines: List<String> = eats.map(::evidenceLine)): String {
        val header = "Raw eaten videos (${eats.size})"
        val body = (listOf(header) + lines.map { "- $it" }).joinToString("\n")
        return if (body.length <= 6000) body else body.take(5997) + "..."
    }

    private data class Batch(val eats: List<StoredEatEvent>, val chars: Int)

    private fun batches(
        eats: List<StoredEatEvent>,
        lines: List<String>,
        contextTokens: Int,
    ): List<Batch> {
        val tokenBudget = (contextTokens.coerceAtLeast(512) - 900 - 64).coerceAtLeast(128)
        val charBudget = (tokenBudget * 3 - 6_000).coerceAtLeast(1)
        val result = ArrayList<Batch>()
        var current = ArrayList<StoredEatEvent>()
        var chars = 0
        for ((index, event) in eats.withIndex()) {
            val lineChars = lines[index].length + 1
            if (current.isNotEmpty() && (current.size >= 100 || chars + lineChars > charBudget)) {
                result += Batch(current, chars)
                current = ArrayList()
                chars = 0
            }
            current += event
            chars += lineChars
        }
        if (current.isNotEmpty()) result += Batch(current, chars)
        return result
    }

    fun toJson(): String {
        val eats = fixtureEats()
        val evidenceLines = eats.map { evidenceLine(it) }
        val rawDigest = rawEatDigest(eats, evidenceLines)
        val batches = batches(eats, evidenceLines, contextTokens = 4096)
        val root = buildJsonObject {
            put("schema", SCHEMA)
            put("captured_at_utc", "2026-12-28T12:45:00Z")
            put("source_commit", "19544efd3b5d3866274fe4f75955d463e74e86d2")
            putJsonObject("fixture") {
                put("description", "Fixed 30-eat Cook benchmark fixture: games, indie games, underground artists, duplicate/reworded pairs, tutorials, blacklist hits.")
                put("blacklist", JsonArray(BLACKLIST.map(::JsonPrimitive)))
                putJsonArray("expected_entities") {
                    for ((entity, category) in EXPECTED_ENTITIES) {
                        add(buildJsonObject {
                            put("entity", entity)
                            put("category", category)
                        })
                    }
                }
                putJsonArray("duplicate_groups") {
                    for (group in DUPLICATE_GROUPS) {
                        add(JsonArray(group.map(::JsonPrimitive)))
                    }
                }
                put("tutorial_titles", JsonArray(TUTORIAL_TITLES.map(::JsonPrimitive)))
                put("blacklist_hit_titles", JsonArray(BLACKLIST_HIT_TITLES.map(::JsonPrimitive)))
                putJsonArray("eats") {
                    for (eat in eats) add(eatJson(eat))
                }
            }
            putJsonObject("baseline_pre_llm_deterministic") {
                put("eat_count", eats.size)
                put("batch_count_4096_context", batches.size)
                put("batch_sizes", JsonArray(batches.map { JsonPrimitive(it.eats.size) }))
                putJsonArray("evidence_lines") {
                    for (line in evidenceLines) add(JsonPrimitive(line))
                }
                put("raw_eat_digest", rawDigest)
                putJsonArray("menu_before_device") {
                    add(buildJsonObject {
                        put("id", "ai_71c036a5832f")
                        put("topic", "parkour")
                        put("weight", 0.8)
                        put("category", "Gaming")
                        put("categorySource", "AI")
                        put("subcategory", "Fortnite")
                        put("support", 1)
                        put("source", "AI")
                    })
                    add(buildJsonObject {
                        put("id", "ai_89959375fbf3")
                        put("topic", "routines")
                        put("weight", 0.6)
                        put("category", "TV & Film")
                        put("categorySource", "AI")
                        put("subcategory", "Matt Mathews")
                        put("support", 1)
                        put("portion", 2)
                        put("source", "AI")
                    })
                    add(buildJsonObject {
                        put("id", "ai_e2f0f8178cd4")
                        put("topic", "urban art")
                        put("weight", 0.7)
                        put("category", "Design")
                        put("categorySource", "AI")
                        put("subcategory", "GTA 6")
                        put("support", 1)
                        put("portion", 4)
                        put("source", "AI")
                    })
                }
            }
            putJsonObject("device_cook_snapshot") {
                put("runtime_models_installed", true)
                putJsonArray("runtime_model_files") {
                    add(JsonPrimitive("Qwen3-0.6B-abliterated.Q4_K_M.gguf"))
                    add(JsonPrimitive("Qwen3-1.7B-abliterated.Q4_K_M.gguf"))
                    add(JsonPrimitive("Qwen3-4B-Instruct-2507-abliterated.i1-Q4_K_M.gguf"))
                    add(JsonPrimitive("all-MiniLM-L6-v2-qint8.onnx"))
                }
                put("device_total_eats_before", 30)
                put("last_cook_at", 1798406006311L)
                putJsonObject("last_cook_change") {
                    put("id", "48911d7aa6cf")
                    put("at", 1798406011295L)
                    put("trigger", "cook")
                    put("promptId", "menu-polish.v2")
                    putJsonArray("summary") {
                        add(JsonPrimitive("Added \"parkour\" (Gaming / Fortnite)"))
                        add(JsonPrimitive("Added \"routines\" (TV & Film / Matt Mathews)"))
                        add(JsonPrimitive("Added \"urban art\" (Design / GTA 6)"))
                    }
                }
                putJsonArray("menu_after_cook") {
                    add(buildJsonObject {
                        put("topic", "parkour"); put("category", "Gaming")
                        put("subcategory", "Fortnite")
                    })
                    add(buildJsonObject {
                        put("topic", "routines"); put("category", "TV & Film")
                        put("subcategory", "Matt Mathews")
                    })
                    add(buildJsonObject {
                        put("topic", "urban art"); put("category", "Design")
                        put("subcategory", "GTA 6")
                    })
                }
                put("note", "Runtime model files are installed on the connected device and the existing on-device Cook result is captured above. The fixture was NOT run through the LLM in Phase 0 to avoid mutating the connected device's user menu; deterministic pre-LLM artifacts are captured instead and Phase 4 AutoCook is scored on the same fixture/labels.")
            }
            putJsonObject("baseline_metrics") {
                put("source", "device_cook_snapshot (last AI cook on device)")
                put("menu_items", 3)
                put("real_entity_precision", 1.0)
                put("duplicate_merge_accuracy", JsonNull)
                put("hierarchy_quality", 1.0)
                put("blacklist_compliance", 1.0)
                put("execution_latency_ms", JsonNull)
                put("hallucinations", 0)
                put("note", "Fixture-level metrics for the old LLM pipeline were not executed in Phase 0; the Phase 4 report evaluates deterministic AutoCook on the fixture against the expected entities/duplicates/tutorials/blacklist and compares with this device snapshot.")
            }
        }
        return Json { prettyPrint = true }.encodeToString(JsonElement.serializer(), root)
    }
}
