// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.scaffold

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ObserverStatusWakeDelayTest {
    @Test
    fun schedulesTransferDecayEvenBeyondFiveSecondPollInterval() {
        assertNull(ObserverAppContainer.computeNextStatusWakeDelayMs(null, null))
        assertNull(ObserverAppContainer.computeNextStatusWakeDelayMs(12_000L, null))
        assertEquals(1_501L, ObserverAppContainer.computeNextStatusWakeDelayMs(1_500L, null))
        assertEquals(14_501L, ObserverAppContainer.computeNextStatusWakeDelayMs(null, 14_500L))
        assertEquals(14_501L, ObserverAppContainer.computeNextStatusWakeDelayMs(20_000L, 14_500L))
        assertEquals(1_501L, ObserverAppContainer.computeNextStatusWakeDelayMs(1_500L, 14_500L))
    }
}
