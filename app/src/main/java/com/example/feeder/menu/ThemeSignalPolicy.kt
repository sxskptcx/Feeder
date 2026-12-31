package com.example.feeder.menu

import com.example.feeder.discovery.TopicSuffixPolicy
import com.example.feeder.graph.EntityKinds
import java.text.Normalizer
import java.util.Locale

/**
 * Shared, deterministic signal hygiene for auto-organize (Phase 6.5).
 *
 * Centralizes platform hashtag-spam/slang/CTA filtering, meta-subreddit
 * detection, common-word guards and category/kind alignment so the graph
 * linker, YAKE! extractor, clustering engine and grounding gate agree on what
 * counts as a meaningful theme signal. Pure JVM, no network/database/Android.
 */
object ThemeSignalPolicy {

    fun normalize(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val decomposed = Normalizer.normalize(trimmed.replace("&", " and "), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase(Locale.ROOT)
        return decomposed.replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")
    }

    fun compact(raw: String): String = normalize(raw).replace(" ", "")

    fun tokens(raw: String): List<String> =
        normalize(raw).split(' ').filter { it.isNotEmpty() }

    fun containsPhraseTokens(haystack: List<String>, needle: List<String>): Boolean {
        if (needle.isEmpty() || needle.size > haystack.size) return false
        outer@ for (start in 0..(haystack.size - needle.size)) {
            for (offset in needle.indices) {
                if (haystack[start + offset] != needle[offset]) continue@outer
            }
            return true
        }
        return false
    }

    fun containsNormalizedPhrase(text: String, phrase: String): Boolean {
        val haystack = tokens(text)
        val needle = tokens(phrase)
        if (haystack.isEmpty() || needle.isEmpty()) return false
        return containsPhraseTokens(haystack, needle)
    }

    // ------------------------------------------------------------------
    // Platform hashtag spam / low-signal tags / meta subreddits
    // ------------------------------------------------------------------

    /** Hashtags that are platform noise/slang/promo and must never become themes. */
    val PLATFORM_SPAM_TAGS: Set<String> = setOf(
        "fyp", "foryou", "foryoupage", "fy", "viral", "viralvideo", "viralreels",
        "shorts", "short", "reels", "reel", "reelsinstagram", "reelitfeelit",
        "tiktok", "trending", "trendingreels", "trendingnow", "explore",
        "explorepage", "funny", "funnymemes", "funnyvideos", "meme", "memes",
        "dankmemes", "follow", "followme", "followforfollow", "likeforlike",
        "l4l", "f4f", "like", "subscribe", "sub4sub", "giveaway", "notclickbait",
        "clickbait", "relatable", "slay", "fr", "frfr", "cap", "nocap",
        "instagood", "instadaily", "photooftheday", "ad", "ads", "sponsored",
        "promo", "promocode", "discount", "duet", "stitch", "repost", "viralreel",
        "animeedit", "animeedits", "animefan", "animemoments",
    )

    /**
     * Broad category/format hashtags that are legitimate context but should not
     * act as topic signals or dominate keyphrase ranking.
     */
    val LOW_SIGNAL_TAGS: Set<String> = PLATFORM_SPAM_TAGS + setOf(
        "gaming", "game", "games", "gamer", "gameplay", "food", "foodie", "music",
        "song", "songs", "anime", "manga", "art", "artist", "tech", "technology",
        "ai", "crypto", "news", "politics", "sports", "sport", "movie", "movies",
        "film", "films", "tv", "books", "book", "review", "reviews", "tutorial",
        "howto", "diy", "life", "daily", "vlog", "nature", "travel", "fitness",
        "workout", "cooking", "recipe", "recipes", "entertainment", "comedy",
        "adaptation", "edit", "edits", "clip", "clips", "highlight", "highlights",
        "meme", "memes", "bossfight", "boss", "epic", "best", "top",
    )

    val PLATFORM_NOISE_TOKENS: Set<String> = setOf(
        "fyp", "foryou", "foryoupage", "fy", "viral", "viralvideo", "shorts",
        "reels", "reel", "reelsinstagram", "tiktok", "trending", "trendingreels",
        "explore", "explorepage", "slay", "fr", "frfr", "nocap", "instagood",
        "instadaily", "sponsored", "promocode", "clickbait", "notclickbait",
        "relatable", "giveaway", "subscribe", "sub4sub", "likeforlike", "l4l",
        "f4f", "duet", "stitch", "til", "pov", "promo", "ads", "ad", "animeedit",
        "animeedits", "animefan", "animemoments", "fight", "fighting", "fought",
    )

    val CTA_SLANG_TOKENS: Set<String> = setOf(
        "subscribe", "subscribed", "subscribing", "giveaway", "promocode", "promo",
        "code", "bio", "linkinbio", "sponsored", "sponsor", "patreon", "merch",
        "notifications", "clickbait", "notclickbait", "fr", "frfr", "slay",
        "fyp", "foryou", "foryoupage", "pov", "til", "cap", "nocap", "bestie",
        "waitforit", "nocap", "smash", "bell", "comment", "comments", "follow",
        "followme", "like", "share", "subscribe", "trending", "viral",
    )

    val META_SUBREDDITS: Set<String> = setOf(
        "videos", "funny", "pics", "mildlyinteresting", "wellthatsucks",
        "todayilearned", "askreddit", "nextfuckinglevel", "interestingasfuck",
        "damnthatsinteresting", "oddlysatisfying", "nottheonion", "facepalm",
        "holdmybeer", "therewasanattempt", "woosh", "unexpected", "mademesmile",
        "wholesomememes", "memes", "dankmemes", "meirl", "shitposting", "gaming",
        "games", "movies", "music", "books", "food", "art", "aww", "gifs",
        "politics", "worldnews", "news", "technology", "science",
        "explainlikeimfive", "subredditdrama", "crappydesign", "assholedesign",
        "cursedcomments", "blursedimages", "blursed_videos", "publicfreakout",
        "popular", "all", "reddit", "frontpage", "rand", "random", "unknown",
        "deleted",
    )

    private val META_SUBREDDITS_COMPACT: Set<String> =
        META_SUBREDDITS.mapTo(HashSet()) { it.replace("_", "") }

    /**
     * Meta-subreddit names that are never valid topic words. Broad domain
     * subreddit names (music, art, gaming, ...) stay usable inside real topics
     * like "Music Theory" but are still ignored as context/topic sources.
     */
    private val META_JUNK_SUBREDDIT_TOKENS: Set<String> = setOf(
        "todayilearned", "wellthatsucks", "mildlyinteresting", "askreddit",
        "nextfuckinglevel", "interestingasfuck", "damnthatsinteresting",
        "oddlysatisfying", "nottheonion", "facepalm", "holdmybeer",
        "therewasanattempt", "woosh", "unexpected", "mademesmile",
        "wholesomememes", "dankmemes", "meirl", "shitposting", "gifs",
        "explainlikeimfive", "subredditdrama", "crappydesign", "assholedesign",
        "cursedcomments", "blursedimages", "blursedvideos", "publicfreakout",
        "funny", "pics", "videos", "mildlyinteresting",
    )

    fun isPlatformSpamTag(raw: String): Boolean {
        val key = compact(raw)
        return key.isNotEmpty() && (key in PLATFORM_SPAM_TAGS || key in PLATFORM_SPAM_TAGS.map { it.replace("_", "") })
    }

    fun isLowSignalTag(raw: String): Boolean {
        val key = compact(raw)
        if (key.isEmpty()) return true
        if (key in LOW_SIGNAL_TAGS) return true
        return LOW_SIGNAL_TAGS.any { it.replace("_", "") == key }
    }

    fun isPlatformNoiseToken(token: String): Boolean =
        token in PLATFORM_NOISE_TOKENS || token in CTA_SLANG_TOKENS

    fun isMetaSubreddit(raw: String): Boolean {
        if (raw.isBlank()) return false
        val cleaned = raw.trim().removePrefix("r/").removePrefix("R/").lowercase(Locale.ROOT)
        val key = cleaned.replace("_", "")
        return cleaned in META_SUBREDDITS || key in META_SUBREDDITS_COMPACT
    }

    fun normalizeSubreddit(raw: String): String =
        raw.trim().removePrefix("r/").removePrefix("R/").trim()

    /** Removes all #hashtags from a title/description so they only count as tags. */
    fun stripAllHashtags(raw: String): String =
        HASHTAG_REGEX.replace(raw) { match ->
            if (match.value.startsWith("#")) " " else match.value
        }.replace(Regex("\\s+"), " ").trim()

    /** Removes only spam/slang/low-signal hashtags, keeping meaningful #tags in text. */
    fun stripLowSignalHashtags(raw: String): String =
        HASHTAG_REGEX.replace(raw) { match ->
            val tag = match.groupValues.getOrNull(1).orEmpty()
            if (isLowSignalTag(tag)) " " else match.value
        }.replace(Regex("\\s+"), " ").trim()

    fun extractMeaningfulHashtags(raw: String): List<String> =
        HASHTAG_REGEX.findAll(raw)
            .map { it.groupValues.getOrNull(1).orEmpty() }
            .filter { it.isNotBlank() && !isLowSignalTag(it) }
            .map { it.trim() }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .toList()

    /** Cleans channel boilerplate from creator names for disambiguation only. */
    fun cleanCreatorName(raw: String): String {
        val cleaned = raw.trim().removePrefix("@").trim()
        if (cleaned.isEmpty()) return ""
        val words = cleaned.replace(Regex("\\s+"), " ").split(' ')
            .filter { it.isNotBlank() }
            .toMutableList()
        while (words.isNotEmpty() && words.last().lowercase(Locale.ROOT) in CREATOR_BOILERPLATE) {
            words.removeAt(words.lastIndex)
        }
        while (words.isNotEmpty() && words.first().lowercase(Locale.ROOT) in CREATOR_BOILERPLATE) {
            words.removeAt(0)
        }
        val joined = words.joinToString(" ").trim()
        return joined.ifEmpty { cleaned }
    }

    private val CREATOR_BOILERPLATE: Set<String> = setOf(
        "official", "vevo", "topic", "channel", "tv", "music", "records", "record",
        "hq", "hd", "shorts", "clips", "officialvideo", "officialaudio",
    )

    // ------------------------------------------------------------------
    // Clickbait / generic phrases / common words
    // ------------------------------------------------------------------

    val CLICKBAIT_PHRASES: Set<String> = setOf(
        "gone wrong", "won t believe", "wont believe", "you won t believe",
        "what happened next", "what happens next", "this changes everything",
        "not clickbait", "official video", "official audio", "music video",
        "full movie", "full video", "full episode", "part 1", "part 2",
        "in 100 seconds", "in 60 seconds", "you won t", "believe what happened",
        "wait for it", "no cap", "link in bio", "smash that like",
        "like and subscribe", "thanks for watching", "watch till end", "must watch",
        "gone sexual", "epic fail",
    )

    val JUNK_THEME_PHRASES: Set<String> = CLICKBAIT_PHRASES + setOf(
        "many press clippings", "press clippings", "press clippings about himself",
        "big problems", "guy used", "gaming fyp foryou", "fyp foryou",
        "boss gaming fyp", "gaming fyp", "fyp foryou bossfight", "boss gaming",
        "guy used to have", "interesting stuff", "clearly has read",
        "read too many", "trash media", "many press", "clippings about himself",
        "reading too many", "this changes everything not clickbait",
        "ron s gone wrong", "world gone wrong",
    )

    /**
     * Common single English words that collide with TV/albums/books/games.
     * They stay linkable only when strongly corroborated by domain context.
     */
    val COMMON_WORD_TOKENS: Set<String> = setOf(
        "legend", "legends", "crumb", "crumbs", "pulling", "pull", "pulls", "pulled",
        "mannequin", "mannequins", "viral", "yesterday", "today", "tomorrow", "able",
        "unable", "drive", "drives", "driving", "drove", "mine", "mines", "mining",
        "radio", "radios", "go", "goes", "going", "went", "gone", "went", "rust", "thru", "through",
        "rusty", "apex", "model", "models", "problem", "problems", "fight", "fights",
        "fighting", "fought", "night", "nights", "stone", "stones", "base", "bases",
        "elevator", "elevators", "floor", "floors", "scene", "scenes", "boss", "bosses",
        "guy", "guys", "man", "men", "woman", "women", "people", "person", "world",
        "worlds", "life", "lives", "day", "days", "time", "times", "way", "ways",
        "thing", "things", "stuff", "video", "videos", "watch", "watching", "look",
        "looks", "looked", "good", "bad", "big", "small", "long", "short", "high",
        "low", "new", "old", "first", "last", "next", "best", "worst", "top", "real",
        "fake", "true", "false", "easy", "hard", "simple", "complex", "crazy", "weird",
        "funny", "amazing", "awesome", "epic", "insane", "cool", "great", "nice",
        "perfect", "many", "much", "more", "most", "less", "few", "little", "some",
        "any", "all", "every", "other", "another", "same", "different", "used",
        "using", "use", "uses", "make", "makes", "making", "made", "take", "takes",
        "taking", "took", "give", "gives", "giving", "gave", "get", "gets", "getting",
        "got", "come", "comes", "coming", "came", "say", "says", "saying", "said",
        "know", "knows", "knowing", "knew", "think", "thinks", "thinking", "thought",
        "want", "wants", "wanting", "wanted", "need", "needs", "needing", "needed",
        "see", "sees", "seeing", "saw", "seen", "keep", "keeps", "keeping", "kept",
        "let", "lets", "letting", "put", "puts", "putting", "work", "works", "working",
        "worked", "worker", "workers", "play", "plays", "playing", "played", "game",
        "games", "gaming", "gamer", "win", "wins", "winning", "won", "lose", "loses",
        "losing", "lost", "kill", "kills", "killing", "killed", "dead", "death",
        "live", "living", "lived", "love", "loves", "loving", "loved", "hate", "hates",
        "like", "likes", "liked", "share", "shares", "sharing", "shared", "comment",
        "comments", "subscribe", "follow", "follows", "trending", "shorts", "reel",
        "reels", "meme", "memes", "fun", "story", "stories", "music", "song", "songs",
        "album", "albums", "movie", "movies", "film", "films", "show", "shows",
        "series", "episode", "episodes", "clip", "clips", "trailer", "teaser",
        "gameplay", "tutorial", "tutorials", "guide", "guides", "review", "reviews",
        "reaction", "reactions", "highlights", "explained", "intro", "outro",
        "conclusion", "sponsor", "chapter", "chapters", "part", "parts", "road",
        "hardcore", "survival", "speedrun", "bossfight", "secrets", "secret",
        "hidden", "manual", "timelapse", "perfection", "farm", "update", "updates",
        "castle", "fort", "tower", "base", "world", "lover", "lovers",
        "speculation", "release", "leak", "rumor", "clips", "stream", "live",
        "remix", "remaster", "edition", "deluxe", "official", "trailer", "teaser",
        "roads", "street", "streets", "car", "cars", "house", "houses", "home",
        "room", "rooms", "door", "doors", "window", "windows", "light", "lights",
        "dark", "darkness", "fire", "water", "wind", "earth", "air", "sun", "moon",
        "star", "stars", "sky", "sea", "ocean", "river", "lake", "mountain", "tree",
        "trees", "flower", "flowers", "animal", "animals", "dog", "dogs", "cat",
        "cats", "bird", "birds", "fish", "food", "cooking", "kitchen", "recipe",
        "recipes", "travel", "nature", "sport", "sports", "team", "teams", "player",
        "players", "coach", "league", "match", "matches", "goal", "goals", "score",
        "champion", "winner", "winners", "doctor", "teacher", "student", "students",
        "school", "job", "jobs", "money", "business", "market", "price", "cost",
        "free", "paid", "buy", "sell", "shop", "store", "online", "internet", "phone",
        "computer", "computers", "machine", "machines", "tool", "tools", "tech",
        "technology", "data", "code", "coding", "programming", "software", "system",
        "systems", "language", "languages", "question", "questions", "answer",
        "answers", "issue", "issues", "solvent", "solvents", "paint", "painting",
        "paintings", "oil", "used", "believe", "happened", "changes", "everything",
        "next", "wrong", "suddenly", "finally", "beat", "beating", "part", "press",
        "clippings", "media", "trash", "brain", "permanent", "gig", "himself",
        "interesting", "clearly", "read", "too", "throw", "threw", "trying", "try",
        "shift", "shifts", "worker", "funny", "fr", "nail", "nails",
        "cap", "bestie", "slay", "promo", "giveaway", "subscribe", "bio", "ad",
        "left", "gone", "right", "wrong", "wont", "believe", "next", "seconds",
        "start", "starting", "hard", "ring", "finger", "breaking", "broke",
        "ate", "and", "no", "check", "pinned", "comment", "free", "crypto",
        "after", "partner", "called", "flamboyance", "group", "flamingos",
        "pran", "jit", "lovers", "pork", "dollar", "dollars", "vpn", "bestvpn",
    )

    fun isCommonWordToken(token: String): Boolean {
        val normalized = normalize(token)
        if (normalized.isEmpty() || ' ' in normalized) return false
        if (normalized in COMMON_WORD_TOKENS) return true
        // Basic plural/gerund forms of common words ("legends", "problems", ...).
        if (normalized.endsWith("s") && normalized.dropLast(1) in COMMON_WORD_TOKENS) return true
        if (normalized.endsWith("es") && normalized.dropLast(2) in COMMON_WORD_TOKENS) return true
        if (normalized.endsWith("ing") && normalized.dropLast(3) in COMMON_WORD_TOKENS) return true
        if (normalized.endsWith("ed") && normalized.dropLast(2) in COMMON_WORD_TOKENS) return true
        return false
    }

    fun isClickbaitPhrase(raw: String): Boolean {
        val key = normalize(raw)
        if (key.isEmpty()) return false
        if (key in CLICKBAIT_PHRASES) return true
        val toks = key.split(' ')
        if (toks.size >= 2) {
            val clickTokens = toks.all { token ->
                token in CLICKBAIT_TOKENS ||
                    isCommonWordToken(token) && token in setOf(
                        "gone", "wrong", "won", "believe", "what", "happened", "next",
                        "this", "changes", "everything", "not", "clickbait", "official",
                        "full", "movie", "part", "seconds",
                    )
            }
            if (clickTokens) return true
        }
        return false
    }

    private val CLICKBAIT_TOKENS: Set<String> = setOf(
        "gone", "wrong", "won", "won't", "wont", "believe", "what", "happened",
        "next", "this", "changes", "everything", "not", "clickbait", "official",
        "video", "full", "movie", "part", "seconds", "you", "t",
    )

    /** Blatant junk/clickbait/meta/subreddit noise; valid all-common entities survive. */
    fun isJunkLabelPhrase(raw: String): Boolean {
        val key = normalize(raw)
        if (key.isEmpty()) return true
        if (key in JUNK_THEME_PHRASES || key in CLICKBAIT_PHRASES) return true
        if (key in META_JUNK_SUBREDDIT_TOKENS) return true
        val compactKey = key.replace(" ", "")
        if (compactKey in META_JUNK_SUBREDDIT_TOKENS) return true
        val toks = key.split(' ')
        if (toks.any { it in META_JUNK_SUBREDDIT_TOKENS }) return true
        if (toks.any { it in PLATFORM_NOISE_TOKENS } &&
            toks.all { it in PLATFORM_NOISE_TOKENS || it in COMMON_WORD_TOKENS || it in setOf("boss", "gaming", "fyp", "foryou") }
        ) {
            return true
        }
        if (isClickbaitPhrase(key)) return true
        return false
    }

    /** Generic/unusable theme label (applies to kept and skipped clusters). */
    fun isGenericThemePhrase(raw: String): Boolean = isJunkLabelPhrase(raw)

    /** Stricter check for residual (Tier-2) labels: single common words are junk too. */
    fun isGenericResidualPhrase(raw: String): Boolean {
        if (isGenericThemePhrase(raw)) return true
        val toks = tokens(raw)
        if (toks.isEmpty()) return true
        if (toks.size == 1) {
            val token = toks.first()
            if (token in COMMON_WORD_TOKENS || isCommonWordToken(token)) return true
            if (token in PLATFORM_NOISE_TOKENS) return true
        }
        if (toks.size >= 2 && toks.all { it in COMMON_WORD_TOKENS || it in STOP_GLUE }) return true
        if (toks.any { it in PLATFORM_NOISE_TOKENS || it in META_JUNK_SUBREDDIT_TOKENS }) return true
        return false
    }

    fun isGenericActivityEntity(name: String): Boolean {
        val toks = tokens(name)
        if (toks.isEmpty() || toks.size > 3) return false
        val key = toks.joinToString(" ")
        if (key in GENERIC_ACTIVITY_PHRASES) return true
        val head = toks.last()
        if (head in CRAFT_ACTIVITY_HEADS && toks.all { it in CRAFT_MODIFIERS || it == head }) return true
        return false
    }

    private val CRAFT_ACTIVITY_HEADS: Set<String> = setOf(
        "painting", "drawing", "sketching", "sketch", "sculpting", "sculpture",
        "pottery", "cooking", "baking", "gardening", "photography", "knitting",
        "crochet", "sewing", "woodworking", "calligraphy", "origami", "embroidery",
        "weaving", "carving", "welding", "bouldering", "climbing",
    )

    private val CRAFT_MODIFIERS: Set<String> = setOf(
        "oil", "water", "watercolour", "watercolor", "acrylic", "digital", "pencil",
        "ink", "charcoal", "pastel", "portrait", "landscape", "still", "life",
        "figure", "abstract", "food", "bread", "sourdough", "rock", "free",
    )

    private val GENERIC_ACTIVITY_PHRASES: Set<String> = setOf(
        "oil painting", "watercolor painting", "acrylic painting", "digital painting",
        "rock climbing", "free climbing", "bread baking", "home cooking",
    )

    private val STOP_GLUE: Set<String> = setOf(
        "a", "an", "the", "and", "or", "of", "to", "in", "on", "at", "for", "with",
        "from", "is", "are", "was", "were", "be", "it", "its", "this", "that",
        "these", "those", "my", "your", "his", "her", "their", "our", "i", "you",
        "we", "they", "he", "she", "me", "him", "them", "us", "as", "by", "but",
        "not", "no", "so", "if", "then", "than", "too", "very", "just", "also",
    )

    fun isCommonPhraseForFts(tokens: List<String>): Boolean {
        if (tokens.isEmpty()) return true
        if (tokens.all { it in COMMON_WORD_TOKENS || it in STOP_GLUE || it in PLATFORM_NOISE_TOKENS }) {
            return true
        }
        return tokens.all { token ->
            isCommonWordToken(token) || token in STOP_GLUE || token in PLATFORM_NOISE_TOKENS
        }
    }

    // ------------------------------------------------------------------
    // Domain context helpers
    // ------------------------------------------------------------------

    fun categoryAlignsWithKind(rawCategory: String, kind: String): Boolean {
        val raw = normalize(rawCategory)
        if (raw.isEmpty()) return false
        val canonical = TopicSuffixPolicy.normalizeCategory(raw)?.lowercase(Locale.ROOT) ?: raw
        val aligned = mutableSetOf<String>()
        when {
            canonical.contains("game") || canonical.contains("gaming") ||
                canonical.contains("esport") || raw.contains("gaming") ->
                aligned += EntityKinds.GAME
            canonical.contains("music") || raw.contains("music") ->
                aligned += listOf(EntityKinds.MUSIC_ARTIST, EntityKinds.ALBUM)
            canonical.contains("film") || canonical.contains("movie") ||
                canonical.contains("tv") || raw.contains("film") || raw.contains("movie") ||
                raw.contains("animation") ->
                aligned += listOf(EntityKinds.FILM, EntityKinds.TV_SHOW, EntityKinds.ANIME)
            canonical.contains("anime") || raw.contains("anime") ->
                aligned += listOf(EntityKinds.ANIME, EntityKinds.TV_SHOW, EntityKinds.FILM)
            canonical.contains("book") || canonical.contains("literature") ||
                canonical.contains("writing") || raw.contains("book") || raw.contains("education") ->
                aligned += EntityKinds.BOOK
            canonical.contains("sport") || canonical.contains("movement") ||
                raw.contains("sport") || raw.contains("fitness") ->
                aligned += listOf(EntityKinds.TEAM, EntityKinds.ATHLETE)
            canonical.contains("science") || raw.contains("science") ->
                aligned += listOf(EntityKinds.SCIENCE, EntityKinds.TECH)
            canonical.contains("tech") || canonical.contains("programming") ||
                canonical.contains("computer") || raw.contains("tech") || raw.contains("howto") ->
                aligned += listOf(EntityKinds.TECH)
            canonical.contains("history") || canonical.contains("archaeology") ||
                raw.contains("history") ->
                aligned += listOf(EntityKinds.HISTORY, EntityKinds.PLACE, EntityKinds.TOPIC)
            canonical.contains("travel") || canonical.contains("place") ->
                aligned += listOf(EntityKinds.PLACE, EntityKinds.TOPIC)
            canonical.contains("creator") || canonical.contains("people") ->
                aligned += EntityKinds.CREATOR
            canonical.contains("topic") -> aligned += EntityKinds.TOPIC
        }
        return kind in aligned
    }

    /**
     * True when a non-meta subreddit's domain clearly conflicts with an entity
     * kind (e.g., r/bouldering sports post vs a TV show, r/painting art post
     * vs a video game).
     */
    fun subredditKindConflict(rawSubreddit: String, kind: String): Boolean {
        val sub = normalizeSubreddit(rawSubreddit).lowercase(Locale.ROOT)
        if (sub.isEmpty() || isMetaSubreddit(sub)) return false
        val domain = subredditDomain(sub)
        if (domain == SubredditDomain.GENERAL) return false
        val allowedKinds = when (domain) {
            SubredditDomain.SPORTS -> setOf(
                EntityKinds.ATHLETE, EntityKinds.TEAM, EntityKinds.PLACE, EntityKinds.TOPIC,
            )
            SubredditDomain.VISUAL_ART -> setOf(
                EntityKinds.CREATOR, EntityKinds.TOPIC, EntityKinds.PLACE,
            )
            SubredditDomain.CRAFT -> setOf(
                EntityKinds.CREATOR, EntityKinds.TOPIC, EntityKinds.PLACE,
            )
            SubredditDomain.GAMING -> setOf(
                EntityKinds.GAME, EntityKinds.CREATOR, EntityKinds.TOPIC, EntityKinds.TECH,
            )
            SubredditDomain.FILM_TV -> setOf(
                EntityKinds.FILM, EntityKinds.TV_SHOW, EntityKinds.ANIME, EntityKinds.CREATOR,
                EntityKinds.TOPIC, EntityKinds.PLACE,
            )
            SubredditDomain.MUSIC -> setOf(
                EntityKinds.MUSIC_ARTIST, EntityKinds.ALBUM, EntityKinds.CREATOR,
                EntityKinds.TOPIC, EntityKinds.PLACE,
            )
            SubredditDomain.TECH -> setOf(
                EntityKinds.TECH, EntityKinds.SCIENCE, EntityKinds.CREATOR, EntityKinds.TOPIC,
            )
            SubredditDomain.GENERAL -> emptySet()
        }
        return kind !in allowedKinds
    }

    private enum class SubredditDomain {
        GENERAL, SPORTS, VISUAL_ART, CRAFT, GAMING, FILM_TV, MUSIC, TECH,
    }

    private fun subredditDomain(sub: String): SubredditDomain = when {
        sub in SPORTS_SUBREDDITS || sub.contains("boulder") || sub.contains("climb") ||
            sub.contains("fitness") || sub.contains("running") || sub.contains("soccer") ||
            sub.contains("football") || sub.contains("basketball") -> SubredditDomain.SPORTS
        sub in ART_SUBREDDITS || sub.contains("paint") || sub.contains("draw") ||
            sub.contains("sketch") || sub.contains("watercolor") ||
            sub.contains("illustration") -> SubredditDomain.VISUAL_ART
        sub in CRAFT_SUBREDDITS || sub.contains("woodwork") ||
            sub.contains("knit") || sub.contains("sew") || sub.contains("pottery") ->
            SubredditDomain.CRAFT
        sub in GAMING_SUBREDDITS || sub.contains("gaming") || sub.contains("game") ->
            SubredditDomain.GAMING
        sub in FILM_TV_SUBREDDITS || sub.contains("movie") || sub.contains("film") ||
            sub.contains("cinema") || sub.contains("television") -> SubredditDomain.FILM_TV
        sub in MUSIC_SUBREDDITS || sub.contains("music") || sub.contains("vinyl") ||
            sub.contains("guitar") || sub.contains("band") -> SubredditDomain.MUSIC
        sub in TECH_SUBREDDITS || sub.contains("programming") || sub.contains("linux") ||
            sub.contains("rust") || sub.contains("coding") || sub.contains("python") ||
            sub.contains("unix") -> SubredditDomain.TECH
        else -> SubredditDomain.GENERAL
    }

    private val SPORTS_SUBREDDITS: Set<String> = setOf(
        "bouldering", "climbing", "climbharder", "running", "soccer", "nba", "nfl",
        "baseball", "hockey", "tennis", "golf", "boxing", "mma", "formula1", "cycling",
        "swimming", "weightroom", "bodybuilding", "fitness", "sports",
    )
    private val ART_SUBREDDITS: Set<String> = setOf(
        "painting", "art", "drawing", "sketch", "watercolor", "digitalpainting",
        "oilpainting", "artists", "illustration", "learntodraw", "sculpture",
    )
    private val CRAFT_SUBREDDITS: Set<String> = setOf(
        "crafts", "woodworking", "knitting", "crochet", "sewing", "pottery",
        "origami", "bookbinding", "leathercraft", "calligraphy", "bookbinding",
    )
    private val GAMING_SUBREDDITS: Set<String> = setOf(
        "gaming", "games", "pcgaming", "minecraft", "fortnitebr", "fortnite",
        "eldenring", "leagueoflegends", "apexlegends", "globaloffensive", "playrust",
        "indiegames", "steam", "nintendo", "ps5", "xbox", "balatro",
    )
    private val FILM_TV_SUBREDDITS: Set<String> = setOf(
        "movies", "television", "film", "cinema", "truefilm", "moviereviews",
        "netflix", "hbo", "anime", "animesuggest", "manga",
    )
    private val MUSIC_SUBREDDITS: Set<String> = setOf(
        "music", "listentothis", "letstalkmusic", "indieheads", "vinyl", "jazz",
        "electronicmusic", "hiphopheads", "metal", "punk", "classicalmusic",
    )
    private val TECH_SUBREDDITS: Set<String> = setOf(
        "technology", "programming", "linux", "rust", "coding", "python", "sqlite",
        "compsci", "unixporn", "golang", "javascript", "androiddev", "webdev",
    )

    private val HASHTAG_REGEX = Regex("#([\\p{L}\\p{N}_]+)")

    // ------------------------------------------------------------------
    // Promo / CTA boilerplate removal for keyphrase inputs
    // ------------------------------------------------------------------

    private val CTA_PHRASES: List<Regex> = listOf(
        Regex("(?i)\\blink\\s+in\\s+bio\\b"),
        Regex("(?i)\\buse\\s+code\\s+[a-z0-9]+\\b"),
        Regex("(?i)\\bpromo\\s+code\\s+[a-z0-9]+\\b"),
        Regex("(?i)\\bcheck\\s+(?:the\\s+)?(?:pinned\\s+)?(?:comment|description|link)\\b"),
        Regex("(?i)\\b(?:like\\s+and\\s+)?subscribe(?:\\s+to\\s+(?:the|my)\\s+channel)?\\b"),
        Regex("(?i)\\bsmash\\s+that\\s+(?:like|subscribe|bell)\\b"),
        Regex("(?i)\\b(?:turn\\s+on\\s+)?notifications?\\b"),
        Regex("(?i)\\bthanks?\\s+for\\s+watching\\b"),
        Regex("(?i)\\bgiveaway\\b"),
        Regex("(?i)\\bsubscribe\\b"),
    )

    fun stripPromoBoilerplate(raw: String): String {
        var text = raw
        for (regex in CTA_PHRASES) {
            text = regex.replace(text, " ")
        }
        return text.replace(Regex("\\s+"), " ").trim()
    }

    fun stripClickbaitPhrases(raw: String): String {
        var text = raw
        for (phrase in CLICKBAIT_PHRASES) {
            val regex = Regex("(?i)\\b${Regex.escape(phrase).replace("\\ ", "\\s+")}\\b")
            text = regex.replace(text, " ")
        }
        return text.replace(Regex("\\s+"), " ").trim()
    }

    fun isMetaSubredditToken(token: String): Boolean =
        token in META_SUBREDDITS || token.replace("_", "") in META_SUBREDDITS_COMPACT
}
