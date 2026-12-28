// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.persistence.room

import app.solstone.core.model.QueueState
import app.solstone.core.sources.OBSIDIAN_STREAM
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

sealed interface FailedSegmentRetirementResult {
    data object Retired : FailedSegmentRetirementResult
    data object InFlight : FailedSegmentRetirementResult
    data object ReadOnly : FailedSegmentRetirementResult
    data class UnsafePath(val reason: JournalCachePathRefusal) : FailedSegmentRetirementResult
    data object IoError : FailedSegmentRetirementResult
}

/**
 * Safely retires an unfixable failed segment from `technical details` without ever hard-deleting
 * its Room row (so `SpoolRoomReconciler` cannot resurrect the directory and downstream source
 * sessions can observe `EVICTED` + `SEGMENT_DISCARDED_LOCALLY`).
 *
 * Proves the local spool directory FIRST (`proveSegmentDirectory`) before any disk or database
 * mutation, allowing `MISSING_DIRECTORY` through so `payload missing` rows can retire cleanly
 * while refusing symlinks or malformed path components without touching Room.
 */
class FailedSegmentRetirer(
    private val spoolRoot: Path,
    private val dao: SegmentDao,
    private val directoryRemover: SpoolDirectoryRemover = NioSpoolDirectoryRemover(),
) {
    fun retire(segmentId: String, homeInstanceId: String? = null): FailedSegmentRetirementResult {
        val row = dao.segmentById(segmentId) ?: return FailedSegmentRetirementResult.Retired
        if (row.state == QueueState.EVICTED) return FailedSegmentRetirementResult.Retired
        if (row.state != QueueState.FAILED) return FailedSegmentRetirementResult.InFlight
        if (row.lastError?.startsWith("local copy unproven:") == true) {
            return FailedSegmentRetirementResult.ReadOnly
        }
        val latestObsidian = if (row.stream == OBSIDIAN_STREAM) {
            dao.latestDelivered(OBSIDIAN_STREAM, homeInstanceId)
        } else {
            null
        }
        if (!isUnfixableFailedSegment(row, homeInstanceId, latestObsidian)) {
            return FailedSegmentRetirementResult.InFlight
        }

        val directoryToRemove: Path? = when (val proof = proveSegmentDirectory(spoolRoot, row)) {
            is SegmentDirectoryProof.Proven -> proof.path
            is SegmentDirectoryProof.Refused -> when (proof.reason) {
                JournalCachePathRefusal.MISSING_DIRECTORY -> null
                else -> return FailedSegmentRetirementResult.UnsafePath(proof.reason)
            }
        }

        if (directoryToRemove == null) {
            val updated = dao.retireFailedSegmentAsEvicted(segmentId, SEGMENT_DISCARDED_LOCALLY)
            if (updated > 0) return FailedSegmentRetirementResult.Retired
            return when (dao.segmentState(segmentId)) {
                QueueState.EVICTED, null -> FailedSegmentRetirementResult.Retired
                else -> FailedSegmentRetirementResult.InFlight
            }
        }

        // Claim the row atomically in Room BEFORE unlinking disk bytes so SegmentDrainer
        // cannot transition FAILED -> UPLOADING and race against directory removal.
        val claimed = dao.claimFailedSegmentForRetirement(segmentId, SEGMENT_DISCARDED_LOCALLY)
        if (claimed == 0) {
            return when (dao.segmentState(segmentId)) {
                QueueState.EVICTED, null -> FailedSegmentRetirementResult.Retired
                else -> FailedSegmentRetirementResult.InFlight
            }
        }

        val removed = directoryRemover.remove(directoryToRemove)
        if (removed != DirectoryRemovalResult.ConfirmedAbsent || Files.exists(directoryToRemove, NOFOLLOW_LINKS)) {
            dao.restoreFailedSegmentAfterRetirementIoError(
                id = segmentId,
                priorError = row.lastError,
                discardedReason = SEGMENT_DISCARDED_LOCALLY,
            )
            return FailedSegmentRetirementResult.IoError
        }

        dao.markLocalCopyAbsent(segmentId)
        return FailedSegmentRetirementResult.Retired
    }
}
