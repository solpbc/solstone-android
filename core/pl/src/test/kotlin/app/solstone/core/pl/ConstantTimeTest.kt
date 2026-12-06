// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.pl

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConstantTimeTest {

    @Test
    fun matchesEqualStringsAndRejectsDifferences() {
        assertTrue(constantTimeEquals("", ""))
        assertTrue(constantTimeEquals("abc", "abc"))
        assertTrue(constantTimeEquals("0123456789abcdef0123456789abcdef", "0123456789abcdef0123456789abcdef"))

        assertFalse(constantTimeEquals("abc", "xbc"))
        assertFalse(constantTimeEquals("abc", "axc"))
        assertFalse(constantTimeEquals("abc", "abx"))
        assertFalse(constantTimeEquals("abc", "ab"))
        assertFalse(constantTimeEquals("ab", "abc"))
        assertFalse(constantTimeEquals("abc", "abcd"))
    }

    @Test
    fun rejectsLeadingAndTrailingNulLengthDifferences() {
        assertFalse(constantTimeEquals("", "\u0000"))
        assertFalse(constantTimeEquals("\u0000", ""))
        assertFalse(constantTimeEquals("abc", "abc\u0000"))
        assertFalse(constantTimeEquals("abc\u0000", "abc"))
        assertFalse(constantTimeEquals("\u0000abc", "abc"))
    }

    @Test
    fun distinguishesUnpairedUtf16SurrogatesAndUnicode() {
        assertTrue(constantTimeEquals("\uD800", "\uD800"))
        assertFalse(constantTimeEquals("\uD800", "\uD801"))
        assertFalse(constantTimeEquals("\uD800", "\uFFFD"))
        assertTrue(constantTimeEquals("caf\u00E9\uD83D\uDE00", "caf\u00E9\uD83D\uDE00"))
        assertFalse(constantTimeEquals("caf\u00E9\uD83D\uDE00", "caf\u00E9\uD83D\uDE01"))
    }
}
