// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.i18n.phoneText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class GlowConflictsCopyTest {
    @Test
    fun discardFailureUsesTheDiskResultEvenWhenTheListEmpties() {
        val failure = java.nio.file.FileSystemException("/private/glow", null, "disk full")
        assertEquals("FileSystemException: disk full", glowDiscardFailure(listOf(failure, failure)))
        assertEquals(null, glowDiscardFailure(emptyList()))
    }

    @Test
    fun glowConflictActionsUseDedicatedDeleteCopyDistinctFromImportRemove() {
        assertEquals("android.glow.delete", GLOW_DELETE_ACTION_KEY)
        assertEquals(phoneText("android.glow.delete"), glowDeleteActionText())
        assertNotEquals(glowDeleteActionText(), phoneText("android.import.remove"))
        assertEquals(phoneText("android.glow.remove.title"), glowDeleteConfirmTitle(1))
        assertEquals(phoneText("android.glow.remove.title.count", "count" to 3), glowDeleteConfirmTitle(3))
        assertEquals(phoneText("android.glow.remove.body"), glowDeleteConfirmBody(1))
        assertEquals(phoneText("android.glow.remove.body.many"), glowDeleteConfirmBody(3))
        assertTrue(glowDeleteConfirmTitle(1).isNotBlank())
        assertTrue(glowDeleteConfirmBody(1).isNotBlank())
    }
}
