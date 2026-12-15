package com.example.feeder.discovery

/**
 * Curated "randomness pools" for discovery.
 *
 * At first the user has no preferences, so discovery must be able to surface
 * ANY video — shorts, long documentaries, lets-plays, vlogs, clips. Each
 * platform fetcher picks a random entry from one of these pools per run, so
 * over a few cycles the pool covers wildly different formats and topics.
 *
 * Keep these lists public-account / public-endpoint friendly: no login, no
 * API keys.
 */
object DiscoverySources {

    // ------------------------------------------------------------------
    // YouTube — random Invidious search queries. Combined with a random
    // duration filter (short / medium / long / none) and a random result
    // page, this surfaces anything from 30s shorts to 2h documentaries.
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
    // ------------------------------------------------------------------
    val REDDIT_SUBREDDITS = listOf(
        "nextfuckinglevel", "interestingasfuck", "Damnthatsinteresting",
        "oddlysatisfying", "blackmagicfuckery", "Unexpected", "woahdude",
        "HoldMyBeer", "bettereveryloop", "videos", "PublicFreakout",
        "natureismetal", "gifs", "nonononoyes", "AbruptChaos",
        "sports", "soccer", "nba", "formula1", "golf", "Skateboarding",
        "woahdude", "BeAmazed", "nextlevel", "ThatsInsane", "ContagiousLaughter",
        "Minecraft", "gaming", "LiveStreams", "LivestreamFail",
    )

    // ------------------------------------------------------------------
    // X — the embed-widget syndication timeline (cdn.syndication.twimg.com)
    // is the only no-login profile feed left in 2026 (Nitter is dead).
    // Pick a few random video-heavy accounts per run; tweets with video
    // mediaDetails become feed candidates resolved later via FxTwitter.
    // ------------------------------------------------------------------
    val X_ACCOUNTS = listOf(
        "SpaceX", "NASA", "veritasium", "MrBeast", "NASAHubble",
        "NatGeo", "redbull", "GoPro", "InterestingEng", "Rainbolt01",
        "CleoAbridge", "stripe", "github", "AndroidDev", "earthpix",
        "WildEarth", "NASAEarth", "esports", "NBA", "Formula1",
    )

    // ------------------------------------------------------------------
    // Instagram — yt-dlp profile pages are login-gated/broken in 2026, so
    // reel URLs are discovered via DuckDuckGo lite search
    // ("site:instagram.com/reel <tag>") over random tags. Single reels are
    // resolved at playback time via the working yt-dlp path. Rate-protected
    // by the 30-min platform cooldown.
    // ------------------------------------------------------------------
    val INSTAGRAM_TAGS = listOf(
        "nature", "food", "travel", "animals", "cars", "fitness", "art",
        "photography", "cooking", "fashion", "gaming", "underwater", "city",
        "mountains", "dogs", "cats", "sunset", "architecture", "sports",
        "wildlife", "space",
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
        "lexfridman", "mkbhd",
    )
}
