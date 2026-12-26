// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.material3.adaptive.HingeInfo
import androidx.compose.material3.adaptive.Posture
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Density
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PhoneSidesTest {
    private fun two(home: Float, gap: Float, right: Float) = PhoneSides.Two(home, gap, right)

    @Test
    fun twoSidesStartAt660By480() {
        assertEquals(two(320f, 0f, 340f), planPhoneSides(660f, 480f, fontScale = 1f))
        assertEquals(PhoneSides.One, planPhoneSides(659f, 480f, fontScale = 1f))
        assertEquals(PhoneSides.One, planPhoneSides(660f, 479f, fontScale = 1f))
        assertEquals(PhoneSides.One, planPhoneSides(915f, 412f, fontScale = 1f), "a phone on its side")
    }

    @Test
    fun homeIsWhatTheJournalLeavesBetween320And404() {
        assertEquals(two(320f, 0f, 436f), planPhoneSides(756f, 900f, fontScale = 1f))
        assertEquals(two(364f, 0f, 436f), planPhoneSides(800f, 1280f, fontScale = 1f))
        assertEquals(two(404f, 0f, 436f), planPhoneSides(840f, 900f, fontScale = 1f))
        assertEquals(two(404f, 0f, 876f), planPhoneSides(1280f, 800f, fontScale = 1f))
    }

    /** Two tiles and what is around them take 44 and 272 a step, so 356.8 at 1.15 and 397.6 at 1.3. */
    @Test
    fun homeGrowsForLargerTextWhileTheJournalKeeps340() {
        fun home(width: Float, scale: Float): Float? =
            (planPhoneSides(width, 900f, scale) as? PhoneSides.Two)?.also {
                assertEquals(width, it.home + it.right, 0.01f)
                assertTrue(it.home <= 404f && it.right >= 340f, "$width at $scale: $it")
            }?.home
        assertEquals(320f, home(660f, 1f))
        assertEquals(null, home(660f, 1.15f), "the journal is already at its narrowest")
        assertEquals(320f, home(756f, 1f))
        assertEquals(356.8f, checkNotNull(home(756f, 1.15f)), 0.01f)
        assertEquals(397.6f, checkNotNull(home(756f, 1.3f)), 0.01f)
        assertEquals(null, home(756f, 1.33f), "Home would pass 404")
        assertEquals(404f, home(1280f, 1.3f))
        assertEquals(null, home(1280f, 1.33f), "Home would pass 404")
        assertEquals(null, home(696f, 1.15f))
        assertEquals(356.8f, checkNotNull(home(697f, 1.15f)), 0.01f)
        assertEquals(320f, home(756f, 0.85f), "smaller text doesn't narrow it")
    }

    @Test
    fun aCutoutTakesTileRoom() {
        assertEquals(PhoneSides.One, planPhoneSides(660f, 800f, fontScale = 1f, leftInsetDp = 24f))
        assertEquals(two(340f, 0f, 416f), planPhoneSides(756f, 800f, fontScale = 1f, leftInsetDp = 24f))
    }

    @Test
    fun homeDoesNotGrowInAWindowWithACrease() {
        val middle = PhoneCrease(378f, 378f, halfOpen = false)
        assertEquals(two(378f, 0f, 378f), planPhoneSides(756f, 900f, 1.15f, crease = middle))
        assertEquals(PhoneSides.One, planPhoneSides(756f, 900f, 1.3f, crease = middle))
        val ignored = PhoneCrease(200f, 200f, halfOpen = false)
        assertEquals(PhoneSides.One, planPhoneSides(756f, 900f, 1.15f, crease = ignored))
    }

    @Test
    fun theSidesMeetOnACreaseThatRunsTopToBottom() {
        val flat = PhoneCrease(425f, 425f, halfOpen = false)
        assertEquals(two(425f, 0f, 425f), planPhoneSides(850f, 880f, 1f, crease = flat))
        assertEquals(two(411f, 28f, 411f), planPhoneSides(850f, 880f, 1f, crease = flat.copy(halfOpen = true)))
        val wide = PhoneCrease(400f, 434f, halfOpen = true)
        assertEquals(two(400f, 34f, 400f), planPhoneSides(834f, 880f, 1f, crease = wide), "a hinge with its own width")
    }

    @Test
    fun aCentredCreaseAlwaysGivesEqualSides() {
        assertEquals(two(336.5f, 0f, 336.5f), planPhoneSides(673f, 841f, 1f, crease = PhoneCrease(336.5f, 336.5f, halfOpen = false)))
        assertEquals(two(322.5f, 28f, 322.5f), planPhoneSides(673f, 841f, 1f, crease = PhoneCrease(336.5f, 336.5f, halfOpen = true)))
        assertEquals(two(316f, 28f, 316f), planPhoneSides(660f, 841f, 1f, crease = PhoneCrease(330f, 330f, halfOpen = true)))
    }

    @Test
    fun aCreaseThatWouldStarveASideIsIgnored() {
        val plain = planPhoneSides(800f, 880f, 1f)
        assertEquals(plain, planPhoneSides(800f, 880f, 1f, crease = PhoneCrease(200f, 200f, halfOpen = false)))
        assertEquals(plain, planPhoneSides(800f, 880f, 1f, crease = PhoneCrease(600f, 600f, halfOpen = false)))
    }

    @Test
    fun aCreaseOffCentreIsStillWhereTheSidesMeet() {
        assertEquals(two(360f, 0f, 440f), planPhoneSides(800f, 880f, 1f, crease = PhoneCrease(360f, 360f, halfOpen = false)))
    }

    @Test
    fun onlyAFoldRunningTopToBottomIsACrease() {
        fun hinge(vertical: Boolean, flat: Boolean) = HingeInfo(
            bounds = if (vertical) Rect(400f, 0f, 420f, 900f) else Rect(0f, 440f, 800f, 460f),
            isFlat = flat, isVertical = vertical, isSeparating = !flat, isOccluding = false,
        )
        val density = Density(2f)
        assertEquals(null, Posture(isTabletop = true, hingeList = listOf(hinge(vertical = false, flat = false))).crease(density))
        assertEquals(PhoneCrease(200f, 210f, halfOpen = true), Posture(hingeList = listOf(hinge(vertical = true, flat = false))).crease(density))
        assertEquals(PhoneCrease(200f, 210f, halfOpen = false), Posture(hingeList = listOf(hinge(vertical = true, flat = true))).crease(density))
    }

    private val source = PhoneOpenPages(stack = PhoneRouteStack.Empty.showInDetail(PhoneRoute.SourceDetail("audio")))
    private val settings = PhoneOpenPages(panes = PaneStates.Empty.open(PhonePane.SHELF))
    private val helpInSettings = settings.copy(stack = PhoneRouteStack.Empty.showInDetail(PhoneRoute.Help))
    private val nothing = PhoneOpenPages()
    private val wide = PhoneSidesMemory(two = true)

    private fun shut(memory: PhoneSidesMemory, pages: PhoneOpenPages) =
        crossPhoneSides(memory, pages, toTwo = false, journalOpen = true)

    private fun open(memory: PhoneSidesMemory, pages: PhoneOpenPages, journalOpen: Boolean = false) =
        crossPhoneSides(memory, pages, toTwo = true, journalOpen = journalOpen)

    @Test
    fun theFirstShapeIsNotACrossing() {
        val first = crossPhoneSides(PhoneSidesMemory(), settings, toTwo = false, journalOpen = false)
        assertEquals(settings, first.pages)
        assertTrue(first.journalStays)
    }

    @Test
    fun nothingTouchedOrHomeTouchedLastShowsHomeAndPutsTheRightBack() {
        val one = shut(wide, source)
        assertEquals(nothing, one.pages)
        assertEquals(false, one.journalStays)
        assertEquals(source, open(one.memory, one.pages).pages)
    }

    @Test
    fun theJournalTouchedLastStays() {
        val one = shut(wide.copy(touchedRight = true), nothing)
        assertTrue(one.journalStays)
        assertEquals(nothing, open(one.memory, one.pages, journalOpen = true).pages)
    }

    @Test
    fun aPageTouchedLastStaysAndKeepsItsWayBackForTheRight() {
        val one = shut(wide.copy(touchedRight = true), helpInSettings)
        assertEquals(PhoneOpenPages(stack = helpInSettings.stack), one.pages, "a page, not a page under the drawer")
        assertEquals(false, one.journalStays)
        assertEquals(helpInSettings, open(one.memory, one.pages).pages)
        assertEquals(settings, shut(wide.copy(touchedRight = true), settings).pages, "settings alone is the drawer")
    }

    @Test
    fun withoutAJournalTheRightSideStaysAsStatus() {
        val one = crossPhoneSides(wide.copy(touchedRight = true), nothing, toTwo = false, journalOpen = false, journalRests = false)
        assertEquals(PhoneOpenPages(panes = PaneStates.Empty.open(PhonePane.STATUS)), one.pages)
        assertEquals(nothing, open(one.memory, one.pages).pages)
    }

    @Test
    fun homeTuckedAwayCountsAsTheRightAndIsTuckedAwayAgain() {
        val one = shut(wide.copy(homeHidden = true), nothing)
        assertTrue(one.journalStays)
        assertTrue(open(one.memory, one.pages, journalOpen = true).memory.homeHidden)
    }

    @Test
    fun openingOrClosingSomethingOnOneSideDropsWhatWasParked() {
        val one = shut(wide, source)
        assertEquals(one.memory, one.memory.forgetParkedUnless(nothing), "nothing done yet")
        val after = one.memory.forgetParkedUnless(settings)
        assertEquals(settings, open(after, settings).pages)
        assertEquals(nothing, open(after, nothing).pages, "closed again on one side")
        val page = shut(wide.copy(touchedRight = true), source)
        assertEquals(nothing, open(page.memory.forgetParkedUnless(nothing), nothing).pages, "the owner closed it")
    }

    @Test
    fun aJournalOpenOnOneSideIsWhatTheRightShows() {
        val after = open(PhoneSidesMemory(two = false), source, journalOpen = true)
        assertEquals(nothing, after.pages)
        assertTrue(after.memory.touchedRight)
    }

    @Test
    fun theMemorySurvivesBeingSaved() {
        val scope = SaverScope { true }
        listOf(
            PhoneSidesMemory(),
            wide.copy(touchedRight = true, homeHidden = true),
            shut(wide.copy(touchedRight = true), helpInSettings).memory,
        ).forEach { memory ->
            val saved = assertNotNull(with(PhoneSidesMemorySaver) { scope.save(memory) })
            assertEquals(memory, PhoneSidesMemorySaver.restore(saved))
        }
    }
}
