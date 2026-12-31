package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import kotlin.random.Random

/**
 * Shuffled-deck random subreddit rotation for open Reddit discovery.
 *
 *  - SFW and NSFW communities live in strictly separate pools; SFW draws can
 *    never return an over-18 or known-NSFW community.
 *  - The SFW pool is a curated, orthogonal, video-friendly set spanning
 *    science, space, engineering, nature, history, travel, food, music, film,
 *    gaming, sports, outdoors, crafts, restoration, tech and more (230+).
 *  - Drawing is a Fisher-Yates shuffled-deck exhaustion cycle: each name is
 *    used once per cycle, and a rolling cooldown of the last [COOLDOWN_SIZE]
 *    used names is honored before any name repeats. The worker/store persists
 *    the remaining deck + cooldown so process restarts do not replay the set.
 *  - A failed/empty subreddit is excluded and replaced by a brand-new draw
 *    ([Deck.drawReplacement]), never by the last working name.
 *
 * Pure JVM and deterministic for a supplied [Random].
 */
object SubredditDeckPolicy {

    const val SFW_POOL_SIZE: Int = 1200

    /** SFW tag tokens that strongly indicate video/clip communities in the bundled index. */
    private val VIDEO_TAG_TOKENS: Set<String> = setOf(
        "video", "videos", "vid", "vids", "clip", "clips", "footage", "gifs", "gif",
        "highlight", "highlights", "movies", "movie", "animation", "anime", "dashcam",
        "drone", "timelapse", "combatfootage", "mechanical_gifs", "mp4", "gifv",
    )

    private fun isVideoTagged(entry: SubredditEntry): Boolean =
        entry.keywords.substringBefore(' ')
            .lowercase()
            .split(',')
            .any { it.trim() in VIDEO_TAG_TOKENS }

    private val SFW_EXTRA_BLOCKLIST: List<String> = listOf(
        "porn", "nsfw", "gonewild", "onlyfans", "hentai", "sex", "sexy", "nude", "naked",
        "boobs", "tits", "titties", "ass", "milf", "upskirt", "lingerie", "bikini", "celebs",
        "celebrity", "curvy", "thick", "ebony", "femboy", "transfem", "bbw", "jerk",
        "cum", "fetish", "bdsm", "escort", "stripper", "camgirl", "fap", "butt", "booty",
        "thigh", "babe",
        // Obvious NSFW/edge tokens that some public bank rows are missing
        // over_18 flags for (default open discovery must stay safe).
        "incest", "3some", "threesome", "cuckold", "swinger", "orgy", "rape",
        "gore", "guro", "beheading", "disturbing", "yogapants", "fnia",
        "loli", "shota", "pedo", "leak",
        // Profanity / war-gore / personal dump community names observed in
        // the open pool audit (not suitable for default open discovery).
        "fuckyou", "combatfootage", "ukraine", "warporn", "liveleak",
    )

    /**
     * Piracy / link-dump / directory / low-quality community names excluded
     * from the default open-discovery pool (never from explicit user scopes).
     */
    private val LOW_QUALITY_NAME_REGEX = Regex(
        """(?i)(fullmovies?|fullmovieson|watchmovies?|moviesonline|movieonline|fullmovieswatchonline|123movies|fmovies|soap2day|""" +
            """fullmoviesonsockshare|freemoviesonline|moviestream|dvdcollection|fullmoviegifs|fulllengthfilms|""" +
            """animepiracy|digitalpiracy|gamepiracy|piracy|torrents?|warez|keygen|opendirectories|""" +
            """linkdump|wallpaperdump|tiktokdump|movieleaks|tvleaks|leaks?$|""" +
            """bestoftheinternet|best_favs|my_best_favs|favsdump)""",
    )

    private val OF_SUFFIX_REGEX = Regex(""".*[a-z]OF$""")

    /** Per-category ceiling for open-pool balance (General/Movies & TV no longer dominate). */
    const val OPEN_CATEGORY_CAP: Int = 60

    internal fun isUnsafeName(name: String): Boolean {
        val lower = name.lowercase()
        if (RedditNsfwPolicy.isKnownSfwEdgeName(name)) return false
        if (OF_SUFFIX_REGEX.matches(name)) return true
        return SFW_EXTRA_BLOCKLIST.any { token ->
            if (token == "ass") {
                lower == "ass" || lower.startsWith("ass") && !lower.startsWith("assass") ||
                    lower.endsWith("ass") || lower.contains("_ass")
            } else {
                lower.contains(token)
            }
        }
    }

