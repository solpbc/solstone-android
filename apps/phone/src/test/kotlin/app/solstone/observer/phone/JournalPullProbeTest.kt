// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JournalPullProbeTest {
    @Test
    fun insetFilterForwardsOnlyGestureBarOnM144PlusWithoutIme() {
        // Pre-M144 (forwardGestureBar = false): Compose owns navigationBars.Bottom; never forward.
        assertEquals(
            0,
            JournalInsetFilter.filteredBottomNavInset(
                forwardGestureBar = false,
                imeVisible = false,
                tappableBottom = 0,
                navBottom = 72,
            ),
        )
        // M144+ with gesture nav and IME hidden: forward navBottom.
        assertEquals(
            72,
            JournalInsetFilter.filteredBottomNavInset(
                forwardGestureBar = true,
                imeVisible = false,
                tappableBottom = 0,
                navBottom = 72,
            ),
        )
        // M144+ with 3-button nav (tappableBottom > 0): Compose pads tappableElement; never forward.
        assertEquals(
            0,
            JournalInsetFilter.filteredBottomNavInset(
                forwardGestureBar = true,
                imeVisible = false,
                tappableBottom = 144,
                navBottom = 144,
            ),
        )
        // M144+ with IME visible: Compose pads ime; never forward.
        assertEquals(
            0,
            JournalInsetFilter.filteredBottomNavInset(
                forwardGestureBar = true,
                imeVisible = true,
                tappableBottom = 0,
                navBottom = 72,
            ),
        )
    }

    @Test
    fun freshTouchAtTopCommitsOnDistanceOrFlickAndSpringsBackWhenShort() {
        val m = PagePullStateMachine()
        val token = assertNotNull(
            m.onDown(
                pullEnabled = true,
                probeReady = true,
                pointerCount = 1,
                webViewScrollY = 1,
                scrollTolerancePx = 2,
                rawX = 500f,
                rawY = 400f,
                eventTimeMs = 1_000L,
            ),
        )
        m.onProbeVerdict(token, allow = true)

        val firstDrag = m.onMove(
            pointerCount = 1,
            rawX = 502f,
            rawY = 440f,
            eventTimeMs = 1_020L,
            webViewScrollY = 0,
            scrollTolerancePx = 2,
            touchSlopPx = 24f,
            longPressTimeoutMs = 400L,
            imeVisible = false,
        )
        assertTrue(firstDrag is PagePullStateMachine.MoveAction.Drag)
        assertEquals(0f, firstDrag.downwardPx, 0.01f)

        val drag = m.onMove(
            pointerCount = 1,
            rawX = 502f,
            rawY = 940f,
            eventTimeMs = 1_120L,
            webViewScrollY = 0,
            scrollTolerancePx = 2,
            touchSlopPx = 24f,
            longPressTimeoutMs = 400L,
            imeVisible = false,
        )
        assertTrue(drag is PagePullStateMachine.MoveAction.Drag)
        assertEquals(500f, drag.downwardPx, 0.01f)

        val commit = m.onUpOrCancel(
            canceled = false,
            rawY = 940f,
            eventTimeMs = 1_140L,
            containerHeightPx = 2000f,
            density = 2f,
        )
        assertEquals(PagePullStateMachine.EndAction.CommitClose, commit)

        // Short slow pull springs back.
        val t2 = assertNotNull(m.onDown(true, true, 1, 0, 2, 500f, 400f, 2_000L))
        m.onProbeVerdict(t2, allow = true)
        assertTrue(m.onMove(1, 500f, 440f, 2_020L, 0, 2, 24f, 400L, false) is PagePullStateMachine.MoveAction.Drag)
        assertTrue(m.onMove(1, 500f, 520f, 2_120L, 0, 2, 24f, 400L, false) is PagePullStateMachine.MoveAction.Drag)
        val spring = m.onUpOrCancel(false, 520f, 2_250L, 2000f, 2f)
        assertEquals(PagePullStateMachine.EndAction.SpringBack, spring)
    }

    @Test
    fun nonZeroScrollUpwardMoveAndHorizontalSwipeDenyWholeTouch() {
        val m = PagePullStateMachine()
        // Already scrolled down on ACTION_DOWN: immediately denied.
        assertNull(m.onDown(true, true, 1, webViewScrollY = 12, scrollTolerancePx = 2, 500f, 400f, 100L))
        assertEquals(PagePullStateMachine.Verdict.DENIED, m.verdict)

        // Started at top, moved upward first (scrolled down), then reversed downward on same touch -> stays denied.
        val t1 = assertNotNull(m.onDown(true, true, 1, 0, 2, 500f, 400f, 200L))
        m.onProbeVerdict(t1, allow = true)
        assertEquals(
            PagePullStateMachine.MoveAction.Ignore,
            m.onMove(1, 500f, 360f, 220L, 0, 2, 24f, 400L, false),
        )
        assertEquals(PagePullStateMachine.Verdict.DENIED, m.verdict)
        assertEquals(
            PagePullStateMachine.MoveAction.Ignore,
            m.onMove(1, 500f, 600f, 260L, 0, 2, 24f, 400L, false),
        )

        // Horizontal swipe outside the 1.25x cone denies whole touch.
        val t2 = assertNotNull(m.onDown(true, true, 1, 0, 2, 500f, 400f, 300L))
        m.onProbeVerdict(t2, allow = true)
        assertEquals(
            PagePullStateMachine.MoveAction.Ignore,
            m.onMove(1, 540f, 420f, 320L, 0, 2, 24f, 400L, false),
        )
        assertEquals(PagePullStateMachine.Verdict.DENIED, m.verdict)
        assertEquals(
            PagePullStateMachine.MoveAction.Ignore,
            m.onMove(1, 540f, 700f, 360L, 0, 2, 24f, 400L, false),
        )
    }

    @Test
    fun longPressDeniesTouchBeforeSlopButClockStopsOnceSlopIsPassed() {
        val m = PagePullStateMachine()
        // Case 1: finger stays inside touch slop past longPressTimeoutMs -> denied for good.
        val t1 = assertNotNull(m.onDown(true, true, 1, 0, 2, 500f, 400f, 1_000L))
        m.onProbeVerdict(t1, allow = true)
        assertEquals(
            PagePullStateMachine.MoveAction.Ignore,
            m.onMove(1, 500f, 410f, 1_400L, 0, 2, 24f, 400L, false),
        )
        assertEquals(PagePullStateMachine.Verdict.DENIED, m.verdict)
        assertEquals(
            PagePullStateMachine.MoveAction.Ignore,
            m.onMove(1, 500f, 700f, 1_450L, 0, 2, 24f, 400L, false),
        )

        // Case 2: finger crosses slop BEFORE longPressTimeoutMs (while verdict is still PENDING),
        // stopping the long-press clock so a late ALLOW (within 100ms) or slow drag continues cleanly.
        val t2 = assertNotNull(m.onDown(true, true, 1, 0, 2, 500f, 400f, 2_000L))
        assertEquals(
            PagePullStateMachine.MoveAction.Ignore,
            m.onMove(1, 500f, 430f, 2_030L, 0, 2, 24f, 400L, false),
        )
        // Verdict arrives at 50ms.
        m.onProbeVerdict(t2, allow = true)
        // Even if the next move arrives after longPressTimeoutMs (400ms), passedSlop already stopped the clock.
        val slowDrag = m.onMove(1, 500f, 460f, 2_450L, 0, 2, 24f, 400L, false)
        assertTrue(slowDrag is PagePullStateMachine.MoveAction.Drag)
    }

    @Test
    fun pendingProbeFailsClosedAt100msAndRejectsStaleTokensAndDocumentStart() {
        val m = PagePullStateMachine()
        val t1 = assertNotNull(m.onDown(true, true, 1, 0, 2, 500f, 400f, 1_000L))
        // Stale token is ignored.
        m.onProbeVerdict(t1 - 1, allow = true)
        assertEquals(PagePullStateMachine.Verdict.PENDING, m.verdict)

        // Still pending at 50ms: wait without locking out.
        assertEquals(
            PagePullStateMachine.MoveAction.Ignore,
            m.onMove(1, 500f, 440f, 1_050L, 0, 2, 24f, 400L, false),
        )
        assertEquals(PagePullStateMachine.Verdict.PENDING, m.verdict)

        // At 100ms with no reply: fails closed to DENIED.
        assertEquals(
            PagePullStateMachine.MoveAction.Ignore,
            m.onMove(1, 500f, 460f, 1_100L, 0, 2, 24f, 400L, false),
        )
        assertEquals(PagePullStateMachine.Verdict.DENIED, m.verdict)
        // Late ALLOW after fail-closed is ignored.
        m.onProbeVerdict(t1, allow = true)
        assertEquals(PagePullStateMachine.Verdict.DENIED, m.verdict)

        // Navigation starting retires the in-flight gesture token.
        val t2 = assertNotNull(m.onDown(true, true, 1, 0, 2, 500f, 400f, 2_000L))
        m.onDocumentStarted()
        m.onProbeVerdict(t2, allow = true)
        assertEquals(PagePullStateMachine.Verdict.DENIED, m.verdict)
    }

    @Test
    fun keyboardUpDismissesImeOnlyAndMultiTouchAndCancelSpringBack() {
        val m = PagePullStateMachine()
        val t1 = assertNotNull(m.onDown(true, true, 1, 0, 2, 500f, 400f, 1_000L))
        m.onProbeVerdict(t1, allow = true)
        assertEquals(
            PagePullStateMachine.MoveAction.DismissIme,
            m.onMove(1, 500f, 440f, 1_020L, 0, 2, 24f, 400L, imeVisible = true),
        )
        assertEquals(
            PagePullStateMachine.MoveAction.ConsumeKeyboard,
            m.onMove(1, 500f, 900f, 1_080L, 0, 2, 24f, 400L, imeVisible = false),
        )
        assertEquals(
            PagePullStateMachine.EndAction.None,
            m.onUpOrCancel(canceled = false, rawY = 900f, eventTimeMs = 1_100L, containerHeightPx = 2000f, density = 2f),
        )

        // Second finger cancels active drag cleanly.
        val t2 = assertNotNull(m.onDown(true, true, 1, 0, 2, 500f, 400f, 2_000L))
        m.onProbeVerdict(t2, allow = true)
        assertTrue(m.onMove(1, 500f, 440f, 2_020L, 0, 2, 24f, 400L, false) is PagePullStateMachine.MoveAction.Drag)
        assertEquals(
            PagePullStateMachine.MoveAction.CancelDrag,
            m.onMove(2, 500f, 500f, 2_040L, 0, 2, 24f, 400L, false),
        )
        assertFalse(m.intercepting)

        // ACTION_CANCEL during drag springs back even past 22%.
        val t3 = assertNotNull(m.onDown(true, true, 1, 0, 2, 500f, 400f, 3_000L))
        m.onProbeVerdict(t3, allow = true)
        assertTrue(m.onMove(1, 500f, 440f, 3_020L, 0, 2, 24f, 400L, false) is PagePullStateMachine.MoveAction.Drag)
        assertTrue(m.onMove(1, 500f, 1200f, 3_080L, 0, 2, 24f, 400L, false) is PagePullStateMachine.MoveAction.Drag)
        assertEquals(
            PagePullStateMachine.EndAction.SpringBack,
            m.onUpOrCancel(canceled = true, rawY = 1200f, eventTimeMs = 3_100L, containerHeightPx = 2000f, density = 2f),
        )
    }
}
