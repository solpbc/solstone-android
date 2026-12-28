// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.foldersync

import app.solstone.core.model.QueueState
import app.solstone.core.segment.SealedSegment
import app.solstone.core.segment.SegmentPayload
import app.solstone.core.spool.FileSpoolWriter
import app.solstone.core.spool.PayloadBytesProvider
import app.solstone.core.spool.SealState
import app.solstone.platform.persistence.room.ConfirmedCopyFinisher
import app.solstone.platform.persistence.room.RoomSealedSegmentSink
import app.solstone.platform.persistence.room.SegmentRow
import app.solstone.platform.persistence.room.SolstonePersistenceDatabase
import app.solstone.platform.persistence.room.id
import app.solstone.platform.persistence.room.occupiedDirSegments
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.Callable

const val DISCARDED_LOCALLY = "deleted_locally"

enum class DiscardResult {
    DISCARDED,
    NOT_FOUND,
    ALREADY_DELIVERED,
    IN_FLIGHT,
}

/** Hands one source payload to the ordinary spool and reads its delivery receipt. */
class FolderDelivery(private val spool: Path, private val database: SolstonePersistenceDatabase) {
    private val dao = database.segmentDao()

    fun seal(segment: SealedSegment, bytes: ByteArray): String? {
        val result = FileSpoolWriter(spool, occupiedLeaves = dao::occupiedDirSegments).seal(
            segment,
            object : PayloadBytesProvider {
                override fun open(payload: SegmentPayload) = ByteArrayInputStream(bytes)
            },
        )
        if (result.state != SealState.SEALED) return null
        RoomSealedSegmentSink(dao).persistSealed(segment, result, System.currentTimeMillis())
        return segment.id(result.directory?.fileName?.toString() ?: segment.key.segment)
    }

    fun receipt(segmentId: String): SegmentRow? = dao.segmentById(segmentId)

    fun latestDelivered(stream: String, homeInstanceId: String?): SegmentRow? =
        dao.latestDelivered(stream, homeInstanceId)

    fun receipt(day: String, stream: String, name: String): SegmentRow? =
        dao.segmentsByDay(day).firstOrNull { row ->
            row.stream == stream && dao.filesBySegmentId(row.id).any { it.name == name }
        }

    fun hasPayload(row: SegmentRow, name: String): Boolean =
        Files.isRegularFile(spool.resolve(row.day).resolve(row.stream).resolve(row.dirSegment).resolve(name))

    /**
     * Drops a segment that is still waiting to send and deletes its staged spool directory.
     * Leaves an already-delivered or mid-upload segment untouched.
     */
    fun discardUnsent(segmentId: String): DiscardResult {
        val outcome = database.runInTransaction(Callable {
            val row = dao.segmentById(segmentId) ?: return@Callable DiscardResult.NOT_FOUND
            when {
                row.journalHasSegment() -> DiscardResult.ALREADY_DELIVERED
                row.state == QueueState.EVICTED -> DiscardResult.DISCARDED
                row.state == QueueState.UPLOADING -> DiscardResult.IN_FLIGHT
                else -> {
                    dao.recordFailure(segmentId, null, DISCARDED_LOCALLY)
                    dao.updateState(segmentId, QueueState.EVICTED)
                    DiscardResult.DISCARDED
                }
            }
        })
        if (outcome == DiscardResult.DISCARDED) {
            ConfirmedCopyFinisher(spool, dao).finishUploaded(segmentId)
            val row = dao.segmentById(segmentId)
            if (row != null && row.state == QueueState.EVICTED) {
                val dir = spool.resolve(row.day).resolve(row.stream).resolve(row.dirSegment)
                if (!Files.exists(dir, NOFOLLOW_LINKS)) dao.markLocalCopyAbsent(segmentId)
            }
        }
        return outcome
    }
}

fun SegmentRow?.journalHasSegment(): Boolean =
    this != null && (state == QueueState.UPLOADED || (state == QueueState.EVICTED && lastError != DISCARDED_LOCALLY))