    internal fun isLowQualityCommunity(name: String): Boolean =
        LOW_QUALITY_NAME_REGEX.containsMatchIn(name)

    private fun isSafeAndQuality(entry: SubredditEntry): Boolean =
        !isUnsafeName(entry.name) && !isLowQualityCommunity(entry.name) && !entry.over18
    const val NSFW_POOL_SIZE: Int = 80
    const val SFW_MIN_SUBSCRIBERS: Long = 10_000L
    /** Minimum video-first pool size before falling back to generic SFW rows. */
    private const val MIN_OPEN_POOL: Int = 120
    const val NSFW_MIN_SUBSCRIBERS: Long = 10_000L

    /** Rolling cooldown window persisted across fetches (40-60 recently used). */
    const val COOLDOWN_SIZE: Int = 60

    /** Maximum distinct subreddit slots drawn for one Reddit fetch batch. */
    const val MAX_DECK_SLOTS_PER_FETCH: Int = 10

    /**
     * Curated SFW video-friendly communities (all public, non-adult, active).
     * Deliberately spans many orthogonal domains so open discovery never
     * collapses into the same handful of subreddits.
     */
    val CURATED_SFW_SUBREDDITS: List<String> = listOf(
        // Science, physics, experiments
        "science", "askscience", "Physics", "PhysicsGifs", "chemistry",
        "chemicalreactiongifs", "EverythingScience", "materials", "microscopy",
        "Biology", "geology", "rockhounding", "space",
        // Space & astronomy
        "spaceporn", "Astronomy", "astrophotography", "astrophysics", "nasa",
        "SpaceX", "blueorigin", "spaceflight", "KerbalSpaceProgram", "telescopes",
        "iss", "Mars", "cosmology", "jameswebb",
        // Engineering, mechanics, hardware
        "engineering", "mechanical_gifs", "EngineeringPorn", "MachinePorn",
        "tools", "specialeffects", "machining", "Machinists", "welding",
        "metalworking", "blacksmith", "Blacksmith", "woodworking", "turning",
        "Woodcarving", "Scrollsaw", "whittling", "greenwoodworking", "3Dprinting",
        "3Dprintinggifs", "functionalprint", "robotics", "electronics",
        "AskElectronics", "arduino", "raspberry_pi", "homelab", "selfhosted",
        "buildapc", "pcmasterrace", "battlestations", "mechanicalkeyboards",
        "hardware", "technology", "vintagecomputing", "retrocomputing",
        "computerhistory", "gamecollecting", "retrogaming", "emulation",
        "linux", "unixporn", "programming", "coding", "learnprogramming",
        "gamedev", "python", "javascript", "kotlin",
        // Nature, wildlife, animals, pets
        "Nature", "natureismetal", "wildlife", "birding", "birdwatching",
        "Ornithology", "birdpics", "animalsbeingderps", "animalsbeingbros",
        "AnimalsBeingGeniuses", "animalsdoingstuff", "Aww", "awwgifs", "cats",
        "catvideos", "CatGifs", "CatAdvice", "dogs", "dogvideos", "DogGifs",
        "puppies", "lookatmydog", "DogTraining", "funnyanimals", "zoomies",
        "StartledCats", "GuineaPigs", "rabbits", "parrots", "reptiles",
        "BeardedDragons", "leopardgeckos", "tarantulas", "marinebiology",
        "oceanography", "jumpingspiders", "entomology",
        // Outdoors, travel, geography
        "EarthPorn", "LandscapePhotography", "travel", "travelvideos", "hiking",
        "camping", "CampingandHiking", "backpacking", "ultralight", "Bushcraft",
        "survival", "foraging", "mycology", "MushroomGrowers", "gardening",
        "vegetablegardening", "IndoorGarden", "houseplants", "Bonsai",
        "Permaculture", "homestead", "Hydroponics", "aquaponics", "beekeeping",
        "MapPorn", "geography", "urbanplanning", "urbanhell", "CityPorn",
        "ArchitecturePorn", "architecture", "AbandonedPorn", "InfrastructurePorn",
        // Water & ocean
        "ocean", "oceans", "aquariums", "Aquariums", "plantedtank", "reefkeeping",
        "scuba", "diving", "freediving", "spearfishing", "fishing", "FlyFishing",
        "kayaking", "whitewater", "sailing", "sailingvideos", "boats", "tallships",
        // History & archaeology
        "history", "AskHistorians", "todayilearned", "HistoryPorn", "archaeology",
        "ArtifactPorn", "ancienthistory", "ancientrome", "ancientegypt",
        "medievalhistory", "paleontology", "fossils", "Dinosaurs",
        // Transport
        "aviation", "flying", "planes", "fighterjets", "helicopters", "motorcycles",
        "cars", "MechanicAdvice", "cartalk",
        "trains", "modeltrains", "railroading", "trams", "bicycling", "bikeworld",
        // Food & cooking
        "cooking", "Cooking", "recipes", "GifRecipes", "FoodPorn", "FoodVideos",
        "Breadit", "Baking", "Sourdough", "pizza", "ramen", "sushi", "steak",
        "BBQ", "smoking", "grilling", "Cocktails", "mixology", "coffee", "Coffee",
        "espresso", "tea", "fermentation", "Fermentation", "pickling", "Canning",
        "HotPeppers", "spicy", "streetfood", "eatcheapandhealthy",
        // Art, crafts, restoration, textiles
        "Art", "ArtisanVideos", "painting", "Watercolor", "Learnart", "drawing",
        "SketchDaily", "IDAP", "ArtHistory", "restoration", "leathercraft",
        "Leathercraft", "bookbinding", "origami", "calligraphy", "embroidery",
        "knitting", "crochet", "weaving", "sewing", "quilting", "somethingimade",
        "crafts", "DIY", "HowTo", "learnuselesstalents", "oddlysatisfying",
        "mildlysatisfying", "OddlySatisfying",
        // Music
        "music", "Music", "listentothis", "WeAreTheMusicMakers", "Guitar",
        "GuitarLessons", "Bass", "piano", "Jazz", "drums", "drumming",
        "synthesizers", "modular", "edmproduction", "classicalmusic", "opera",
        "choir", "hiphopheads", "vinyl", "Vinyl",
        // Film, photography, visual arts
        "movies", "MovieDetails", "TrueFilm", "Filmmakers", "filmmaking",
        "cinematography", "visualeffects", "VFX", "editing", "VideoEditing",
        "Screenwriting", "photography", "AskPhotography", "photojournalism",
        "analog", "filmphotography", "Darkroom", "StreetPhotography",
        // Gaming & puzzles
        "gaming", "Games", "gamingvideos", "pcgaming", "Minecraft",
        "MinecraftBuilds", "MinecraftCommands", "redstone", "Terraria", "factorio",
        "dwarffortress", "RimWorld", "StardewValley", "animalcrossing",
        "Breath_of_the_Wild", "zelda", "Eldenring", "darksouls", "speedrun",
        "speedrunning", "RetroGaming", "pinball", "Pinball", "chess",
        "chessbeginners", "chesspuzzles", "boardgames", "BoardGames", "DnD",
        "DungeonsAndDragons", "warhammer", "warhammer40k", "MagicTCG", "pokemon",
        "PokemonTCG", "yugioh", "cosplay", "cosplayers",
        // Comedy, reactions, oddities
        "funny", "videos", "StandUpComedy", "standupcomedy", "comedy",
        "ContagiousLaughter", "PerfectTiming", "WatchPeopleDieInside",
        "Wellthatsucks", "therewasanattempt", "CatastrophicFailure",
        "holdmybeer", "holdmycatnip", "Whatcouldgowrong", "instantregret",
        "yesyesyesyesno", "nononoyes", "maybemaybemaybe", "nextfuckinglevel",
        "Damnthatsinteresting", "interestingasfuck", "blackmagicfuckery",
        "woahdude", "gifs", "gifsthatkeepongiving", "BetterEveryLoop",
        "educationalgifs", "oddlyterrifying", "UnresolvedMysteries",
        // Sports & movement
        "sports", "soccer", "football", "nba", "basketball", "Baseball", "hockey",
        "nfl", "formula1", "motorsports", "MotoGP", "rally", "drifting",
        "mountainbiking", "MTB", "bmx", "skateboarding", "NewSkaters",
        "snowboarding", "skiing", "icehockey", "climbing", "bouldering",
        "parkour", "gymnastics", "martialarts", "boxing", "MMA", "wrestling",
        "tennis", "tabletennis", "badminton", "swimming", "triathlon", "running",
        "trailrunning", "bodyweightfitness", "Fitness", "weightroom",
        "powerlifting", "olympicweightlifting", "crossfit", "strongman", "yoga",
    ).distinctBy { it.lowercase() }

