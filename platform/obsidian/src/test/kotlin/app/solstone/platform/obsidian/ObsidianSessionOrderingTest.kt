// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.platform.obsidian

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ObsidianSessionOrderingTest {
    @Test
    fun runObsidianCheckStepOrdersStageScanAndDeliveryGatedClose() {
        val events = mutableListOf<String>()
        runObsidianCheckStep(
            stageExisting = { events += "stageExisting" },
            scan = { events += "scan" },
            allowsDelivery = { events += "allowsDelivery"; true },
            closeDue = { events += "closeDue" },
            stageAfter = { events += "stageAfter" },
        )
        assertEquals(listOf("stageExisting", "scan", "allowsDelivery", "closeDue", "stageAfter"), events)
    }

    @Test
    fun runObsidianCheckStepSkipsCloseWhenDeliveryIsNotAllowedAfterScan() {
        val events = mutableListOf<String>()
        var allowed = true
        runObsidianCheckStep(
            stageExisting = { events += "stageExisting" },
            scan = {
                events += "scan"
                allowed = false
            },
            allowsDelivery = {
                events += "allowsDelivery"
                allowed
            },
            closeDue = { events += "closeDue" },
            stageAfter = { events += "stageAfter" },
        )
        assertEquals(listOf("stageExisting", "scan", "allowsDelivery"), events)
    }

    @Test
    fun runObsidianCheckStepDoesNotCloseWhenScanThrows() {
        val events = mutableListOf<String>()
        assertFailsWith<IOException> {
            runObsidianCheckStep(
                stageExisting = { events += "stageExisting" },
                scan = {
                    events += "scan"
                    throw IOException("walk failed")
                },
                allowsDelivery = {
                    events += "allowsDelivery"
                    true
                },
                closeDue = { events += "closeDue" },
                stageAfter = { events += "stageAfter" },
            )
        }
        assertEquals(listOf("stageExisting", "scan"), events)
    }

    @Test
    fun shouldTriggerObsidianCheckOnPauseChangeFiresOnlyOnFalseToTrueTransition() {
        assertFalse(shouldTriggerObsidianCheckOnPauseChange(wasAllowed = false, nowAllowed = false))
        assertTrue(shouldTriggerObsidianCheckOnPauseChange(wasAllowed = false, nowAllowed = true))
        assertFalse(shouldTriggerObsidianCheckOnPauseChange(wasAllowed = true, nowAllowed = false))
        assertFalse(shouldTriggerObsidianCheckOnPauseChange(wasAllowed = true, nowAllowed = true))
    }
}
