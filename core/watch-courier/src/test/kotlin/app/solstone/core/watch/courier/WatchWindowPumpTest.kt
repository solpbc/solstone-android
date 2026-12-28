// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.watch.courier

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WatchWindowPumpTest {

    @Test
    fun acceptsAbuttingFramesAndRotatesAtWindowBoundary() {
        val completedWindows = mutableListOf<CompletedWatchWindow>()
        val pump = WatchWindowPump(windowMs = 300_000L) { window ->
            completedWindows.add(window)
        }

        pump.start()
        assertTrue(pump.receiving)

        // Window 1 starts at first frame: 1_000_000L, boundary is at 1_300_000L
        pump.feed(1_000_000L, 50_000L)
        pump.feed(1_050_000L, 50_000L)
        pump.feed(1_100_000L, 50_000L)

        assertEquals(0, completedWindows.size)
        assertTrue(pump.receiving)

        // Opens new window query: false before window boundary, true at or after boundary
        assertFalse(pump.opensNewWindow(1_299_999L))
        assertTrue(pump.opensNewWindow(1_300_000L))

        // Frame 4 starts at 1_300_000L (crosses boundary into next window [1_300_000, 1_600_000))
        pump.feed(1_300_000L, 50_000L)

        // Rotating closes previous window while frame 4 is accepted and receiving stays true
        assertEquals(1, completedWindows.size)
        assertTrue(pump.receiving)

        val w1 = completedWindows.first()
        assertEquals(3, w1.frameCount)
        assertEquals(1_000_000L, w1.startEpochMs)
        assertEquals(1_150_000L, w1.endEpochMs)

        // Stop pump
        pump.stop()
        assertFalse(pump.receiving)
        assertEquals(2, completedWindows.size)
        val w2 = completedWindows[1]
        assertEquals(1_300_000L, w2.startEpochMs)
        assertEquals(1_350_000L, w2.endEpochMs)
        assertEquals(1, w2.frameCount)
    }

    @Test
    fun framesOfferedDuringRemuxAreKeptAndReceivingStaysTrue() {
        var framesAcceptedDuringRemux = 0

        val completedWindows = mutableListOf<CompletedWatchWindow>()
        lateinit var pump: WatchWindowPump
        pump = WatchWindowPump(windowMs = 300_000L) { window ->
            // Simulate parallel frame offering while previous window is completing
            if (pump.feed(window.startEpochMs + 300_000L + 10L, 10L)) {
                framesAcceptedDuringRemux++
            }
            completedWindows.add(window)
        }

        pump.start()
        pump.feed(0L, 100_000L)

        // Trigger rotation by feeding frame past 300_000 ms
        pump.feed(300_000L, 50_000L)

        assertEquals(1, completedWindows.size)
        assertEquals(1, framesAcceptedDuringRemux)
        assertTrue(pump.receiving)

        pump.stop()
        assertEquals(2, completedWindows.size)
        // The trigger frame (at 300_000L) + the parallel frame (at 300_010L) were both accepted in the second window
        assertEquals(2, completedWindows[1].frameCount)
    }

    @Test
    fun aClockSetBackEndsTheWindowSoEachOneRunsForward() {
        val windows = mutableListOf<CompletedWatchWindow>()
        val pump = WatchWindowPump { windows += it }
        val hour = 3_600_000L
        val before = List(3) { 10 * hour + it * 64L }
        val after = List(3) { 9 * hour + it * 64L }

        pump.start()
        before.forEach { pump.feed(it, 64L) }
        assertTrue(pump.opensNewWindow(after.first()), "The session must roll over on the same frame as the window")
        after.forEach { pump.feed(it, 64L) }
        pump.stop()

        assertEquals(listOf(3, 3), windows.map { it.frameCount })
        assertEquals(listOf(before.first(), after.first()), windows.map { it.startEpochMs })
        assertEquals(listOf(before.last() + 64L, after.last() + 64L), windows.map { it.endEpochMs })
        assertTrue(windows.all { it.endEpochMs > it.startEpochMs })
    }

    @Test
    fun aSmallStepBackStaysInOneWindowThatStillEndsAfterItStarts() {
        val windows = mutableListOf<CompletedWatchWindow>()
        val pump = WatchWindowPump { windows += it }

        pump.start()
        pump.feed(1_000_000L, 64L)
        assertFalse(pump.opensNewWindow(999_800L))
        pump.feed(999_800L, 64L)
        pump.stop()

        val window = windows.single()
        assertEquals(2, window.frameCount)
        assertEquals(1_000_000L, window.startEpochMs)
        assertEquals(1_000_128L, window.endEpochMs)
    }

    @Test
    fun rotationResetsDurationAndFrameCountersForSubsequentSmallStepBack() {
        val windows = mutableListOf<CompletedWatchWindow>()
        val pump = WatchWindowPump(windowMs = 300_000L) { windows += it }

        pump.start()
        // Window 1 accumulates 10 frames (640 ms total duration).
        repeat(10) { i -> pump.feed(1_000_000L + i * 64L, 64L) }
        // Window 2 starts at boundary, then sees a small step-back so fallback uses window 2's duration only.
        pump.feed(1_300_000L, 64L)
        assertFalse(pump.opensNewWindow(1_299_800L))
        pump.feed(1_299_800L, 64L)
        pump.stop()

        assertEquals(2, windows.size)
        assertEquals(10, windows[0].frameCount)
        assertEquals(2, windows[1].frameCount)
        assertEquals(1_300_000L, windows[1].startEpochMs)
        // Must use window 2's 128 ms duration, never carrying window 1's 640 ms.
        assertEquals(1_300_128L, windows[1].endEpochMs)
    }
}