    /** Curated NSFW names used only when the user explicitly allows Reddit NSFW. */
    val CURATED_NSFW_SUBREDDITS: List<String> = listOf(
        "gonewild", "gonewildaudio", "gonewildcouples", "gonewild30plus",
        "gonewildcurvy", "gonewildcd", "asiansgonewild", "nsfw", "nsfw_gif",
        "nsfw_gifs", "nsfwhardcore", "nsfwcyoa", "nsfwfunny", "nsfwhumor",
        "nsfwoutfits", "nsfwcostumes", "nsfwallows", "rule34", "rule34video",
        "rule34cartoons", "rule34_comics", "porn", "porn_gifs", "pornvids",
        "porninfifteenseconds", "porngifs", "biggerthanyouthought", "burstingout",
        "cleavage", "downblouse", "upskirt", "realgirls", "jilling",
        "gettingherselfoff", "anal", "blowjobs", "boobies", "boobs", "tittydrop",
        "nudes", "hentai", "hentai_gif", "assgods", "asstastic", "bdsm",
        "bondage", "dirtysnapchat", "exxxtras", "passionx", "adultgifs",
        "sexsells", "slutwife", "onlyfans", "onlyfansgirls", "tiktoknsfw",
        "yiff", "furryyiff", "bulges", "girlsfinishingthejob",
    ).distinctBy { it.lowercase() }

