// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.core.watch.courier.WatchCourierProtocol
import app.solstone.core.watch.courier.WatchCourierStrings
import app.solstone.core.pl.UnknownJournalSighting
import app.solstone.observer.harness.HarnessBacklogStatus
import app.solstone.observer.harness.HarnessPlStatus
import app.solstone.observer.harness.PresentedConnection
import app.solstone.observer.harness.SourceStatus
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.WishStoreState
import app.solstone.observer.harness.journalRefusesThisDevice

data class PhoneStatusSnapshot(
    val status: PhoneStatusModel,
    val waiting: List<SourceStatus>,
)

/**
 * Whether this backlog status represents a live legacy journal connection.
 *
 * A journal that answers is heard, a 503 included. One that refuses this phone (401, 403, a stop)
 * has not accepted it, so it is never connected.
 */
fun HarnessBacklogStatus.isStatusOnline(): Boolean {
    val paired = plStatus != HarnessPlStatus.NotPaired
    val refused = plStatus.journalRefusesThisDevice()
    return paired && !refused && connection == PresentedConnection.CONNECTED
}

fun phoneStatusSnapshotOf(
    backlog: HarnessBacklogStatus,
    registered: List<SourceStatus>,
    awaitingMarkConfirmation: Boolean,
    recoveryCompleted: Boolean,
    audioAwaitingCustody: Boolean,
    gaps: PhoneGapStatus = PhoneGapStatus(),
    unknownJournals: List<UnknownJournalSighting> = emptyList(),
    unreadableSwitches: WishStoreState.Unreadable? = null,
): PhoneStatusSnapshot {
    val paired = backlog.plStatus != HarnessPlStatus.NotPaired
    val refused = backlog.plStatus.journalRefusesThisDevice()
    val online = backlog.isStatusOnline()
    val registeredById = registered.associateBy { it.sourceId }
    val pendingIds = backlog.pendingSourceIds.map {
        if (it == WatchCourierProtocol.SOURCE_ID_WATCH_AUDIO) WatchCourierStrings.WATCH else it
    }.toSet()
    val waiting = buildList {
        registered.forEach { status ->
            if (status.sourceId in pendingIds) add(status)
        }
        (pendingIds - registeredById.keys).sorted().forEach { sourceId ->
            add(SourceStatus(sourceId, SourceWish.Off, SourceState.OFF, ReasonCode.NONE))
        }
    }
    return PhoneStatusSnapshot(
        status = PhoneStatusModel(
            paired = paired,
            online = online,
            connecting = paired && !refused && backlog.connection == PresentedConnection.CONNECTING,
            refused = refused,
            pendingCount = backlog.pendingCount,
            pendingCountKnown = backlog.pendingCountKnown,
            hasContentPending = backlog.pendingSourceIds.isNotEmpty(),
            awaitingMarkConfirmation = awaitingMarkConfirmation,
            recoveryCompleted = recoveryCompleted,
            audioAwaitingCustody = audioAwaitingCustody,
            unknownPresent = gaps.unknownPresent,
            gapTechnicalDetails = gaps.technicalDetails,
            journalVersion = backlog.journalVersion,
            calendarHeldForJournal = backlog.calendarHeldForJournal,
            glowsHeldForJournal = backlog.glowsHeldForJournal,
            importsHeldForJournal = backlog.imports?.heldForJournal == true,
            unknownJournals = unknownJournals,
            importReviewCount = backlog.imports?.reviewCount ?: 0,
            importsNeedAttention = (backlog.imports?.attentionCount ?: 0) > 0,
            activelyTransferring = backlog.activelyTransferring,
            syncingLingers = backlog.syncingLingers,
            networkPresent = backlog.networkPresent,
            journalAnswered = (backlog.plStatus as? HarnessPlStatus.PairedButUnreachable)?.journalAnswered == true,
            unreadableSwitches = unreadableSwitches,
            journalTookIn = backlog.journalTookIn,
            hasRefusedFolderPhoto = backlog.hasRefusedFolderPhoto,
            holdsBack = backlog.holdsBack || gaps.recordingKept,
        ),
        waiting = waiting,
    )
}
