// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.identity.JournalVersionRecord
import app.solstone.core.identity.PairingGeneration
import app.solstone.platform.persistence.room.IMPORT_STATE_ATTENTION
import app.solstone.platform.persistence.room.IMPORT_STATE_PENDING
import app.solstone.platform.persistence.room.IMPORT_STATE_READY_TO_REVIEW
import app.solstone.platform.persistence.room.IMPORT_STATE_REVIEW_EXPIRED
import app.solstone.platform.persistence.room.ImportAttentionScope
import app.solstone.platform.persistence.room.ImportListItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ImportBacklogTest {
    private fun active(keyed: Boolean = false) = ActivePairing(
        pairing = PairingGeneration("home-1", "sha256:cert-1"),
        caChainFingerprint = "sha256:ca-1",
        keyed = keyed,
    )

    private fun version(v: String) = JournalVersionRecord("home-1", "sha256:ca-1", v)

    private fun item(
        id: String,
        state: String = IMPORT_STATE_PENDING,
        scope: ImportAttentionScope = ImportAttentionScope.NONE,
        reasonCode: String? = null,
        hasCaption: Boolean = false,
        hasSavedProgress: Boolean = false,
        inFlight: Boolean = false,
    ) = ImportListItem(
        id = id,
        displayName = "$id.bin",
        state = state,
        error = null,
        reasonCode = reasonCode,
        kind = null,
        scope = scope,
        inFlight = inFlight,
        hasSavedProgress = hasSavedProgress,
        hasCaption = hasCaption,
    )

    @Test
    fun tooOldJournalHoldsAllMovingItemsWhileKeepingTotalWaitingCount() {
        val result = classifyImportBacklog(
            active = active(),
            versionRecord = version("2.0.10"),
            items = listOf(item("a"), item("b")),
            paired = true,
            pairingIncomplete = false,
            pairingRevoked = false,
            awaitingConfirmation = false,
            refusedInStore = false,
        )

        assertEquals(0, result.deliverableWaitingCount)
        assertEquals(2, result.movingCount)
        assertEquals(2, result.totalWaitingCount)
        assertEquals(2, result.heldForVersionCount)
        assertTrue(result.heldForJournal)
        assertEquals(ImportVersionGate.TOO_OLD, result.effectiveGate)
        assertEquals(ImportWaitingReason.JOURNAL_TOO_OLD, result.waitingReason)
    }

    @Test
    fun captionHeldOn2085DivergesBetweenDeliverableAndTotalAndClearsOn2086() {
        val mixedItems = listOf(
            item("captioned", hasCaption = true, hasSavedProgress = false),
            item("saved-captioned", hasCaption = true, hasSavedProgress = true),
            item("plain", hasCaption = false),
        )

        val on2085Mixed = classifyImportBacklog(
            active = active(),
            versionRecord = version("2.0.85"),
            items = mixedItems,
            paired = true,
            pairingIncomplete = false,
            pairingRevoked = false,
            awaitingConfirmation = false,
            refusedInStore = false,
        )
        assertEquals(2, on2085Mixed.deliverableWaitingCount)
        assertEquals(3, on2085Mixed.totalWaitingCount)
        assertEquals(1, on2085Mixed.heldForVersionCount)
        assertTrue(on2085Mixed.heldForJournal)
        assertEquals(ImportVersionGate.SUPPORTED, on2085Mixed.effectiveGate)
        assertEquals(ImportWaitingReason.WAITING, on2085Mixed.waitingReason)

        val on2085AllCaptioned = classifyImportBacklog(
            active = active(),
            versionRecord = version("2.0.85"),
            items = listOf(item("captioned", hasCaption = true)),
            paired = true,
            pairingIncomplete = false,
            pairingRevoked = false,
            awaitingConfirmation = false,
            refusedInStore = false,
        )
        assertEquals(0, on2085AllCaptioned.deliverableWaitingCount)
        assertEquals(1, on2085AllCaptioned.totalWaitingCount)
        assertEquals(ImportVersionGate.TOO_OLD, on2085AllCaptioned.effectiveGate)
        assertEquals(ImportWaitingReason.JOURNAL_TOO_OLD, on2085AllCaptioned.waitingReason)

        val on2086 = classifyImportBacklog(
            active = active(),
            versionRecord = version("2.0.86"),
            items = mixedItems,
            paired = true,
            pairingIncomplete = false,
            pairingRevoked = false,
            awaitingConfirmation = false,
            refusedInStore = false,
        )
        assertEquals(3, on2086.deliverableWaitingCount)
        assertEquals(3, on2086.totalWaitingCount)
        assertEquals(0, on2086.heldForVersionCount)
        assertFalse(on2086.heldForJournal)
        assertEquals(ImportVersionGate.SUPPORTED, on2086.effectiveGate)
    }

    @Test
    fun attachedNoteUpdateMapsReasonAndCountsWithoutCountingAsOwnerAttention() {
        val attachedNote = item(
            id = "note",
            state = IMPORT_STATE_ATTENTION,
            scope = ImportAttentionScope.HERE,
            reasonCode = "attached_note_update",
        )

        val alone = classifyImportBacklog(
            active = active(),
            versionRecord = version("2.1.0"),
            items = listOf(attachedNote),
            paired = true,
            pairingIncomplete = false,
            pairingRevoked = false,
            awaitingConfirmation = false,
            refusedInStore = false,
        )
        assertEquals(0, alone.deliverableWaitingCount)
        assertEquals(0, alone.movingCount)
        assertEquals(1, alone.attachedNoteUpdateCount)
        assertEquals(1, alone.totalWaitingCount)
        assertEquals(0, alone.attentionCount)
        assertTrue(alone.heldForJournal)
        assertEquals(ImportWaitingReason.JOURNAL_TOO_OLD, alone.waitingReason)

        val withDeliverable = classifyImportBacklog(
            active = active(),
            versionRecord = version("2.1.0"),
            items = listOf(attachedNote, item("pending-1")),
            paired = true,
            pairingIncomplete = false,
            pairingRevoked = false,
            awaitingConfirmation = false,
            refusedInStore = false,
        )
        assertEquals(1, withDeliverable.deliverableWaitingCount)
        assertEquals(2, withDeliverable.totalWaitingCount)
        assertEquals(0, withDeliverable.attentionCount)
        assertTrue(withDeliverable.heldForJournal)
        assertEquals(ImportWaitingReason.WAITING, withDeliverable.waitingReason)
    }

    @Test
    fun countsElsewhereHereLocalExpiredAndReadyToReviewIndependently() {
        val result = classifyImportBacklog(
            active = active(),
            versionRecord = version("2.1.0"),
            items = listOf(
                item("elsewhere", state = IMPORT_STATE_ATTENTION, scope = ImportAttentionScope.ELSEWHERE, reasonCode = "other"),
                item("here", state = IMPORT_STATE_ATTENTION, scope = ImportAttentionScope.HERE, reasonCode = "bad_file"),
                item("local", state = IMPORT_STATE_ATTENTION, scope = ImportAttentionScope.LOCAL),
                item("expired", state = IMPORT_STATE_REVIEW_EXPIRED),
                item("review", state = IMPORT_STATE_READY_TO_REVIEW),
            ),
            paired = true,
            pairingIncomplete = false,
            pairingRevoked = false,
            awaitingConfirmation = false,
            refusedInStore = false,
        )

        assertEquals(1, result.deliverableWaitingCount)
        assertEquals(1, result.movingCount)
        assertEquals(1, result.totalWaitingCount)
        assertEquals(3, result.attentionCount)
        assertEquals(1, result.reviewCount)
        assertFalse(result.heldForJournal)
    }

    @Test
    fun revokedLegacySetsRefusedWhileKeyedMasksStaleLegacyFlags() {
        val revokedLegacy = classifyImportBacklog(
            active = null,
            versionRecord = null,
            items = listOf(item("a")),
            paired = true,
            pairingIncomplete = false,
            pairingRevoked = true,
            awaitingConfirmation = false,
            refusedInStore = false,
        )
        assertTrue(revokedLegacy.refused)
        assertEquals(ImportWaitingReason.PAIRING_REFUSED, revokedLegacy.waitingReason)

        val keyedWithStaleLegacy = classifyImportBacklog(
            active = active(keyed = true),
            versionRecord = version("2.1.0"),
            items = listOf(item("a")),
            paired = true,
            pairingIncomplete = true,
            pairingRevoked = true,
            awaitingConfirmation = true,
            refusedInStore = true,
        )
        assertFalse(keyedWithStaleLegacy.refused)
        assertFalse(keyedWithStaleLegacy.pairingIncomplete)
        assertFalse(keyedWithStaleLegacy.awaitingConfirmation)
        assertEquals(ImportWaitingReason.WAITING, keyedWithStaleLegacy.waitingReason)
    }
}
