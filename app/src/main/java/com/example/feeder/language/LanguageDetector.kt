package com.example.feeder.language

/**
 * Phase 3.2 - a lightweight, fully offline language hint for feed items.
 *
 * Two signals, cheapest first:
 *  1. the writing system (Devanagari, Kana, Hangul, ...): decisive and cheap;
 *  2. Latin-script stop words plus diacritics for the European languages.
 *
 * It is a filter hint, not a translator: short titles with no signal are
 * treated as English, and unknown text is "und". Pure JVM and deterministic.
 */
object LanguageDetector {

    private const val MAX_CHARS = 800

    fun detect(raw: String): String {
        val text = raw.replace(Regex("https?://\\S+"), " ").take(MAX_CHARS)
        if (text.isBlank()) return LanguageCatalog.UNKNOWN
        var devanagari = 0
        var bengali = 0
        var gurmukhi = 0
        var gujarati = 0
        var tamil = 0
        var telugu = 0
        var kannada = 0
        var malayalam = 0
        var thai = 0
        var hebrew = 0
        var arabic = 0
        var greek = 0
        var cyrillic = 0
        var kana = 0
        var han = 0
        var hangul = 0
        var latin = 0
        for (char in text) {
            when (char.code) {
                in 0x0900..0x097F -> devanagari++
                in 0x0980..0x09FF -> bengali++
                in 0x0A00..0x0A7F -> gurmukhi++
                in 0x0A80..0x0AFF -> gujarati++
                in 0x0B80..0x0BFF -> tamil++
                in 0x0C00..0x0C7F -> telugu++
                in 0x0C80..0x0CFF -> kannada++
                in 0x0D00..0x0D7F -> malayalam++
                in 0x0E00..0x0E7F -> thai++
                in 0x0590..0x05FF -> hebrew++
                in 0x0600..0x06FF, in 0x0750..0x077F -> arabic++
                in 0x0370..0x03FF -> greek++
                in 0x0400..0x04FF -> cyrillic++
                in 0x3040..0x30FF -> kana++
                in 0x4E00..0x9FFF -> han++
                in 0xAC00..0xD7AF, in 0x1100..0x11FF -> hangul++
                in 0x0041..0x005A, in 0x0061..0x007A, in 0x00C0..0x024F -> latin++
            }
        }
        return when {
            devanagari > 0 -> "hi"
            bengali > 0 -> "bn"
            gurmukhi > 0 -> "pa"
            gujarati > 0 -> "gu"
            tamil > 0 -> "ta"
            telugu > 0 -> "te"
            kannada > 0 -> "kn"
            malayalam > 0 -> "ml"
            thai > 0 -> "th"
            hebrew > 0 -> "he"
            arabic > 0 -> "ar"
            greek > 0 -> "el"
            hangul > 0 -> "ko"
            kana > 0 -> "ja"
            han > 0 -> "zh"
            cyrillic > 0 -> "ru"
            latin > 0 -> latinLanguage(text.lowercase())
            else -> LanguageCatalog.UNKNOWN
        }
    }

    // Latin-script scoring: one point per whole-word stop word, diacritics as
    // a tie breaker. The lowest-priority languages only win on a clear lead.

    private val STOP_WORDS: Map<String, Set<String>> = mapOf(
        "en" to setOf("the", "and", "you", "to", "of", "is", "in", "that", "it", "for", "with", "this", "what", "how", "my", "we"),
        "de" to setOf("der", "die", "und", "das", "ist", "nicht", "ein", "eine", "mit", "für", "auf", "ich", "du", "wir", "von"),
        "es" to setOf("el", "la", "los", "las", "que", "de", "y", "en", "un", "una", "por", "con", "para", "mi", "es"),
        "fr" to setOf("le", "la", "les", "des", "et", "est", "une", "un", "pour", "dans", "que", "pas", "je", "avec"),
        "pt" to setOf("os", "as", "que", "de", "e", "do", "da", "em", "um", "uma", "para", "com", "não", "meu"),
        "it" to setOf("il", "la", "gli", "le", "che", "di", "e", "un", "una", "per", "con", "non", "sono", "mio"),
        "nl" to setOf("het", "een", "en", "van", "is", "dat", "op", "te", "ik", "niet", "met"),
        "pl" to setOf("i", "w", "na", "z", "do", "to", "że", "jest", "nie", "się"),
        "tr" to setOf("ve", "bir", "bu", "için", "ile", "de", "da", "çok", "ben"),
        "id" to setOf("yang", "dan", "di", "ini", "itu", "untuk", "dengan", "saya", "tidak"),
        "vi" to setOf("và", "của", "là", "có", "trong", "một", "không", "tôi"),
    )

    private val DIACRITICS: Map<String, Regex> = mapOf(
        "de" to Regex("[äöüß]"),
        "es" to Regex("[ñ¿¡]"),
        "fr" to Regex("[èêàçœ]"),
        "pt" to Regex("[ãõç]"),
        "it" to Regex("[àèéòùì]"),
        "pl" to Regex("[ąęłżźćńś]"),
        "tr" to Regex("[ğışçöü]"),
        "vi" to Regex("[ơưăđạảấầẩẫậắằẳẵặẹẻẽếềểễệ]"),
        "cs" to Regex("[ěščřžýáíéů]"),
        "sv" to Regex("[åäö]"),
    )

    private fun latinLanguage(lower: String): String {
        val words = lower.split(Regex("[^\\p{L}']+")).filter { it.isNotEmpty() }
        val wordSet = words.toSet()
        val scores = LinkedHashMap<String, Int>()
        for ((code, stops) in STOP_WORDS) {
            scores[code] = stops.count { it in wordSet }
        }
        for ((code, pattern) in DIACRITICS) {
            if (pattern.containsMatchIn(lower)) {
                scores[code] = (scores[code] ?: 0) + 2
            }
        }
        val best = scores.maxByOrNull { it.value }
        if (best != null && best.value >= 2) return best.key
        // A short Latin title with no evidence is most likely English; this is
        // a documented heuristic, not a claim.
        return if (words.isNotEmpty()) "en" else LanguageCatalog.UNKNOWN
    }
}
