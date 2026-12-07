// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebTileUnlockGateTest {
    private val got = mutableListOf<Pair<String, Boolean>>()
    private fun done(name: String): (Boolean) -> Unit = { got += name to it }

    @Test
    fun successAndFailureCompleteOnce() {
        val gate = WebTileUnlockGate()
        val a = gate.begin(done("a"))
        gate.complete(a, true)
        gate.complete(a, false)
        gate.cancel()
        val b = gate.begin(done("b"))
        gate.complete(b, false)
        gate.complete(b, true)
        assertEquals(listOf("a" to true, "b" to false), got)
    }

    @Test
    fun cancelRefusesForInvalidationDestructionAndTheBound() {
        val gate = WebTileUnlockGate()
        gate.begin(done("a"))
        assertTrue(gate.active)
        gate.cancel()
        gate.cancel()
        assertFalse(gate.active)
        assertEquals(listOf("a" to false), got)
    }

    @Test
    fun aNewerUnlockRefusesTheOlderAndALateOldPromptDoesNothing() {
        val gate = WebTileUnlockGate()
        val a = gate.begin(done("a"))
        val b = gate.begin(done("b"))
        assertFalse(gate.isPending(a))
        gate.complete(a, true)
        gate.complete(b, true)
        assertEquals(listOf("a" to false, "b" to true), got)
    }
}