    private val SUBREDDIT_URL_REGEX = Regex("""/r/([A-Za-z0-9_]+)""", RegexOption.IGNORE_CASE)

    /** Subreddit slug of a Reddit page URL ("" for anything else). */
    fun subredditNameOf(pageUrl: String): String =
        SUBREDDIT_URL_REGEX.find(pageUrl)?.groupValues?.getOrNull(1).orEmpty()

    /** Curated SFW entries merged with known public metadata; never over18. */
    fun sfwPool(entries: List<SubredditEntry> = emptyList()): List<SubredditEntry> {
        val byName = entries.associateBy { it.name.lowercase() }
        val nsfwNames = CURATED_NSFW_SUBREDDITS.mapTo(HashSet()) { it.lowercase() }
        val seen = HashSet<String>()
        val out = ArrayList<SubredditEntry>(SFW_POOL_SIZE)
        for (name in CURATED_SFW_SUBREDDITS) {
            val lower = name.lowercase()
            if (lower.contains('?')) continue
            if (!seen.add(lower)) continue
            if (lower in nsfwNames || RedditNsfwPolicy.isKnownNsfwSubreddit(name) || isUnsafeName(name)) continue
            val metadata = byName[lower]
            if (metadata != null && metadata.over18) continue
            out += metadata ?: SubredditEntry(name = name, category = "Curated", over18 = false)
        }
        // Augment with video-tagged SFW communities from the bundled index
        // (larger fresh pool keeps long-lived seen-URL dedupe from starving the
        // curated 400-subreddit set), then fill any remaining slots with top
        // SFW communities.
        if (entries.isNotEmpty()) {
            val extras = topBySubscribers(
                entries = entries,
                limit = (SFW_POOL_SIZE - out.size).coerceAtLeast(0),
                predicate = { entry ->
                    val lower = entry.name.lowercase()
                    lower !in seen && lower !in nsfwNames &&
                        entry.subscribers >= SFW_MIN_SUBSCRIBERS &&
                        !entry.over18 && !RedditNsfwPolicy.isKnownNsfwSubreddit(entry.name) &&
                        !isUnsafeName(entry.name) && isVideoTagged(entry)
                },
            )
            out += extras
            for (e in extras) seen += e.name.lowercase()
        }
        if (out.size < SFW_POOL_SIZE && entries.isNotEmpty()) {
            val extras = topBySubscribers(
                entries = entries,
                limit = SFW_POOL_SIZE - out.size,
                predicate = { entry ->
                    val lower = entry.name.lowercase()
                    lower !in seen && lower !in nsfwNames &&
                        entry.subscribers >= SFW_MIN_SUBSCRIBERS &&
                        !entry.over18 && !RedditNsfwPolicy.isKnownNsfwSubreddit(entry.name) &&
                        !isUnsafeName(entry.name)
                },
            )
            out += extras
        }
        return out
    }

