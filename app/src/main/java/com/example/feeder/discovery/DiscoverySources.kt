package com.example.feeder.discovery

import com.example.feeder.preference.DiscoveryKeywordGenerator
import kotlin.random.Random

/**
 * Discovery randomness pools for the 5 platforms.
 *
 * At first the user has no preferences, so discovery must be able to surface
 * ANY available video — shorts, long documentaries, lets-plays, vlogs, clips,
 * old archive posts, obscure/low-view uploads. Each platform fetcher picks
 * random entries from these pools per run, so repeated cycles cover wildly
 * different sources, topics, dates and formats.
 *
 * Phase 2.5c change: hardcoded keyword pools are deprecated in favor of
 * [DiscoveryKeywordGenerator], which produces effectively infinite unique,
 * spontaneous search terms. The curated lists below are kept only as a small
 * static supplement so the very first discovery run has something to work
 * with before the random generator takes over. No platform is ever limited
 * to its hardcoded list.
 *
 * Keep all lists public-account / public-endpoint friendly: no login, no
 * API keys.
 */
object DiscoverySources {

    // ------------------------------------------------------------------
    // YouTube — random Invidious search queries. Combined with a random
    // duration filter (short / medium / long / none), random upload-date
    // window, sort order and random result page (1-5), this samples anything
    // from 30s shorts to multi-hour documentaries, including low-view videos.
    // ------------------------------------------------------------------
    val YOUTUBE_QUERIES = listOf(
        "documentary", "full documentary", "short film", "lets play",
        "vlog", "travel vlog", "science explained", "how it's made",
        "cooking tutorial", "gaming highlights", "music video", "live music",
        "wildlife documentary", "space exploration", "history documentary",
        "animation short", "DIY project", "tech review", "podcast clip",
        "stand up comedy", "sports highlights", "city walk 4k", "drone footage",
        "minecraft", "speedrun", "satisfying", "nature relaxation",
        "interview", "explained", "mystery", "true crime documentary",
        "engineering", "physics experiments", "cooking", "street food",
        "recipe", "baking", "coffee", "asmr", "woodworking", "pottery",
        "painting", "drawing", "restoration", "repair", "unboxing", "teardown",
        "timelapse", "slow motion", "dashcam", "road trip", "van life",
        "sailing", "aviation", "train", "motorcycle", "photography",
        "cinematography", "animation", "3d printing", "robotics", "coding",
        "electronics", "chemistry", "biology", "astronomy", "microscope",
        "geology", "ocean", "cave diving", "hiking", "camping", "fishing",
        "gardening", "farming", "aquarium", "pets", "dogs", "cats", "birds",
        "dance", "piano", "guitar", "drumming", "singing", "orchestra",
        "theatre", "magic", "puzzle", "lego", "board games", "chess",
        "movie trailer", "film analysis", "video essay", "lecture", "math",
        "language learning", "urban exploration", "architecture", "history",
        "geography", "cars", "boats", "planes", "space", "night sky",
        "storm", "volcano", "underwater", "desert", "forest", "mountains",
        "street market", "factory", "craftsmanship", "old footage", "archive",
        "random", "clip", "short",
    )

    /**
     * Invidious instances tried in order (same fast-path family as
     * StreamResolver). Verified from the test phone 2026-12-20: the first two
     * answered 200 with JSON; the others are hedged fallbacks (dynamic refresh
     * can add more, bundled seeds always remain).
     */
    val INVIDIOUS_BASES = listOf(
        "https://yt.chocolatemoo53.com",
        "https://invidious.f5.si",
        "https://invidious.tiekoetter.com",
        "https://invidious.nerdvpn.de",
        "https://inv.nadeko.net",
    )

    /** Maps endpoint pool ids to the actual Invidious base they represent. */
    fun invidiousBaseFor(endpointId: String): String? = when (endpointId) {
        "invidious-1" -> INVIDIOUS_BASES[0]
        "invidious-2" -> INVIDIOUS_BASES[1]
        "invidious-3" -> INVIDIOUS_BASES[2]
        "invidious-4" -> INVIDIOUS_BASES[3]
        "invidious-5" -> INVIDIOUS_BASES[4]
        else -> null
    }

    /**
     * Keyless Piped API instances used as YouTube search backups. Bundled
     * seeds are always kept; dynamic instance refresh is governed by
     * [EndpointRegistryPolicy] (24 h TTL, never wipes working seeds).
     */
    val PIPED_BASES = listOf(
        "https://api.piped.private.coffee",
        "https://pipedapi.ducks.party",
        "https://pipedapi.kavin.rocks",
        "https://pipedapi.leptons.xyz",
        "https://pipedapi.adminforge.de",
    )

    fun pipedBaseFor(endpointId: String): String? = when (endpointId) {
        "piped-1" -> PIPED_BASES[0]
        "piped-2" -> PIPED_BASES[1]
        "piped-3" -> PIPED_BASES[2]
        "piped-4" -> PIPED_BASES[3]
        "piped-5" -> PIPED_BASES[4]
        else -> null
    }

