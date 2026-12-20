package com.example.feeder.language

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageDetectorTest {

    @Test
    fun english() {
        assertEquals("en", LanguageDetector.detect("The best minecraft castle tutorial you will ever see"))
    }

    @Test
    fun german() {
        assertEquals("de", LanguageDetector.detect("Die besten Minecraft Farmen und wie du sie baust"))
    }

    @Test
    fun spanish() {
        assertEquals("es", LanguageDetector.detect("Los mejores momentos de la temporada con la comunidad"))
    }

    @Test
    fun french() {
        assertEquals("fr", LanguageDetector.detect("Les meilleures astuces pour danser avec des amis"))
    }

    @Test
    fun czechDiacriticsIncludeAllCzechLetters() {
        val title = "Nejlepší momenty z této sezóny a jak je postavit uťatý ďábel ňouma úžasný"
        assertEquals("cs", LanguageDetector.detect(title))
        // Every diacritic Czech uses must be recognized as a signal.
        for (char in "ěščřžýáíéůúťďňó") {
            assertTrue(
                "Czech diacritic '$char' not detected",
                LanguageDetector.detect("Nejlepší momenty $char") == "cs",
            )
        }
    }

    @Test
    fun hindi() {
        assertEquals("hi", LanguageDetector.detect("माइनक्राफ्ट में सबसे अच्छा घर कैसे बनाएं"))
    }

    @Test
    fun marathiIsSeparatedFromHindi() {
        assertEquals("mr", LanguageDetector.detect("माइनक्राफ्ट मध्ये सर्वात चांगले घर कसे बनवायचे"))
        assertEquals("mr", LanguageDetector.detect("माझा आवडता खेळ आणि छान गाणी"))
    }

    @Test
    fun japaneseUsesKana() {
        assertEquals("ja", LanguageDetector.detect("マインクラフトで最高の城を作る方法"))
    }

    @Test
    fun chineseWithoutKana() {
        assertEquals("zh", LanguageDetector.detect("我的世界最好的城堡建筑教程"))
    }

    @Test
    fun korean() {
        assertEquals("ko", LanguageDetector.detect("마인크래프트 최고의 성 건설"))
    }

    @Test
    fun russian() {
        assertEquals("ru", LanguageDetector.detect("Лучшие моменты в майнкрафте"))
    }

    @Test
    fun ukrainianIsSeparatedFromRussian() {
        assertEquals("uk", LanguageDetector.detect("Кращі моменти в майнкрафті та що робити"))
        assertEquals("uk", LanguageDetector.detect("Це новий український ґанок"))
    }

    @Test
    fun bulgarianIsSeparatedFromRussian() {
        assertEquals("bg", LanguageDetector.detect("Най-добрите моменти от майнкрафт и как се прави"))
        assertEquals("bg", LanguageDetector.detect("Това е много добър български клип"))
    }

    @Test
    fun serbianIsSeparatedFromRussian() {
        assertEquals("sr", LanguageDetector.detect("Најбољи моменти у Мајнкрафту и за све"))
        assertEquals("sr", LanguageDetector.detect("Његова љубав и ћутање"))
    }

    @Test
    fun arabicPersianUrduAreSeparated() {
        assertEquals("ar", LanguageDetector.detect("أفضل لحظات ماين كرافت"))
        assertEquals("fa", LanguageDetector.detect("بهترین لحظات ماینکرفت در این فصل و برای شما"))
        assertEquals("ur", LanguageDetector.detect("بہترین لمحات مائن کرافٹ میں اور آپ کے لیے"))
    }

    @Test
    fun thaiAndHebrew() {
        assertEquals("th", LanguageDetector.detect("ที่สุดของไมน์คราฟต์"))
        assertEquals("he", LanguageDetector.detect("הרגעים הטובים ביותר במיינקראפט"))
    }

    @Test
    fun emptyAndUrls() {
        assertEquals(LanguageCatalog.UNKNOWN, LanguageDetector.detect(""))
        assertEquals(LanguageCatalog.UNKNOWN, LanguageDetector.detect("   "))
        assertEquals(LanguageCatalog.UNKNOWN, LanguageDetector.detect("https://youtube.com/watch?v=abc"))
    }

    @Test
    fun evidenceFreeLatinTextIsUnknownNotEnglish() {
        assertEquals(LanguageCatalog.UNKNOWN, LanguageDetector.detect("Minecraft parkour"))
        assertEquals(LanguageCatalog.UNKNOWN, LanguageDetector.detect("Minecraft castle tutorial"))
        assertEquals(LanguageCatalog.UNKNOWN, LanguageDetector.detect("Rain World"))
        assertEquals(LanguageCatalog.UNKNOWN, LanguageDetector.detect("12345 !!!"))
    }

    @Test
    fun mixedScriptPrefersTheDecisiveScript() {
        assertEquals("hi", LanguageDetector.detect("Minecraft में सबसे अच्छा घर"))
    }

    @Test
    fun deterministicAndBounded() {
        val long = "the and you ".repeat(1_000)
        assertEquals("en", LanguageDetector.detect(long))
        assertEquals(
            LanguageDetector.detect("Los mejores momentos"),
            LanguageDetector.detect("Los mejores momentos"),
        )
    }

    @Test
    fun everyOfferedLanguageIsDetected() {
        val samples = mapOf(
            "en" to "The best minecraft castle tutorial you will ever see",
            "ar" to "أفضل لحظات ماين كرافت",
            "bn" to "মাইনক্রাফ্টে সেরা দুর্গ তৈরি",
            "bg" to "Най-добрите моменти от майнкрафт и как се прави",
            "zh" to "我的世界最好的城堡建筑教程",
            "hr" to "Što se događa u ovoj sezoni i gdje gledati",
            "cs" to "Nejlepší momenty z této sezóny a jak je postavit",
            "da" to "De bedste øjeblikke i denne sæson og hvad der sker",
            "nl" to "De beste momenten van het seizoen met mijn vrienden",
            "et" to "Parimad hetked sellest hooajast ja kui sõbrad on kaasas",
            "fil" to "Ang pinakamahusay na mga sandali sa season na ito at para sa lahat",
            "fi" to "Parhaat hetket tällä kaudella ja kun ystävät ovat mukana",
            "fr" to "Les meilleures astuces pour danser avec des amis",
            "de" to "Die besten Minecraft Farmen und wie du sie baust",
            "el" to "Τα καλύτερα στιγμιότυπα από το Minecraft",
            "gu" to "માઇનક્રાફ્ટમાં શ્રેષ્ઠ ઘર",
            "he" to "הרגעים הטובים ביותר במיינקראפט",
            "hi" to "माइनक्राफ्ट में सबसे अच्छा घर कैसे बनाएं",
            "hu" to "A legjobb pillanatok ebből a szezonból és mindenki számára",
            "id" to "Video terbaik di musim ini untuk kamu dan saya",
            "it" to "I migliori momenti della stagione con gli amici",
            "ja" to "マインクラフトで最高の城を作る方法",
            "kn" to "ಮೈನ್‌ಕ್ರಾಫ್ಟ್‌ನಲ್ಲಿ ಅತ್ಯುತ್ತಮ ಮನೆ",
            "ko" to "마인크래프트 최고의 성 건설",
            "lv" to "Labākie mirkļi šajā sezonā un kā tos atrast",
            "lt" to "Geriausi akimirkos šiame sezone ir kaip jas rasti per dieną į namus",
            "ml" to "മൈൻക്രാഫ്റ്റിൽ മികച്ച വീട്",
            "mr" to "माइनक्राफ्ट मध्ये सर्वात चांगले घर कसे बनवायचे",
            "no" to "De beste øyeblikkene i denne sesongen og hva som skjer",
            "pa" to "ਮਾਈਨਕ੍ਰਾਫਟ ਵਿੱਚ ਵਧੀਆ ਘਰ",
            "fa" to "بهترین لحظات ماینکرفت در این فصل و برای شما",
            "pl" to "Najlepsze momenty z tego sezonu i dla wszystkich",
            "pt" to "Os melhores momentos da temporada com os amigos",
            "ro" to "Cele mai bune momente din acest sezon și pentru toți",
            "ru" to "Лучшие моменты в майнкрафте",
            "sr" to "Најбољи моменти у Мајнкрафту и за све",
            "sk" to "Najlepšie momenty zo sezóny a sú pre všetkých",
            "sl" to "Najboljši trenutki te sezone in za vse prijatelje",
            "es" to "Los mejores momentos de la temporada con la comunidad",
            "sv" to "De bästa ögonblicken i denna säsong och vad som händer",
            "ta" to "மைன்கிராப்டில் சிறந்த வீடு",
            "te" to "మైన్‌క్రాఫ్ట్‌లో ఉత్తమ ఇల్లు",
            "th" to "ที่สุดของไมน์คราฟต์",
            "tr" to "Bu sezonun en iyi anları ve çok güzel sahneler",
            "uk" to "Кращі моменти в майнкрафті та що робити",
            "ur" to "بہترین لمحات مائن کرافٹ میں اور آپ کے لیے",
            "vi" to "Những khoảnh khắc tuyệt vời nhất trong mùa này của chúng tôi",
        )
        val offered = LanguageCatalog.options.map { it.code }.toSet()
        assertEquals(offered, LanguageDetector.supportedLanguages)
        assertEquals(offered, samples.keys)
        for (option in LanguageCatalog.options) {
            assertEquals(
                "language ${option.code}",
                option.code,
                LanguageDetector.detect(samples.getValue(option.code)),
            )
        }
    }
}
