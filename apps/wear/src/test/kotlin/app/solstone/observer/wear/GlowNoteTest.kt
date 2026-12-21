// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.wear

import kotlin.test.Test
import kotlin.test.assertEquals

class GlowNoteTest {
    @Test
    fun composedNoteKeepsTheWordsAndDropsDirectionMarks() {
        assertEquals("ich bin bei Zoë 👩‍🚀", composedNote("ich bin bei \u2068Zoë 👩‍🚀\u2069"))
    }
}
