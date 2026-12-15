// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.scaffold

import kotlin.test.Test
import kotlin.test.assertEquals

class BackgroundPollCadenceTest {
    @Test
    fun statusPollIntervalIsFiveSecondsWhenActiveAndAlignedWhenBackgroundIdle() {
        assertEquals(
            ObserverAppContainer.STATUS_POLL_INTERVAL_MS,
            ObserverAppContainer.statusPollIntervalMs(inForeground = true, fgsLive = false, desiredOn = false, nextBackgroundCheckInMs = 60_000L),
        )
        assertEquals(
            ObserverAppContainer.STATUS_POLL_INTERVAL_MS,
            ObserverAppContainer.statusPollIntervalMs(inForeground = false, fgsLive = true, desiredOn = false, nextBackgroundCheckInMs = 60_000L),
        )
        assertEquals(
            ObserverAppContainer.STATUS_POLL_INTERVAL_MS,
            ObserverAppContainer.statusPollIntervalMs(inForeground = false, fgsLive = false, desiredOn = true, nextBackgroundCheckInMs = 60_000L),
        )
        assertEquals(
            ObserverAppContainer.BACKGROUND_IDLE_POLL_INTERVAL_MS,
            ObserverAppContainer.statusPollIntervalMs(inForeground = false, fgsLive = false, desiredOn = false, nextBackgroundCheckInMs = null),
        )
        assertEquals(
            60_050L,
            ObserverAppContainer.statusPollIntervalMs(inForeground = false, fgsLive = false, desiredOn = false, nextBackgroundCheckInMs = 60_000L),
        )
        assertEquals(
            18_050L,
            ObserverAppContainer.statusPollIntervalMs(inForeground = false, fgsLive = false, desiredOn = false, nextBackgroundCheckInMs = 18_000L),
        )
        // Never poll faster than STATUS_POLL_INTERVAL_MS while a check is already due / in flight / failing.
        assertEquals(
            ObserverAppContainer.STATUS_POLL_INTERVAL_MS,
            ObserverAppContainer.statusPollIntervalMs(inForeground = false, fgsLive = false, desiredOn = false, nextBackgroundCheckInMs = 0L),
        )
    }

    @Test
    fun computeNextStatusWakeDelaySchedulesShortTransitionsInsideIdlePollWindow() {
        assertEquals(
            15_001L,
            ObserverAppContainer.computeNextStatusWakeDelayMs(
                connectionChangeInMs = 15_000L,
                transferDecayInMs = null,
                pollIntervalMs = ObserverAppContainer.BACKGROUND_IDLE_POLL_INTERVAL_MS,
            ),
        )
        assertEquals(
            14_501L,
            ObserverAppContainer.computeNextStatusWakeDelayMs(
                connectionChangeInMs = 30_000L,
                transferDecayInMs = 14_500L,
                pollIntervalMs = ObserverAppContainer.BACKGROUND_IDLE_POLL_INTERVAL_MS,
            ),
        )
    }
}
