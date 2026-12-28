// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.screen

import android.content.BroadcastReceiver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ScreenCaptureGateTest {
    @Test fun privateInputCutsThePortionWithoutStoppingTheProjection() {
        val gate = ScreenCaptureGate()
        val before = gate.openPortion()!!
        checkNotNull(app.solstone.core.sources.CaptureExclusion.phone.reserve(100)).use {
            assertFalse(before.allowsFrame())
            assertNull(gate.openPortion())
        }
        assertFalse(before.allowsFrame())
        assertTrue(gate.openPortion()!!.allowsFrame())
    }

    @Test fun lockedAndDisplayOffCannotOpenAPortion() {
        var interactive = false
        var keyguard = true
        val gate = ScreenCaptureGate({ interactive && !keyguard })
        assertNull(gate.openPortion())
        interactive = true
        assertNull(gate.openPortion())
        keyguard = false
        assertTrue(gate.openPortion()!!.allowsFrame())
    }

    @Test fun aQueuedFrameNeverRegainsAdmissionAfterUnlock() {
        var allowed = true
        var now = 100L
        val gate = ScreenCaptureGate({ allowed }, { now })
        val before = gate.openPortion()!!
        assertTrue(before.allowsFrame())
        now = 200L
        allowed = false
        assertFalse(before.allowsFrame())
        now = 900L
        allowed = true
        assertFalse(before.allowsFrame())
        assertEquals(200L, before.cutoffEpochMs)
        assertTrue(gate.openPortion()!!.allowsFrame())
        assertFalse(before.allowsFrame())
    }

    @Test fun delayedScreenOffInvalidatesEvenAfterAQuickUnlock() {
        val gate = ScreenCaptureGate()
        val before = gate.openPortion()!!
        gate.pause()
        assertFalse(before.allowsFrame())
        val after = gate.openPortion()!!
        assertTrue(after.allowsFrame())
        gate.stop()
        assertFalse(after.allowsFrame())
    }

    @Test fun androidGateGuardsDoubleStartAndResetsOnRegistrationOrUnregisterFailure() {
        val registered = mutableListOf<BroadcastReceiver>()
        val unregistered = mutableListOf<BroadcastReceiver>()
        var failRegister = false
        var failUnregister = false

        val gate = AndroidScreenCaptureGate(
            registerReceiver = { receiver, _ ->
                if (failRegister) throw SecurityException("denied")
                registered += receiver
            },
            unregisterReceiver = { receiver ->
                if (failUnregister) throw IllegalArgumentException("already unregistered")
                unregistered += receiver
            },
            eligible = { true },
        )

        gate.start()
        gate.start()
        assertEquals(1, registered.size)

        gate.stop()
        gate.stop()
        assertEquals(1, unregistered.size)
        assertSame(registered.single(), unregistered.single())

        // Restart cycle registers again cleanly.
        gate.start()
        assertEquals(2, registered.size)
        gate.stop()
        assertEquals(2, unregistered.size)

        // Failed registration leaves registered=false so stop() does not unregister.
        failRegister = true
        assertFailsWith<SecurityException> { gate.start() }
        gate.stop()
        assertEquals(2, unregistered.size)

        // Failed unregister resets registered=false and still pauses any open permit.
        failRegister = false
        gate.start()
        assertEquals(3, registered.size)
        val permit = gate.openPortion()!!
        assertTrue(permit.allowsFrame())
        failUnregister = true
        assertFailsWith<IllegalArgumentException> { gate.stop() }
        assertFalse(permit.allowsFrame())

        // Subsequent stop does not attempt unregister again, and start re-registers cleanly.
        failUnregister = false
        gate.stop()
        assertEquals(2, unregistered.size)
        gate.start()
        assertEquals(4, registered.size)
        gate.stop()
        assertEquals(3, unregistered.size)
    }
}
