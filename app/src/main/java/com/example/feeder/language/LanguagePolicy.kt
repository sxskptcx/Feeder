package com.example.feeder.language

/**
 * Phase 3.2 - the user's language filter.
 *
 * The language tab belongs to the user; a cook never writes it. An EMPTY list
 * means "all languages" (the default), so a fresh install is unfiltered.
 */
object LanguagePolicy {

    /** Upstream locale hints derived from the user's active language filter. */
    data class SearchLocale(
        val hl: String,
        val gl: String,
        val mkt: String,
        val yahooVl: String,
    )

    /**
     * Layered language evaluation result so callers can inspect WHY an item
     * passed or was filtered (audio/caption > platform lang > region > text).
     */
    data class Decision(
        val allowed: Boolean,
        val effectiveLanguage: String,
        val layer: String,
    )

    private val NON_LANGUAGE_PLATFORM_CODES = setOf(
        "und", "zxx", "qme", "qht", "qam", "qst", "art", "in", "mul", "none", "unknown",
    )

    /**
     * Maps ISO-3166 country/region codes to primary language(s). Used as a
     * soft/weighted origin signal (e.g. TikWM `region` / TikTok `locationCreated`)
     * so we never solo-ban English creators from bilingual/global hubs while
     * catching clearly foreign-region neutral-titled clips.
     */
    private val REGION_PRIMARY_LANGUAGES: Map<String, Set<String>> = mapOf(
        "US" to setOf("en"), "GB" to setOf("en"), "UK" to setOf("en"),
        "CA" to setOf("en", "fr"), "AU" to setOf("en"), "NZ" to setOf("en"),
        "IE" to setOf("en"), "ZA" to setOf("en"), "SG" to setOf("en", "zh"),
        "PH" to setOf("en", "fil"), "NG" to setOf("en"),
        "CZ" to setOf("cs"), "SK" to setOf("sk", "cs"),
        "DE" to setOf("de"), "AT" to setOf("de"), "CH" to setOf("de", "fr", "it"),
        "FR" to setOf("fr"), "BE" to setOf("nl", "fr"),
        "ES" to setOf("es"), "MX" to setOf("es"), "AR" to setOf("es"),
        "CO" to setOf("es"), "CL" to setOf("es"), "PE" to setOf("es"),
        "VE" to setOf("es"), "EC" to setOf("es"), "GT" to setOf("es"),
        "BR" to setOf("pt"), "PT" to setOf("pt"),
        "IT" to setOf("it"), "NL" to setOf("nl"), "PL" to setOf("pl"),
        "RU" to setOf("ru"), "BY" to setOf("ru"), "KZ" to setOf("ru"),
        "UA" to setOf("uk", "ru"),
        "TR" to setOf("tr"), "JP" to setOf("ja"), "KR" to setOf("ko"),
        "CN" to setOf("zh"), "TW" to setOf("zh"), "HK" to setOf("zh", "en"),
        "VN" to setOf("vi"), "TH" to setOf("th"), "ID" to setOf("id"),
        "MY" to setOf("id"), // Malay/Indonesian region — distinct from en/cs
        "IN" to setOf("hi", "en", "ta", "te", "bn", "mr", "gu", "kn", "ml", "pa"),
        "PK" to setOf("ur", "en"), "BD" to setOf("bn"),
        "SA" to setOf("ar"), "EG" to setOf("ar"), "AE" to setOf("ar", "en"),
        "MA" to setOf("ar", "fr"), "IQ" to setOf("ar"), "JO" to setOf("ar"),
        "IR" to setOf("fa"), "IL" to setOf("he"),
        "GR" to setOf("el"), "RO" to setOf("ro"), "HU" to setOf("hu"),
        "BG" to setOf("bg"), "HR" to setOf("hr"), "RS" to setOf("sr"),
        "SI" to setOf("sl"), "FI" to setOf("fi"), "EE" to setOf("et"),
        "LV" to setOf("lv"), "LT" to setOf("lt"),
        "SE" to setOf("sv"), "NO" to setOf("no"), "DK" to setOf("da"),
    )

    /**
     * Regions where a large fraction of creators produce English-language
     * global videos: never reject an English-titled video solely on region.
     */
    private val GLOBAL_ENGLISH_HUBS: Set<String> = setOf(
        "US", "GB", "UK", "CA", "AU", "NZ", "IE", "ZA", "SG", "PH", "NG",
        "IN", "SE", "NO", "DK", "NL", "FI", "DE", "AT", "CH", "BE", "HK", "AE",
    )

