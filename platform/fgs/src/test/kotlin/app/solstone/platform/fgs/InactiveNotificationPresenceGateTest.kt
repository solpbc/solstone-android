// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.fgs

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InactiveNotificationPresenceGateTest {
    @Test
    fun absenceSuppressesFurtherChecksUntilNewPost() {
        val gate = InactiveNotificationPresenceGate()
        assertTrue(gate.shouldCheck())

        val gen = gate.snapshotGeneration()
        gate.markAbsent(gen)
        assertFalse(gate.shouldCheck())

        gate.markPossiblyPresent()
        assertTrue(gate.shouldCheck())
    }

    @Test
    fun presentNotificationKeepsChecking() {
        val gate = InactiveNotificationPresenceGate()
        assertTrue(gate.shouldCheck())
        // Observed present -> markAbsent is not called
        gate.snapshotGeneration()
        assertTrue(gate.shouldCheck())
    }

    @Test
    fun staleAbsenceDoesNotClearConcurrentPost() {
        val gate = InactiveNotificationPresenceGate()
        val observedGen = gate.snapshotGeneration()
        // Concurrent post (e.g. postAttentionNotification or ObserverBootReceiver) runs before absence completes
        gate.markPossiblyPresent()
        gate.markAbsent(observedGen)
        assertTrue(gate.shouldCheck())
    }

    @Test
    fun queuedCheckBeforePostDoesNotStickGateFalse() {
        val gate = InactiveNotificationPresenceGate()
        val mainQueue = ArrayDeque<() -> Unit>()
        var shadePresent = false

        // 1. Background refreshInactiveNotification sees shouldCheck() == true and queues CheckTask.
        assertTrue(gate.shouldCheck())
        mainQueue.addLast {
            val observedGen = gate.snapshotGeneration()
            if (!shadePresent) gate.markAbsent(observedGen)
        }

        // 2. Before CheckTask runs, postAttentionNotification marks possiblyPresent and queues PostTask.
        gate.markPossiblyPresent()
        mainQueue.addLast {
            gate.markPossiblyPresent()
            shadePresent = true
        }

        // 3. Main looper drains FIFO: CheckTask runs first (sees absent), then PostTask posts notification.
        mainQueue.removeFirst().invoke()
        assertFalse(gate.shouldCheck())
        mainQueue.removeFirst().invoke()
        assertTrue(shadePresent)
        assertTrue(gate.shouldCheck(), "PostTask on main thread must re-assert presence after earlier CheckTask")
    }

    @Test
    fun queuedCancelBeforePostDoesNotStickGateFalse() {
        val gate = InactiveNotificationPresenceGate()
        val mainQueue = ArrayDeque<() -> Unit>()
        var shadePresent = true

        // 1. cancelAttentionNotification queues CancelTask on main looper.
        mainQueue.addLast {
            shadePresent = false
            gate.markCancelled()
        }

        // 2. Before CancelTask runs, postAttentionNotification marks possiblyPresent and queues PostTask.
        gate.markPossiblyPresent()
        mainQueue.addLast {
            gate.markPossiblyPresent()
            shadePresent = true
        }

        // 3. Main looper drains FIFO: CancelTask cancels, then PostTask posts notification.
        mainQueue.removeFirst().invoke()
        assertFalse(gate.shouldCheck())
        mainQueue.removeFirst().invoke()
        assertTrue(shadePresent)
        assertTrue(gate.shouldCheck(), "PostTask on main thread must re-assert presence after earlier CancelTask")
    }

    @Test
    fun cancelClearsPresenceAndInvalidatesOlderGenerations() {
        val gate = InactiveNotificationPresenceGate()
        gate.markPossiblyPresent()
        assertTrue(gate.shouldCheck())

        gate.markCancelled()
        assertFalse(gate.shouldCheck())
    }
}