    /**
     * Video-first SFW pool for empty-menu open Reddit discovery:
     *  - curated SFW communities that are video-tagged in the bundled index,
     *  - plus video-tagged SFW communities from the full bundled bank, capped
     *    per category so one huge category (e.g. Movies & TV) cannot dominate,
     *  - plus curated entries missing from the index / not yet tagged, then a
     *    top-SFW fallback only if the pool would otherwise be too small.
     * Every row is SFW; NSFW stays in its own opt-in pool.
     */
    fun openPool(entries: List<SubredditEntry> = emptyList()): List<SubredditEntry> {
        if (entries.isEmpty()) return sfwPool(emptyList())
        val byName = entries.associateBy { it.name.lowercase() }
        val nsfwNames = CURATED_NSFW_SUBREDDITS.mapTo(HashSet()) { it.lowercase() }
        val seen = HashSet<String>()
        val out = ArrayList<SubredditEntry>(SFW_POOL_SIZE)
        val perCategory = HashMap<String, Int>()
        fun safe(entry: SubredditEntry): Boolean {
            val lower = entry.name.lowercase()
            return lower !in nsfwNames &&
                !RedditNsfwPolicy.isKnownNsfwSubreddit(entry.name) &&
                isSafeAndQuality(entry)
        }
        fun add(entry: SubredditEntry, categoryCap: Int = OPEN_CATEGORY_CAP): Boolean {
            if (out.size >= SFW_POOL_SIZE) return false
            val lower = entry.name.lowercase()
            if (lower in seen) return false
            val category = entry.category.ifBlank { "General" }
            val count = perCategory[category] ?: 0
            // Curated anchors missing from a sparse bank are not bank rows and
            // stay exempt from the per-category bank cap.
            if (categoryCap > 0 && category != "Curated" && count >= categoryCap) return false
            seen += lower
            out += entry
            perCategory[category] = count + 1
            return true
        }
        // 1. Curated video-tagged communities (orthogonal curated domains).
        for (name in CURATED_SFW_SUBREDDITS) {
            val lower = name.lowercase()
            val metadata = byName[lower]
            if (metadata != null) {
                if (safe(metadata) && isVideoTagged(metadata)) add(metadata)
            } else if (safe(SubredditEntry(name = name, category = "Curated"))) {
                // Missing from the bank: keep curated anchor with a video tag.
                add(
                    SubredditEntry(
                        name = name,
                        category = "Curated",
                        keywords = "video",
                        subscribers = SFW_MIN_SUBSCRIBERS,
                    ),
                )
            }
        }
        // 2. Video-tagged SFW communities from the full bank, category-capped
        //    so General/Movies & TV cannot crowd out Science/Nature/Tech/etc.
        val candidates = entries.asSequence()
            .filter { entry ->
                entry.subscribers >= SFW_MIN_SUBSCRIBERS &&
                    safe(entry) && isVideoTagged(entry) &&
                    entry.name.lowercase() !in seen
            }
            .sortedByDescending { it.subscribers }
        for (entry in candidates) {
            if (out.size >= SFW_POOL_SIZE) break
            add(entry)
        }
        // 3. Fill any remaining slots from curated SFW entries even if under-tagged,
        //    then top SFW bank entries so a sparse/old asset never dead-ends.
        if (out.size < SFW_POOL_SIZE) {
            for (name in CURATED_SFW_SUBREDDITS) {
                if (out.size >= SFW_POOL_SIZE) break
                val entry = byName[name.lowercase()] ?: SubredditEntry(name = name, category = "Curated")
                if (safe(entry)) add(entry)
            }
        }
        if (out.size < MIN_OPEN_POOL && entries.isNotEmpty()) {
            val extras = topBySubscribers(
                entries = entries,
                limit = SFW_POOL_SIZE - out.size,
                predicate = { entry ->
                    entry.subscribers >= SFW_MIN_SUBSCRIBERS &&
                        safe(entry) && entry.name.lowercase() !in seen
                },
            )
            for (entry in extras) add(entry, categoryCap = 0)
        }
        return out
    }

    /** Separate NSFW pool, only ever drawn when the user allows Reddit NSFW. */
    fun nsfwPool(entries: List<SubredditEntry> = emptyList()): List<SubredditEntry> {
        val byName = entries.associateBy { it.name.lowercase() }
        val seen = HashSet<String>()
        val out = ArrayList<SubredditEntry>(NSFW_POOL_SIZE)
        for (name in CURATED_NSFW_SUBREDDITS) {
            val lower = name.lowercase()
            if (!seen.add(lower)) continue
            val metadata = byName[lower]
            out += metadata?.takeIf { it.over18 }?.copy(over18 = true)
                ?: SubredditEntry(name = name, category = "NSFW", over18 = true)
        }
        if (out.size < NSFW_POOL_SIZE && entries.isNotEmpty()) {
            val extras = topBySubscribers(
                entries = entries,
                limit = NSFW_POOL_SIZE - out.size,
                predicate = { entry ->
                    val lower = entry.name.lowercase()
                    lower !in seen && entry.subscribers >= NSFW_MIN_SUBSCRIBERS &&
                        (entry.over18 || RedditNsfwPolicy.isKnownNsfwSubreddit(entry.name))
                },
            )
            out += extras
        }
        return out
    }

