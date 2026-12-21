package com.example.feeder.language

/**
 * The languages the user can pick in Menu -> Languages.
 *
 * Only codes [LanguageDetector] can actually distinguish are offered; tests
 * keep this list and [LanguageDetector.supportedLanguages] in sync. "und" is
 * unknown, "all" is the empty selection (no filter).
 */
object LanguageCatalog {

    const val UNKNOWN: String = "und"

    data class Option(
        val code: String,
        val name: String,
        val native: String,
        val defaultRegion: String = "US",
        val market: String = "$code-${defaultRegion}",
    )

    /** English first, then alphabetical; enough to cover common feed content. */
    val options: List<Option> = listOf(
        Option("en", "English", "English", "US", "en-US"),
        Option("ar", "Arabic", "العربية", "SA", "ar-SA"),
        Option("bn", "Bengali", "বাংলা", "BD", "bn-BD"),
        Option("bg", "Bulgarian", "Български", "BG", "bg-BG"),
        Option("zh", "Chinese", "中文", "TW", "zh-TW"),
        Option("hr", "Croatian", "Hrvatski", "HR", "hr-HR"),
        Option("cs", "Czech", "Čeština", "CZ", "cs-CZ"),
        Option("da", "Danish", "Dansk", "DK", "da-DK"),
        Option("nl", "Dutch", "Nederlands", "NL", "nl-NL"),
        Option("et", "Estonian", "Eesti", "EE", "et-EE"),
        Option("fil", "Filipino", "Filipino", "PH", "fil-PH"),
        Option("fi", "Finnish", "Suomi", "FI", "fi-FI"),
        Option("fr", "French", "Français", "FR", "fr-FR"),
        Option("de", "German", "Deutsch", "DE", "de-DE"),
        Option("el", "Greek", "Ελληνικά", "GR", "el-GR"),
        Option("gu", "Gujarati", "ગુજરાતી", "IN", "gu-IN"),
        Option("he", "Hebrew", "עברית", "IL", "he-IL"),
        Option("hi", "Hindi", "हिन्दी", "IN", "hi-IN"),
        Option("hu", "Hungarian", "Magyar", "HU", "hu-HU"),
        Option("id", "Indonesian", "Bahasa Indonesia", "ID", "id-ID"),
        Option("it", "Italian", "Italiano", "IT", "it-IT"),
        Option("ja", "Japanese", "日本語", "JP", "ja-JP"),
        Option("kn", "Kannada", "ಕನ್ನಡ", "IN", "kn-IN"),
        Option("ko", "Korean", "한국어", "KR", "ko-KR"),
        Option("lv", "Latvian", "Latviešu", "LV", "lv-LV"),
        Option("lt", "Lithuanian", "Lietuvių", "LT", "lt-LT"),
        Option("ml", "Malayalam", "മലയാളം", "IN", "ml-IN"),
        Option("mr", "Marathi", "मराठी", "IN", "mr-IN"),
        Option("no", "Norwegian", "Norsk", "NO", "nb-NO"),
        Option("pa", "Punjabi", "ਪੰਜਾਬੀ", "IN", "pa-IN"),
        Option("fa", "Persian", "فارسی", "IR", "fa-IR"),
        Option("pl", "Polish", "Polski", "PL", "pl-PL"),
        Option("pt", "Portuguese", "Português", "BR", "pt-BR"),
        Option("ro", "Romanian", "Română", "RO", "ro-RO"),
        Option("ru", "Russian", "Русский", "RU", "ru-RU"),
        Option("sr", "Serbian", "Српски", "RS", "sr-RS"),
        Option("sk", "Slovak", "Slovenčina", "SK", "sk-SK"),
        Option("sl", "Slovenian", "Slovenščina", "SI", "sl-SI"),
        Option("es", "Spanish", "Español", "ES", "es-ES"),
        Option("sv", "Swedish", "Svenska", "SE", "sv-SE"),
        Option("ta", "Tamil", "தமிழ்", "IN", "ta-IN"),
        Option("te", "Telugu", "తెలుగు", "IN", "te-IN"),
        Option("th", "Thai", "ไทย", "TH", "th-TH"),
        Option("tr", "Turkish", "Türkçe", "TR", "tr-TR"),
        Option("uk", "Ukrainian", "Українська", "UA", "uk-UA"),
        Option("ur", "Urdu", "اردو", "PK", "ur-PK"),
        Option("vi", "Vietnamese", "Tiếng Việt", "VN", "vi-VN"),
    )

    private val byCode = options.associateBy { it.code }

    fun find(code: String): Option? = byCode[code.trim().lowercase()]

    fun isKnown(code: String): Boolean = find(code) != null

    fun label(code: String): String = find(code)?.name ?: code.uppercase()
}
