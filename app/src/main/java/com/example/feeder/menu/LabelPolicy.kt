package com.example.feeder.menu

/**
 * Small canonical label utility shared by the menu, cook and validator
 * policies. Labels are matched case/whitespace-insensitively and a leading
 * "#" is ignored.
 */
object LabelPolicy {

    private const val WHITESPACE = "\\s+"

    fun canonicalLabel(raw: String): String =
        raw.lowercase()
            .replace(Regex(WHITESPACE), " ")
            .trim()
            .removePrefix("#")
}
