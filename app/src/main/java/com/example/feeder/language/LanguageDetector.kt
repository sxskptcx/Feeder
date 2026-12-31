package com.example.feeder.language

/**
 * Phase 3.2 - a lightweight, fully offline language hint for feed items.
 *
 * Signals, cheapest first:
 *  1. the writing system (Devanagari, Bengali, Kana, Hangul, ...): decisive;
 *  2. for shared scripts (Cyrillic, Arabic, Devanagari) distinctive letters
 *     plus stop words separate the offered languages;
 *  3. Latin-script stop words plus diacritics for every offered Latin language.
 *
 * It is a filter hint, not a translator: text with no real evidence returns
 * [LanguageCatalog.UNKNOWN] ("und") instead of guessing English. Unknown text
 * passes the language filter, so short titles and proper nouns never starve a
 * non-English feed to zero. Pure JVM and deterministic.
 */
object LanguageDetector {

    private const val MAX_CHARS = 800
    private const val MIN_SCORE = 2
    private const val LETTER_BONUS = 3
    private const val DIACRITIC_BONUS = 2
    private const val MAX_DIACRITIC_MATCHES = 4

    private val URL_REGEX = Regex("https?://\\S+")
    // Include combining marks (\p{M}) so Devanagari/Arabic vowel signs stay
    // attached to their words instead of splitting them apart.
    private val WORD_SPLIT = Regex("[^\\p{L}\\p{M}']+")

    /**
     * Languages the picker may offer: every code below has a distinguishing
     * signal, and [LanguageCatalog.options] is kept in sync by tests.
     */
    val supportedLanguages: Set<String> = setOf(
        "en", "ar", "bn", "bg", "zh", "hr", "cs", "da", "nl", "et", "fil",
        "fi", "fr", "de", "el", "gu", "he", "hi", "hu", "id", "it", "ja",
        "kn", "ko", "lv", "lt", "ml", "mr", "no", "pa", "fa", "pl", "pt",
        "ro", "ru", "sr", "sk", "sl", "es", "sv", "ta", "te", "th", "tr",
        "uk", "ur", "vi",
    )

    fun supports(code: String): Boolean = code.trim().lowercase() in supportedLanguages

    private data class Profile(
        val code: String,
        val stops: Set<String>,
        val letters: String = "",
        val diacritics: Regex? = null,
        val patterns: List<Pair<Regex, Int>> = emptyList(),
    )

    fun detect(raw: String): String {
        val text = raw.replace(URL_REGEX, " ").take(MAX_CHARS)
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
        val lower = text.lowercase()
        return when {
            devanagari > 0 -> bestOf(lower, DEVANAGARI_PROFILES)
            bengali > 0 -> "bn"
            gurmukhi > 0 -> "pa"
            gujarati > 0 -> "gu"
            tamil > 0 -> "ta"
            telugu > 0 -> "te"
            kannada > 0 -> "kn"
            malayalam > 0 -> "ml"
            thai > 0 -> "th"
            hebrew > 0 -> "he"
            arabic > 0 -> bestOf(lower, ARABIC_PROFILES)
            greek > 0 -> "el"
            hangul > 0 -> "ko"
            kana > 0 -> "ja"
            han > 0 -> "zh"
            cyrillic > 0 -> bestOf(lower, CYRILLIC_PROFILES)
            latin > 0 -> bestOf(lower, LATIN_PROFILES)
            else -> LanguageCatalog.UNKNOWN
        }
    }

    private fun bestOf(lower: String, profiles: List<Profile>): String {
        val words = lower.split(WORD_SPLIT).filter { it.isNotEmpty() }.toSet()
        val scores = LinkedHashMap<String, Int>()
        for (profile in profiles) {
            var score = profile.stops.count { it in words }
            if (profile.letters.isNotEmpty()) {
                val hits = profile.letters.count { lower.contains(it) }
                score += hits * LETTER_BONUS
            }
            val diacritics = profile.diacritics
            if (diacritics != null) {
                val distinct = diacritics.findAll(lower)
                    .map { it.value }
                    .distinct()
                    .take(MAX_DIACRITIC_MATCHES)
                    .count()
                score += distinct * DIACRITIC_BONUS
            }
            for ((pattern, bonus) in profile.patterns) {
                if (pattern.containsMatchIn(lower)) score += bonus
            }
            scores[profile.code] = score
        }
        val best = scores.values.maxOrNull() ?: 0
        if (best < MIN_SCORE) return LanguageCatalog.UNKNOWN
        val winners = scores.filterValues { it == best }.keys
        // An exact tie means the evidence is not decisive; unknown is safer
        // than confidently dropping a valid title.
        return if (winners.size == 1) winners.first() else LanguageCatalog.UNKNOWN
    }

