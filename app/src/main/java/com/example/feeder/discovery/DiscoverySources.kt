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

    /** Invidious instances tried in order (same fast-path family as StreamResolver). */
    val INVIDIOUS_BASES = listOf(
        "https://yt.chocolatemoo53.com",
        "https://invidious.nerdvpn.de",
        "https://inv.nadeko.net",
        "https://invidious.privacyredirect.com",
        "https://iv.melmac.space",
    )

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
    // X — the embed-widget syndication timeline (cdn.syndication.twimg.com)
    // is the only no-login profile feed left in 2026 (Nitter is dead).
    // Broad mix of video-heavy accounts across topics/regions; tweets with
    // video media become candidates resolved later via FxTwitter.
    // ------------------------------------------------------------------
    val X_ACCOUNTS = listOf(
        "SpaceX", "NASA", "veritasium", "MrBeast", "NASAHubble",
        "NatGeo", "redbull", "GoPro", "WildEarth", "NASAEarth",
        "Formula1", "NBA", "NFL", "MLB", "premierleague", "ChampionsLeague",
        "espn", "BBCSport", "SkySports", "BBCEarth", "Discovery",
        "Smithsonian", "historyinmemes", "wonderofscience",
        "NatGeoTravel", "Reuters", "AP", "BBCWorld", "CNN", "nytimes",
        "guardian", "TechCrunch", "TheVerge", "engadget", "WIRED",
        "mashable", "IGN", "GameSpot", "Polygon", "Kotaku", "PCGamer",
        "ArsTechnica", "github", "AndroidDev", "Google", "Apple", "Tesla",
        "blueorigin", "ESA", "Firefly_Space", "RocketLab", "Space_Station",
        "NOAA", "USGS", "NWS", "USInterior", "YellowstoneNPS",
        "WWF", "Greenpeace", "Natures_Voice", "AudubonSociety",
        "AMNH", "BritishMuseum", "Louvre", "TED", "TEDTalks",
        "NatGeoWild", "AnimalPlanet", "history", "BBCNews",
        "60Minutes", "TheDailyShow", "VICE", "NowThisNews", "AJEnglish",
        "DWEnglish", "France24_en", "SkyNews", "FIFAWorldCup", "UEFA",
        "F1", "MotoGP", "IndyCar", "NASCAR", "NHL", "PGATOUR", "UFC",
        "PlayStation", "Xbox", "NintendoAmerica",
    )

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
    // TikTok — small batches from random public creator pages via
    // unauthenticated yt-dlp --flat-playlist (TikWM feed search is
    // Cloudflare-challenged from many IPs). TikTok is the most
    // rate-sensitive source: at most once per 3h and at most
    // TikTokCooldown.MAX_PER_BATCH items per batch.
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

    /** Returns [count] random X account hints. */
    fun randomXAccounts(count: Int, random: Random = Random.Default): List<String> =
        DiscoveryKeywordGenerator.randomAccountHints(count, random)

    /** Returns [count] random Instagram tag hints. */
    fun randomInstagramTags(count: Int, random: Random = Random.Default): List<String> =
        DiscoveryKeywordGenerator.randomTags(count, random)

    /** Returns [count] random TikTok creator hints. */
    fun randomTikTokUsers(count: Int, random: Random = Random.Default): List<String> =
        DiscoveryKeywordGenerator.randomCommunityHints(count, random)
}
