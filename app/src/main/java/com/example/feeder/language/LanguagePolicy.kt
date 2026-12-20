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
     * When the user explicitly filters languages, unknown ("und") items are
     * REJECTED: silently treating undetectable items as matching every
     * language is how an "English only" pool ended up 55% und. Detection uses
     * title + creator + description (and resolver metadata when present); an
     * item that cannot be identified never masquerades as an allowed language.
     */
    fun allows(detected: String, allowed: Collection<String>): Boolean {
        if (allowed.isEmpty()) return true
        val code = detected.trim().lowercase().ifEmpty { LanguageCatalog.UNKNOWN }
        if (code == LanguageCatalog.UNKNOWN) return false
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
