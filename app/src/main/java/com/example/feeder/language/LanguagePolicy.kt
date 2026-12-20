package com.example.feeder.language

/**
 * Phase 3.2 - the user's language filter.
 *
 * The language tab belongs to the user; a cook never writes it. An EMPTY list
 * means "all languages" (the default), so a fresh install is unfiltered.
 */
object LanguagePolicy {

    /**
     * True when a feed item in [detected] passes the [allowed] filter.
     *
     * Confidently detected off-language items (non-Latin scripts or Latin text
     * with clear language stopwords/diacritics) are strictly rejected. Unknown
     * ("und") items pass so short titles, proper nouns ("Minecraft 100 Days"),
     * and URL-only discovery surfaces (TikTok/Instagram before stream metadata
     * is fetched) are never starved.
     */
    fun allows(detected: String, allowed: Collection<String>): Boolean {
        if (allowed.isEmpty()) return true
        val code = detected.trim().lowercase().ifEmpty { LanguageCatalog.UNKNOWN }
        if (code == LanguageCatalog.UNKNOWN) return true
        return code in allowed
    }

    /**
     * Language gate for search queries / AI seeds. Unknown ("und") text still
     * passes here so short topics and proper nouns ("Minecraft", "Rain World")
     * remain searchable; only confident off-language queries are dropped.
     * Feed items themselves are gated strictly by [allows].
     */
    fun allowsText(text: String, allowed: Collection<String>): Boolean {
        if (allowed.isEmpty()) return true
        val detected = LanguageDetector.detect(text)
        if (detected == LanguageCatalog.UNKNOWN) return true
        return detected.trim().lowercase() in allowed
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
