// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.pl.browser.JournalBrowserOriginKeeper
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.platform.identity.file.KeyedSetup
import app.solstone.platform.work.KeyedJournal
import app.solstone.platform.work.SyncStores
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

internal data class KeyedViewer(
    val pairing: PairingGeneration,
    val sessionEpoch: Long,
)

internal data class KeyedBrowserSnapshot(
    val admittedInfo: KeyedSetup.StoredPairing?,
    val removed: Boolean,
    val emptyOrUnavailable: Boolean,
    val sessionEpoch: Long,
    val cleared: Long,
    val liveViewer: KeyedViewer?,
)

internal interface KeyedJournalBrowserHost {
    @Composable
    fun collectSnapshot(): KeyedBrowserSnapshot

    val originKeeper: JournalBrowserOriginKeeper?

    fun confirmedPairing(): KeyedSetup.StoredPairing?

    fun peekConfirmedPairing(): KeyedSetup.StoredPairing?

    fun vacant(): Boolean

    fun currentAdmittedViewer(): KeyedViewer?

    /** Includes the current viewer, then changes to either the connection or the session. */
    val viewerChanges: Flow<KeyedViewer?>

    fun pairingStillCurrent(expected: PairingGeneration, startEpoch: Long): Boolean

    fun browserUpstream(expected: PairingGeneration, startEpoch: Long): JournalBrowserUpstream

    fun reconnectIfConfirmed()
}

internal class LiveKeyedJournalBrowserHost(
    private val journal: KeyedJournal,
    private val approval: PhoneApproval,
    private val stores: SyncStores,
) : KeyedJournalBrowserHost {
    @Composable
    override fun collectSnapshot(): KeyedBrowserSnapshot {
        val live = journal.observed.collectAsState().value
        val sessionEpoch = journal.sessionEpoch.collectAsState().value
        val cleared = journal.cleared.collectAsState().value
        val admitted = live as? KeyedJournal.Admission
        val liveViewer = journal.currentBrowserViewer()?.let { KeyedViewer(it.first, it.second) }
        return KeyedBrowserSnapshot(
            admittedInfo = admitted?.let {
                KeyedSetup.StoredPairing(it.pairing, it.caFingerprint, it.isRelay, it.relayOrigin)
            },
            removed = live is KeyedJournal.Removed,
            emptyOrUnavailable = live === KeyedJournal.Empty || live === KeyedJournal.Unavailable,
            sessionEpoch = sessionEpoch,
            cleared = cleared,
            liveViewer = liveViewer,
        )
    }

    override val originKeeper: JournalBrowserOriginKeeper?
        get() = stores.journalBrowserOrigins

    override fun confirmedPairing(): KeyedSetup.StoredPairing? = journal.confirmedPairing()

    override fun peekConfirmedPairing(): KeyedSetup.StoredPairing? = journal.peekConfirmedPairing()

    override fun vacant(): Boolean = journal.vacant()

    override fun currentAdmittedViewer(): KeyedViewer? =
        journal.currentBrowserViewer()?.let { KeyedViewer(it.first, it.second) }

    override val viewerChanges: Flow<KeyedViewer?>
        get() = combine(journal.observed, journal.sessionEpoch) { _, _ -> currentAdmittedViewer() }

    override fun pairingStillCurrent(expected: PairingGeneration, startEpoch: Long): Boolean =
        journal.pairingStillCurrent(expected, startEpoch)

    override fun browserUpstream(expected: PairingGeneration, startEpoch: Long): JournalBrowserUpstream =
        journal.browserUpstream(expected, startEpoch)

    override fun reconnectIfConfirmed() {
        approval.reconnectIfConfirmed(stores)
    }
}
