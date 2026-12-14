// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.obsidian

import app.solstone.core.obsidian.ObsidianLedger
import app.solstone.core.obsidian.PreparedObsidianBatch
import app.solstone.platform.foldersync.IncompleteFolderListing
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ObsidianFaultPolicyTest {
    private class MemoryObsidianLedger : ObsidianLedger {
        private val records = linkedMapOf<Triple<String, String, String>, String>()
        override fun <T> transaction(action: () -> T): T = action()
        override fun get(root: String, bucket: String, key: String): String? = records[Triple(root, bucket, key)]
        override fun put(root: String, bucket: String, key: String, value: String) {
            records[Triple(root, bucket, key)] = value
        }
        override fun remove(root: String, bucket: String, key: String) {
            records.remove(Triple(root, bucket, key))
        }
        override fun keys(root: String, bucket: String): List<String> =
            records.keys.filter { it.first == root && it.second == bucket }.map { it.third }.sorted()
        override fun roots(): List<String> = records.keys.map { it.first }.distinct().sorted()
        override fun prepare(batch: PreparedObsidianBatch, bytes: ByteArray) = Unit
        override fun batches(): List<PreparedObsidianBatch> = emptyList()
        override fun batchBytes(root: String, name: String): ByteArray? = null
        override fun markSpooled(root: String, name: String) = Unit
        override fun retireBatch(root: String, name: String) = Unit
    }

    @Test
    fun backgroundIoAndIncompleteListingRequireTwoPersistedStrikesAndHydrateAfterRestart() {
        val ledger = MemoryObsidianLedger()
        val global = SqliteObsidianLedger.GLOBAL_ROOT

        // Strike 1 background IOException stays calm and persists streak=1.
        val afterFirstIo = recordObsidianFailure(ledger, global, IOException("transient"), interactive = false, currentFault = null)
        assertNull(afterFirstIo)
        assertEquals("1", ledger.get(global, "settings", OBSIDIAN_READ_FAILURE_STREAK_KEY))
        assertNull(resolveObsidianEffectiveFault(ledger, global, inMemoryFault = null, enabled = true))

        // Strike 2 background IncompleteFolderListing across fresh process escalates and hydrates.
        val afterSecond = recordObsidianFailure(
            ledger,
            global,
            IncompleteFolderListing(),
            interactive = false,
            currentFault = null,
        )
        assertEquals("incomplete_listing", afterSecond)
        // Fresh process with null in-memory fault hydrates persisted read_failed immediately while enabled.
        assertEquals("read_failed", resolveObsidianEffectiveFault(ledger, global, inMemoryFault = null, enabled = true))
        // When OFF, persisted streak does not surface a fault.
        assertNull(resolveObsidianEffectiveFault(ledger, global, inMemoryFault = null, enabled = false))

        // Clearing streak restores clean state.
        clearObsidianReadFailureStreak(ledger, global)
        assertNull(resolveObsidianEffectiveFault(ledger, global, inMemoryFault = null, enabled = true))

        // Strike 1 background IncompleteFolderListing alone stays calm.
        val firstIncomplete = recordObsidianFailure(
            ledger,
            global,
            IncompleteFolderListing(),
            interactive = false,
            currentFault = null,
        )
        assertNull(firstIncomplete)

        // Interactive owner retry fails fast on strike 1.
        clearObsidianReadFailureStreak(ledger, global)
        val interactiveIo = recordObsidianFailure(ledger, global, IOException("disk"), interactive = true, currentFault = null)
        assertEquals("read_failed", interactiveIo)
    }

    @Test
    fun securityAndVaultAccessFailImmediatelyAndSetupFaultsStayOutOfAttention() {
        val ledger = MemoryObsidianLedger()
        val global = SqliteObsidianLedger.GLOBAL_ROOT

        assertEquals(
            "access_lost",
            recordObsidianFailure(ledger, global, SecurityException("revoked"), interactive = false, currentFault = null),
        )
        assertEquals(
            "turn_off_first",
            recordObsidianFailure(ledger, global, VaultAccessException("turn_off_first"), interactive = false, currentFault = null),
        )

        for (nonAttention in listOf("not_vault", "device_storage", "invalid_name", "turn_off_first", null)) {
            assertFalse(isObsidianAttentionFault(nonAttention, enabled = false), "expected non-attention while disabled for $nonAttention")
        }
        assertFalse(isObsidianAttentionFault("turn_off_first", enabled = true))
        assertTrue(isObsidianAttentionFault("not_vault", enabled = true))
        for (attention in listOf("access_lost", "read_failed", "wish_not_saved")) {
            assertTrue(isObsidianAttentionFault(attention, enabled = true), "expected attention for $attention")
        }
    }
}
