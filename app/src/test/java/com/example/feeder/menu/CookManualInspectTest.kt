package com.example.feeder.menu

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntityLinker
import com.example.feeder.graph.EntityLinkerConfig
import com.example.feeder.graph.EntitySeedImporter
import com.example.feeder.graph.JdbcSqlDriver
import com.example.feeder.graph.LinkedEntity
import com.example.feeder.graph.SeedImportResult
import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredUserProfile
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/**
 * Phase 6.1 READ-ONLY manual inspection tool for auto-organize ("cook").
 *
 * By default it inspects a deterministic 30-eat messy fixture (clickbait,
 * hashtag spam, ironic Reddit titles, 1-word common-word collisions, misleading
 * descriptions, promo links, Shorts/TikTok slang, game clips with meme titles).
 *
 * Supply a local eats JSON file instead via `-Dfeeder.eats.file=/path/file.json`
 * or env `FEEDER_EATS_FILE=/path/file.json`. Both the storage-document envelope
 * (`{"payload":"{\"items\":[...]}"}`) and a direct `{"items":[...]}`/array JSON
 * are accepted. Nothing is written; benchmark JSON fixtures under `app/src/test/resources/benchmarks`
 * and archives stay untouched.
 */
class CookManualInspectTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun `manual cook inspection prints metadata links keyphrases clusters and ops per eat`() = runBlocking {
        val sourcePath = System.getProperty("feeder.eats.file")
            ?.takeIf { it.isNotBlank() }
            ?: System.getenv("FEEDER_EATS_FILE")?.takeIf { it.isNotBlank() }
        val fromFile = sourcePath != null
        val events = if (sourcePath != null) loadEatsFile(File(sourcePath)) else messyFixture()
        if (!fromFile) assertEquals(30, events.size)
        println("P6COOK source=${if (fromFile) "file:$sourcePath" else "messy_fixture_30"} eats=${events.size}")
        if (events.isEmpty()) {
            println("P6COOK no eats available; nothing to inspect")
            return@runBlocking
        }

        val linker = EntityLinker(core, EntityLinkerConfig(maxResultsPerInput = 8))
        val extractor = YakeKeyphraseExtractor(YakeKeyphraseConfig(topN = 10))
        val engine = TopicClusteringEngine(extractor = extractor)

        val links = linker.linkEatBatch(events)
        val keyphrases = extractor.extractFromEatBatch(events)
        val items = events.mapIndexed { index, event ->
            TopicClusteringItem(
                event = event,
                linkedEntities = links.getOrElse(index) { emptyList() },
                keyphrases = keyphrases.getOrElse(index) { emptyList() },
            )
        }
        val clustering = engine.clusterItems(items, menuItems = emptyList(), blacklist = emptyList())

        // Print raw metadata + per-eat link/keyphrase audit.
        for ((index, event) in events.withIndex()) {
            val evidence = event.evidence
            val identityContext = com.example.feeder.storage.EvidencePolicy
                .platformIdentity(event.pageUrl).context
            val subreddit = sequenceOf(
                evidence?.platformContext,
                identityContext,
            ).filterNotNull().firstOrNull { it.startsWith("r/", ignoreCase = true) }
                ?: identityContext.takeIf { event.platform.equals("REDDIT", ignoreCase = true) }.orEmpty()
            println("P6COOK EAT ${index + 1}/${events.size} id=${event.videoId}")
            println(
                "P6COOK   raw platform=${event.platform} title=\"${oneLine(event.title)}\" " +
                    "creator=\"${oneLine(event.creator)}\" subreddit=\"${subreddit}\" url=${event.pageUrl}",
            )
            if (evidence == null) {
                println("P6COOK   evidence=<null>")
            } else {
                println(
                    "P6COOK   evidence version=${evidence.version} " +
                        "descLen=${evidence.description.length} desc=\"${oneLine(evidence.description).take(240)}\" " +
                        "tags=${evidence.tags} categories=${evidence.categories} " +
                        "durationSec=${evidence.durationSec} language=${evidence.language.ifBlank { "<empty>" }} " +
                        "viewCount=${evidence.viewCount} likeCount=${evidence.likeCount} " +
                        "creatorSubs=${evidence.creatorSubscribers} platformId=${evidence.platformId} " +
                        "platformContext=${evidence.platformContext.ifBlank { "<empty>" }} " +
                        "extras=${evidence.platformExtras} " +
                        "enrichmentSource=${evidence.enrichmentSource.ifBlank { "<empty>" }}",
                )
            }
            val eatLinks = links.getOrElse(index) { emptyList() }
            if (eatLinks.isEmpty()) {
                println("P6COOK   links=<none>")
            } else {
                for (link in eatLinks) {
                    println(
                        String.format(
                            Locale.US,
                            "P6COOK   link name=\"%s\" kind=%s domain=%s category=%s confidence=%.3f " +
                                "matchType=%s field=%s span=\"%s\" breakdown={%s} " +
                                "entityCategories=%s entitySource=%s pop=%.3f year=%s entityId=%d",
                            link.name,
                            link.kind,
                            link.domain,
                            link.categories.joinToString("/"),
                            link.confidence,
                            link.matchType,
                            link.matchSource,
                            oneLine(link.matchedSpan),
                            link.scoreBreakdown.entries.joinToString(",") {
                                String.format(Locale.US, "%s=%.3f", it.key, it.value)
                            },
                            link.categories.joinToString("/"),
                            link.source,
                            link.popularityScore,
                            link.releaseYear?.toString() ?: "-",
                            link.entityId,
                        ),
                    )
                }
            }
            val eatKeyphrases = keyphrases.getOrElse(index) { emptyList() }
            println(
                "P6COOK   yake=" + if (eatKeyphrases.isEmpty()) {
                    "<none>"
                } else {
                    eatKeyphrases.joinToString(" | ") { kp ->
                        String.format(
                            Locale.US,
                            "\"%s\"(score=%.4f rel=%.3f n=%d freq=%d)",
                            kp.phrase,
                            kp.score,
                            kp.relevance,
                            kp.ngramSize,
                            kp.frequency,
                        )
                    }
                },
            )
        }

