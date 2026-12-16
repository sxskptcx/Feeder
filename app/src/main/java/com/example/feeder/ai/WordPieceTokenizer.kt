package com.example.feeder.ai

import java.text.Normalizer

/** Token ids plus the attention mask for one bounded input sequence. */
data class TokenizedText(
    val ids: LongArray,
    val attentionMask: LongArray,
) {
    val length: Int get() = ids.size
}

/**
 * Phase 3.0b - BERT WordPiece tokenizer for the all-MiniLM-L6-v2 embedding
 * model (the same tokenizer as HuggingFace `BertTokenizer` with
 * `do_lower_case=true` and default accent stripping).
 *
 * It is pure JVM on purpose: the exact ids can be unit-tested against
 * reference output from the Python tokenizer (WordPieceTokenizerTest), and the
 * Android glue only has to read `vocab.txt` from the assets.
 *
 * Pipeline (mirrors HuggingFace):
 *  1. clean text: control characters and U+FFFD become spaces,
 *  2. pad CJK characters with spaces,
 *  3. split on whitespace,
 *  4. lowercase + strip accents (NFD, drop combining marks),
 *  5. split punctuation into its own tokens,
 *  6. greedy longest-match-first WordPiece with `##` continuations,
 *  7. add [CLS]/[SEP] and truncate to [maxLength].
 *
 * Everything iterates by code point, exactly like the Python reference: a
 * `Char` loop would split surrogate pairs (an emoji would look like two
 * control characters) and change the ids.
 *
 * The tokenizer is stateless after construction and safe to share.
 */
