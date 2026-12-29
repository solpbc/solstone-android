// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.identity.JournalVersionRecord
import app.solstone.platform.persistence.room.IMPORT_STATE_ATTENTION
import app.solstone.platform.persistence.room.IMPORT_STATE_PENDING
import app.solstone.platform.persistence.room.IMPORT_STATE_READY_TO_REVIEW
import app.solstone.platform.persistence.room.IMPORT_STATE_REVIEW_EXPIRED
import app.solstone.platform.persistence.room.ImportAttentionScope
import app.solstone.platform.persistence.room.ImportListItem

private const val ATTACHED_NOTE_UPDATE_REASON = "attached_note_update"

/**
 * Shared classification of waiting, held, review, and attention imports for both the backlog
 * status summary and the import pane so the two surfaces cannot drift.
 */
data class ImportBacklogBreakdown(
    /** Moving items deliverable at the current journal version (excludes `TOO_OLD`, caption-held, and `attached_note_update`). */
    val deliverableWaitingCount: Int,
    /** Items in `PENDING` or `ELSEWHERE` state. */
    val movingCount: Int,
    /** Moving items held because the journal is too old for imports or captions. */
    val heldForVersionCount: Int,
    /** Items held with `attached_note_update` waiting for a journal upgrade. */
    val attachedNoteUpdateCount: Int,
    /** Items requiring owner attention (`HERE`/`LOCAL` attention excluding `attached_note_update`, plus `REVIEW_EXPIRED`). */
    val attentionCount: Int,
    /** Items staged on the journal waiting for owner preview and confirmation. */
    val reviewCount: Int,
    val effectiveGate: ImportVersionGate,
    val pairingIncomplete: Boolean,
    val awaitingConfirmation: Boolean,
    val refused: Boolean,
    val sending: Boolean,
    val waitingReason: ImportWaitingReason,
) {
    /** Total waiting count shown in the import pane (`movingCount + attachedNoteUpdateCount`). */
    val totalWaitingCount: Int get() = movingCount + attachedNoteUpdateCount

    /** Whether any item is held waiting for a journal update. */
    val heldForJournal: Boolean get() = heldForVersionCount > 0 || attachedNoteUpdateCount > 0
}

fun classifyImportBacklog(
    active: ActivePairing?,
    versionRecord: JournalVersionRecord?,
    items: List<ImportListItem>,
    paired: Boolean,
    pairingIncomplete: Boolean,
    pairingRevoked: Boolean,
    awaitingConfirmation: Boolean,
    refusedInStore: Boolean,
): ImportBacklogBreakdown {
    val gate = if (active == null) {
        ImportVersionGate.UNKNOWN
    } else {
        importVersionGate(versionRecord, active.pairing.instanceId, active.caChainFingerprint)
    }
    val journalVersion = versionRecord?.version.orEmpty()
    // An item another journal refused is going again here, so it counts as waiting and can
    // still shrink; only attention this journal gave, or a missing copy, needs the owner. A
    // journal too old to take imports holds every waiting one until the owner updates it.
    val movingItems = items.filter {
        it.state == IMPORT_STATE_PENDING || it.scope == ImportAttentionScope.ELSEWHERE
    }
    val captionHeldCount = if (gate == ImportVersionGate.SUPPORTED && !journalSupportsImportCaptions(journalVersion)) {
        movingItems.count { it.hasCaption && !it.hasSavedProgress }
    } else {
        0
    }
    val effectiveGate = effectiveImportGate(gate, journalVersion, movingItems.size, captionHeldCount)
    val heldForVersionCount = if (gate == ImportVersionGate.TOO_OLD) movingItems.size else captionHeldCount
    val reviewCount = items.count { it.state == IMPORT_STATE_READY_TO_REVIEW }
    val attachedNoteUpdateCount = items.count {
        it.state == IMPORT_STATE_ATTENTION &&
            it.scope != ImportAttentionScope.ELSEWHERE &&
            it.reasonCode == ATTACHED_NOTE_UPDATE_REASON
    }
    val attentionCount = items.count {
        (it.state == IMPORT_STATE_ATTENTION &&
            it.scope != ImportAttentionScope.ELSEWHERE &&
            it.reasonCode != ATTACHED_NOTE_UPDATE_REASON) ||
            it.state == IMPORT_STATE_REVIEW_EXPIRED
    }
    val effectivePairingIncomplete = active?.keyed != true && pairingIncomplete
    val effectiveAwaitingConfirmation = active?.keyed != true && awaitingConfirmation
    // A revoked pairing is a refusal too: only pairing again sends waiting imports.
    val refused = active?.keyed != true && (pairingRevoked || (active != null && refusedInStore))
    val sending = items.any { it.inFlight }
    val baseReason = importWaitingReason(
        paired = paired,
        pairingIncomplete = effectivePairingIncomplete,
        awaitingConfirmation = effectiveAwaitingConfirmation,
        refused = refused,
        gate = effectiveGate,
        sending = sending,
    )
    val waitingReason = if (
        attachedNoteUpdateCount > 0 &&
        movingItems.isEmpty() &&
        baseReason == ImportWaitingReason.WAITING
    ) {
        ImportWaitingReason.JOURNAL_TOO_OLD
    } else {
        baseReason
    }
    return ImportBacklogBreakdown(
        deliverableWaitingCount = movingItems.size - heldForVersionCount,
        movingCount = movingItems.size,
        heldForVersionCount = heldForVersionCount,
        attachedNoteUpdateCount = attachedNoteUpdateCount,
        attentionCount = attentionCount,
        reviewCount = reviewCount,
        effectiveGate = effectiveGate,
        pairingIncomplete = effectivePairingIncomplete,
        awaitingConfirmation = effectiveAwaitingConfirmation,
        refused = refused,
        sending = sending,
        waitingReason = waitingReason,
    )
}
