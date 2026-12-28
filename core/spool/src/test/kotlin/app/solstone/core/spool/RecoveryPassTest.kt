// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.spool

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecoveryPassTest {
    @Test
    fun aFailingStepDoesNotSkipLaterStepsAndThePassEndsWithoutTheGapStore() {
        val ran = mutableListOf<String>()
        val pass = RecoveryPass()
        pass.run(
            steps = listOf(
                { ran += "one" },
                { error("gap store") },
                { ran += "three" },
            ),
        )
        assertEquals(listOf("one", "three"), ran)
        assertTrue(pass.passEnded)
    }

    @Test
    fun emptyAndFailingPassesStillEnd() {
        val empty = RecoveryPass()
        empty.run(steps = emptyList())
        assertTrue(empty.passEnded)

        val failing = RecoveryPass()
        failing.run(steps = listOf { error("gap store") })
        assertTrue(failing.passEnded)
    }

    @Test
    fun cancellationStopsThePassAndLeavesPassEndedFalse() {
        var cancelled = false
        val ran = mutableListOf<String>()
        val pass = RecoveryPass { cancelled }
        pass.run(
            steps = listOf(
                { ran += "one"; cancelled = true },
                { ran += "two" },
            ),
        )
        assertEquals(listOf("one"), ran)
        assertFalse(pass.passEnded)
    }
}
