// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.core.i18n

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

/**
 * The languages that put spaces between words. This runs on the JDK's line-break rules, not
 * Android's; the watch's instrumented tests cover the languages that don't.
 */
class WholeWordsTest {
    private fun words(text: String, tag: String) = wholeWords(text, Locale.forLanguageTag(tag))

    @Test
    fun wordsComeApartAtSpacesAndKeepTheirPunctuation() {
        assertEquals(listOf("one", "two,", "three."), words("one two, three.", "en"))
        assertEquals(listOf("die", "Uhr", "ist", "voll"), words("die Uhr ist voll", "de"))
        assertEquals(listOf("jam", "tangan", "penuh"), words("jam tangan penuh", "id"))
    }

    @Test
    fun koreanMeasurementsKeepTheCountAndItsSuffixTogether() {
        assertEquals(listOf("지난", "5개월", "동안"), words("지난 5개월 동안", "ko-KR"))
        assertEquals(listOf("지난", "\u20685\u2069개월"), words("지난 \u20685\u2069개월", "ko"))
    }

    @Test
    fun aHyphenatedWordStaysWhole() {
        assertEquals(listOf("berhenti", "tiba-tiba"), words("berhenti tiba-tiba", "id"))
        assertEquals(listOf("a", "last-minute", "change"), words("a last-minute change", "en"))
    }

    @Test
    fun aNoBreakSpaceHoldsItsWordsTogether() {
        assertEquals(listOf("an", "idea\u00A0…"), words("an idea\u00A0…", "en"))
    }

    @Test
    fun textWithNoWordsHasNone() {
        assertEquals(emptyList<String>(), words("", "en"))
        assertEquals(emptyList<String>(), words("  ", "en"))
    }
}
