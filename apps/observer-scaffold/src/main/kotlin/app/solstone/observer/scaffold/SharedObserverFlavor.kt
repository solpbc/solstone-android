// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.scaffold

import app.solstone.core.identity.JournalConfirmationStore
import app.solstone.core.identity.SubscriptionHandle
import app.solstone.observer.harness.BacklogStatusReader
import app.solstone.observer.harness.HarnessController
import app.solstone.observer.harness.OpportunisticSync

data class SharedObserverFlavor(
    val controller: HarnessController,
    val backlogStatus: BacklogStatusReader,
    val heartbeatControl: HeartbeatControl? = null,
    val syncControl: SyncControl? = null,
    val opportunisticSync: OpportunisticSync? = null,
    /** The owner's answer to the mark question; null where nothing asks it. */
    val journalConfirmation: JournalConfirmationStore? = null,
    /** Active owner-confirmed journal id across legacy and keyed pairings. */
    val committedJournalId: (() -> String?)? = null,
    /** Observes pairing and confirmation changes across legacy and keyed pairings. */
    val observePairingChanges: ((() -> Unit) -> SubscriptionHandle)? = null,
    private val onClose: () -> Unit = {},
) {
    fun close() = onClose()
}

interface HeartbeatControl {
    fun setFresh(fresh: Boolean)
}

interface SyncControl {
    val enqueuePeriodicCalls: Int
    val enqueueNowCalls: Int
}
