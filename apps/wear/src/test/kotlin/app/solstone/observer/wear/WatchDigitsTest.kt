// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

class WatchDigitsTest {
    private val marathi = Locale.forLanguageTag("mr-IN")

    @Test fun marathiTextGetsTheDigitsInOurMessages() =
        assertEquals("2:05", watchDigits("\u0968:\u0966\u096b", marathi, "\u0924\u092a\u0936\u0940\u0932"))

    @Test fun aMarathiWatchShowingEnglishKeepsItsOwnDigits() =
        assertEquals("\u0968:\u0966\u096b", watchDigits("\u0968:\u0966\u096b", marathi, "details"))

    @Test fun otherLanguagesInTheSameScriptAreUntouched() =
        assertEquals("\u0968", watchDigits("\u0968", Locale.forLanguageTag("ne"), "\u0935\u093f\u0935\u0930\u0923"))
}