    /**
     * Bounded O(n log k) top-subscriber scan; avoids sorting the entire
     * 138k-row bundled metadata index every Reddit fetch.
     */
    private fun topBySubscribers(
        entries: List<SubredditEntry>,
        limit: Int,
        predicate: (SubredditEntry) -> Boolean,
    ): List<SubredditEntry> {
        if (limit <= 0) return emptyList()
        val heap = java.util.PriorityQueue<SubredditEntry>(
            limit + 1,
            compareBy<SubredditEntry> { it.subscribers },
        )
        val seenLower = HashSet<String>()
        for (entry in entries) {
            if (!predicate(entry)) continue
            val lower = entry.name.lowercase()
            if (!seenLower.add(lower)) continue
            if (heap.size < limit) {
                heap.add(entry)
            } else if (entry.subscribers > (heap.peek()?.subscribers ?: Long.MIN_VALUE)) {
                heap.poll()
                heap.add(entry)
            }
        }
        return heap.sortedByDescending { it.subscribers }
    }

    /** How many distinct subreddit slots a Reddit fetch should draw. */
    fun deckSlotCount(limit: Int, freeShare: Double = 1.0): Int {
        if (limit <= 0) return 0
        val share = if (freeShare.isFinite()) freeShare.coerceIn(0.0, 1.0) else 1.0
        if (share <= 0.0) return 0
        val raw = (limit * share / 8.0).toInt().coerceAtLeast(4)
        return raw.coerceAtMost(MAX_DECK_SLOTS_PER_FETCH).coerceAtMost(limit)
    }