        // Print all clusters with provenance and explanatory evidence.
        println("P6COOK CLUSTERS count=${clustering.clusters.size} diagnostics=${clustering.diagnostics}")
        val linksByEntity = HashMap<Long, MutableList<Pair<StoredEatEvent, LinkedEntity>>>()
        for ((index, event) in events.withIndex()) {
            for (link in links.getOrElse(index) { emptyList() }) {
                linksByEntity.getOrPut(link.entityId) { ArrayList() } += event to link
            }
        }
        val groundingByTopic = LinkedHashMap<String, String>()
        for ((index, cluster) in clustering.clusters.withIndex()) {
            val sourcesForCluster = linksByEntity
                .filterKeys { it in cluster.matchedEntityIds }
                .values
                .flatten()
                .filter { pair -> pair.first.videoId in cluster.sourceEatIds }
            val fields = sourcesForCluster.map { it.second.matchSource }.distinct()
            val grounding = ThemeGroundingPolicy.evaluate(cluster)
            groundingByTopic.putIfAbsent(cluster.topic, grounding.reason)
            println(
                String.format(
                    Locale.US,
                    "P6COOK CLUSTER #%d topic=\"%s\" category=\"%s\" subcategory=\"%s\" " +
                        "support=%d weight=%.3f provenance=%s aliases=%s sourceEatIds=%s " +
                        "matchedEntityIds=%s evidenceFields=%s groundingSignals=%s " +
                        "groundingDecision=%s singleEat=%s singleField=%s",
                    index + 1,
                    cluster.topic,
                    cluster.category,
                    cluster.subcategory.orEmpty(),
                    cluster.support,
                    cluster.weight,
                    cluster.provenance,
                    cluster.aliases,
                    cluster.sourceEatIds,
                    cluster.matchedEntityIds,
                    fields.ifEmpty { listOf("<none>") },
                    cluster.evidenceSignals.ifEmpty { listOf("<none>") },
                    grounding.reason,
                    cluster.support == 1,
                    fields.size == 1,
                ),
            )
        }

