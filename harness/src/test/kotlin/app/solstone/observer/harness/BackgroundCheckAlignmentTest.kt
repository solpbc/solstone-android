// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.harness

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackgroundCheckAlignmentTest {
    @Test
    fun alignedBackgroundTicksNeverPhaseSlipPastBackgroundLeaseOverMultiMinuteRun() {
        for (probeDurationMs in listOf(50L, 500L, 4_000L, 12_000L)) {
            var now = 10_000L
            var probes = 0
            val f = fixture(
                plStatusProbe = PlStatusProbe {
                    probes++
                    now += probeDurationMs
                    HarnessPlStatus.Reachable(200)
                },
                awakeMs = { now },
                realtimeMs = { now },
            )
            val controller = f.controller
            controller.onForeground(false)

            // Initial probe establishes CONNECTED.
            assertTrue(controller.checkIfDue())
            assertEquals(1, probes)
            assertEquals(PresentedConnection.CONNECTED, controller.presentConnection(0).connection)

            // Simulate 4 full background cycles (~240+ s) using nextBackgroundCheckInMs() + 50 ms margin.
            repeat(4) { cycle ->
                val remaining = controller.nextBackgroundCheckInMs()
                assertEquals(60_000L, remaining, "probeDuration=$probeDurationMs cycle=$cycle")
                val delay = remaining!! + 50L
                // Just before the next scheduled wake, connection must still be CONNECTED (never dropped).
                now += delay - 10L
                assertEquals(
                    PresentedConnection.CONNECTED,
                    controller.presentConnection(0).connection,
                    "probeDuration=$probeDurationMs cycle=$cycle dropped before wake",
                )
                now += 10L
                assertTrue(
                    controller.checkIfDue(),
                    "probeDuration=$probeDurationMs cycle=$cycle missed due check at aligned wake",
                )
                assertEquals(
                    PresentedConnection.CONNECTED,
                    controller.presentConnection(0).connection,
                    "probeDuration=$probeDurationMs cycle=$cycle dropped after probe",
                )
            }
            assertEquals(5, probes)
        }
    }

    @Test
    fun nextBackgroundCheckInMsReturnsNullWhenForegroundOrOfflineOrUnpaired() {
        var now = 10_000L
        var online = true
        val f = fixture(
            plStatusProbe = PlStatusProbe { HarnessPlStatus.Reachable(200) },
            awakeMs = { now },
            realtimeMs = { now },
            hasNetwork = { online },
        )
        val controller = f.controller

        controller.onForeground(true)
        assertNull(controller.nextBackgroundCheckInMs())

        controller.onForeground(false)
        assertEquals(0L, controller.nextBackgroundCheckInMs())
        controller.checkIfDue()
        assertEquals(60_000L, controller.nextBackgroundCheckInMs())

        now += 25_000L
        assertEquals(35_000L, controller.nextBackgroundCheckInMs())

        online = false
        assertNull(controller.nextBackgroundCheckInMs())
    }
}