class WordPieceTokenizer(
    vocab: Map<String, Int>,
    private val lowercase: Boolean = true,
    private val stripAccents: Boolean = true,
    private val maxInputCharsPerWord: Int = 100,
) {
    private val vocab: Map<String, Int> = HashMap(vocab)

    /** Vocabulary size (diagnostics and tests). */
    val vocabularySize: Int get() = vocab.size

    private val unkId: Int = requireToken("[UNK]")
    private val clsId: Int = requireToken("[CLS]")
    private val sepId: Int = requireToken("[SEP]")

    private fun requireToken(token: String): Int =
        vocab[token] ?: throw IllegalArgumentException("Vocabulary is missing $token")

    /**
     * Encodes [text] into ids with [CLS] ... [SEP], truncated to [maxLength]
     * tokens in total. The attention mask is always all ones: the sequence is
     * never padded here.
     */
    fun tokenize(text: String, maxLength: Int = DEFAULT_MAX_LENGTH): TokenizedText {
        require(maxLength >= 2) { "maxLength must leave room for [CLS] and [SEP]" }
        val content = basicTokenize(text)
            .flatMap { wordPiece(it) }
            .take(maxLength - 2)
        val ids = LongArray(content.size + 2)
        ids[0] = clsId.toLong()
        content.forEachIndexed { index, id -> ids[index + 1] = id.toLong() }
        ids[ids.size - 1] = sepId.toLong()
        return TokenizedText(ids = ids, attentionMask = LongArray(ids.size) { 1L })
    }

    /** Convenience view of [tokenize] with Int ids. */
    fun tokenIds(text: String, maxLength: Int = DEFAULT_MAX_LENGTH): List<Int> =
        tokenize(text, maxLength).ids.map { it.toInt() }

    // ------------------------------------------------------------------
    // Basic tokenization
    // ------------------------------------------------------------------

    private fun basicTokenize(text: String): List<String> {
        val cleaned = padChineseChars(cleanText(text))
        val result = mutableListOf<String>()
        for (token in whitespaceTokenize(cleaned)) {
            var word = token
            if (lowercase) word = word.lowercase()
            if (stripAccents) word = stripAccents(word)
            for (part in splitOnPunctuation(word)) {
                if (part.isNotEmpty()) result += part
            }
        }
        return result
    }

    /** HF `clean_text`: control chars and U+FFFD become spaces. */
    private fun cleanText(text: String): String = buildString(text.length) {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (isControl(cp)) append(' ') else appendCodePoint(cp)
            i += Character.charCount(cp)
        }
    }

    /** HF `tokenize_chinese_chars`: CJK characters are their own words. */
    private fun padChineseChars(text: String): String = buildString(text.length + 8) {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (isChineseCodePoint(cp)) {
                append(' ').appendCodePoint(cp).append(' ')
            } else {
                appendCodePoint(cp)
            }
            i += Character.charCount(cp)
        }
    }

    private fun stripAccents(text: String): String {
        val decomposed = Normalizer.normalize(text, Normalizer.Form.NFD)
        return buildString(decomposed.length) {
            for (ch in decomposed) {
                if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) append(ch)
            }
        }
    }

    /** HF `run_split_on_punc` keeps the punctuation as its own token. */
    private fun splitOnPunctuation(word: String): List<String> {
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        var i = 0
        while (i < word.length) {
            val cp = word.codePointAt(i)
            if (isPunctuation(cp)) {
                if (current.isNotEmpty()) {
                    parts += current.toString()
                    current.setLength(0)
                }
                parts += String(Character.toChars(cp))
            } else {
                current.appendCodePoint(cp)
            }
            i += Character.charCount(cp)
        }
        if (current.isNotEmpty()) parts += current.toString()
        return parts
    }

    private fun whitespaceTokenize(text: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (isWhitespace(cp)) {
                if (current.isNotEmpty()) {
                    tokens += current.toString()
                    current.setLength(0)
                }
            } else {
                current.appendCodePoint(cp)
            }
            i += Character.charCount(cp)
        }
        if (current.isNotEmpty()) tokens += current.toString()
        return tokens
    }

    // ------------------------------------------------------------------
    // WordPiece
    // ------------------------------------------------------------------

    private fun wordPiece(token: String): List<Int> {
        if (token.length > maxInputCharsPerWord) return listOf(unkId)
        val ids = mutableListOf<Int>()
        var start = 0
        while (start < token.length) {
            var end = token.length
            var match: Int? = null
            while (start < end) {
                val piece =
                    if (start > 0) "##" + token.substring(start, end)
                    else token.substring(start, end)
                val id = vocab[piece]
                if (id != null) {
                    match = id
                    break
                }
                end--
            }
            val found = match ?: return listOf(unkId)
            ids += found
            start = end
        }
        return ids
    }

    // ------------------------------------------------------------------
    // Character classes (exact HuggingFace definitions, code-point based)
    // ------------------------------------------------------------------

    private fun isControl(codePoint: Int): Boolean {
        if (codePoint == 0xFFFD || codePoint == 0) return true
        if (codePoint == '\t'.code || codePoint == '\n'.code || codePoint == '\r'.code) return false
        return when (Character.getType(codePoint)) {
            Character.CONTROL.toInt(),
            Character.FORMAT.toInt(),
            Character.UNASSIGNED.toInt(),
            Character.PRIVATE_USE.toInt(),
            Character.SURROGATE.toInt(),
            -> true

            else -> false
        }
    }

    private fun isWhitespace(codePoint: Int): Boolean =
        codePoint == ' '.code || codePoint == '\t'.code || codePoint == '\n'.code ||
            codePoint == '\r'.code || Character.getType(codePoint) == Character.SPACE_SEPARATOR.toInt()

    private fun isPunctuation(codePoint: Int): Boolean {
        if (codePoint in 33..47 || codePoint in 58..64 || codePoint in 91..96 || codePoint in 123..126) {
            return true
        }
        return when (Character.getType(codePoint)) {
            Character.CONNECTOR_PUNCTUATION.toInt(),
            Character.DASH_PUNCTUATION.toInt(),
            Character.START_PUNCTUATION.toInt(),
            Character.END_PUNCTUATION.toInt(),
            Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
            Character.FINAL_QUOTE_PUNCTUATION.toInt(),
            Character.OTHER_PUNCTUATION.toInt(),
            -> true

            else -> false
        }
    }

    private fun isChineseCodePoint(codePoint: Int): Boolean =
        codePoint in 0x4E00..0x9FFF ||
            codePoint in 0x3400..0x4DBF ||
            codePoint in 0x20000..0x2A6DF ||
            codePoint in 0x2A700..0x2B73F ||
            codePoint in 0x2B740..0x2B81F ||
            codePoint in 0x2B820..0x2CEAF ||
            codePoint in 0xF900..0xFAFF ||
            codePoint in 0x2F800..0x2FA1F

    companion object {
        /** all-MiniLM-L6-v2 was trained with max_seq_length 256. */
        const val DEFAULT_MAX_LENGTH: Int = 256
    }
}
