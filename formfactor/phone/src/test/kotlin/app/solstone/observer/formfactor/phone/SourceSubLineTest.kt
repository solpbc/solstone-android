// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.formfactor.phone

import app.solstone.core.i18n.phoneText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SourceSubLineTest {
    @Test
    fun calendarSourceSubLineSurfacesReadFailureOnlyWhenEnabled() {
        assertNull(calendarSourceSubLine(PhoneCalendarPaneState(enabled = false, readFailed = false)))
        assertNull(calendarSourceSubLine(PhoneCalendarPaneState(enabled = false, readFailed = true)))
        assertNull(calendarSourceSubLine(PhoneCalendarPaneState(enabled = true, readFailed = false)))
        assertEquals(
            phoneText("android.calendar.last.check.couldn.t.finish"),
            calendarSourceSubLine(PhoneCalendarPaneState(enabled = true, readFailed = true)),
        )
    }

    @Test
    fun obsidianSourceSubLineSuppressesDisabledFaultsAndPreservesPersistedReadFailure() {
        assertNull(obsidianSourceSubLine(PhoneObsidianState(enabled = false, fault = "access_lost")))
        assertNull(obsidianSourceSubLine(PhoneObsidianState(enabled = false, fault = "not_vault")))
        assertNull(obsidianSourceSubLine(PhoneObsidianState(enabled = false, persistedReadFailure = true)))
        assertNull(obsidianSourceSubLine(PhoneObsidianState(enabled = true, fault = "turn_off_first", persistedReadFailure = false)))
        assertNull(obsidianSourceSubLine(PhoneObsidianState(enabled = true, turnOffFirst = true, persistedReadFailure = false)))

        assertEquals(
            obsidianFaultCopy("access_lost"),
            obsidianSourceSubLine(PhoneObsidianState(enabled = true, fault = "access_lost", turnOffFirst = true)),
        )
        assertEquals(
            obsidianFaultCopy("read_failed"),
            obsidianSourceSubLine(PhoneObsidianState(enabled = true, fault = "turn_off_first", persistedReadFailure = true)),
        )
        assertEquals(
            obsidianFaultCopy("read_failed"),
            obsidianSourceSubLine(PhoneObsidianState(enabled = true, turnOffFirst = true, persistedReadFailure = true)),
        )
    }
}