    // ------------------------------------------------------------------
    // Shared scripts
    // ------------------------------------------------------------------

    private val CYRILLIC_PROFILES: List<Profile> = listOf(
        Profile(
            code = "ru",
            stops = setOf(
                "и", "в", "во", "на", "что", "это", "как", "не", "для", "с", "со",
                "по", "он", "она", "они", "но", "из", "к", "ко", "у", "был", "была",
                "было", "были", "быть", "его", "её", "все", "всё", "мы", "вы", "я",
                "ты", "очень", "лучшие", "лучших", "моменты", "видео", "новый",
                "новая", "новое", "самый", "самая", "топ", "обзор", "гайд", "почему",
                "когда", "где", "за",
            ),
            letters = "ыэё",
        ),
        Profile(
            code = "uk",
            stops = setOf(
                "і", "й", "та", "в", "у", "на", "з", "що", "це", "як", "не", "для",
                "від", "до", "але", "його", "вона", "вони", "ще", "бути", "має",
                "дуже", "кращі", "кращих", "моменти", "відео", "новий", "нова",
                "найкращі", "найкращі", "чому", "коли", "де", "за",
            ),
            letters = "іїєґ",
        ),
        Profile(
            code = "bg",
            stops = setOf(
                "и", "в", "на", "не", "се", "за", "от", "с", "със", "че", "това",
                "как", "са", "да", "много", "той", "тя", "ние", "вие", "аз", "ти",
                "но", "или", "при", "към", "през", "като", "има", "няма", "най-добри",
                "най-добрите", "моменти", "видео", "нов", "нова", "защо", "кога",
                "къде", "прави",
            ),
            letters = "ѝ",
            patterns = listOf(Regex("ъ[\\s\\S]*ъ") to LETTER_BONUS),
        ),
        Profile(
            code = "sr",
            stops = setOf(
                "и", "у", "на", "за", "од", "са", "да", "се", "је", "су", "као",
                "што", "шта", "не", "али", "овај", "ово", "тај", "то", "ми", "ви",
                "он", "она", "они", "врло", "много", "најбољи", "најбоље", "моменти",
                "видео", "све", "ко", "где", "зашто", "такође", "већ", "само",
            ),
            letters = "ђљњћџ",
        ),
    )

    private val ARABIC_PROFILES: List<Profile> = listOf(
        Profile(
            code = "ar",
            stops = setOf(
                "و", "في", "من", "على", "إلى", "الي", "عن", "أن", "ان", "إن",
                "هذا", "هذه", "ذلك", "تلك", "هو", "هي", "هم", "نحن", "أنا", "انا",
                "أنت", "كان", "كانت", "لا", "ما", "مع", "أو", "او", "ثم", "كل",
                "بعد", "قبل", "جدا", "كيف", "لماذا", "أفضل", "افضل", "لحظات",
                "الفيديو", "مقاطع",
            ),
            letters = "ةىؤئإأآ",
        ),
        Profile(
            code = "fa",
            stops = setOf(
                "و", "در", "به", "از", "که", "این", "را", "با", "برای", "است",
                "می", "یک", "آن", "تا", "هم", "یا", "بود", "شد", "کرد", "تو",
                "ما", "او", "آنها", "خیلی", "چه", "چگونه", "نیست", "هست", "دارد",
                "می‌شود", "بهترین", "لحظات", "ویدیو", "فصل", "شما",
            ),
            letters = "پچژگکی",
        ),
        Profile(
            code = "ur",
            stops = setOf(
                "اور", "میں", "کا", "کی", "کے", "ہے", "ہیں", "سے", "کو", "پر",
                "یہ", "وہ", "یا", "نہیں", "لیے", "بھی", "کیا", "کیسے", "ایک", "دو",
                "بہت", "تھا", "تھی", "تھے", "کر", "رہا", "رہی", "گیا", "گئی",
                "ساتھ", "بہترین", "لمحات", "ویڈیو", "آپ",
            ),
            letters = "ٹڈڑںےھۃپچژگکی",
        ),
    )

