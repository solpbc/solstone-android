// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals

class StatusPlacementTest {
    /** Every letter is one wide and every line [LINE] high, and a line ends between words. */
    private fun set(words: String, room: Int): StatusWords {
        val lines = words.split("\n").flatMap { part ->
            part.split(" ").fold(listOf("")) { set, word ->
                val longer = "${set.last()} $word".trim()
                if (longer.length <= room) set.dropLast(1) + longer else set + word
            }
        }.filter { it.isNotEmpty() }
        val whole = lines.all { it.length <= room }
        return StatusWords(if (whole) lines.joinToString("\n") else words, lines.size, lines.size * LINE, whole)
    }

    private fun placed(
        status: String,
        bar: Int,
        greeting: Int = 40,
        barHeight: Int = LINE,
        everyday: List<String> = emptyList(),
        around: Int = 0,
    ) = placeStatus(status, everyday, bar, barHeight, greeting, around, this::set)

    /** The words as set, and whether they are under the greeting. */
    private fun place(status: String, bar: Int, greeting: Int = 40) =
        placed(status, bar, greeting).let { it.set.words to it.underGreeting }

    @Test
    fun theBarTakesOneLine() {
        assertEquals("offline · 2 waiting" to false, place("offline · 2 waiting", bar = 19))
        assertEquals("offline · 2 waiting" to true, place("offline · 2 waiting", bar = 18))
    }

    @Test
    fun underTheGreetingALongerOneBreaksBetweenItsParts() {
        assertEquals("offline ·\n2 waiting" to true, place("offline · 2 waiting", bar = 5, greeting = 18))
        assertEquals("waiting to\nsync" to true, place("waiting to sync", bar = 5, greeting = 10))
    }

    @Test
    fun theEverydayOnesKeepOnePlace() {
        val everyday = listOf("connected", "888 waiting", "offline · 888 waiting")
        for (status in everyday) assertEquals(false, placed(status, bar = 21, everyday = everyday).underGreeting, status)
        // The longest has no room here, so not one of them is in the bar.
        for (status in everyday + "pair") assertEquals(true, placed(status, bar = 20, everyday = everyday).underGreeting, status)
        assertEquals(true, placed("a gap that is longer than usual", bar = 21, everyday = everyday).underGreeting)
    }

    @Test
    fun underTheGreetingEachEverydayOneTakesTheSameRoom() {
        val everyday = listOf("connected", "offline · 888 waiting")
        for (status in everyday) assertEquals(2 * LINE, placed(status, bar = 5, greeting = 12, everyday = everyday).keeps, status)
        for (status in everyday) assertEquals(LINE, placed(status, bar = 5, greeting = 30, everyday = everyday).keeps, status)
    }

    @Test
    fun twoLinesKeepRoomAroundThemAndOneLineStaysWhereItWas() {
        fun keeps(status: String, everyday: List<String>) = placed(status, bar = 5, greeting = 12, everyday = everyday, around = 3).keeps
        assertEquals(LINE, keeps("connected", listOf("connected", "syncing")))
        assertEquals(2 * LINE + 6, keeps("offline · 888 waiting", listOf("connected", "syncing")))
        // One that waits behind a sync keeps its room during it, so the tiles stay when it shows.
        assertEquals(2 * LINE + 6, keeps("syncing", listOf("syncing", "offline · 888 waiting")))
    }

    @Test
    fun lettersTooTallForTheBarGoUnderTheGreeting() {
        assertEquals(false, placed("connected", bar = 20, barHeight = LINE).underGreeting)
        assertEquals(true, placed("connected", bar = 20, barHeight = LINE - 1).underGreeting)
    }

    @Test
    fun whatShowsAgainAfterASyncIsKnownDuringIt() {
        val now = 1_790_000_000_000
        val zone = ZoneId.of("UTC")
        val after = PhoneStatusModel(
            paired = true,
            online = true,
            pendingCount = 0,
            hasContentPending = false,
            awaitingMarkConfirmation = false,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
            gateOpen = true,
            importReviewCount = 12,
            gapLosses = listOf(PhoneGapLoss("one", null, now, seen = false)),
        )
        val seen = after.copy(gapLosses = emptyList())
        val shownAfter = listOf(after, seen).map { statusPillText(it, now, zone) }
        assertEquals(2, shownAfter.toSet().size)
        for (during in listOf(
            after.copy(pendingCount = 888, activelyTransferring = true),
            after.copy(syncingLingers = true),
            after.copy(audioAwaitingCustody = true),
            after.copy(online = false, connecting = true),
        )) {
            assertEquals(shownAfter, statusesBehindASync(during, now, zone))
        }
    }

    @Test
    fun oneThatFitsNowhereIsStillWhole() {
        assertEquals("status unavailable" to true, place("status unavailable", bar = 5, greeting = 8))
    }

    private companion object {
        const val LINE = 20
    }
}