    // ------------------------------------------------------------------
    // Reddit — video-heavy public subreddits, fetched through the Arctic
    // Shift archive (already used for playback resolution) instead of
    // reddit.com .json, which returns 403 for unauthenticated clients in 2026.
    // Large + niche list so random sampling is not dominated by a few popular
    // subs; paired with random archive time windows (DiscoveryPolicy).
    // ------------------------------------------------------------------
    val REDDIT_SUBREDDITS = listOf(
        "nextfuckinglevel", "interestingasfuck", "Damnthatsinteresting",
        "oddlysatisfying", "blackmagicfuckery", "Unexpected", "woahdude",
        "HoldMyBeer", "bettereveryloop", "PublicFreakout",
        "natureismetal", "nonononoyes", "AbruptChaos",
        "sports", "soccer", "nba", "formula1",
        "BeAmazed", "nextlevel", "ThatsInsane", "ContagiousLaughter",
        "gaming", "LivestreamFail",
        "aww", "AnimalsBeingDerps", "AnimalsBeingBros", "NatureIsFuckingLit",
        "Astronomy", "MechanicalGifs", "machines",
        "engineering", "DIY", "woodworking", "Welding", "restoration",
        "Cooking", "Baking", "foodhacks", "FoodPorn",
        "travel", "vandwellers", "aviation",
        "motorcycles", "cars", "dashcamgifs", "roadcam", "Whatcouldgowrong",
        "Instantregret", "IdiotsInCars", "slomo", "timelapse",
        "StandUpComedy", "Documentaries", "ArtisanVideos", "educationalgifs",
        "science", "physicsgifs", "deepintoyoutube", "mealtimevideos",
        "hidden_gems", "Nature", "wildlife", "Ocean",
        "bouldering", "climbing", "surfing", "skiing", "snowboarding",
        "bicycling", "mildlyinteresting", "DiWHY", "redneckengineering",
        "FellingGoneWild", "Powerwashingporn",
    )

    // ------------------------------------------------------------------
    // X — query-driven only (search engines + Fx/vx/syndication resolution).
    // No account-timeline scraping pool is kept here.
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // Instagram — yt-dlp profile pages are login-gated/broken in 2026, so
    // reel URLs are discovered via DuckDuckGo lite search
    // ("site:instagram.com/reel <tag>") over random tags.
    // ------------------------------------------------------------------
    val INSTAGRAM_TAGS = listOf(
        "nature", "food", "travel", "animals", "cars", "fitness", "art",
        "photography", "cooking", "fashion", "gaming", "underwater", "city",
        "mountains", "dogs", "cats", "sunset", "architecture", "sports",
        "wildlife", "space", "dance", "music", "streetfood", "coffee",
        "baking", "dessert", "ocean", "surfing", "skateboarding", "hiking",
        "camping", "fishing", "gardening", "flowers", "rain", "snow",
        "timelapse", "slowmotion", "drone", "aerial", "roadtrip", "vintage",
        "comedy", "magic", "pottery", "painting", "drawing", "woodworking",
        "crafts", "diy", "makeup", "hairstyle", "workout", "yoga", "cycling",
        "climbing", "motorcycle", "aviation", "trains", "aquarium", "birds",
    )

    // ------------------------------------------------------------------
    // TikTok — query search surfaces seed the snowball creator graph; once
    // handles exist, official creator embed polling (up to ten videos per
    // creator, zero search-engine calls) drives recurrence. Every endpoint is
    // budgeted independently by EndpointBudgetPolicy (no legacy 3h platform lock).
    // ------------------------------------------------------------------
    val TIKTOK_USERS = listOf(
        "nasa", "tiktok", "khaby.lame", "charlidamelio", "bellapoarch",
        "mrbeast", "therock", "natgeo", "redbull", "zachking",
        "spencer.x", "addisonre", "willsmith", "gordonramsayofficial",
        "lexfridman", "mkbhd", "natgeotravel", "bbcearth", "discovery",
        "spacex", "blueorigin", "esa", "history", "foodnetwork",
        "nytimes", "washingtonpost", "reuters", "nba", "nfl", "f1",
        "redbullmotorsports", "gopro", "dji", "canonusa", "nike",
        "adidas", "peloton", "coffee", "tasty", "cheflife", "streetfood",
        "recipe", "diy", "craft", "pottery", "woodworking", "art",
        "drawing", "painting", "dance", "music", "guitar", "piano",
        "cats", "dogs", "animals", "nature", "ocean", "travel",
        "adventure", "hiking", "camping", "fishing", "gardening", "fitness",
        "yoga", "running", "cycling", "skate", "surf", "snowboard",
    )

    // ------------------------------------------------------------------
    // Phase 2.5c: Random keyword generation (replaces hardcoded pools)
    // ------------------------------------------------------------------

    /** Returns [count] random YouTube search queries, generated on the fly. */
    fun randomYouTubeQueries(count: Int, random: Random = Random.Default): List<String> =
        DiscoveryKeywordGenerator.randomQueries(count, random)

    /** Returns [count] random Reddit community hints. */
    fun randomRedditSubreddits(count: Int, random: Random = Random.Default): List<String> =
        DiscoveryKeywordGenerator.randomCommunityHints(count, random)

    /** Returns [count] random Instagram tag hints. */
    fun randomInstagramTags(count: Int, random: Random = Random.Default): List<String> =
        DiscoveryKeywordGenerator.randomTags(count, random)

    /** Returns [count] random TikTok creator hints. */
    fun randomTikTokUsers(count: Int, random: Random = Random.Default): List<String> =
        DiscoveryKeywordGenerator.randomCommunityHints(count, random)
}
