// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.pl.TilePin
import app.solstone.core.pl.TilesAvailability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PhoneHomeOrderTest {
    private val audio = HomeCardKey.source("audio")
    private val camera = HomeCardKey.source("camera")
    private val screen = HomeCardKey.source("screen")
    private val location = HomeCardKey.source("location")
    private val talk = HomeCardKey.tile("tl_0000000000000000000000a1")
    private val sleep = HomeCardKey.tile("tl_0000000000000000000000b2")
    private val mines = HomeCardKey.tile("tl_0000000000000000000000c3")

    @Test
    fun nothingSavedIsTodaysSourcesThenPinsInPinOrder() {
        val default = listOf(audio, camera, screen, talk, sleep)
        assertEquals(default, arrangeHomeCards(default, emptyList()))
    }

    @Test
    fun savedRankingWinsAndANewPinGoesAtTheEnd() {
        val saved = listOf(talk, screen, audio, camera)
        val default = listOf(audio, camera, screen, talk, sleep)
        assertEquals(listOf(talk, screen, audio, camera, sleep), arrangeHomeCards(default, saved))
    }

    @Test
    fun anUnpinnedTileLeavesAndTheRestKeepTheirOrder() {
        val saved = listOf(talk, screen, sleep, audio, camera)
        val default = listOf(audio, camera, screen, sleep)
        assertEquals(listOf(screen, sleep, audio, camera), arrangeHomeCards(default, saved))
    }

    @Test
    fun aSourceThatUnfoldsKeepsItsDefaultPlaceBesideItsNeighbour() {
        // location was folded into `running quietly` when the order was saved, then a fault promoted it.
        val saved = listOf(camera, audio, screen, talk)
        val default = listOf(audio, camera, screen, location, talk)
        assertEquals(listOf(camera, audio, screen, location, talk), arrangeHomeCards(default, saved))
    }

    @Test
    fun aSourceThatFoldsIsSkippedWithoutMovingTheOthers() {
        val saved = listOf(location, talk, audio, camera, screen)
        val default = listOf(audio, camera, screen, talk)
        assertEquals(listOf(talk, audio, camera, screen), arrangeHomeCards(default, saved))
    }

    @Test
    fun aSourceWithNoRankedNeighbourGoesFirst() {
        val saved = listOf(screen, talk)
        val default = listOf(audio, screen, talk)
        assertEquals(listOf(audio, screen, talk), arrangeHomeCards(default, saved))
    }

    @Test
    fun newPinsAppendInPinOrderAfterUnrankedSources() {
        val saved = listOf(screen, audio)
        val default = listOf(audio, camera, screen, talk, sleep, mines)
        assertEquals(listOf(screen, audio, camera, talk, sleep, mines), arrangeHomeCards(default, saved))
    }

    @Test
    fun movesClampAtTheEndsAndIgnoreUnknownKeys() {
        val order = listOf(audio, talk, camera)
        assertEquals(listOf(talk, audio, camera), moveHomeCard(order, talk, -1))
        assertEquals(listOf(audio, camera, talk), moveHomeCard(order, talk, 1))
        assertEquals(order, moveHomeCard(order, audio, -1))
        assertEquals(order, moveHomeCard(order, camera, 1))
        assertEquals(order, moveHomeCard(order, mines, 1))
        assertEquals(listOf(camera, audio, talk), moveHomeCardTo(order, camera, 0))
    }

    @Test
    fun keysNeverCollide() {
        assertEquals("audio", HomeCardKey.sourceId(audio))
        assertEquals(null, HomeCardKey.tileId(audio))
        assertEquals("tl_0000000000000000000000a1", HomeCardKey.tileId(talk))
        assertTrue(HomeCardKey.isTile(talk))
        assertFalse(HomeCardKey.isTile(HomeCardKey.source("tile:x")))
    }

    @Test
    fun darkTilesDrawNoCardsAndCannotBeArrangedWhateverIsStored() {
        val stored = listOf(TilePin("tl_0000000000000000000000a1", "bafyreimanifest", "who i talked with this month"))
        val dark = PhoneTilesBinding(state = PhoneTilesUiState(pairing = "fp", availability = TilesAvailability.Off, pins = stored))
        assertTrue(dark.state.visiblePins.isEmpty())
        assertFalse(dark.arrangeable)
        val unknownEmpty = PhoneTilesBinding(state = PhoneTilesUiState(pairing = "fp", availability = TilesAvailability.Unknown))
        assertFalse(unknownEmpty.arrangeable)
        val on = PhoneTilesBinding(state = dark.state.copy(availability = TilesAvailability.On("r")))
        assertEquals(stored, on.state.visiblePins)
        assertTrue(on.arrangeable)
        assertFalse(on.offline)
    }

    @Test
    fun unreachableOrAppOfflineMakesCardsQuieterButKeepsThem() {
        val pins = listOf(TilePin("tl_0000000000000000000000a1", "bafyreimanifest", "x"))
        val unknown = PhoneTilesBinding(state = PhoneTilesUiState(pairing = "fp", availability = TilesAvailability.Unknown, pins = pins))
        assertTrue(unknown.offline)
        assertEquals(pins, unknown.state.visiblePins)
        val appOffline = PhoneTilesBinding(
            state = PhoneTilesUiState(pairing = "fp", availability = TilesAvailability.On("r"), pins = pins),
            journalOffline = true,
        )
        assertTrue(appOffline.offline)
        val unreadable = PhoneTilesBinding(state = PhoneTilesUiState(pairing = "fp", availability = TilesAvailability.Unreadable, pins = pins))
        assertFalse(unreadable.offline)
        assertEquals(pins, unreadable.state.visiblePins)
    }
}
