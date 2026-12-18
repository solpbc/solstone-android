// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.pl.acceptPairLink
import app.solstone.observer.formfactor.phone.PhonePairingEvent
import app.solstone.observer.formfactor.phone.PhonePairingSession
import app.solstone.observer.formfactor.phone.PhonePairingState
import app.solstone.observer.formfactor.phone.reducePhonePairing
import app.solstone.platform.identity.file.KeyedSetup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalLaunchTest {
    @Test fun ordinaryStartupDoesNotInterruptTheOwner() {
        assertTrue(quietLaunch(KeyedSetup.Empty))
        assertTrue(quietLaunch(KeyedSetup.Busy))
        assertFalse(quietLaunch(KeyedSetup.Unavailable))
        assertFalse(quietLaunch(KeyedSetup.Revoked))
    }

    @Test fun olderDirectAndRelayLinksStillStageFromLaunchOrScanner() {
        val initial = PhonePairingState()
        if (BuildConfig.SPL2 && BuildConfig.FLAVOR == "real") {
            assertTrue(keyedPairingEnabled)
            assertNull(PhonePairingViewModel().approval!!.panel)
        }
        val scan = reducePhonePairing(initial, PhonePairingEvent.OpenScan)
        assertTrue(scan.state.session is PhonePairingSession.Scanning)
        for (fragment in listOf(
            "0M0G27F9180G40R0041061050R3GG28A1C60T3GFM2GT58X4MPKAFA59NANTSBDENW",
            "0R0J6HB7H6NWVVR1VTPVXVYAZTXBW0938NKRKAYDXW00",
        )) {
            val link = "https://go.solstone.app/p#$fragment"
            for (entry in listOf(initial, scan.state)) {
                assertFalse(entry.session.blocksIncomingLink())
                val stage = reducePhonePairing(entry, PhonePairingEvent.Submit(acceptPairLink(link)))
                assertNull(stage.dial)
                assertEquals(link, (stage.state.session as PhonePairingSession.Entry).stagedCanonical)
                assertEquals(link, reducePhonePairing(stage.state, PhonePairingEvent.Connect).dial)
            }
        }
    }
}
