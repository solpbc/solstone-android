// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.persistence.room

import app.solstone.core.model.QueueState
import app.solstone.core.sources.OBSIDIAN_STREAM

/**
 * In-memory intake and default helpers for a hand-written [SegmentDao] test double.
 * The database dao is generated from [SegmentDao] itself and does not use this class.
 */
abstract class SegmentDaoWithoutIntake : SegmentDao() {
    override fun calendarHeld() = false

    private val intake = mutableMapOf<String, SourceIntakeRow>()
    private val fixes = mutableMapOf<String, SourceIntakeFixRow>()
    private val seen = mutableSetOf<Pair<String, String>>()

    override fun intakeBySource(sourceId: String): SourceIntakeRow? = intake[sourceId]

    override fun allIntake(): List<SourceIntakeRow> = intake.values.toList()

    override fun upsertIntake(row: SourceIntakeRow) {
        intake[row.sourceId] = row
    }

    override fun intakeFix(sourceId: String): SourceIntakeFixRow? = fixes[sourceId]

    override fun upsertIntakeFix(row: SourceIntakeFixRow) {
        fixes[row.sourceId] = row
    }

    override fun intakeSeenKeys(sourceId: String, keys: List<String>): List<String> =
        keys.filter { (sourceId to it) in seen }

    override fun insertIntakeSeen(rows: List<SourceIntakeSeenRow>) {
        rows.forEach { seen += it.sourceId to it.seenKey }
    }

    override fun receiptBySegmentId(segmentId: String): WatchBundleReceiptRow? = null

    override fun evictedWithLocalCopy(): List<SegmentRow> =
        segmentsByState(QueueState.EVICTED).filterNot { it.localCopyAbsent }

    override fun markLocalCopyAbsent(id: String): Int {
        val row = segmentById(id)?.takeIf { it.state == QueueState.EVICTED } ?: return 0
        insertSegment(row.copy(localCopyAbsent = true))
        return 1
    }

    override fun latestDelivered(stream: String, homeInstanceId: String?): SegmentRow? =
        latestDeliveredOf(
            listOf(QueueState.UPLOADED, QueueState.EVICTED, QueueState.FAILED).flatMap(::segmentsByState),
            stream,
            homeInstanceId,
        )

    override fun pendingSegmentSourcePairs(stream: String, homeInstanceId: String?): List<PendingSegmentSourcePair> {
        val latestObsidian = if (stream == OBSIDIAN_STREAM) latestDelivered(OBSIDIAN_STREAM, homeInstanceId) else null
        return segmentsForDrain(stream)
            .filter { row ->
                val files = filesBySegmentId(row.id)
                isSealedQueuedWaitingSegment(row, hasFiles = files.isNotEmpty(), homeInstanceId = homeInstanceId, latestObsidian = latestObsidian)
            }
            .flatMap { row ->
                filesBySegmentId(row.id).map { file ->
                    PendingSegmentSourcePair(segmentId = row.id, sourceId = file.sourceId)
                }
            }
    }

    override fun unfixableFailedSegments(homeInstanceId: String?): List<UnfixableFailedSegmentRow> {
        val latestObsidian = latestDelivered(OBSIDIAN_STREAM, homeInstanceId)
        return segmentsByState(QueueState.FAILED)
            .filter { row ->
                val files = filesBySegmentId(row.id)
                files.isNotEmpty() && isUnfixableFailedSegment(
                    row,
                    homeInstanceId,
                    latestObsidian = if (row.stream == OBSIDIAN_STREAM) latestObsidian else null,
                )
            }
            .sortedWith(compareByDescending<SegmentRow> { it.sealedAt }.thenByDescending { it.id })
            .map { row ->
                val earliest = filesBySegmentId(row.id).mapNotNull { it.captureStartEpochMs }.minOrNull()
                UnfixableFailedSegmentRow(
                    id = row.id,
                    day = row.day,
                    stream = row.stream,
                    segment = row.segment,
                    dirSegment = row.dirSegment,
                    sealedAt = row.sealedAt,
                    captureStartEpochMs = earliest,
                    lastStatusCode = row.lastStatusCode,
                    lastError = row.lastError,
                    attemptCount = row.attemptCount,
                )
            }
    }

    override fun hasRefusedSegment(homeInstanceId: String?): Boolean {
        if (homeInstanceId == null) return false
        val failed = segmentsByState(QueueState.FAILED).filter { row ->
            row.lastError != "removed_in_journal" &&
                row.lastError?.startsWith("local copy unproven:") != true &&
                filesBySegmentId(row.id).isNotEmpty()
        }
        if (failed.isEmpty()) return false
        val latestObsidian = if (failed.any { it.stream == OBSIDIAN_STREAM }) {
            latestDelivered(OBSIDIAN_STREAM, homeInstanceId)
        } else {
            null
        }
        return failed.any { row ->
            isUnfixableFailedSegment(
                row,
                homeInstanceId,
                latestObsidian = if (row.stream == OBSIDIAN_STREAM) latestObsidian else null,
            )
        }
    }

    override fun retireFailedSegmentAsEvicted(id: String, discardedReason: String): Int {
        val row = segmentById(id)?.takeIf { it.state == QueueState.FAILED } ?: return 0
        insertSegment(
            row.copy(
                state = QueueState.EVICTED,
                lastError = discardedReason,
                localCopyAbsent = true,
            ),
        )
        return 1
    }

    override fun claimFailedSegmentForRetirement(id: String, discardedReason: String): Int {
        val row = segmentById(id)?.takeIf { it.state == QueueState.FAILED } ?: return 0
        insertSegment(
            row.copy(
                state = QueueState.EVICTED,
                lastError = discardedReason,
                localCopyAbsent = false,
            ),
        )
        return 1
    }

    override fun restoreFailedSegmentAfterRetirementIoError(
        id: String,
        priorError: String?,
        discardedReason: String,
    ): Int {
        val row = segmentById(id)?.takeIf {
            it.state == QueueState.EVICTED && it.lastError == discardedReason
        } ?: return 0
        insertSegment(
            row.copy(
                state = QueueState.FAILED,
                lastError = priorError,
                localCopyAbsent = false,
            ),
        )
        return 1
    }
}
