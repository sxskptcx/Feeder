package com.example.feeder.language

import org.junit.Assert.assertEquals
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
    fun hindi() {
        assertEquals("hi", LanguageDetector.detect("माइनक्राफ्ट में सबसे अच्छा घर कैसे बनाएं"))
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
    fun arabic() {
        assertEquals("ar", LanguageDetector.detect("أفضل لحظات ماين كرافت"))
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
    fun shortLatinTitleFallsBackToEnglish() {
        // Documented heuristic: no stop words and no diacritics -> English.
        assertEquals("en", LanguageDetector.detect("Minecraft parkour"))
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
}
