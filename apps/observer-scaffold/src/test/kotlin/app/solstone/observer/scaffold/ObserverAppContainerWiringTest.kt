// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.scaffold

import app.solstone.core.identity.JournalConfirmation
import app.solstone.core.identity.JournalConfirmationStore
import app.solstone.core.identity.StoreInspectResult
import app.solstone.core.identity.SubscriptionHandle
import app.solstone.core.spool.GapNoticeStore
import java.nio.file.Files
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ObserverAppContainerWiringTest {
    @Test
    fun journalCacheMaintenancePassRunsFinisherEvenWhenReconcileThrows() {
        var finishCalls = 0
        val errors = mutableListOf<String>()

        runJournalCacheMaintenancePass(
            reconcile = { throw IllegalStateException("database or disk is full") },
            finish = { finishCalls += 1 },
            onReconcileError = { errors += it.message.orEmpty() },
        )

        assertEquals(1, finishCalls)
        assertEquals(listOf("database or disk is full"), errors)
    }

    @Test
    fun attachPairingGapListenersStampsGapStoreOnLegacyAndKeyedChangesAndCancelsBothOnClose() {
        val gapDir = Files.createTempDirectory("gap-pairing-wiring")
        try {
            val gaps = GapNoticeStore(
                directory = gapDir,
                clock = { 10_000L },
                zone = { ZoneId.of("UTC") },
                listener = { _, _, _, _ -> },
            )
            assertTrue(gaps.recordLoss("audio", "seal failed", "seg-1.m4a", 1_000L))
            val confirmListeners = mutableListOf<() -> Unit>()
            var keyedObserver: (() -> Unit)? = null
            var keyedCancelled = false
            var activeJournalId: String? = null

            val confirmStore = object : JournalConfirmationStore {
                override fun inspect(): StoreInspectResult<JournalConfirmation> = StoreInspectResult.Missing
                override fun confirm(fingerprint: String) = Unit
                override fun settle() = Unit
                override fun addListener(listener: () -> Unit): () -> Unit {
                    confirmListeners += listener
                    return { confirmListeners -= listener }
                }
            }

            var applied = 0
            val cancelAll = attachPairingGapListeners(
                confirmation = confirmStore,
                observePairingChanges = { onChange ->
                    keyedObserver = onChange
                    SubscriptionHandle { keyedCancelled = true }
                },
                onChanged = {
                    applied += 1
                    gaps.journalId(activeJournalId)
                },
            )

            // Synchronous legacy confirmation stamps the first journal without marking prior gaps seen.
            assertEquals(1, confirmListeners.size)
            activeJournalId = "legacy-journal-1"
            confirmListeners.toList().forEach { it() }
            assertEquals(1, applied)
            assertEquals(false, gaps.snapshot(ZoneId.of("UTC"))!!.rows.single().seen)

            // Live keyed pairing switch stamps the new journal and marks prior-journal gaps seen.
            activeJournalId = "keyed-journal-2"
            keyedObserver!!.invoke()
            assertEquals(2, applied)
            assertEquals(true, gaps.snapshot(ZoneId.of("UTC"))!!.rows.single().seen)

            // Closing cancels both handles so no further callbacks fire.
            cancelAll()
            assertTrue(confirmListeners.isEmpty())
            assertTrue(keyedCancelled)
        } finally {
            gapDir.toFile().deleteRecursively()
        }
    }
}