        // AutoCookService proposal on the same eats with an empty current menu.
        val service = AutoCookService(
            menuReader = { StoredUserProfile() },
            menuWriter = {},
            eatReader = { events },
            blacklistReader = { emptyList() },
            graphProvider = { core },
            stateStore = CookStateStore(MemoryCookKeyValueStore()),
            clock = { FIXED_NOW },
        )
        val proposal = service.preview(manual = true, nowMs = FIXED_NOW)
        if (proposal == null) {
            println("P6COOK AUTOCOOK proposal=<null>")
            return@runBlocking
        }
        println(
            "P6COOK AUTOCOOK ops=${proposal.ops.size} summary=${proposal.summary} " +
                "skipped=${proposal.skipped} diagnostics=${proposal.diagnostics}",
        )
        val clusterByTopic = clustering.clusters.groupBy {
            LabelPolicy.canonicalLabel(it.topic)
        }
        for ((index, op) in proposal.ops.withIndex()) {
            val cluster = clusterByTopic[LabelPolicy.canonicalLabel(op.topic)]
                ?.firstOrNull { it.sourceEatIds == op.sourceEatIds }
                ?: clusterByTopic[LabelPolicy.canonicalLabel(op.topic)]?.firstOrNull()
            val fields = if (cluster != null) {
                cluster.matchedEntityIds
                    .flatMap { id -> linksByEntity[id].orEmpty() }
                    .filter { it.first.videoId in cluster.sourceEatIds }
                    .map { it.second.matchSource }
                    .distinct()
            } else {
                emptyList()
            }
            println(
                String.format(
                    Locale.US,
                    "P6COOK OP #%d type=%s itemId=%s topic=\"%s\" category=\"%s\" subcategory=\"%s\" " +
                        "aliases=%s weight=%.3f supportDelta=%d mergeIds=%s sourceEatIds=%s reason=%s " +
                        "WHY clusterProvenance=%s clusterSupport=%d singleEat=%s evidenceFields=%s " +
                        "singleField=%s matchedEntityIds=%s",
                    index + 1,
                    op.type,
                    op.itemId,
                    op.topic,
                    op.category,
                    op.subcategory,
                    op.aliases,
                    op.weight,
                    op.supportDelta,
                    op.mergeIds,
                    op.sourceEatIds,
                    op.reason,
                    cluster?.provenance ?: "<no-cluster>",
                    cluster?.support ?: -1,
                    cluster?.support == 1,
                    fields.ifEmpty { listOf("<none>") },
                    fields.size == 1,
                    cluster?.matchedEntityIds ?: emptyList<Long>(),
                ),
            )
        }

        // Per-eat result: the exact proposed op or held/skipped reason.
        val opByEat = HashMap<String, CookMenuOp>()
        for (op in proposal.ops) {
            for (eatId in op.sourceEatIds) opByEat.putIfAbsent(eatId, op)
        }
        for ((index, event) in events.withIndex()) {
            val eatId = event.videoId
            val eventClusters = clustering.clusters.filter { eatId in it.sourceEatIds }
            val op = opByEat[eatId]
            if (op != null) {
                println(
                    "P6COOK EATRESULT ${index + 1}/${events.size} id=$eatId " +
                        "result=PROPOSED type=${op.type} topic=\"${oneLine(op.topic)}\" " +
                        "category=\"${op.category}\" reason=${op.reason}",
                )
            } else if (eventClusters.isNotEmpty()) {
                val cluster = eventClusters.first()
                val reason = groundingByTopic[cluster.topic]
                    ?: ThemeGroundingPolicy.evaluate(cluster).reason
                println(
                    "P6COOK EATRESULT ${index + 1}/${events.size} id=$eatId " +
                        "result=SKIPPED topic=\"${oneLine(cluster.topic)}\" reason=$reason " +
                        "provenance=${cluster.provenance} support=${cluster.support}",
                )
            } else {
                val rawText = buildString {
                    append(event.title).append(' ')
                    append(event.evidence?.description.orEmpty()).append(' ')
                    append(event.evidence?.tags.orEmpty().joinToString(" "))
                }
                val key = ThemeSignalPolicy.normalize(
                    ThemeSignalPolicy.stripAllHashtags(ThemeSignalPolicy.stripClickbaitPhrases(rawText)),
                )
                val reason = if (key.isEmpty() ||
                    key.split(' ').all {
                        ThemeSignalPolicy.isPlatformNoiseToken(it) ||
                            ThemeSignalPolicy.isMetaSubredditToken(it) ||
                            it in ThemeSignalPolicy.COMMON_WORD_TOKENS
                    }
                ) {
                    ThemeGroundingPolicy.SKIPPED_GENERIC_PHRASE
                } else {
                    "skipped_no_clean_cluster"
                }
                println(
                    "P6COOK EATRESULT ${index + 1}/${events.size} id=$eatId " +
                        "result=SKIPPED topic=\"<no cluster>\" reason=$reason",
                )
            }
        }

