// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.i18n

import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class NumberLocaleTest {
    private val marathi = Locale.forLanguageTag("mr-IN")
    private val burmese = Locale.forLanguageTag("my-MM")
    private fun String.hasDevanagariDigit() = any { it in '\u0966'..'\u096f' }
    private fun String.hasMyanmarDigit() = any { it in '\u1040'..'\u1049' }

    @Test
    fun marathiNumbersAndDatesUseTheDigitsInOurMessages() {
        val shown = NumberFormat.getNumberInstance(numberLocale(marathi))
        assertEquals("0", shown.format(0))
        assertEquals("0.5", shown.format(0.5))
        assertEquals("1.5", shown.format(1.5))
        assertEquals("12", shown.format(12))
        // The platform's own default is what the tag is for. Without it this helper isn't needed.
        assertTrue(NumberFormat.getNumberInstance(marathi).format(12).hasDevanagariDigit())
        val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, numberLocale(marathi))
            .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(1_798_466_700_000))
        assertTrue(date.contains("28") && date.contains("2:05") && !date.hasDevanagariDigit(), date)
    }

    @Test
    fun burmeseNumbersAndDatesUseTheDigitsInOurMessages() {
        for (locale in listOf(burmese, Locale.forLanguageTag("my"))) {
            val shown = NumberFormat.getNumberInstance(numberLocale(locale))
            assertEquals("0", shown.format(0))
            assertEquals("0.5", shown.format(0.5))
            assertEquals("1.5", shown.format(1.5))
            assertEquals("12", shown.format(12))
            assertTrue(NumberFormat.getNumberInstance(locale).format(12).hasMyanmarDigit())
            val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, numberLocale(locale))
                .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(1_798_466_700_000))
            assertTrue(date.contains("28") && date.contains("14:05") && !date.hasMyanmarDigit(), date)
        }
    }

    @Test
    fun systemTextInMarathiAndBurmeseIsRewrittenAndNothingElseIs() {
        assertEquals("2:05 PM", messageDigits("\u0968:\u0966\u096b PM", marathi))
        assertEquals("\u0968", messageDigits("\u0968", Locale.forLanguageTag("ne")))
        assertEquals("14:05", messageDigits("\u1041\u1044:\u1040\u1045", burmese))
        assertEquals("\u1042", messageDigits("\u1042", Locale.forLanguageTag("shn")))
    }

    @Test
    fun aMarathiZeroAsksForThePluralAndStillShowsZero() {
        val reader = PhoneText.reader
        val locale = PhoneText.locale
        try {
            PhoneText.reader = PhoneTextReader { _, _, quantity, shown -> "$quantity:${shown.single()}" }
            fun asked(tag: String) = listOf(0, 1, 2).map { count ->
                PhoneText.locale = { Locale.forLanguageTag(tag) }
                phoneText("android.deck.running.quietly", "count" to count)
            }
            assertEquals(listOf("2:0", "1:1", "2:2"), asked("mr"))
            assertEquals(listOf("0:0", "1:1", "2:2"), asked("hi"))
        } finally {
            PhoneText.reader = reader
            PhoneText.locale = locale
        }
    }

    @Test
    fun otherLanguagesAndTheJournalHeaderAreUntouched() {
        for (tag in listOf("en-US", "hi", "zh-Hans", "pt-BR")) {
            val locale = Locale.forLanguageTag(tag)
            assertSame(locale, numberLocale(locale))
        }
        assertEquals("mr-IN", journalLocaleHeaderValue(marathi))
        assertEquals("my-MM", journalLocaleHeaderValue(burmese))
    }
}
