// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PhoneLargeTextTest {
    @Test
    fun aLayoutThatBreaksAWordIsCaughtAndOneThatBreaksAtSpacesIsNot() {
        assertTrue(breaksInsideAWord("screenshots", lineEnds = listOf(6, 11), overflowedWidth = false, Locale.ENGLISH), "screen/shots")
        assertFalse(breaksInsideAWord("ready to set up", lineEnds = listOf(6, 9, 13, 15), overflowedWidth = false, Locale.ENGLISH))
        assertFalse(breaksInsideAWord("screenshots", lineEnds = listOf(11), overflowedWidth = false, Locale.ENGLISH))
        assertTrue(breaksInsideAWord("calendar", lineEnds = listOf(8), overflowedWidth = true, Locale.ENGLISH), "clipped on one line")
    }

    @Test
    fun aHyphenatedWordIsWholeAndChineseMayBreakBetweenItsWords() {
        assertTrue(breaksInsideAWord("last-minute", lineEnds = listOf(5, 11), overflowedWidth = false, Locale.ENGLISH))
        assertFalse(breaksInsideAWord("手表已满", lineEnds = listOf(2, 4), overflowedWidth = false, Locale.SIMPLIFIED_CHINESE))
    }

    @Test
    fun besideTheJournalAWordShrinksToItsFloorBeforeItIsHyphenated() {
        val steps = generateSequence(TileTextStep()) { nextTileTextStep(it, fontSizeSp = 20f) }.takeWhile { !it.hyphenate }.toList()
        assertEquals(TileTextStep(factor = 1f), steps.first())
        assertEquals(SMALLEST_TILE_WORD_SP, steps.last().factor * 20f, 0.01f)
        assertTrue(steps.zipWithNext().all { (a, b) -> b.factor < a.factor })
        val state = generateSequence(TileTextStep()) { nextTileTextStep(it, fontSizeSp = 14f) }.takeWhile { !it.hyphenate }.toList()
        assertEquals(13f, state.last().factor * 14f, 0.01f, "text already near the floor goes one sp smaller first")
    }

    @Test
    fun aLabelAndValueStackOnlyWhenTheirLongestWordsCannotSitSideBySide() {
        assertEquals(RowFit.SIDE_BY_SIDE, rowFit(startMinPx = 200, endMinPx = 150, gapPx = 30, availablePx = 400))
        assertEquals(RowFit.STACKED, rowFit(startMinPx = 260, endMinPx = 150, gapPx = 30, availablePx = 400))
    }

    @Test
    fun aValueThatWrapsLeavesItsLabelALineAndOneThatFitsKeepsItsOwn() {
        assertEquals(180, valueWidth(startMinPx = 100, startMaxPx = 260, endMinPx = 80, endMaxPx = 180, sharedPx = 400))
        assertEquals(240, valueWidth(startMinPx = 100, startMaxPx = 160, endMinPx = 80, endMaxPx = 600, sharedPx = 400))
        assertEquals(200, valueWidth(startMinPx = 100, startMaxPx = 500, endMinPx = 80, endMaxPx = 600, sharedPx = 400))
        assertEquals(120, valueWidth(startMinPx = 280, startMaxPx = 500, endMinPx = 80, endMaxPx = 600, sharedPx = 400))
        assertEquals(230, valueWidth(startMinPx = 100, startMaxPx = 300, endMinPx = 230, endMaxPx = 600, sharedPx = 400))
        assertEquals(200, valueWidth(startMinPx = 100, startMaxPx = 300, endMinPx = 80, endMaxPx = 260, sharedPx = 400), "a label of three lines")
    }

    @Test
    fun theJournalPillBandFollowsTheMeasuredPillAndNeverShrinksBelowItsSlot() {
        assertEquals(56.dp, journalPillBand(measured = 44.dp, slot = 56.dp))
        assertEquals(130.dp, journalPillBand(measured = 130.dp, slot = 56.dp))
    }

    @Test
    fun onlySyncingPulsesSoAStillPillAsksForNoFrames() {
        assertTrue(statusPillPulses(StatusPillKind.SYNCING))
        StatusPillKind.entries.filter { it != StatusPillKind.SYNCING }.forEach { assertFalse(statusPillPulses(it), it.name) }
    }
}