    private val DEVANAGARI_PROFILES: List<Profile> = listOf(
        Profile(
            code = "hi",
            stops = setOf(
                "और", "में", "का", "की", "के", "है", "हैं", "से", "को", "पर",
                "यह", "वह", "या", "नहीं", "लिए", "भी", "क्या", "कैसे", "एक", "दो",
                "बहुत", "था", "थी", "थे", "कर", "रहा", "रही", "गया", "गई", "सबसे",
                "अच्छा", "अच्छे", "बनाएं", "बनाना", "सीखें", "वीडियो", "कैसा",
                "क्यों", "किस", "हम", "आप",
            ),
        ),
        Profile(
            code = "mr",
            stops = setOf(
                "आणि", "मध्ये", "चा", "ची", "चे", "आहे", "आहेत", "पासून", "ला",
                "वर", "हा", "ही", "हे", "किंवा", "नाही", "साठी", "सुद्धा", "काय",
                "कसे", "एक", "दोन", "खूप", "होता", "होती", "होते", "करणे", "करत",
                "गेला", "गेली", "गेले", "सर्वात", "चांगले", "चांगला", "बनवा",
                "बनवणे", "व्हिडिओ", "का", "कधी", "आम्ही", "तुम्ही",
            ),
            letters = "ळऱ",
        ),
    )

    // ------------------------------------------------------------------
    // Latin script: stop words + diacritics for every offered language
    // ------------------------------------------------------------------