    /**
     * Script -> languages that legitimately use it. A language filter such as
     * ["en"] must reject Cyrillic/Han/Arabic/etc. text even when the lightweight
     * stopword detector cannot name the exact language.
     */
    private val SCRIPT_LANGUAGES: List<Pair<(Char) -> Boolean, Set<String>>> = listOf(
        { c: Char -> c.code in 0x0400..0x052F } to setOf("ru", "uk", "bg", "sr", "mk", "be", "kk"),
        { c: Char -> c.code in 0x0370..0x03FF } to setOf("el"),
        { c: Char -> c.code in 0x0600..0x06FF || c.code in 0x0750..0x077F } to setOf("ar", "fa", "ur"),
        { c: Char -> c.code in 0x0590..0x05FF } to setOf("he"),
        { c: Char -> c.code in 0x0900..0x097F } to setOf("hi", "mr", "ne"),
        { c: Char -> c.code in 0x0980..0x09FF } to setOf("bn"),
        { c: Char -> c.code in 0x0A00..0x0A7F } to setOf("pa"),
        { c: Char -> c.code in 0x0A80..0x0AFF } to setOf("gu"),
        { c: Char -> c.code in 0x0B80..0x0BFF } to setOf("ta"),
        { c: Char -> c.code in 0x0C00..0x0C7F } to setOf("te"),
        { c: Char -> c.code in 0x0C80..0x0CFF } to setOf("kn"),
        { c: Char -> c.code in 0x0D00..0x0D7F } to setOf("ml"),
        { c: Char -> c.code in 0x0E00..0x0E7F } to setOf("th"),
        { c: Char -> c.code in 0x4E00..0x9FFF } to setOf("zh", "ja"),
        { c: Char -> c.code in 0x3040..0x30FF } to setOf("ja"),
        { c: Char -> c.code in 0xAC00..0xD7AF || c.code in 0x1100..0x11FF } to setOf("ko"),
    )

    fun hasNonLatinScript(text: String): Boolean =
        text.any { ch -> ch.isLetter() && ch.code > 0x024F }

    /** True when [allowedSet] contains at least one language for every non-Latin script in [text]. */
    fun scriptsAllowed(text: String, allowedSet: Set<String>): Boolean {
        if (text.isEmpty()) return true
        for ((matches, langs) in SCRIPT_LANGUAGES) {
            if (text.any { matches(it) } && allowedSet.none { it in langs }) {
                return false
            }
        }
        return true
    }

    /** Normalizes BCP-47 tags ("en-US", "pt_BR", "zh-Hans") to base ISO code. */
    fun normalizeCode(raw: String): String {
        val clean = raw.trim().lowercase().replace('_', '-')
        if (clean.isEmpty()) return ""
        val base = clean.substringBefore('-')
        val mapped = when (base) {
            "tl" -> "fil"
            "iw" -> "he"
            "nb", "nn" -> "no"
            "in" -> "id"
            "cmn", "yue" -> "zh"
            else -> base
        }
        return if (mapped in NON_LANGUAGE_PLATFORM_CODES) "" else mapped
    }

    /** Builds upstream search locale params for the first active language filter. */
    fun localeFor(allowed: Collection<String>): SearchLocale? {
        val primary = allowed.asSequence()
            .map(::normalizeCode)
            .firstOrNull { it.isNotEmpty() }
            ?: return null
        val option = LanguageCatalog.find(primary)
        val region = option?.defaultRegion ?: "US"
        val mkt = option?.market ?: "$primary-$region"
        val yahooLang = if (primary == "zh") "zh-Hant" else primary
        return SearchLocale(
            hl = primary,
            gl = region,
            mkt = mkt,
            yahooVl = "lang_$yahooLang",
        )
    }

