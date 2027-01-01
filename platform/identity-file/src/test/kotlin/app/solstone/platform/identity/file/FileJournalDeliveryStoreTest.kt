// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.identity.file

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileJournalDeliveryStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun keepsOnlyTheLastJournalAcrossARestart() {
        val file = File(temp.root, "pl/journal_delivery.json")
        val store = FileJournalDeliveryStore(file)
        assertNull(store.last())
        assertTrue(store.record("journal-a", 1_000L))
        assertEquals(JournalDelivery("journal-a", 1_000L), FileJournalDeliveryStore(file).last())
        assertTrue(store.record("journal-b", 2_000L))
        assertTrue(store.record("journal-b", 3_000L))
        assertEquals(JournalDelivery("journal-b", 3_000L), FileJournalDeliveryStore(file).last())
        assertFalse(store.record(" ", 4_000L))
        assertEquals("journal-b", store.last()?.instanceId)
    }

    @Test
    fun aDamagedRecordSaysNothingAndIsReplaced() {
        val file = File(temp.root, "journal_delivery.json")
        for (damaged in listOf("", "{", "[]", "{}", """{"instance_id":"journal-a"}""", """{"instance_id":"","at":1}""", """{"instance_id":3,"at":1}""")) {
            file.writeText(damaged)
            assertNull(FileJournalDeliveryStore(file).last(), damaged)
        }
        assertTrue(FileJournalDeliveryStore(file).record("journal-a", 1L))
        assertEquals(JournalDelivery("journal-a", 1L), FileJournalDeliveryStore(file).last())
    }

    @Test
    fun aFailedWriteNeitherThrowsNorLeavesAnotherJournalNamed() {
        val blocked = File(temp.newFile("not-a-directory"), "journal_delivery.json")
        assertFalse(FileJournalDeliveryStore(blocked).record("journal-a", 1L))
        assertNull(FileJournalDeliveryStore(blocked).last())

        val dir = temp.newFolder("full")
        val file = File(dir, "journal_delivery.json")
        // The write fails the way a full disk makes it fail, and the old record is there when it does.
        var full = false
        val store = FileJournalDeliveryStore(file) { target, bytes ->
            if (full) throw java.io.IOException("no space left") else target.writeBytes(bytes)
        }
        assertTrue(store.record("journal-a", 1L))
        full = true
        assertFalse(store.record("journal-a", 2L))
        assertEquals(JournalDelivery("journal-a", 1L), store.last())
        assertFalse(store.record("journal-b", 3L))
        assertNull(store.last())
    }
}