    private val LATIN_PROFILES: List<Profile> = listOf(
        Profile(
            code = "en",
            stops = setOf(
                "the", "and", "you", "to", "of", "is", "in", "that", "it", "for",
                "with", "this", "what", "how", "my", "we", "are", "was", "were",
                "on", "at", "as", "be", "by", "from", "or", "an", "he", "she",
                "they", "them", "their", "his", "her", "your", "our", "me", "him",
                "us", "not", "no", "but", "if", "so", "do", "does", "did", "have",
                "has", "had", "will", "would", "can", "could", "should", "about",
                "into", "over", "after", "before", "more", "most", "very", "just",
                "when", "where", "why", "who", "which", "there", "here", "all",
                "some", "any", "out", "up", "down", "off", "than", "then", "also",
                "these", "those", "its",
            ),
        ),
        Profile(
            code = "de",
            stops = setOf(
                "der", "die", "das", "den", "dem", "des", "und", "ist", "sind",
                "war", "waren", "nicht", "ein", "eine", "einen", "einem", "einer",
                "mit", "für", "auf", "aus", "bei", "nach", "von", "zu", "zum",
                "zur", "ich", "du", "er", "sie", "es", "wir", "ihr", "mein",
                "dein", "sehr", "wie", "was", "wer", "wo", "wann", "warum", "aber",
                "oder", "auch", "noch", "nur", "schon", "jetzt", "immer", "mehr",
            ),
            diacritics = Regex("[äöüß]"),
        ),
        Profile(
            code = "es",
            stops = setOf(
                "el", "la", "los", "las", "un", "una", "unos", "unas", "que", "de",
                "del", "y", "en", "por", "con", "para", "mi", "mis", "tu", "tus",
                "su", "sus", "es", "son", "está", "están", "era", "fue", "ser",
                "como", "pero", "más", "muy", "también", "cuando", "donde", "porque",
                "este", "esta", "estos", "estas", "ese", "esa", "hay", "no", "sí",
                "al", "lo", "le", "les", "se", "me", "te", "nos", "os", "mejores",
                "momentos", "temporada", "desde", "hasta", "ventana", "noche", "vida",
                "amor", "mundo", "tiempo", "casa", "calle", "ciudad", "país", "hombre",
                "mujer", "niño", "familia", "amigo", "historia", "música", "canción",
                "juego", "trabajo", "escuela", "color", "luz", "sombra", "sueño",
                "miedo", "alegría", "dolor", "guerra", "corazón", "hola", "buenos",
                "buenas", "pero", "porque", "cuando", "donde", "también", "muy",
            ),
            diacritics = Regex("[ñ¿¡áéíóúü]"),
        ),
        Profile(
            code = "fr",
            stops = setOf(
                "le", "la", "les", "un", "une", "des", "du", "de", "et", "est",
                "sont", "était", "être", "pour", "dans", "que", "qui", "quoi",
                "pas", "je", "tu", "il", "elle", "on", "nous", "vous", "ils",
                "elles", "avec", "sans", "sur", "sous", "au", "aux", "ce", "cette",
                "ces", "mais", "ou", "où", "comment", "pourquoi", "quand", "très",
                "plus", "mon", "ma", "mes", "ton", "ta", "tes", "son", "sa", "ses",
                "meilleures", "astuces", "amis", "bonjour", "merci", "nuit", "jour",
                "demain", "hier", "vie", "coeur", "monde", "temps", "maison", "rue",
                "ville", "pays", "homme", "femme", "enfant", "famille", "histoire",
                "musique", "chanson", "livre", "jeu", "travail", "ecole", "couleur",
                "lumiere", "ombre", "reve", "peur", "joie", "douleur", "paix", "guerre",
                "amour", "vive", "détail", "detail",
            ),
            diacritics = Regex("[àâæçéèêëîïôœùûüÿ]"),
        ),
        Profile(
            code = "pt",
            stops = setOf(
                "o", "a", "os", "as", "um", "uma", "uns", "umas", "que", "de",
                "do", "da", "dos", "das", "e", "em", "no", "na", "nos", "nas",
                "para", "com", "por", "pelo", "pela", "não", "meu", "minha", "seu",
                "sua", "é", "são", "era", "foi", "ser", "como", "mas", "mais",
                "muito", "também", "quando", "onde", "porque", "este", "esta",
                "isso", "isto", "ao", "aos", "à", "às", "se", "me", "te", "melhores",
                "momentos", "temporada",
            ),
            diacritics = Regex("[ãõçáâêôéíóúà]"),
        ),
        Profile(
            code = "it",
            stops = setOf(
                "amore", "dis", "vive", "società", "calcistica", "giorno", "notte",
                "domani", "ieri", "perché", "perche", "anche", "della", "delle",
                "degli", "molto", "tutto", "tutti", "questa", "questo", "sono",
                "essere", "dove", "quando", "sempre", "senza", "sopra", "sotto",
                "dentro", "fuori", "dopo", "prima", "oggi", "vita", "cuore", "sole",
                "luna", "mare", "terra", "cielo", "fuoco", "acqua", "mondo", "tempo",
                "casa", "strada", "città", "paese", "uomo", "donna", "famiglia",
                "amico", "storia", "musica", "canzone", "libro", "gioco", "lavoro",
                "scuola", "colore", "luce", "ombra", "sogno", "paura", "gioia",
                "dolore", "pace", "guerra",
                "il", "lo", "la", "i", "gli", "le", "un", "uno", "una", "che", "di",
                "del", "della", "dei", "delle", "e", "è", "sono", "era", "per",
                "con", "non", "in", "su", "sul", "sulla", "da", "dal", "dalla",
                "al", "alla", "ai", "alle", "questo", "questa", "questi", "queste",
                "come", "ma", "più", "molto", "anche", "quando", "dove", "perché",
                "mio", "mia", "tuo", "tua", "suo", "sua", "noi", "voi", "loro",
                "migliori", "momenti", "stagione",
            ),
            diacritics = Regex("[àèéìòù]"),
        ),
        Profile(
            code = "nl",
            stops = setOf(
                "de", "het", "een", "en", "van", "is", "zijn", "was", "waren",
                "dat", "die", "op", "te", "ik", "je", "jij", "hij", "zij", "ze",
                "wij", "we", "jullie", "niet", "met", "voor", "naar", "bij", "aan",
                "uit", "om", "als", "maar", "of", "ook", "nog", "wel", "geen",
                "wat", "wie", "waar", "wanneer", "waarom", "hoe", "mijn", "jouw",
                "deze", "dit", "beste", "seizoen", "vrienden",
            ),
            diacritics = Regex("[ëïéèöüáó]"),
        ),
        Profile(
            code = "pl",
            stops = setOf(
                "i", "w", "we", "na", "z", "ze", "do", "od", "po", "pod", "nad",
                "dla", "o", "a", "ale", "lub", "że", "jest", "są", "był", "była",
                "było", "być", "nie", "się", "to", "ten", "ta", "te", "ci", "my",
                "wy", "oni", "on", "ona", "ja", "ty", "mój", "moja", "twój", "jak",
                "co", "kto", "gdzie", "kiedy", "dlaczego", "bardzo", "też", "jeszcze",
                "już", "tylko", "przez", "przy", "między", "najlepsze", "momenty",
                "tego", "wszystkich",
            ),
            diacritics = Regex("[ąćęłńóśźż]"),
        ),
        Profile(
            code = "tr",
            stops = setOf(
                "ve", "bir", "bu", "şu", "için", "ile", "de", "da", "çok", "ben",
                "sen", "o", "biz", "siz", "onlar", "ne", "nasıl", "neden", "nerede",
                "zaman", "ama", "fakat", "veya", "ya", "değil", "var", "yok", "gibi",
                "daha", "en", "her", "bazı", "tüm", "sezon", "anları", "sahneler",
                "güzel",
            ),
            diacritics = Regex("[ğışçöüâî]"),
        ),
        Profile(
            code = "id",
            stops = setOf(
                "yang", "dan", "di", "ke", "dari", "ini", "itu", "untuk", "dengan",
                "saya", "kamu", "dia", "kami", "kita", "mereka", "tidak", "bukan",
                "ada", "adalah", "akan", "sudah", "belum", "juga", "atau", "tetapi",
                "karena", "jika", "kalau", "saat", "ketika", "bagaimana", "mengapa",
                "apa", "siapa", "mana", "sangat", "paling", "lebih", "bisa", "harus",
                "dalam", "pada", "oleh", "sebagai", "tentang", "seperti", "semua",
                "setiap", "terbaik", "musim", "video",
            ),
        ),
        Profile(
            code = "vi",
            stops = setOf(
                "và", "của", "là", "có", "trong", "một", "không", "tôi", "bạn",
                "anh", "chị", "em", "chúng", "họ", "này", "đó", "kia", "cho", "với",
                "để", "được", "đã", "đang", "sẽ", "rất", "nhiều", "ít", "nhưng",
                "hoặc", "vì", "nếu", "khi", "ở", "tại", "từ", "đến", "về", "người",
                "những", "các", "cái", "con", "làm", "ra", "vào", "lên", "xuống",
                "hay", "gì", "nào", "sao", "thế", "tuyệt", "nhất", "mùa",
            ),
            diacritics = Regex(
                "[ơưăđạảấầẩẫậắằẳẵặẹẻẽếềểễệỉịọỏốồổỗộớờởỡợụủứừửữựỳỵỷỹ]",
            ),
        ),
        Profile(
            code = "cs",
            stops = setOf(
                "a", "i", "v", "ve", "na", "do", "od", "po", "pod", "pro", "s",
                "se", "z", "ze", "že", "je", "jsou", "byl", "byla", "bylo", "být",
                "není", "to", "ten", "ta", "ty", "tento", "tato", "toto", "já",
                "ty", "on", "ona", "my", "vy", "oni", "jak", "co", "kdo", "kde",
                "kdy", "proč", "protože", "ale", "nebo", "také", "ještě", "už",
                "jen", "velmi", "nejlepší", "momenty", "sezóny", "této", "postavit",
            ),
            diacritics = Regex("[ěščřžýáíéůúťďňó]"),
        ),
        Profile(
            code = "sk",
            stops = setOf(
                "a", "i", "v", "vo", "na", "do", "od", "po", "pod", "pre", "s",
                "sa", "z", "zo", "že", "je", "sú", "bol", "bola", "bolo", "byť",
                "nie", "to", "ten", "tá", "tie", "tento", "táto", "toto", "ja",
                "ty", "on", "ona", "my", "vy", "oni", "ako", "čo", "kto", "kde",
                "kedy", "prečo", "lebo", "ale", "alebo", "tiež", "ešte", "už",
                "len", "veľmi", "najlepšie", "najlepší", "momenty", "všetkých",
            ),
            diacritics = Regex("[áäčďéíĺľňóôŕšťúýž]"),
        ),
        Profile(
            code = "sl",
            stops = setOf(
                "in", "v", "na", "za", "od", "do", "po", "pod", "pri", "z", "s",
                "se", "je", "so", "bil", "bila", "bilo", "biti", "ni", "to", "ta",
                "te", "ti", "jaz", "on", "ona", "mi", "vi", "oni", "kot", "kaj",
                "kdo", "kje", "kdaj", "zakaj", "ker", "ali", "tudi", "še", "že",
                "samo", "zelo", "najboljši", "najboljše", "trenutki", "vse", "sezone",
            ),
            diacritics = Regex("[čšž]"),
        ),
        Profile(
            code = "hr",
            stops = setOf(
                "i", "u", "na", "za", "od", "do", "po", "pod", "pri", "iz", "s",
                "sa", "je", "su", "bio", "bila", "bilo", "biti", "nije", "to",
                "taj", "ta", "te", "ovaj", "ova", "ovo", "ja", "ti", "on", "ona",
                "mi", "vi", "oni", "kao", "što", "tko", "gdje", "kada", "zašto",
                "jer", "ali", "ili", "također", "još", "već", "samo", "vrlo",
                "najbolji", "najbolje", "sezoni", "gdje", "gledati",
            ),
            diacritics = Regex("[čćđšž]"),
        ),
        Profile(
            code = "sr",
            stops = setOf(
                "šta", "gde", "takođe", "ko", "će", "ću", "ćeš", "ćemo", "ćete",
                "nisu", "nismo", "niste", "mene", "tebe", "njega", "nju", "nama",
                "vama", "njima", "ovde", "tamo", "sada", "uvek", "ništa", "neko",
                "nešto", "svaki", "svaka", "svako", "najbolji", "najbolje", "momenti",
            ),
            diacritics = Regex("[čćđšž]"),
        ),
        Profile(
            code = "ro",
            stops = setOf(
                "și", "în", "de", "la", "cu", "pe", "din", "pentru", "care",
                "este", "sunt", "era", "fost", "fi", "nu", "da", "se", "un", "o",
                "ce", "cine", "unde", "când", "dar", "sau", "foarte", "mai", "acest",
                "această", "aceste", "al", "ale", "lui", "ei", "eu", "tu", "el",
                "ea", "noi", "voi", "cele", "bune", "momente", "sezon", "toți",
            ),
            diacritics = Regex("[ăâîșțşţ]"),
        ),
        Profile(
            code = "hu",
            stops = setOf(
                "a", "az", "egy", "és", "meg", "de", "hogy", "nem", "is", "van",
                "volt", "lesz", "voltak", "vannak", "ez", "ezek", "azok", "én",
                "te", "ő", "mi", "ti", "ők", "mint", "vagy", "ha", "mert", "amikor",
                "hol", "miért", "hogyan", "nagyon", "még", "már", "csak", "minden",
                "néhány", "legjobb", "pillanatok", "szezonból", "számára", "ebből",
            ),
            diacritics = Regex("[áéíóöőúüű]"),
        ),
        Profile(
            code = "fi",
            stops = setOf(
                "ja", "on", "ei", "se", "että", "kuin", "mutta", "tai", "jos",
                "kun", "joka", "mikä", "mitä", "kuka", "missä", "milloin", "miksi",
                "miten", "minä", "sinä", "hän", "me", "te", "he", "tämä", "tuo",
                "nämä", "nuo", "oli", "ovat", "olen", "olet", "ole", "kanssa",
                "ilman", "varten", "myös", "vain", "vielä", "jo", "hyvin", "parhaat",
                "hetket", "kaudella", "tällä", "ystävät", "mukana",
            ),
            diacritics = Regex("[äöå]"),
        ),
        Profile(
            code = "et",
            stops = setOf(
                "ja", "on", "ei", "et", "kui", "aga", "või", "kes", "mis", "mida",
                "kus", "millal", "miks", "kuidas", "mina", "sina", "tema", "meie",
                "teie", "nemad", "see", "too", "need", "oli", "olid", "olen",
                "oled", "olema", "koos", "ilma", "jaoks", "ka", "ainult", "veel",
                "juba", "väga", "parimad", "hetked", "sellest", "hooajast", "sõbrad",
                "kaasas",
            ),
            diacritics = Regex("[äöüõšž]"),
        ),
        Profile(
            code = "da",
            stops = setOf(
                "og", "i", "at", "det", "den", "der", "en", "et", "er", "var",
                "være", "har", "havde", "til", "fra", "med", "for", "af", "på",
                "om", "som", "men", "eller", "også", "ikke", "jeg", "du", "han",
                "hun", "vi", "de", "dem", "dette", "denne", "disse", "hvad", "hvem",
                "hvor", "hvornår", "hvorfor", "hvordan", "meget", "mere", "kun",
                "allerede", "bedste", "øjeblikke", "sæson", "sker",
            ),
            diacritics = Regex("[æøå]"),
            patterns = listOf(Regex("øj") to LETTER_BONUS),
        ),
        Profile(
            code = "no",
            stops = setOf(
                "og", "i", "det", "den", "der", "en", "et", "er", "var", "være",
                "har", "hadde", "til", "fra", "med", "for", "av", "på", "om", "som",
                "men", "eller", "også", "ikke", "jeg", "du", "han", "hun", "vi",
                "dere", "de", "dem", "dette", "denne", "disse", "hva", "hvem",
                "hvor", "når", "hvorfor", "hvordan", "mye", "mer", "bare",
                "allerede", "beste", "øyeblikkene", "sesongen", "skjer",
            ),
            diacritics = Regex("[æøå]"),
            patterns = listOf(Regex("øy") to LETTER_BONUS),
        ),
        Profile(
            code = "sv",
            stops = setOf(
                "och", "i", "att", "det", "den", "en", "ett", "är", "var", "vara",
                "har", "hade", "till", "från", "med", "för", "av", "på", "om",
                "som", "men", "eller", "också", "inte", "jag", "du", "han", "hon",
                "vi", "ni", "de", "dem", "detta", "denna", "dessa", "vad", "vem",
                "när", "varför", "hur", "mycket", "mer", "bara", "redan", "bästa",
                "ögonblicken", "säsong", "händer",
            ),
            diacritics = Regex("[åäö]"),
        ),
        Profile(
            code = "lv",
            stops = setOf(
                "un", "ir", "ar", "bija", "būt", "nav", "nē", "ka", "kas", "kur",
                "kad", "kāpēc", "kā", "es", "tu", "viņš", "viņa", "mēs", "jūs",
                "viņi", "šis", "šī", "tas", "tā", "tie", "tās", "ar", "bez", "par",
                "no", "uz", "pie", "pēc", "pirms", "ļoti", "vēl", "jau", "tikai",
                "labākie", "mirkļi", "šajā", "sezonā", "jums", "mums", "atrast",
            ),
            diacritics = Regex("[āčēģīķļņšūž]"),
        ),
        Profile(
            code = "lt",
            stops = setOf(
                "ir", "yra", "buvo", "būti", "ne", "kad", "kas", "kur", "kada",
                "kodėl", "kaip", "aš", "tu", "jis", "ji", "mes", "jūs", "jie",
                "jos", "šis", "ši", "tas", "ta", "tie", "tos", "su", "be", "per",
                "nuo", "iki", "po", "prieš", "labai", "dar", "jau", "tik",
                "geriausi", "akimirkos", "šiame", "sezone", "rasti", "dieną", "į",
            ),
            diacritics = Regex("[ąčęėįšųūž]"),
        ),
        Profile(
            code = "fil",
            stops = setOf(
                "ang", "ng", "sa", "at", "na", "ay", "mga", "si", "ni", "kay",
                "ko", "mo", "ako", "ikaw", "siya", "kami", "tayo", "kayo", "sila",
                "ito", "iyan", "iyon", "hindi", "oo", "pero", "ngunit", "o",
                "kung", "dahil", "kapag", "habang", "paano", "bakit", "saan",
                "kailan", "ano", "sino", "alin", "napaka", "mas", "pinaka", "lahat",
                "bawat", "may", "mayroon", "walang", "para", "tungkol", "bilang",
                "mula", "hanggang", "din", "rin", "lang", "lamang", "pinakamahusay",
                "sandali", "season", "ito",
            ),
        ),
    )
}