        // Compact failure-mode counters for the report.
        val singleEatGraph = clustering.clusters.count {
            it.provenance == TopicClusterProvenance.GRAPH_ENTITY && it.support == 1
        }
        val singleEatResidual = clustering.clusters.count {
            it.provenance == TopicClusterProvenance.YAKE_TFIDF && it.support == 1
        }
        val singleFieldTopics = clustering.clusters.filter { cluster ->
            val fields = cluster.matchedEntityIds
                .flatMap { id -> linksByEntity[id].orEmpty() }
                .filter { it.first.videoId in cluster.sourceEatIds }
                .map { it.second.matchSource }
                .distinct()
            fields.size == 1
        }.map { it.topic to it.sourceEatIds }
        val residualTopics = clustering.clusters
            .filter { it.provenance == TopicClusterProvenance.YAKE_TFIDF }
            .map { "${it.topic}(support=${it.support},source=${it.sourceEatIds})" }
        val reasonCounts = groundingByTopic.values.groupingBy { it }.eachCount().toSortedMap()
        println(
            "P6COOK GROUNDING reasons=$reasonCounts skippedCounts=(" +
                "residual=${proposal.diagnostics.skippedSingleEatResidual}," +
                "singleToken=${proposal.diagnostics.skippedUncorroboratedSingleToken}," +
                "descriptionOnly=${proposal.diagnostics.skippedDescriptionOnly}," +
                "tagOnly=${proposal.diagnostics.skippedTagOnly}," +
                "generic=${proposal.diagnostics.skippedGenericPhrase}) " +
                "keptCounts=(multiEat=${proposal.diagnostics.keptMultiEat}," +
                "multiField=${proposal.diagnostics.keptMultiFieldCorroborated}," +
                "specificMultiwordTitle=${proposal.diagnostics.keptSpecificMultiwordTitle})",
        )
        println(
            "P6COOK SUMMARY eats=${events.size} clusters=${clustering.clusters.size} " +
                "ops=${proposal.ops.size} graphClusters=${clustering.clusters.count { it.provenance == TopicClusterProvenance.GRAPH_ENTITY }} " +
                "residualClusters=${clustering.clusters.count { it.provenance == TopicClusterProvenance.YAKE_TFIDF }} " +
                "mergedClusters=${clustering.clusters.count { it.provenance == TopicClusterProvenance.MERGED }} " +
                "singleEatGraph=$singleEatGraph singleEatResidual=$singleEatResidual " +
                "singleFieldClusters=${singleFieldTopics.size} singleFieldSamples=${singleFieldTopics.take(15)} " +
                "residualTopics=$residualTopics",
        )
        assertTrue(core.countEntities() >= 380_000L)
    }

    // ------------------------------------------------------------------
    // Local file loading
    // ------------------------------------------------------------------

    private fun loadEatsFile(file: File): List<StoredEatEvent> {
        if (!file.exists() || file.length() == 0L) {
            println("P6COOK file missing or empty: ${file.absolutePath}")
            return emptyList()
        }
        val raw = file.readText()
        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull()
            ?: return emptyList()
        val envelope = root as? JsonObject
        val payload = envelope?.get("payload")?.jsonPrimitive?.contentOrNull
        val target = if (payload != null) {
            runCatching { json.parseToJsonElement(payload) }.getOrNull() ?: return emptyList()
        } else {
            root
        }
        val items = when (target) {
            is JsonArray -> target
            is JsonObject -> target["items"]?.jsonArray ?: return emptyList()
            else -> return emptyList()
        }
        return items.mapNotNull { element ->
            runCatching { json.decodeFromString<StoredEatEvent>(element.toString()) }.getOrNull()
        }
    }

    // ------------------------------------------------------------------
    // Deterministic 30-eat messy fixture
    // ------------------------------------------------------------------

    private fun messyFixture(): List<StoredEatEvent> {
        val base = 1_790_000_000_000L
        var seq = 0
        fun baseEvent(
            platform: String,
            pageUrl: String,
            title: String,
            creator: String,
            seconds: Int = 45,
            language: String = "",
            views: Long = 0,
            likes: Long = 0,
            subs: Long = 0,
            platformId: String = "",
            context: String = "",
            extras: Map<String, String> = emptyMap(),
        ): StoredEatEvent {
            val idx = seq++
            return StoredEatEvent(
                videoId = "messy_${idx + 1}",
                platform = platform,
                pageUrl = pageUrl,
                title = title,
                creator = creator,
                timestamp = base + idx * 1_000L,
                foodEmoji = "🍕",
                evidence = EatEvidence(
                    description = "",
                    durationSec = seconds,
                    language = language,
                    viewCount = views,
                    likeCount = likes,
                    creatorSubscribers = subs,
                    platformId = platformId,
                    platformContext = context,
                    platformExtras = extras,
                    enrichedAt = base + idx * 1_000L,
                    enrichmentSource = "feed-metadata",
                ),
            )
        }
        fun withEvidence(
            event: StoredEatEvent,
            description: String = "",
            tags: List<String> = emptyList(),
            categories: List<String> = emptyList(),
            language: String = event.evidence?.language.orEmpty(),
            source: String = "feed-metadata",
        ): StoredEatEvent = event.copy(
            evidence = event.evidence?.copy(
                description = description,
                tags = tags,
                categories = categories,
                language = language,
                enrichmentSource = source,
            ),
        )
        val out = ArrayList<StoredEatEvent>(30)

        // 1. YouTube clickbait + hashtag spam + promo links, no real topic.
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/watch?v=messy000001",
                "You Won't BELIEVE What Happened Next... (Gone Wrong) #shorts #viral #fyp",
                "DailyClips",
                seconds = 34,
                language = "en",
                views = 2_400_000,
                likes = 180_000,
                subs = 1_200_000,
                platformId = "messy000001",
            ),
            description = "SUBSCRIBE and check the link in bio https://bit.ly/promo-shop ! " +
                "Promo code SAVE90 #ad #giveaway #trending #shorts #fyp #viral",
            tags = listOf("shorts", "viral", "fyp", "ad", "giveaway", "trending"),
            language = "en",
        )

        // 2. YouTube Minecraft meme clip (game clip with meme title).
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/watch?v=messy000002",
                "Mining at 3AM and this happened 💀 #minecraft #meme",
                "BlockBoi",
                seconds = 28,
                language = "en",
                views = 940_000,
                likes = 62_000,
                subs = 120_000,
                platformId = "messy000002",
            ),
            description = "when the creeper sneezes behind you #minecraft #meme #shorts",
            tags = listOf("minecraft", "meme", "shorts"),
            language = "en",
        )

        // 3. YouTube clean Minecraft video.
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/watch?v=messy000003",
                "I Built a Secret Base in Minecraft Hardcore (100 Days)",
                "CraftLab",
                seconds = 1240,
                language = "en",
                views = 1_800_000,
                likes = 95_000,
                subs = 650_000,
                platformId = "messy000003",
            ),
            description = "Full survival timelapse of my underground base. Seed in pinned comment." +
                " #minecraft #hardcore #survival",
            tags = listOf("minecraft", "hardcore", "survival"),
            language = "en",
        )

        // 4. Reddit ironic short title, subreddit context only (thin evidence).
        out += withEvidence(
            baseEvent(
                "REDDIT",
                "https://www.reddit.com/r/Minecraft/comments/messy04/i_made_a_terrible_mistake/",
                "I made a terrible mistake",
                "u/BlockHead",
                seconds = 18,
                platformId = "messy04",
                context = "r/Minecraft",
            ),
            source = "feed-metadata",
        )

        // 5. Legacy Reddit eat with NO evidence card at all.
        val legacyIdx = seq++
        out += StoredEatEvent(
            videoId = "messy_${legacyIdx + 1}",
            platform = "REDDIT",
            pageUrl = "https://www.reddit.com/r/Wellthatsucks/comments/messy05/how_to_lose_a_fight_to_a_mannequin/",
            title = "How to lose a fight to a mannequin",
            creator = "u/HomeNowWTF",
            timestamp = base + legacyIdx * 1_000L,
            foodEmoji = "🍅",
            evidence = null,
        )

        // 6. Reddit question title, r/painting subreddit only.
        out += withEvidence(
            baseEvent(
                "REDDIT",
                "https://www.reddit.com/r/painting/comments/messy06/oil_paint_issue/",
                "I was having this issue when oil painting yesterday. No solvents used. Why does this happen?",
                "u/Zaoessss",
                seconds = 29,
                platformId = "messy06",
                context = "r/painting",
            ),
            source = "feed-metadata",
        )

        // 7. X long political rant with creator handle.
        out += withEvidence(
            baseEvent(
                "X",
                "https://x.com/FanProst760/status/2137782544951362035",
                "This guy used to have some interesting stuff, but he clearly has read too many press clippings " +
                    "about himself, threw his brain in the trash, and is trying to get a permanent gig on trash media.",
                "Hamilton and ProstFan",
                seconds = 124,
                language = "en",
                views = 2,
                likes = 0,
                subs = 191,
                platformId = "2137782544951362035",
                context = "@FanProst760",
            ),
            description = "This guy used to have some interesting stuff, but he clearly has read too many press " +
                "clippings about himself, threw his brain in the trash, and is trying to get a permanent gig on trash media.",
            language = "en",
            source = "resolver-metadata",
        )

        // 8. X odd phrase title with resolver metadata.
        out += withEvidence(
            baseEvent(
                "X",
                "https://x.com/slimer48484/status/2097752569212756134",
                "Claude-Pop - I'm Upping My P(Doom)",
                "deckard",
                seconds = 156,
                language = "en",
                views = 805_073,
                likes = 2_726,
                subs = 7_953,
                platformId = "2097752569212756134",
                context = "@slimer48484",
            ),
            description = "Claude-Pop - I'm Upping My P(Doom)",
            language = "en",
            source = "resolver-metadata",
        )

        // 9. Instagram anime recommendation spam (hashtags + long copy).
        out += withEvidence(
            baseEvent(
                "INSTAGRAM",
                "https://www.instagram.com/p/DQ8x7Whkbwg/",
                "Video by anifixtube",
                "Anime Content",
                seconds = 30,
                likes = 22_532,
                platformId = "DQ8x7Whkbwg",
            ),
            description = "Must Watch this new anime by Chainsawman Author 🔥\n\n" +
                "Anime : Tatsuki Fujimoto 17-26\nEpisodes : 8\nGenre : Action • Comedy • Drama • Romance • Supernatural\n" +
                "Song : Lua Pegado\n\nSix studios adapt the early works of Tatsuki Fujimoto into an anime anthology.",
            tags = listOf(
                "anime", "animerecommendations", "animegirl", "animerecommendation",
                "animeedit", "animefan", "animemoments",
            ),
        )

        // 10. Instagram food reel with hashtag spam.
        out += withEvidence(
            baseEvent(
                "INSTAGRAM",
                "https://www.instagram.com/p/C9g7ahNyQyh/",
                "Video by pran_jit_",
                "Pran Jit Bharali",
                seconds = 22,
                likes = 57_092,
                platformId = "C9g7ahNyQyh",
            ),
            description = "Only for pork lovers 😀 #pork #food #reels #reelsinstagram #trending #trendingreels " +
                "#viral #assam #porklovers #foryou #instagood",
            tags = listOf(
                "pork", "food", "reels", "reelsinstagram", "trending", "trendingreels",
                "viral", "assam", "porklovers", "foryou", "instagood",
            ),
        )

        // 11. TikTok slang POV with generic gaming tags.
        out += withEvidence(
            baseEvent(
                "TIKTOK",
                "https://www.tiktok.com/@clips4you/video/7450000000000000011",
                "POV: you finally beat the boss 💀 #gaming #fyp #foryou",
                "@clips4you",
                seconds = 15,
                language = "en",
                views = 1_100_000,
                likes = 88_000,
                platformId = "7450000000000000011",
                context = "@clips4you",
            ),
            description = "wait for it... no cap #gaming #fyp #foryou #bossfight",
            tags = listOf("gaming", "fyp", "foryou", "bossfight"),
            language = "en",
        )

        // 12. TikTok common-word "Drive" collision.
        out += withEvidence(
            baseEvent(
                "TIKTOK",
                "https://www.tiktok.com/@servicejobs/video/7450000000000000012",
                "this drive thru worker is a legend 😂 #drive #work #funny",
                "@servicejobs",
                seconds = 21,
                language = "en",
                views = 3_200_000,
                likes = 410_000,
                platformId = "7450000000000000012",
                context = "@servicejobs",
            ),
            description = "drive thru shift gone right #drive #work #funny #fyp",
            tags = listOf("drive", "work", "funny", "fyp"),
            language = "en",
        )

        // 13. YouTube movie scene for Drive.
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/watch?v=messy000013",
                "Drive (2011) - Elevator Scene [4K]",
                "FilmClipsHD",
                seconds = 280,
                language = "en",
                views = 6_500_000,
                likes = 84_000,
                subs = 1_500_000,
                platformId = "messy000013",
            ),
            description = "Ryan Gosling and Carey Mulligan in the iconic elevator scene from Drive (2011).",
            tags = listOf("drive", "movie", "4k", "ryangosling"),
            categories = listOf("Film & Animation"),
            language = "en",
            source = "resolver-metadata",
        )

        // 14. YouTube Go programming language.
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/watch?v=messy000014",
                "Go Programming Tutorial for Beginners - Learn Go in 10 Minutes",
                "CodeQuick",
                seconds = 620,
                language = "en",
                views = 720_000,
                likes = 31_000,
                subs = 300_000,
                platformId = "messy000014",
            ),
            description = "Learn the Go programming language: goroutines, channels, modules and structs.",
            tags = listOf("go", "golang", "programming", "coding"),
            categories = listOf("Education", "Howto & Style"),
            language = "en",
            source = "resolver-metadata",
        )

        // 15. YouTube Pokémon Go collision.
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/watch?v=messy000015",
                "Pokémon Go: Catching Mewtwo in 2026!",
                "TrainerMax",
                seconds = 310,
                language = "en",
                views = 420_000,
                likes = 22_000,
                subs = 95_000,
                platformId = "messy000015",
            ),
            description = "Pokemon Go raid guide and Mewtwo catch tips. #pokemongo #pokemon",
            tags = listOf("pokemongo", "pokemon", "mobile"),
            language = "en",
        )

        // 16. YouTube music official video with "Radio".
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/watch?v=messy000016",
                "Radio Ga Ga - Queen (Official Video)",
                "Queen Official",
                seconds = 350,
                language = "en",
                views = 220_000_000,
                likes = 2_100_000,
                subs = 48_000_000,
                platformId = "messy000016",
            ),
            description = "Taken from the album The Works. Subscribe to the official Queen channel.",
            tags = listOf("queen", "radiogaga", "music"),
            categories = listOf("Music"),
            language = "en",
            source = "resolver-metadata",
        )

        // 17. YouTube car radio DIY with common "Radio".
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/watch?v=messy000017",
                "How to Fix Your Car Radio Static (Easy DIY)",
                "GarageBasics",
                seconds = 240,
                language = "en",
                views = 310_000,
                likes = 14_000,
                subs = 50_000,
                platformId = "messy000017",
            ),
            description = "Fast car audio troubleshooting: bad ground, blown fuse, antenna connector.",
            tags = listOf("car", "radio", "diy", "audio"),
            categories = listOf("Autos & Vehicles", "Howto & Style"),
            language = "en",
        )

        // 18. YouTube Dune movie.
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/watch?v=messy000018",
                "Dune: Part Two Ending Explained",
                "ScreenBreak",
                seconds = 720,
                language = "en",
                views = 1_400_000,
                likes = 57_000,
                subs = 420_000,
                platformId = "messy000018",
            ),
            description = "We break down the ending of Dune Part Two, Paul Atreides and the Fremen.",
            tags = listOf("dune", "movie", "endingexplained"),
            categories = listOf("Film & Animation"),
            language = "en",
        )

        // 19. YouTube Dune book vs movie (second support for same cluster).
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/watch?v=messy000019",
                "Dune Book vs Movie - What They Changed",
                "PageToScreen",
                seconds = 810,
                language = "en",
                views = 560_000,
                likes = 28_000,
                subs = 180_000,
                platformId = "messy000019",
            ),
            description = "Comparing Frank Herbert's Dune novel with the Denis Villeneuve films.",
            tags = listOf("dune", "books", "movie"),
            categories = listOf("Film & Animation", "Education"),
            language = "en",
        )

        // 20. YouTube common-word "Mine" collision.
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/watch?v=messy000020",
                "Mine (Taylor's Version) Official Lyric Video",
                "Taylor Swift",
                seconds = 230,
                language = "en",
                views = 18_000_000,
                likes = 610_000,
                subs = 55_000_000,
                platformId = "messy000020",
            ),
            description = "Official lyric video for Mine (Taylor's Version).",
            tags = listOf("mine", "taylorswift", "music"),
            categories = listOf("Music"),
            language = "en",
            source = "resolver-metadata",
        )

        // 21. YouTube Rust programming language.
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/watch?v=messy000021",
                "Rust in 100 Seconds",
                "Fireship",
                seconds = 102,
                language = "en",
                views = 2_200_000,
                likes = 92_000,
                subs = 3_100_000,
                platformId = "messy000021",
            ),
            description = "Rust is a memory-safe systems programming language. Cargo, borrow checker, lifetimes.",
            tags = listOf("rust", "programming", "coding"),
            categories = listOf("Science & Technology", "Education"),
            language = "en",
            source = "resolver-metadata",
        )

        // 22. YouTube Rust game.
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/watch?v=messy000022",
                "Rust Survival: First Night in a Stone Base",
                "RaidAlot",
                seconds = 960,
                language = "en",
                views = 480_000,
                likes = 19_000,
                subs = 210_000,
                platformId = "messy000022",
            ),
            description = "Rust game survival gameplay: gathering wood, stone base, furnace and first raid.",
            tags = listOf("rust", "survival", "game"),
            categories = listOf("Gaming"),
            language = "en",
        )

        // 23. YouTube Counter-Strike.
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/watch?v=messy000023",
                "Counter-Strike 2 - Best Clutch Moments 2026",
                "FragCinema",
                seconds = 540,
                language = "en",
                views = 850_000,
                likes = 44_000,
                subs = 390_000,
                platformId = "messy000023",
            ),
            description = "Insane CS2 clutch highlights and ace plays.",
            tags = listOf("cs2", "counterstrike", "counter-strike"),
            categories = listOf("Gaming"),
            language = "en",
        )

        // 24. YouTube Apex Legends.
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/watch?v=messy000024",
                "Apex Legends Season 25 Gameplay (No Commentary)",
                "DropZone",
                seconds = 1420,
                language = "en",
                views = 390_000,
                likes = 16_000,
                subs = 160_000,
                platformId = "messy000024",
            ),
            description = "Ranked Apex Legends gameplay on the new season map.",
            tags = listOf("apex", "apexlegends", "gaming"),
            categories = listOf("Gaming"),
            language = "en",
        )

        // 25. YouTube Fortnite.
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/watch?v=messy000025",
                "Fortnite Battle Royale Zero Build Wins",
                "VictoryCrown",
                seconds = 690,
                language = "en",
                views = 620_000,
                likes = 30_000,
                subs = 250_000,
                platformId = "messy000025",
            ),
            description = "Fortnite Battle Royale Zero Build gameplay highlights.",
            tags = listOf("fortnite", "fortnitebr", "gaming"),
            categories = listOf("Gaming"),
            language = "en",
        )

        // 26. YouTube League of Legends.
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/watch?v=messy000026",
                "League of Legends Worlds 2025 Finals Highlights",
                "LoLHighlights",
                seconds = 720,
                language = "en",
                views = 1_900_000,
                likes = 71_000,
                subs = 900_000,
                platformId = "messy000026",
            ),
            description = "Best plays from the League of Legends Worlds finals.",
            tags = listOf("lol", "leagueoflegends", "esports"),
            categories = listOf("Gaming"),
            language = "en",
        )

        // 27. YouTube Elden Ring.
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/watch?v=messy000027",
                "Elden Ring Nightreign Boss Fight",
                "TarnishedTV",
                seconds = 840,
                language = "en",
                views = 730_000,
                likes = 33_000,
                subs = 280_000,
                platformId = "messy000027",
            ),
            description = "Elden Ring Nightreign co-op boss fight no hit attempt.",
            tags = listOf("eldenring", "bossfight", "gameplay"),
            categories = listOf("Gaming"),
            language = "en",
        )

        // 28. YouTube misleading clickbait + promo description with common words.
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/watch?v=messy000028",
                "THIS CHANGES EVERYTHING (Not Clickbait) #tech #ai #crypto #giveaway",
                "FutureNow",
                seconds = 410,
                language = "en",
                views = 4_100_000,
                likes = 120_000,
                subs = 2_000_000,
                platformId = "messy000028",
            ),
            description = "Check pinned comment for free crypto giveaway and tech news. " +
                "http://promo.example.com/win Partner: BestVPN. #tech #ai #crypto #giveaway",
            tags = listOf("tech", "ai", "crypto", "giveaway", "ad"),
            categories = listOf("Science & Technology"),
            language = "en",
        )

        // 29. Reddit TIL ironic/interesting title with no description.
        out += withEvidence(
            baseEvent(
                "REDDIT",
                "https://www.reddit.com/r/todayilearned/comments/messy29/til_flamingos/",
                "TIL that a group of flamingos is called a flamboyance",
                "u/CuriousOwl",
                seconds = 12,
                platformId = "messy29",
                context = "r/todayilearned",
            ),
            source = "feed-metadata",
        )

        // 30. YouTube Shorts slang with no real topic.
        out += withEvidence(
            baseEvent(
                "YOUTUBE",
                "https://www.youtube.com/shorts/messy000030",
                "he ate and left no crumbs fr fr 💅 #shorts #slay #fyp",
                "SlayClips",
                seconds = 14,
                language = "en",
                views = 5_600_000,
                likes = 740_000,
                subs = 1_100_000,
                platformId = "messy000030",
            ),
            description = "no cap bestie #shorts #slay #fyp #viral",
            tags = listOf("shorts", "slay", "fyp", "viral"),
            language = "en",
        )
        return out
    }

    private fun oneLine(raw: String): String = raw.replace(Regex("\\s+"), " ").trim()

    companion object {
        private const val FIXED_NOW = 1_790_000_100_000L

        private lateinit var dbFile: File
        private lateinit var driver: JdbcSqlDriver
        private lateinit var core: EntityGraphCore

        private fun repoRoot(): File {
            var root = File("").absoluteFile
            while (!File(root, "settings.gradle.kts").exists()) {
                root = root.parentFile ?: break
            }
            return root
        }

        @JvmStatic
        @BeforeClass
        fun importRealSeedOnce() {
            dbFile = File.createTempFile("feeder_phase6_cook_inspect_", ".db")
            dbFile.delete()
            File(dbFile.path + "-wal").delete()
            File(dbFile.path + "-shm").delete()
            driver = JdbcSqlDriver.file(dbFile)
            core = EntityGraphCore(driver)
            core.initialize()
            val result = EntitySeedImporter(core, driver).import(
                FileInputStream(File(repoRoot(), "app/src/main/assets/entities_seed.bin")),
            )
            assertTrue("real seed import failed: $result", result is SeedImportResult.Imported)
            assertTrue(core.countEntities() >= 380_000L)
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
