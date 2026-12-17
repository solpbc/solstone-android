// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import android.content.Context
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.platform.persistence.room.FailedSegmentRetirementResult
import app.solstone.platform.persistence.room.FailedSegmentRetirer

data class SegmentDestination(val instanceId: String?, val canRemove: Boolean)

/** Follow SyncWorker's destination without opening a connection. A cold keyed journal
 * has no admission yet, which does not prove that the phone is unpaired. */
fun segmentDestination(snapshot: PairingGraphSnapshot, keyed: KeyedJournal.Result?): SegmentDestination =
    when {
        snapshot is PairingGraphSnapshot.Committed -> SegmentDestination(snapshot.home.instanceId, true)
        snapshot !is PairingGraphSnapshot.Absent -> SegmentDestination(null, false)
        keyed is KeyedJournal.Admission && keyed.isAlive() -> SegmentDestination(keyed.pairing.instanceId, true)
        else -> SegmentDestination(null, keyed == null)
    }

fun SyncStores.segmentDestination(context: Context): SegmentDestination {
    val snapshot = publisher.currentSnapshot()
    val keyed = if (snapshot is PairingGraphSnapshot.Absent &&
        (context.applicationContext as? KeyedSyncHost)?.keyedSyncEnabled == true
    ) keyedJournal().observed.value else null
    return segmentDestination(snapshot, keyed)
}

/** An old confirmation can outlive both a pairing change and another upload attempt.
 * Exclude both while rechecking the refusal and claiming the row for removal. */
fun SyncStores.retireFailedSegment(
    segmentId: String,
    retirer: FailedSegmentRetirer,
    destination: () -> SegmentDestination,
): FailedSegmentRetirementResult {
    if (!SyncDrainGate.tryAcquire()) return FailedSegmentRetirementResult.InFlight
    try {
        return publisher.withMutationBoundary {
            val current = destination()
            if (current.canRemove) retirer.retire(segmentId, current.instanceId)
            else FailedSegmentRetirementResult.InFlight
        }
    } finally {
        SyncDrainGate.release()
    }
}
