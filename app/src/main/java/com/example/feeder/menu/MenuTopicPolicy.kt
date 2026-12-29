package com.example.feeder.menu

/**
 * Phase 3.1g - menu topic naming rules.
 *
 * Raw topic names often describe a video ("Big Bang Theory bloopers and
 * compilation scenes") instead of the interest ("Big Bang Theory"). This policy strips
 * trailing generic descriptors, the first half of the planned hierarchy
 * (category -> subcategory -> item). It never invents a name: it only removes
 * words that describe the format, never the subject.
 */
object MenuTopicPolicy {

    const val MAX_TOPIC_CHARS: Int = 40

    /**
     * Longest first. "and" is included so "bloopers and compilation scenes"
     * peels completely instead of leaving a dangling conjunction.
     */
    private val GENERIC_SUFFIXES: List<String> = listOf(
        "and compilation scenes",
        "compilation scenes",
        "compilation",
        "bloopers",
        "clips",
        "clip",
        "scenes",
        "scene",
        "tutorials",
        "tutorial",
        "stories",
        "story",
        "tales",
        "tale",
        "analysis",
        "explained",
        "deep dive",
        "gameplay",
        "highlights",
        "moments",
        "series",
        "videos",
        "video",
        "content",
        "from scratch",
        "for beginners",
        "programming",
        "and",
    ).sortedByDescending { it.length }

    /** Short, subject-first name; idempotent and never blank for a non-blank input. */
    fun canonicalize(raw: String): String {
        val original = raw.replace(Regex("\\s+"), " ").trim()
        var text = original.trimEnd('.', ',', ';', ':')
        var changed = true
        while (changed && text.isNotEmpty()) {
            changed = false
            for (suffix in GENERIC_SUFFIXES) {
                if (text.equals(suffix, ignoreCase = true)) {
                    text = ""
                    changed = true
                    break
                }
                if (text.endsWith(" $suffix", ignoreCase = true)) {
                    text = text.dropLast(suffix.length + 1)
                        .trim()
                        .trimEnd('.', ',', ';', ':')
                    changed = true
                    break
                }
            }
        }
        val result = if (text.isBlank()) original else text
        if (result.length <= MAX_TOPIC_CHARS) return result
        // Cut on a word boundary instead of mid-word.
        val cut = result.take(MAX_TOPIC_CHARS)
        return cut.substringBeforeLast(' ').trim().ifEmpty { cut }
    }

    /**
     * True when two names denote the same interest by lexical rules:
     * equal after canonicalization (including simple English singular/plural
     * and punctuation/hyphen normalization), or one contains the other as
     * whole words.
     */
    fun sameInterest(a: String, b: String): Boolean {
        val left = LabelPolicy.canonicalLabel(canonicalize(a))
        val right = LabelPolicy.canonicalLabel(canonicalize(b))
        if (left.isEmpty() || right.isEmpty()) return false
        if (left == right) return true
        val leftStem = stemPhrase(left)
        val rightStem = stemPhrase(right)
        if (leftStem.isNotEmpty() && leftStem == rightStem) return true
        return containsWords(left, right) ||
            containsWords(right, left) ||
            containsWords(leftStem, rightStem) ||
            containsWords(rightStem, leftStem)
    }

    /** Normalizes simple English plurals word-by-word so "cats" matches "cat". */
    fun stemPhrase(canonical: String): String = canonical
        .split(' ')
        .filter { it.isNotBlank() }
        .joinToString(" ") { stemWord(it) }

    private fun stemWord(word: String): String = when {
        word.length > 4 && word.endsWith("ies") -> word.dropLast(3) + "y"
        word.length > 4 && (
            word.endsWith("ches") || word.endsWith("shes") ||
                word.endsWith("xes") || word.endsWith("zes") || word.endsWith("ses")
            ) -> word.dropLast(2)
        word.length > 3 && word.endsWith("s") && !word.endsWith("ss") && !word.endsWith("us") ->
            word.dropLast(1)
        else -> word
    }

    private fun containsWords(haystack: String, needle: String): Boolean {
        if (needle.length < 3) return false
        val index = haystack.indexOf(needle)
        if (index < 0) return false
        val before = index == 0 || !haystack[index - 1].isLetterOrDigit()
        val afterIndex = index + needle.length
        val after = afterIndex == haystack.length || !haystack[afterIndex].isLetterOrDigit()
        return before && after
    }
}
