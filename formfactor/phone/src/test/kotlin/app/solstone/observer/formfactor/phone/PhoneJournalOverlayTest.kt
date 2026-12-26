// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhoneJournalOverlayTest {
    @Test
    fun shouldCommitOpenRespectsDistanceVelocityAndPauseWindow() {
        // Past 18% of 800dp (= 144dp) always commits, even with zero speed and a long pause.
        assertTrue(PhoneJournalGestureMath.shouldCommitOpen(145f, 800f, 0f, 500L))
        assertFalse(PhoneJournalGestureMath.shouldCommitOpen(144f, 800f, 0f, 0L))

        // Fast flick (> 450 dp/s) past 20dp within the 90ms pause window commits.
        assertTrue(PhoneJournalGestureMath.shouldCommitOpen(21f, 800f, 451f, 90L))
        assertFalse(PhoneJournalGestureMath.shouldCommitOpen(20f, 800f, 600f, 0L))
        assertFalse(PhoneJournalGestureMath.shouldCommitOpen(40f, 800f, 450f, 0L))
        // Holding still > 90ms before lifting defeats velocity.
        assertFalse(PhoneJournalGestureMath.shouldCommitOpen(40f, 800f, 800f, 91L))
        assertFalse(PhoneJournalGestureMath.shouldCommitOpen(200f, 0f, 900f, 0L))
    }

    @Test
    fun shouldCommitCloseRespectsDistanceVelocityAndPauseWindow() {
        // Past 22% of 800dp (= 176dp) always commits, even with zero speed and a long pause.
        assertTrue(PhoneJournalGestureMath.shouldCommitClose(177f, 800f, 0f, 500L))
        assertFalse(PhoneJournalGestureMath.shouldCommitClose(176f, 800f, 0f, 0L))

        // Fast flick (> 550 dp/s) past 24dp within the 90ms pause window commits.
        assertTrue(PhoneJournalGestureMath.shouldCommitClose(25f, 800f, 551f, 90L))
        assertFalse(PhoneJournalGestureMath.shouldCommitClose(24f, 800f, 900f, 0L))
        assertFalse(PhoneJournalGestureMath.shouldCommitClose(50f, 800f, 550f, 0L))
        assertFalse(PhoneJournalGestureMath.shouldCommitClose(50f, 800f, 900f, 91L))
        assertFalse(PhoneJournalGestureMath.shouldCommitClose(200f, 0f, 900f, 0L))
    }

    @Test
    fun raiseTopPxCatchesUpAcrossFiftyDpThenTracksOneToOne() {
        val h = 2000f
        val startY = 1850f
        val catchup = 150f

        // At 0px upward travel, sheet starts at the bottom edge of the container.
        assertEquals(h, PhoneJournalGestureMath.raiseTopPx(h, startY, 0f, catchup), 0.01f)
        // Halfway through catchup, top has moved halfway through the bottom band plus upward travel.
        assertEquals(h - 75f - 75f, PhoneJournalGestureMath.raiseTopPx(h, startY, 75f, catchup), 0.01f)
        // Once past catchup, top equals the finger's y position (startY - upwardPx).
        assertEquals(startY - 300f, PhoneJournalGestureMath.raiseTopPx(h, startY, 300f, catchup), 0.01f)
        // Clamps cleanly at 0f and h.
        assertEquals(0f, PhoneJournalGestureMath.raiseTopPx(h, startY, 5000f, catchup), 0.01f)
        assertEquals(h, PhoneJournalGestureMath.raiseTopPx(h, startY, -20f, catchup), 0.01f)
    }

    @Test
    fun dragCornerRadiusAndScrimAlphaMatchPrototypeCurves() {
        assertEquals(0f, PhoneJournalGestureMath.dragCornerRadiusDp(isRaising = true, isDragging = false, travelDp = 80f))
        assertEquals(30f, PhoneJournalGestureMath.dragCornerRadiusDp(isRaising = true, isDragging = true, travelDp = 5f))
        assertEquals(20f, PhoneJournalGestureMath.dragCornerRadiusDp(isRaising = false, isDragging = true, travelDp = 40f))
        assertEquals(34f, PhoneJournalGestureMath.dragCornerRadiusDp(isRaising = false, isDragging = true, travelDp = 200f))

        assertEquals(0.20f, PhoneJournalGestureMath.scrimAlpha(0f, 1000f), 0.001f)
        assertEquals(0.10f, PhoneJournalGestureMath.scrimAlpha(500f, 1000f), 0.001f)
        assertEquals(0f, PhoneJournalGestureMath.scrimAlpha(1000f, 1000f), 0.001f)
        assertEquals(0f, PhoneJournalGestureMath.scrimAlpha(100f, 0f), 0.001f)
    }

    @Test
    fun swipeUpStartZoneExpandsByHaloAndClampsAboveSafeBottom() {
        val pill = Rect(left = 300f, top = 1800f, right = 780f, bottom = 1920f)
        val zone = PhoneJournalGestureMath.swipeUpStartZone(
            pillRect = pill,
            haloPx = 42f,
            containerWidthPx = 1080f,
            containerHeightPx = 2000f,
            safeBottomPx = 72f,
        )
        assertEquals(258f, zone.left, 0.01f)
        assertEquals(822f, zone.right, 0.01f)
        assertEquals(1758f, zone.top, 0.01f)
        // Clamped strictly above containerHeightPx - safeBottomPx (1928f), never 1962f.
        assertEquals(1928f, zone.bottom, 0.01f)
    }

    @Test
    fun verticalConeAndReleaseVelocityEnforceStrictGeometryAndPause() {
        assertTrue(PhoneJournalGestureMath.isVerticalCone(26f, 20f))
        assertFalse(PhoneJournalGestureMath.isVerticalCone(25f, 20f))

        val upwardSamples = listOf(
            PhoneJournalGestureMath.DragSample(yPx = 1000f, timeMs = 100L),
            PhoneJournalGestureMath.DragSample(yPx = 850f, timeMs = 150L),
            PhoneJournalGestureMath.DragSample(yPx = 700f, timeMs = 200L),
        )
        // 300px / 2.0 density = 150dp over 100ms = 1500 dp/s.
        assertEquals(
            1500f,
            PhoneJournalGestureMath.releaseVelocityDpPerSec(upwardSamples, releaseTimeMs = 220L, density = 2f, upward = true),
            0.5f,
        )
        // Pausing > 90ms after the last move clears velocity to 0.
        assertEquals(
            0f,
            PhoneJournalGestureMath.releaseVelocityDpPerSec(upwardSamples, releaseTimeMs = 295L, density = 2f, upward = true),
            0.01f,
        )
        val downwardSamples = listOf(
            PhoneJournalGestureMath.DragSample(yPx = 200f, timeMs = 100L),
            PhoneJournalGestureMath.DragSample(yPx = 500f, timeMs = 200L),
        )
        assertEquals(
            1500f,
            PhoneJournalGestureMath.releaseVelocityDpPerSec(downwardSamples, releaseTimeMs = 210L, density = 2f, upward = false),
            0.5f,
        )
    }

    @Test
    fun controllerReducedMotionAndLifecycleSemanticsHoldSynchronously() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val c = PhoneJournalOverlayController(scope)
            c.containerHeightPx = 2000f
            c.reducedMotion = true

            // Uncommitted peek under reduced motion: nothing follows the finger and Home pill stays visible.
            c.beginPeekUp(startYPx = 1850f, upwardPx = 100f, catchupPx = 150f)
            assertTrue(c.isPeeking)
            assertFalse(c.isOverlayVisible)
            assertFalse(c.hidesHomePill)
            assertEquals(0f, c.offsetPx, 0.01f)
            assertEquals(0f, c.cornerRadiusDp(density = 3f), 0.01f)
            assertEquals(0f, c.currentScrimAlpha(), 0.01f)

            // Committing calls onCommitOpen immediately and snaps OPEN.
            var opens = 0
            c.finishPeekUp(commit = true) { opens++ }
            assertEquals(1, opens)
            assertEquals(PhoneJournalOverlayPhase.OPEN, c.phase)
            assertTrue(c.isOverlayVisible)
            assertTrue(c.hidesHomePill)

            // Closing under reduced motion calls onClose immediately and bumps closeCommitEpoch.
            var closes = 0
            c.commitClose { closes++ }
            assertEquals(1, closes)
            assertEquals(1, c.closeCommitEpoch)
            assertEquals(PhoneJournalOverlayPhase.CLOSED, c.phase)
            assertFalse(c.closingCommitted)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun controllerCommitReentryAndPauseAndFoldCloseHandlePendingCloseCleanly() {
        val scope = CoroutineScope(SupervisorJob())
        try {
            val c = PhoneJournalOverlayController(scope)
            c.containerHeightPx = 2000f
            c.reducedMotion = false

            // Snap open (fold to one side) starts OPEN at 0f.
            c.snapOpen()
            assertEquals(PhoneJournalOverlayPhase.OPEN, c.phase)
            assertEquals(0f, c.offsetPx, 0.01f)

            // Begin drag down, then pause -> uncommitted drag settles back OPEN without closing.
            c.beginDragDown()
            c.updateDragDown(300f)
            assertEquals(300f, c.offsetPx, 0.01f)
            c.onLifecyclePauseOrStop()
            assertEquals(PhoneJournalOverlayPhase.OPEN, c.phase)
            assertEquals(0f, c.offsetPx, 0.01f)

            // Re-entry while CLOSING cancels close without firing onClose.
            var closes = 0
            c.commitClose { closes++ }
            assertTrue(c.closingCommitted)
            assertEquals(PhoneJournalOverlayPhase.CLOSING, c.phase)
            c.onJournalAsked()
            assertFalse(c.closingCommitted)
            assertEquals(0, closes)

            // Lifecycle pause during a committed close finishes onClose once immediately.
            c.snapOpen()
            c.commitClose { closes++ }
            assertTrue(c.closingCommitted)
            c.onLifecyclePauseOrStop()
            assertEquals(1, closes)
            assertFalse(c.closingCommitted)
            assertEquals(PhoneJournalOverlayPhase.CLOSED, c.phase)

            // Fold to two sides during a committed close returns the pending callback cleanly.
            c.snapOpen()
            c.commitClose { closes++ }
            val pending = c.takePendingCloseOnFoldToTwoSides()
            assertNotNull(pending)
            assertEquals(PhoneJournalOverlayPhase.CLOSED, c.phase)
            assertFalse(c.closingCommitted)
            pending.invoke()
            assertEquals(2, closes)
            assertNull(c.takePendingCloseOnFoldToTwoSides())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun hidesHomePillReturnsOnceFallingSheetClearsPillAndMarkIsOffscreen() {
        val scope = CoroutineScope(SupervisorJob())
        try {
            val c = PhoneJournalOverlayController(scope)
            c.containerHeightPx = 2000f
            c.homePillTopPx = 1860f
            c.sheetMarkTopPx = 140f
            c.reducedMotion = false

            // While raising (PEEKING_UP, not falling), Home's pill stays hidden even below homePillTopPx.
            c.beginPeekUp(startYPx = 1940f, upwardPx = 20f, catchupPx = 150f)
            assertTrue(c.offsetPx >= c.homePillTopPx)
            assertFalse(c.isFalling)
            assertTrue(c.hidesHomePill, "Home pill must stay hidden from frame 0 while raising")

            // While falling (DRAGGING_DOWN -> CLOSING), pill hides until sheet top reaches pill AND mark is offscreen.
            c.snapOpen()
            c.beginDragDown()
            c.updateDragDown(1850f)
            c.commitClose {}
            assertTrue(c.isFalling)
            assertTrue(c.hidesHomePill, "sheet top 1850 < pill top 1860 keeps pill hidden")

            // At 1860: reachedPill (1860 >= 1860) and markOffscreen (1860 + 140 >= 2000) -> pill returns!
            c.snapOpen()
            c.beginDragDown()
            c.updateDragDown(1860f)
            c.commitClose {}
            assertFalse(c.hidesHomePill, "falling sheet reached pill and mark is offscreen")

            // 3-button nav guard: if sheet mark would still be on screen when top passes pill, stay hidden!
            c.homePillTopPx = 1760f
            c.sheetMarkTopPx = 120f
            c.snapOpen()
            c.beginDragDown()
            c.updateDragDown(1850f)
            c.commitClose {}
            assertTrue(c.hidesHomePill, "two marks must never show at once")

            c.snapOpen()
            c.beginDragDown()
            c.updateDragDown(1880f)
            c.commitClose {}
            assertFalse(c.hidesHomePill, "once mark is offscreen (1880 + 120 >= 2000), pill returns")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun unopenedSwipeUpCommitAbortsBackToClosedAndLifecyclePauseResetsIt() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val c = PhoneJournalOverlayController(scope)
            c.containerHeightPx = 2000f
            c.reducedMotion = true

            c.beginPeekUp(startYPx = 1850f, upwardPx = 500f, catchupPx = 150f)
            c.finishPeekUp(commit = true) {}
            assertTrue(c.commitAwaitingOpen)
            c.abortUnopenedCommit()
            assertFalse(c.commitAwaitingOpen)
            assertEquals(PhoneJournalOverlayPhase.CLOSED, c.phase)
            assertFalse(c.isOverlayVisible)

            // Under normal motion, lifecycle pause while commitAwaitingOpen resets to CLOSED (not OPEN).
            c.reducedMotion = false
            c.beginPeekUp(startYPx = 1850f, upwardPx = 500f, catchupPx = 150f)
            c.finishPeekUp(commit = true) {}
            assertTrue(c.commitAwaitingOpen)
            assertTrue(c.isPeeking)
            c.onLifecyclePauseOrStop()
            assertFalse(c.commitAwaitingOpen)
            assertEquals(PhoneJournalOverlayPhase.CLOSED, c.phase)
        } finally {
            scope.cancel()
        }
    }
}
