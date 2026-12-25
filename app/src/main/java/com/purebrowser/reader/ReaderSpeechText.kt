package com.purebrowser.reader

import java.text.BreakIterator
import java.util.Locale

/** A paragraph can contain several bounded utterances; skip always moves by paragraph. */
internal object ReaderSpeechText {
    private val languages by lazy { Locale.getISOLanguages().associateBy { Locale.forLanguageTag(it).isO3Language } }
    private val countries by lazy { Locale.getISOCountries().associateBy { Locale.Builder().setRegion(it).build().isO3Country } }

    /** Android engines may return legacy ISO-3 locales. ColorOS additionally uses country
     * codes as languages; keep that compatibility scoped to its reported engine identity. */
    fun voiceLocale(locale: Locale, colorOsAccessibility: Boolean = false): Locale {
        val language = if (colorOsAccessibility) when (locale.language) {
            "chn" -> "zh"
            "usa" -> "en"
            else -> languages[locale.language] ?: locale.language
        } else languages[locale.language] ?: locale.language
        val country = countries[locale.country] ?: locale.country
        if (language == locale.language && country == locale.country) return locale
        return Locale.forLanguageTag(listOf(language, locale.script, country).filter { it.isNotEmpty() }.joinToString("-"))
    }

    /** Many Chinese pages omit lang or inherit an English site template. Han-dominant
     * prose can supply that missing hint, including Chinese with English technical terms.
     * Kana/Hangul and explicit Japanese/Korean metadata prevent guessing Chinese from shared
     * ideographs; Latin text alone cannot tell us which language it is. */
    fun articleLocale(article: ReaderArticle): Locale? {
        val declared = voiceLocale(Locale.forLanguageTag(article.language.replace('_', '-')))
            .takeIf { it.language.isNotBlank() && it.language != "und" }
        if (declared?.language in setOf("zh", "ja", "ko")) return declared
        var han = 0
        var letters = 0
        for (paragraph in article.paragraphs) {
            var offset = 0
            while (offset < paragraph.length) {
                val point = paragraph.codePointAt(offset)
                when (Character.UnicodeScript.of(point)) {
                    Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA,
                    Character.UnicodeScript.HANGUL -> return declared
                    Character.UnicodeScript.HAN -> han++
                    else -> Unit
                }
                if (Character.isLetter(point)) letters++
                offset += Character.charCount(point)
            }
        }
        return if (han > 0 && han * 2 > letters) Locale.CHINESE else declared
    }

    data class Chunk(val text: String, val paragraph: Int)
    fun chunks(paragraphs: List<String>, locale: Locale, limit: Int): List<Chunk> {
        require(limit >= 2)
        return buildList {
            paragraphs.forEachIndexed { paragraph, text ->
                val sentences = BreakIterator.getSentenceInstance(locale).apply { setText(text) }
                var start = sentences.first()
                var end = sentences.next()
                while (end != BreakIterator.DONE) {
                    var offset = start
                    while (offset < end) {
                        var next = minOf(offset + limit, end)
                        if (next < end && Character.isHighSurrogate(text[next - 1]) && Character.isLowSurrogate(text[next])) next--
                        text.substring(offset, next).trim().takeIf { it.isNotEmpty() }?.let { add(Chunk(it, paragraph)) }
                        offset = next
                    }
                    start = end; end = sentences.next()
                }
            }
        }
    }

    fun chooseVoice(voices: List<SpeechVoice>, language: Locale?, preferred: String?): SpeechVoice? {
        // A saved online choice is explicit, scoped to this engine and content language.
        voices.firstOrNull { it.name == preferred }?.let { return it }
        if (language == null || language.language.isBlank() || language.language == "und") return null
        val normalized = voiceLocale(language)
        return voices.filter { !it.network && it.locale.language == normalized.language }
            .sortedWith(compareByDescending<SpeechVoice> { it.locale.toLanguageTag() == normalized.toLanguageTag() }
                .thenByDescending { normalized.country.isNotEmpty() && it.locale.country == normalized.country }
                .thenByDescending { normalized.script.isNotEmpty() && it.locale.script == normalized.script }
                .thenByDescending { it.quality }.thenBy { it.name }).firstOrNull()
    }
}

internal data class SpeechVoice(val name: String, val locale: Locale, val network: Boolean, val quality: Int)
internal data class ReaderArticle(val title: String, val language: String, val paragraphs: List<String>)
