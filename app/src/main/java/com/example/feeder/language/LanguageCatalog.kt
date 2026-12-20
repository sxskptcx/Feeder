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

    data class Option(val code: String, val name: String, val native: String)

    /** English first, then alphabetical; enough to cover common feed content. */
    val options: List<Option> = listOf(
        Option("en", "English", "English"),
        Option("ar", "Arabic", "العربية"),
        Option("bn", "Bengali", "বাংলা"),
        Option("bg", "Bulgarian", "Български"),
        Option("zh", "Chinese", "中文"),
        Option("hr", "Croatian", "Hrvatski"),
        Option("cs", "Czech", "Čeština"),
        Option("da", "Danish", "Dansk"),
        Option("nl", "Dutch", "Nederlands"),
        Option("et", "Estonian", "Eesti"),
        Option("fil", "Filipino", "Filipino"),
        Option("fi", "Finnish", "Suomi"),
        Option("fr", "French", "Français"),
        Option("de", "German", "Deutsch"),
        Option("el", "Greek", "Ελληνικά"),
        Option("gu", "Gujarati", "ગુજરાતી"),
        Option("he", "Hebrew", "עברית"),
        Option("hi", "Hindi", "हिन्दी"),
        Option("hu", "Hungarian", "Magyar"),
        Option("id", "Indonesian", "Bahasa Indonesia"),
        Option("it", "Italian", "Italiano"),
        Option("ja", "Japanese", "日本語"),
        Option("kn", "Kannada", "ಕನ್ನಡ"),
        Option("ko", "Korean", "한국어"),
        Option("lv", "Latvian", "Latviešu"),
        Option("lt", "Lithuanian", "Lietuvių"),
        Option("ml", "Malayalam", "മലയാളം"),
        Option("mr", "Marathi", "मराठी"),
        Option("no", "Norwegian", "Norsk"),
        Option("pa", "Punjabi", "ਪੰਜਾਬੀ"),
        Option("fa", "Persian", "فارسی"),
        Option("pl", "Polish", "Polski"),
        Option("pt", "Portuguese", "Português"),
        Option("ro", "Romanian", "Română"),
        Option("ru", "Russian", "Русский"),
        Option("sr", "Serbian", "Српски"),
        Option("sk", "Slovak", "Slovenčina"),
        Option("sl", "Slovenian", "Slovenščina"),
        Option("es", "Spanish", "Español"),
        Option("sv", "Swedish", "Svenska"),
        Option("ta", "Tamil", "தமிழ்"),
        Option("te", "Telugu", "తెలుగు"),
        Option("th", "Thai", "ไทย"),
        Option("tr", "Turkish", "Türkçe"),
        Option("uk", "Ukrainian", "Українська"),
        Option("ur", "Urdu", "اردو"),
        Option("vi", "Vietnamese", "Tiếng Việt"),
    )

    private val byCode = options.associateBy { it.code }

    fun find(code: String): Option? = byCode[code.trim().lowercase()]

    fun isKnown(code: String): Boolean = find(code) != null

    fun label(code: String): String = find(code)?.name ?: code.uppercase()
}