    /**
     * Pure shuffled-deck state for one fetch. Thread-safe for concurrent slot
     * jobs; [remainingSfwNames]/[remainingNsfwNames] can be persisted by a
     * store between fetches, and [drawnNames] feed the rolling cooldown.
     */
    class Deck(
        sfwPool: List<SubredditEntry>,
        nsfwPool: List<SubredditEntry> = emptyList(),
        cooldown: Collection<String> = emptySet(),
        private val random: Random = Random.Default,
        remainingSfw: Collection<String> = emptyList(),
        remainingNsfw: Collection<String> = emptyList(),
        failedSubreddits: Collection<String> = emptySet(),
    ) {
        private val cooldownSet: Set<String> = (cooldown + failedSubreddits)
            .map { it.trim().removePrefix("r/").lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
        private val failedSet: Set<String> = failedSubreddits
            .map { it.trim().removePrefix("r/").trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()

        private val sfwNames: List<String> = sfwPool
            .asSequence()
            .map { it.name.trim().lowercase() }
            .filter {
                it.isNotEmpty() && it !in CURATED_NSFW_LOWER &&
                    !RedditNsfwPolicy.isKnownNsfwSubreddit(it)
            }
            .distinct()
            .toList()
        private val sfwSet: Set<String> = sfwNames.toSet()

        private val nsfwNames: List<String> = nsfwPool
            .asSequence()
            .map { it.name.trim().lowercase() }
            .filter { it.isNotEmpty() && it !in sfwSet }
            .distinct()
            .toList()
        private val nsfwSet: Set<String> = nsfwNames.toSet()

        private val sfwQueue = ArrayDeque<String>()
        private val nsfwQueue = ArrayDeque<String>()
        private val drawn = LinkedHashSet<String>()
        private val usedThisDeck = HashSet<String>()

        init {
            loadQueue(sfwQueue, remainingSfw, sfwNames)
            loadQueue(nsfwQueue, remainingNsfw, nsfwNames)
        }

        private fun loadQueue(
            queue: ArrayDeque<String>,
            saved: Collection<String>,
            pool: List<String>,
        ) {
            val poolSet = pool.toSet()
            // Restored queues must honor persisted cooldown + failed entries.
            val restored = saved.asSequence()
                .map { it.trim().removePrefix("r/").lowercase() }
                .filter { it in poolSet && it !in cooldownSet && it !in failedSet }
                .distinct()
                .toList()
            if (restored.isNotEmpty()) {
                // Newly added pool entries (e.g. expanded SFW pool) were never
                // visited: serve them first, then continue the restored cycle.
                val restoredSet = restored.toSet()
                val additions = pool.asSequence()
                    .filter { it !in restoredSet && it !in cooldownSet && it !in failedSet }
                    .shuffled(random)
                    .toList()
                queue.addAll(restored)
                queue.addAll(additions)
            } else if (pool.isNotEmpty()) {
                refillCycle(queue, pool)
            }
        }

        /**
         * Builds one full shuffled-deck cycle: names NOT in cooldown come
         * first (Fisher-Yates shuffled), recently used names come last so a
         * term/community cannot repeat until the deck is exhausted.
         */
        private fun refillCycle(
            queue: ArrayDeque<String>,
            pool: List<String>,
            extraAvoid: Set<String> = emptySet(),
        ) {
            val avoid = cooldownSet + usedThisDeck + extraAvoid
            val fresh = pool.filter { it !in avoid }.shuffled(random)
            val deferred = pool.filter { it in avoid }.shuffled(random)
            queue.addAll(fresh)
            queue.addAll(deferred)
        }

        private fun draw(
            queue: ArrayDeque<String>,
            pool: List<String>,
            poolSet: Set<String>,
            blocked: Set<String> = emptySet(),
        ): String? {
            if (pool.isEmpty()) return null
            var guard = 0
            val limit = pool.size * 4 + 16
            while (guard++ < limit) {
                if (queue.isEmpty()) {
                    // Deck cycle exhausted: start a new one, keeping the most
                    // recently drawn names deferred to its tail.
                    val extraAvoid = if (usedThisDeck.size >= pool.size) {
                        val recent = drawn.toList().takeLast(COOLDOWN_SIZE).toSet()
                        usedThisDeck.clear()
                        recent
                    } else {
                        emptySet()
                    }
                    refillCycle(queue, pool, extraAvoid)
                    if (queue.isEmpty()) return null
                }
                val name = queue.removeFirst()
                if (name !in poolSet) continue
                if (name in blocked || name in cooldownSet || name in failedSet) {
                    // Failed/excluded/cooling subreddit: never dispatched again
                    // by this deck instance.
                    continue
                }
                if (name in usedThisDeck) {
                    // A partially restored cycle should never duplicate a name
                    // within the same fetch; skip it if encountered.
                    continue
                }
                usedThisDeck += name
                drawn += name
                return name
            }
            return null
        }

        /** Distinct random SFW subreddit; never an over18/known-NSFW name. */
        @Synchronized
        fun drawSfw(): String? = draw(sfwQueue, sfwNames, sfwSet)

        /** Distinct random NSFW subreddit (only when user allows it). */
        @Synchronized
        fun drawNsfw(): String? = draw(nsfwQueue, nsfwNames, nsfwSet)

        /**
         * Draws a unique subreddit, preferring a query/category-matched
         * candidate when it is available in the appropriate pool and not on
         * cooldown/used/excluded. Falls back to a normal shuffled-deck draw
         * with [exclude] blocked.
         */
        @Synchronized
        fun drawUnique(
            preferred: List<String> = emptyList(),
            wantNsfw: Boolean = false,
            exclude: Collection<String> = emptySet(),
        ): String? {
            val blocked = exclude.mapTo(HashSet()) {
                it.trim().removePrefix("r/").trim().lowercase()
            }.filterTo(HashSet()) { it.isNotEmpty() }
            val pickNsfw = wantNsfw && nsfwNames.isNotEmpty()
            val pool = if (pickNsfw) nsfwNames else sfwNames
            val poolSet = if (pickNsfw) nsfwSet else sfwSet
            val queue = if (pickNsfw) nsfwQueue else sfwQueue
            val avoid = cooldownSet + usedThisDeck + blocked
            for (raw in preferred) {
                val name = raw.trim().removePrefix("r/").trim().lowercase()
                if (name.isEmpty() || name !in poolSet || name in avoid) continue
                queue.remove(name)
                usedThisDeck += name
                drawn += name
                return name
            }
            return draw(queue, pool, poolSet, blocked)
        }

        /**
         * Fresh replacement for a failed/empty subreddit: never returns a name
         * in [exclude] (failed subs and everything already drawn in this deck).
         */
        @Synchronized
        fun drawReplacement(
            exclude: Collection<String>,
            wantNsfw: Boolean = false,
        ): String? {
            val blocked = (exclude + cooldownSet + failedSet).mapTo(HashSet()) {
                it.trim().removePrefix("r/").trim().lowercase()
            }
            val pickNsfw = wantNsfw && nsfwNames.isNotEmpty()
            return if (pickNsfw) {
                draw(nsfwQueue, nsfwNames, nsfwSet, blocked)
            } else {
                draw(sfwQueue, sfwNames, sfwSet, blocked)
            }
        }

        val drawnNames: List<String> get() = drawn.toList()
        val remainingSfwNames: List<String> get() = sfwQueue.toList()
        val remainingNsfwNames: List<String> get() = nsfwQueue.toList()
        val hasNsfwPool: Boolean get() = nsfwNames.isNotEmpty()
    }

    /**
     * Empty-menu direct browse draw: pulls up to [count] unique subreddits
     * straight from the shuffled deck without generating fallback labels or
     * running SubredditMatcher. Honors persisted cooldown/failed exclusions
     * (passed in [exclude]) and never repeats a name within this draw.
     */
    fun drawDirectBrowse(
        deck: Deck,
        count: Int,
        exclude: Collection<String> = emptySet(),
    ): List<String> {
        val target = count.coerceIn(0, 120)
        if (target <= 0) return emptyList()
        val blocked = exclude.mapTo(HashSet()) {
            it.trim().removePrefix("r/").trim().lowercase()
        }.filterTo(HashSet()) { it.isNotEmpty() }
        val out = ArrayList<String>(target)
        repeat(target) {
            val next = deck.drawUnique(
                preferred = emptyList(),
                wantNsfw = false,
                exclude = blocked + out,
            ) ?: return out
            val clean = RedditDiscoveryPolicy.normalizeSubreddit(next)
            if (clean.isEmpty() || clean in out) return@repeat
            out += clean
        }
        return out
    }

    /**
     * Reorders a platform batch so two adjacent Reddit rows never share a
     * subreddit (while another subreddit remains available) and two NSFW
     * Reddit rows are never adjacent. Non-Reddit rows pass through in order.
     */
    fun spreadBySubreddit(items: List<FeedItem>): List<FeedItem> {
        if (items.size < 2) return items
        val out = ArrayList<FeedItem>(items.size)
        val remaining = items.toMutableList()
        var lastSub = ""
        var lastNsfw = false
        while (remaining.isNotEmpty()) {
            val counts = HashMap<String, Int>()
            for (item in remaining) {
                if (!item.source.equals("REDDIT", ignoreCase = true)) continue
                val sub = subredditNameOf(item.pageUrl).lowercase()
                if (sub.isNotEmpty()) counts[sub] = (counts[sub] ?: 0) + 1
            }
            var chosenIndex = -1
            var chosenScore = Int.MIN_VALUE
            var fallbackIndex = -1
            for (index in remaining.indices) {
                val item = remaining[index]
                val isReddit = item.source.equals("REDDIT", ignoreCase = true)
                val sub = if (isReddit) subredditNameOf(item.pageUrl).lowercase() else ""
                val nsfw = if (isReddit) RedditNsfwPolicy.isNsfw(item) else false
                val sameSub = isReddit && sub.isNotEmpty() && sub == lastSub
                val adjacentNsfw = isReddit && nsfw && lastNsfw
                if (sameSub || adjacentNsfw) {
                    if (fallbackIndex < 0) fallbackIndex = index
                    continue
                }
                // Prefer whichever subreddit still has the most items left,
                // so large buckets never strand duplicates at the tail.
                val score = if (isReddit) counts[sub] ?: 0 else Int.MAX_VALUE
                if (score > chosenScore) {
                    chosenScore = score
                    chosenIndex = index
                }
            }
            val pick = if (chosenIndex >= 0) chosenIndex else fallbackIndex
            if (pick < 0) break
            val item = remaining.removeAt(pick)
            out += item
            val isReddit = item.source.equals("REDDIT", ignoreCase = true)
            if (isReddit) {
                lastSub = subredditNameOf(item.pageUrl).lowercase()
                lastNsfw = RedditNsfwPolicy.isNsfw(item)
            } else {
                lastSub = ""
                lastNsfw = false
            }
        }
        return out
    }

    private val CURATED_NSFW_LOWER: Set<String> =
        CURATED_NSFW_SUBREDDITS.mapTo(HashSet()) { it.lowercase() }
}
