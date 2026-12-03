// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import org.junit.Assert.*
import org.junit.Test

class DashboardViewAdmissionTest {
    private val view = DashboardViewAdmission()

    @Test fun coldViewAndNewSheetRequireFreshConfirmation() {
        assertFalse(view.admitted)
        val pending = view.beginChallenge()
        view.endView()
        assertFalse(view.completeChallenge(pending, true))
        assertFalse(view.admitted)
    }

    @Test fun onlyCurrentSuccessfulChallengeCanBeConsumedOnce() {
        val canceled = view.beginChallenge()
        assertFalse(view.completeChallenge(canceled, false))
        assertFalse(view.completeChallenge(canceled, true))
        val oldDocument = view.beginChallenge()
        view.invalidateChallenge()
        assertFalse(view.completeChallenge(oldDocument, true))
        val current = view.beginChallenge()
        assertTrue(view.completeChallenge(current, true))
        assertFalse(view.completeChallenge(current, true))
    }

    @Test fun unconfiguredJournalGetsFiveMinutesAndPinPolicyChangesIt() {
        view.setAdmission(true)
        for ((seconds, pin) in listOf(300 to false, 60 to true, 900 to true)) {
            assertTrue(view.setPolicy(pin, seconds))
            assertFalse(view.leave(100))
            assertFalse(view.resume(100 + seconds * 1000L - 1))
            assertFalse(view.leave(200))
            assertTrue(view.resume(200 + seconds * 1000L))
        }
        assertFalse(view.setPolicy(false, 0))
        assertFalse(view.setPolicy(true, -1))
    }

    @Test fun replacementDocumentKeepsTheIntervalButMustConfirmItsOwnPin() {
        view.setPolicy(true, 0)
        view.setAdmission(true)
        view.newDocument()
        assertFalse(view.hasPin)
        assertTrue(view.leave(100))
        view.endView()
        view.setAdmission(true)
        assertFalse(view.leave(200))
    }

    @Test fun freshSystemChallengeCanReturnAfterImmediateExpiry() {
        view.setPolicy(true, 0)
        view.setAdmission(true)
        val prompt = view.beginChallenge()
        assertTrue(view.leave(100))
        view.setAdmission(false)
        assertFalse(view.leave(200))
        assertTrue(view.completeChallenge(prompt, true))
        view.setAdmission(true)
        assertFalse(view.resume(300))
    }

    @Test fun lostScreenLockDropsNoPinAndHoldsPinOnlyUntilOneShotHandoff() {
        // Disabled switch never covers.
        assertFalse(view.isCovered(enabled = false, available = true))
        assertFalse(view.isCovered(enabled = false, available = false))

        // Available screen lock covers until admitted regardless of PIN.
        assertTrue(view.isCovered(enabled = true, available = true))
        view.setAdmission(true)
        assertFalse(view.isCovered(enabled = true, available = true))
        view.setAdmission(false)

        // Screen lock removed on no-PIN or older journal: uncovered immediately (no lockout).
        assertFalse(view.isCovered(enabled = true, available = false))

        // Screen lock removed on open PIN journal: stays covered only while pinHandoffPending.
        view.setPolicy(pin = true, seconds = 60)
        view.pinHandoffPending = true
        assertTrue(view.isCovered(enabled = true, available = false))
        view.pinHandoffPending = false
        assertFalse(view.isCovered(enabled = true, available = false))

        // Replacement document clears any stale pinHandoffPending.
        view.pinHandoffPending = true
        view.newDocument()
        assertFalse(view.pinHandoffPending)
        assertFalse(view.isCovered(enabled = true, available = false))
    }

    @Test fun pausedStateDisablesRecentsProtectionAndSelectsPausedSettingsMode() {
        assertTrue(view.shouldProtectRecents(sheetOpen = true, enabled = true, available = true))
        assertFalse(view.shouldProtectRecents(sheetOpen = true, enabled = true, available = false))
        assertFalse(view.shouldProtectRecents(sheetOpen = true, enabled = false, available = true))
        assertFalse(view.shouldProtectRecents(sheetOpen = false, enabled = true, available = true))

        assertEquals(DashboardSettingsUiMode.TOGGLE, view.settingsUiMode(enabled = true, available = true))
        assertEquals(DashboardSettingsUiMode.TOGGLE, view.settingsUiMode(enabled = false, available = true))
        assertEquals(DashboardSettingsUiMode.PAUSED, view.settingsUiMode(enabled = true, available = false))
        assertEquals(DashboardSettingsUiMode.SETUP, view.settingsUiMode(enabled = false, available = false))

        assertEquals(DisableUnavailableOutcome.NO_OP, view.evaluateDisableWhenUnavailable(enabled = false, liveSecure = false))
        assertEquals(DisableUnavailableOutcome.REFUSED_LOCK_PRESENT, view.evaluateDisableWhenUnavailable(enabled = true, liveSecure = true))
        assertEquals(DisableUnavailableOutcome.DISABLED, view.evaluateDisableWhenUnavailable(enabled = true, liveSecure = false))
    }
}