    /**
     * Layered language decision (strongest signal wins):
     *  1. Spoken audio / original caption track language (YouTube audio/captions, yt-dlp language)
     *  2. Platform language tag (FxTwitter `lang`, TikTok `textLanguage`, Reddit `language`)
     *  3. Origin/region code (TikWM `region` / TikTok `locationCreated`) — soft/weighted
     *  4. Text script & stopword detector on title/description/creator
     */
    fun evaluate(
        allowed: Collection<String>,
        audioLanguage: String = "",
        platformLanguage: String = "",
        regionCode: String = "",
        text: String = "",
    ): Decision {
        if (allowed.isEmpty()) {
            val best = normalizeCode(audioLanguage)
                .ifEmpty { normalizeCode(platformLanguage) }
                .ifEmpty { LanguageDetector.detect(text) }
            return Decision(true, best.ifEmpty { LanguageCatalog.UNKNOWN }, "unfiltered")
        }
        val allowedSet = allowed.mapTo(HashSet()) { normalizeCode(it) }.apply { remove("") }
        if (allowedSet.isEmpty()) {
            return Decision(true, LanguageCatalog.UNKNOWN, "unfiltered")
        }
        // Decisive script gate: text written in a script none of the allowed
        // languages uses can never leak through as "unknown".
        if (!scriptsAllowed(text, allowedSet)) {
            return Decision(false, LanguageDetector.detect(text).ifEmpty { LanguageCatalog.UNKNOWN }, "script")
        }

        // Layer 1: spoken audio / original caption language (decisive — catches foreign audio with English title!)
        val audio = normalizeCode(audioLanguage)
        if (audio.isNotEmpty()) {
            return Decision(audio in allowedSet, audio, "audio")
        }

        // Layer 2: explicit platform language field (FxTwitter lang, TikTok textLanguage)
        val platform = normalizeCode(platformLanguage)
        if (platform.isNotEmpty()) {
            return Decision(platform in allowedSet, platform, "platform")
        }

        // Text detection (used both to validate region and as Layer 4 fallback)
        val detected = normalizeCode(LanguageDetector.detect(text))

        // Layer 3: origin/region code (soft/weighted)
        val region = regionCode.trim().uppercase()
        val regionLangs = REGION_PRIMARY_LANGUAGES[region]
        if (regionLangs != null) {
            // Region matches allowed language: allow neutral/short titles ("Minecraft 100 Days")
            // unless text is confidently in a DIFFERENT language.
            if (regionLangs.any { it in allowedSet }) {
                if (detected.isNotEmpty() && detected !in allowedSet) {
                    return Decision(false, detected, "text-override")
                }
                val matched = regionLangs.first { it in allowedSet }
                return Decision(true, detected.ifEmpty { matched }, "region-match")
            }
            // Region does NOT match allowed language:
            // If user wants English and region is a global English hub, allow if text says English.
            if ("en" in allowedSet && region in GLOBAL_ENGLISH_HUBS && detected == "en") {
                return Decision(true, "en", "text-global-hub")
            }
            // Otherwise if text did NOT confidently match an allowed language (e.g. short/neutral
            // title "Minecraft" or "DJ Borneo" from MY/JP/RU/BR/TH), reject via region mismatch!
            if (detected.isEmpty() || detected !in allowedSet) {
                return Decision(false, detected.ifEmpty { regionLangs.first() }, "region-mismatch")
            }
            // Even when text looks English, for strongly single-language non-hub regions
            // (e.g. Czech user filtering ["cs"] on a BR/JP/MY clip), reject if text != allowed.
            return Decision(detected in allowedSet, detected, "text-over-region")
        }

        // Layer 4: text fallback
        if (detected.isNotEmpty()) {
            return Decision(detected in allowedSet, detected, "text")
        }
        return Decision(true, LanguageCatalog.UNKNOWN, "und")
    }

    /**
     * True when a feed item in [detected] passes the [allowed] filter.
     *
     * Confidently detected off-language items (non-Latin scripts or Latin text
     * with clear language stopwords/diacritics, or platform/audio metadata) are
     * strictly rejected. Unknown ("und") items pass so short titles, proper
     * nouns ("Minecraft 100 Days"), and URL-only discovery surfaces are never
     * starved before stream metadata arrives.
     */
    fun allows(detected: String, allowed: Collection<String>): Boolean {
        if (allowed.isEmpty()) return true
        val code = normalizeCode(detected)
        if (code.isEmpty()) return true
        val allowedSet = allowed.mapTo(HashSet()) { normalizeCode(it) }
        return code in allowedSet
    }

    /**
     * Language gate for search queries. Unknown ("und") text still
     * passes here so short topics and proper nouns ("Minecraft", "Rain World")
     * remain searchable; only confident off-language queries are dropped.
     * Feed items themselves are gated strictly by [allows].
     */
    fun allowsText(text: String, allowed: Collection<String>): Boolean {
        if (allowed.isEmpty()) return true
        val allowedSet = allowed.mapTo(HashSet()) { normalizeCode(it) }.apply { remove("") }
        if (allowedSet.isEmpty()) return true
        if (!scriptsAllowed(text, allowedSet)) return false
        val detected = LanguageDetector.detect(text)
        if (detected == LanguageCatalog.UNKNOWN) return true
        return detected.trim().lowercase() in allowedSet
    }

    /** Drops confidently off-language entries; order is preserved. */
    fun filterAllowed(texts: Collection<String>, allowed: Collection<String>): List<String> {
        if (allowed.isEmpty()) return texts.toList()
        return texts.filter { allowsText(it, allowed) }
    }

    /** Valid, deduplicated, sorted codes; unknown codes are dropped. */
    fun sanitize(codes: Collection<String>): List<String> = codes
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() && LanguageCatalog.isKnown(it) }
        .distinct()
        .sorted()

    /**
     * Toggles one language. The result is never empty (removing the last
     * language falls back to "all"), so the feed can never be empty by
     * accident.
     */
    fun toggle(allowed: Collection<String>, code: String): List<String> {
        val normalized = sanitize(allowed)
        val target = code.trim().lowercase()
        if (!LanguageCatalog.isKnown(target)) return normalized
        val next = if (target in normalized) {
            normalized - target
        } else {
            normalized + target
        }
        return if (next.isEmpty()) emptyList() else sanitize(next)
    }

    fun summary(allowed: Collection<String>): String = when {
        allowed.isEmpty() -> "All languages"
        allowed.size == 1 -> LanguageCatalog.label(allowed.first())
        else -> "${allowed.size} languages"
    }
}
