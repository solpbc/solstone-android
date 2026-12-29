// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

class WatchDigitsTest {
    private val marathi = Locale.forLanguageTag("mr-IN")
    private val burmese = Locale.forLanguageTag("my-MM")

    @Test fun marathiTextGetsTheDigitsInOurMessages() =
        assertEquals("2:05", watchDigits("\u0968:\u0966\u096b", marathi, "\u0924\u092a\u0936\u0940\u0932"))

    @Test fun aMarathiWatchShowingEnglishKeepsItsOwnDigits() =
        assertEquals("\u0968:\u0966\u096b", watchDigits("\u0968:\u0966\u096b", marathi, "details"))

    @Test fun burmeseTextGetsTheDigitsInOurMessages() =
        assertEquals("14:05", watchDigits("\u1041\u1044:\u1040\u1045", burmese, "\u1021\u101e\u1031\u1038\u1005\u102d\u1010\u103a"))

    @Test fun aBurmeseWatchShowingEnglishKeepsItsOwnDigits() =
        assertEquals("\u1041\u1044:\u1040\u1045", watchDigits("\u1041\u1044:\u1040\u1045", burmese, "details"))

    @Test fun otherLanguagesInTheSameScriptAreUntouched() {
        assertEquals("\u0968", watchDigits("\u0968", Locale.forLanguageTag("ne"), "\u0935\u093f\u0935\u0930\u0923"))
        assertEquals("\u1042", watchDigits("\u1042", Locale.forLanguageTag("shn"), "\u101b\u1019\u103a\u1038"))
    }
}
