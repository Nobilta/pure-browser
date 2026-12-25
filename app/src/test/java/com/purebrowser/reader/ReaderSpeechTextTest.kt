package com.purebrowser.reader

import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class ReaderSpeechTextTest {
    @Test fun chineseProseSuppliesMissingOrIncorrectPageLanguage() {
        val prose = listOf("这是一篇介绍 Android 浏览器的中文文章，正文包含英文术语，但主要内容仍然使用中文。")
        for (language in listOf("", "und", "en-US")) {
            assertEquals(Locale.CHINESE, ReaderSpeechText.articleLocale(ReaderArticle("Title", language, prose)))
        }
        assertEquals(Locale.forLanguageTag("zh-Hant-TW"),
            ReaderSpeechText.articleLocale(ReaderArticle("Title", "zh-Hant-TW", prose)))
        assertEquals(Locale.CHINA,
            ReaderSpeechText.articleLocale(ReaderArticle("Title", "zho_CN", prose)))
    }
    @Test fun sharedIdeographsAndBriefChineseQuotesDoNotGuessChinese() {
        val chinese = listOf("中文正文只能提供有限的语言线索，不能覆盖明确的日语或韩语声明。")
        for (language in listOf("ja", "ko")) {
            assertEquals(language, ReaderSpeechText.articleLocale(ReaderArticle("", language, chinese))?.language)
        }
        for (text in listOf("日本語の文章漢字漢字漢字", "한국어 漢字漢字漢字", "An article without language metadata.")) {
            assertNull(ReaderSpeechText.articleLocale(ReaderArticle("", "", listOf(text))))
        }
        assertEquals(Locale.US, ReaderSpeechText.articleLocale(ReaderArticle("", "en-US",
            listOf("This English article includes a short Chinese quotation: 中文。"))))
    }
    @Test fun legacyEngineLocalesUseStandardLanguageAndCountryCodes() {
        assertEquals(Locale.US, ReaderSpeechText.voiceLocale(Locale("eng", "USA")))
        assertEquals(Locale.CHINA, ReaderSpeechText.voiceLocale(Locale("zho", "CHN")))
        assertEquals(Locale.forLanguageTag("zh-Hant-TW"), ReaderSpeechText.voiceLocale(Locale.forLanguageTag("zho-Hant-TW")))
    }
    @Test fun colorOsCountryCodesAreNotTreatedAsLanguageAliasesForOtherEngines() {
        assertEquals("zh", ReaderSpeechText.voiceLocale(Locale("chn"), colorOsAccessibility = true).language)
        assertEquals("en", ReaderSpeechText.voiceLocale(Locale("usa"), colorOsAccessibility = true).language)
        assertEquals("chn", ReaderSpeechText.voiceLocale(Locale("chn")).language)
        assertEquals("usa", ReaderSpeechText.voiceLocale(Locale("usa")).language)
        val choices = listOf(SpeechVoice("real-voice-id", ReaderSpeechText.voiceLocale(Locale("chn"), true), false, 300))
        assertEquals("real-voice-id", ReaderSpeechText.chooseVoice(choices, Locale.CHINA, null)?.name)
        assertNull(ReaderSpeechText.chooseVoice(choices.map { it.copy(network = true) }, Locale.CHINA, null))
    }
    private fun voice(name: String, language: String, network: Boolean = false, quality: Int = 300) =
        SpeechVoice(name, Locale.forLanguageTag(language), network, quality)
    @Test fun contentLanguageWinsOverDefaultOrHighestQualityOnlineVoice() {
        val choices = listOf(voice("en", "en-US"), voice("zh-net", "zh-CN", true, 500), voice("zh", "zh-CN"))
        assertEquals("zh", ReaderSpeechText.chooseVoice(choices, Locale.CHINA, null)?.name)
        assertNull(ReaderSpeechText.chooseVoice(choices, Locale.JAPAN, null))
        assertNull(ReaderSpeechText.chooseVoice(choices, null, null))
    }
    @Test fun explicitChoiceAndRegionalVariantArePreserved() {
        val choices = listOf(voice("tw", "zh-TW"), voice("cn", "zh-CN"), voice("net", "zh-TW", true))
        assertEquals("tw", ReaderSpeechText.chooseVoice(choices, Locale.TAIWAN, null)?.name)
        assertEquals("net", ReaderSpeechText.chooseVoice(choices, Locale.TAIWAN, "net")?.name)
        assertEquals("cn", ReaderSpeechText.chooseVoice(choices, Locale.TAIWAN, "cn")?.name)
        assertEquals("tw", ReaderSpeechText.chooseVoice(choices, Locale.TAIWAN, "removed")?.name)
    }
    @Test fun noOnlineFallbackWhenOnlyNetworkVoicesMatch() {
        assertNull(ReaderSpeechText.chooseVoice(listOf(voice("online", "de-DE", true)), Locale.GERMANY, null))
    }
    @Test fun boundedUtterancesKeepAllUnicodeAndParagraphIdentity() {
        val text = "甲😀乙𠮷丙".repeat(500)
        val chunks = ReaderSpeechText.chunks(listOf(text, "Another paragraph. Next sentence!"), Locale.CHINA, 17)
        assertEquals(text, chunks.filter { it.paragraph == 0 }.joinToString("") { it.text })
        assertTrue(chunks.all { it.text.length <= 17 && !it.text.first().isLowSurrogate() && !it.text.last().isHighSurrogate() })
        assertTrue(chunks.last().paragraph == 1)
    }
    @Test fun sentencesProvideShortResumeBoundaries() {
        val chunks = ReaderSpeechText.chunks(listOf("First sentence. Second sentence.", "第三句。第四句。"), Locale.US, 500)
        assertEquals(listOf("First sentence.", "Second sentence.", "第三句。", "第四句。"), chunks.map { it.text })
        assertEquals(listOf(0, 0, 1, 1), chunks.map { it.paragraph })
    }
}
