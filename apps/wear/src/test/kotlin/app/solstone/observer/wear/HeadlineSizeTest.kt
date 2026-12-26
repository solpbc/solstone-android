// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import kotlin.test.Test
import kotlin.test.assertEquals

class HeadlineSizeTest {
    @Test fun aHeadlineWhoseWordsFitKeepsItsSize() {
        assertEquals(36f, headlineSize(full = 36f, least = 26f, room = 200, longestWord = 200f))
        assertEquals(36f, headlineSize(full = 36f, least = 26f, room = 200, longestWord = 0f))
    }

    @Test fun aLongWordShrinksItUntilTheWordFits() {
        assertEquals(30f, headlineSize(full = 36f, least = 26f, room = 200, longestWord = 240f))
    }

    @Test fun itNeverGoesBelowTheLineUnderIt() {
        assertEquals(26f, headlineSize(full = 36f, least = 26f, room = 200, longestWord = 900f))
        assertEquals(26f, headlineSize(full = 36f, least = 26f, room = -20, longestWord = 100f))
    }
}
