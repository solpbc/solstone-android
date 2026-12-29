// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.phone

import android.icu.text.PluralRules
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.i18n.messageDigits
import app.solstone.core.i18n.numberLocale
import app.solstone.core.i18n.pluralQuantity
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Android's own Marathi and Burmese numbers, dates and plurals, against the ones our messages expect. */
@RunWith(AndroidJUnit4::class)
class NumberLocaleNativeTest {
    private val marathi = Locale.forLanguageTag("mr-IN")
    private val burmese = Locale.forLanguageTag("my-MM")

    @Test
    fun marathiNumbersAndDatesUseTheDigitsInOurMessages() {
        val number = NumberFormat.getNumberInstance(numberLocale(marathi))
        assertEquals("0", number.format(0))
        assertEquals("0.5", number.format(0.5))
        assertEquals("12,34,567.5", number.format(1_234_567.5))
        val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, numberLocale(marathi))
            .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(1_798_466_700_000))
        assertTrue(date, date.contains("28") && date.contains("2:05"))
        assertFalse(date, date.any { it in '\u0966'..'\u096f' })
        // Android's default is what the helpers are for.
        assertEquals("\u0967\u0968", NumberFormat.getIntegerInstance(marathi).format(12))
        assertEquals("12", messageDigits(NumberFormat.getIntegerInstance(marathi).format(12), marathi))
    }

    @Test
    fun burmeseNumbersAndDatesUseTheDigitsInOurMessages() {
        val number = NumberFormat.getNumberInstance(numberLocale(burmese))
        assertEquals("0", number.format(0))
        assertEquals("0.5", number.format(0.5))
        assertEquals("1,234,567.5", number.format(1_234_567.5))
        val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, numberLocale(burmese))
            .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(1_798_466_700_000))
        assertTrue(date, date.contains("28") && date.contains("14:05"))
        assertFalse(date, date.any { it in '\u1040'..'\u1049' })
        // Android's default is what the helpers are for.
        assertEquals("\u1041\u1042", NumberFormat.getIntegerInstance(burmese).format(12))
        assertEquals("12", messageDigits(NumberFormat.getIntegerInstance(burmese).format(12), burmese))
    }

    @Test
    fun marathiPluralsAreOneOnlyForOne() {
        val rules = PluralRules.forLocale(marathi)
        for ((count, category) in listOf(0 to "other", 1 to "one", 2 to "other", 11 to "other")) {
            assertEquals("$count", category, rules.select(pluralQuantity(count, marathi).toDouble()))
        }
        // Android 8 to 10 put 0 and 0.5 with 1. Our counts are whole numbers, so only 0 needs the helper.
        val zero = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) "other" else "one"
        assertEquals(zero, rules.select(0.0))
        assertEquals(zero, rules.select(0.5))
        assertEquals("other", rules.select(1.5))
    }
}
