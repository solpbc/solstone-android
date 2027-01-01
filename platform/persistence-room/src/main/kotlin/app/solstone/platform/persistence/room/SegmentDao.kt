// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.persistence.room

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import app.solstone.core.model.PrimarySegmentSource
import app.solstone.core.model.QueueState
import app.solstone.core.queue.QueueEvent
import app.solstone.core.queue.transition
import app.solstone.core.sources.OBSIDIAN_STREAM

/** Local-discard sentinel matching `FolderDelivery.DISCARDED_LOCALLY` (`deleted_locally`). */
const val SEGMENT_DISCARDED_LOCALLY = "deleted_locally"

/** Canonical recording order for Obsidian segments across SQL and Kotlin predicates. */
val OBSIDIAN_ROW_ORDER: Comparator<SegmentRow> =
    compareBy<SegmentRow>({ it.day }, { it.segment }, { it.sealedAt }, { it.id })

/** Errors tied to this phone's local copy or payload content that never clear on retry. */
fun isLocalOrContentUnfixableError(error: String?): Boolean =
    error in LOCAL_OR_CONTENT_ERRORS || error?.startsWith("local copy unproven:") == true

/**
 * A failed Obsidian batch strictly older than a batch [homeInstanceId] has already received is
 * superseded on that journal (even if another journal subsequently failed it and overwrote
 * `homeInstanceId`).
 */
fun isSupersededObsidianFailedSegment(row: SegmentRow, latestObsidian: SegmentRow?): Boolean =
    row.stream == OBSIDIAN_STREAM &&
        row.state == QueueState.FAILED &&
        row.lastError != "removed_in_journal" &&
        latestObsidian != null &&
        OBSIDIAN_ROW_ORDER.compare(row, latestObsidian) < 0

/** Content and local failures follow the bytes. A journal refusal belongs to that attempt. */
fun isUnfixableFailedSegment(
    row: SegmentRow,
    homeInstanceId: String?,
    latestObsidian: SegmentRow? = null,
): Boolean {
    if (row.state != QueueState.FAILED || row.lastError == "removed_in_journal") return false
    val error = row.lastError
    if (isLocalOrContentUnfixableError(error)) return true
    if (isSupersededObsidianFailedSegment(row, latestObsidian)) return true
    if (row.homeInstanceId != homeInstanceId) return false
    if (error == "hard failure" || error == "custody_not_written") return true
    val code = row.lastStatusCode ?: return false
    return code in 400..499 && code !in RETRYABLE_4XX_STATUS_CODES && error !in RETRYABLE_409_HOLDS
}

fun isSealedQueuedWaitingSegment(
    row: SegmentRow,
    hasFiles: Boolean,
    homeInstanceId: String?,
    latestObsidian: SegmentRow? = null,
): Boolean {
    if (!hasFiles) return false
    if (row.lastError == "removed_in_journal") return false
    return when (row.state) {
        QueueState.SEALED, QueueState.UPLOADING -> true
        QueueState.FAILED -> !isUnfixableFailedSegment(row, homeInstanceId, latestObsidian)
        else -> false
    }
}

/** [SegmentDao.latestDelivered] over rows already in memory. */
fun latestDeliveredOf(rows: List<SegmentRow>, stream: String, homeInstanceId: String?): SegmentRow? =
    rows.filter {
        it.stream == stream && it.homeInstanceId == homeInstanceId && when (it.state) {
            QueueState.UPLOADED -> true
            QueueState.EVICTED -> it.lastError != SEGMENT_DISCARDED_LOCALLY
            QueueState.FAILED -> it.lastError?.startsWith("local copy unproven:") == true
            else -> false
        }
    }.maxWithOrNull(OBSIDIAN_ROW_ORDER)

private val LOCAL_OR_CONTENT_ERRORS = setOf(
    "calendar_note_invalid",
    "obsidian_note_invalid",
    "screenshot_invalid",
    "multipart_part_too_large",
    "payload missing",
    "payload unreadable",
)

private val RETRYABLE_4XX_STATUS_CODES = setOf(401, 403, 408, 425, 429)
private val RETRYABLE_409_HOLDS = setOf("obsidian_note_ahead", "screenshot_ahead")

data class PendingSegmentSourcePair(
    @ColumnInfo(name = "segment_id") val segmentId: String,
    @ColumnInfo(name = "source_id") val sourceId: String,
)

data class UnfixableFailedSegmentRow(
    @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "day") val day: String,
    @ColumnInfo(name = "stream") val stream: String,
    @ColumnInfo(name = "segment") val segment: String,
    @ColumnInfo(name = "dir_segment") val dirSegment: String,
    @ColumnInfo(name = "sealed_at") val sealedAt: Long,
    @ColumnInfo(name = "capture_start_epoch_ms") val captureStartEpochMs: Long?,
    @ColumnInfo(name = "last_status_code") val lastStatusCode: Int?,
    @ColumnInfo(name = "last_error") val lastError: String?,
    @ColumnInfo(name = "attempt_count") val attemptCount: Int,
) {
    /** Earliest captured instant if present and positive, else `sealedAt`. */
    val displayEpochMs: Long
        get() = captureStartEpochMs?.takeIf { it > 0L } ?: sealedAt

    /** Unproven local copies are already held by the journal; keep read-only in technical details. */
    val removable: Boolean
        get() = lastError?.startsWith("local copy unproven:") != true
}

internal const val SQL_IS_UNFIXABLE_FAILED = "(" +
    "(s.last_error IS NOT NULL AND s.last_error IN ('calendar_note_invalid', 'obsidian_note_invalid', 'screenshot_invalid', 'multipart_part_too_large', 'payload missing', 'payload unreadable')) " +
    "OR (s.last_error IS NOT NULL AND s.last_error LIKE 'local copy unproven:%') " +
    "OR (s.stream = '$OBSIDIAN_STREAM' AND EXISTS (" +
    "SELECT 1 FROM segment d WHERE d.stream = '$OBSIDIAN_STREAM' AND d.home_instance_id IS :homeInstanceId " +
    "AND (d.state = 'UPLOADED' OR (d.state = 'EVICTED' AND (d.last_error IS NULL OR d.last_error != '$SEGMENT_DISCARDED_LOCALLY')) OR (d.state = 'FAILED' AND d.last_error LIKE 'local copy unproven:%')) " +
    "AND (d.day > s.day OR (d.day = s.day AND d.segment > s.segment) OR (d.day = s.day AND d.segment = s.segment AND d.sealed_at > s.sealed_at) OR (d.day = s.day AND d.segment = s.segment AND d.sealed_at = s.sealed_at AND d.id > s.id))" +
    ")) " +
    "OR (s.home_instance_id IS :homeInstanceId AND (" +
    "(s.last_error IS NOT NULL AND s.last_error IN ('hard failure', 'custody_not_written')) " +
    "OR (s.last_status_code IS NOT NULL AND s.last_status_code BETWEEN 400 AND 499 AND s.last_status_code NOT IN (401, 403, 408, 425, 429) AND (s.last_error IS NULL OR s.last_error NOT IN ('obsidian_note_ahead', 'screenshot_ahead')))" +
    ")))"

internal const val SQL_IS_WAITING_SEGMENT =
    "EXISTS (SELECT 1 FROM segment_file wf WHERE wf.segment_id = s.id) " +
        "AND (s.last_error IS NULL OR s.last_error != 'removed_in_journal') " +
        "AND (s.state IN ('SEALED','UPLOADING') OR (s.state = 'FAILED' AND NOT $SQL_IS_UNFIXABLE_FAILED))"

@Dao
abstract class SegmentDao : ConfirmedCopyStore {
    @Query("SELECT EXISTS(SELECT 1 FROM calendar_cancellation)")
    abstract fun calendarHeld(): Boolean

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract fun insertSegment(segment: SegmentRow)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract fun insertFiles(files: List<SegmentFileRow>)

    open fun insertSegmentWithFiles(segment: SegmentRow, files: List<SegmentFileRow>) {
        insertSegmentWithFiles(segment, files, emptyList(), System.currentTimeMillis())
    }

    /**
     * Counts audio, screen, camera, and location only on the first insert of [segment].
     * A later call refreshes files and does not count again. [locationFixes] are ignored when empty.
     */
    @Transaction
    open fun insertSegmentWithFiles(
        segment: SegmentRow,
        files: List<SegmentFileRow>,
        locationFixes: List<IntakeFix>,
        nowEpochMs: Long,
    ) {
        val first = segmentById(segment.id) == null
        if (first) insertSegment(segment)
        deleteFilesBySegmentId(segment.id)
        if (files.isNotEmpty()) insertFiles(files)
        if (first) recordSegmentIntake(segment.id, files, locationFixes, nowEpochMs)
    }

    @Query("SELECT * FROM source_intake WHERE source_id = :sourceId")
    abstract fun intakeBySource(sourceId: String): SourceIntakeRow?

    @Query("SELECT * FROM source_intake")
    abstract fun allIntake(): List<SourceIntakeRow>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract fun upsertIntake(row: SourceIntakeRow)

    @Query("SELECT * FROM source_intake_fix WHERE source_id = :sourceId")
    abstract fun intakeFix(sourceId: String): SourceIntakeFixRow?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract fun upsertIntakeFix(row: SourceIntakeFixRow)

    @Query("SELECT seen_key FROM source_intake_seen WHERE source_id = :sourceId AND seen_key IN (:keys)")
    abstract fun intakeSeenKeys(sourceId: String, keys: List<String>): List<String>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract fun insertIntakeSeen(rows: List<SourceIntakeSeenRow>)

    private fun recordSegmentIntake(
        segmentId: String,
        files: List<SegmentFileRow>,
        fixes: List<IntakeFix>,
        nowEpochMs: Long,
    ) {
        val anchor = intakeFix(INTAKE_LOCATION)?.toFix()
        val counted = screenshotsNotYetCounted(segmentId, files)
        for (delta in segmentIntakeDeltas(counted, fixes, anchor, keptAtMs = nowEpochMs)) {
            val existing = intakeBySource(delta.sourceId)?.toReading()
            val next = advanceIntake(existing, delta.add, delta.materialAt, nowEpochMs, touch = true) ?: continue
            upsertIntake(next.toRow(delta.sourceId))
            if (delta.anchor != null) upsertIntakeFix(delta.anchor.toFixRow(INTAKE_LOCATION))
        }
    }

    /**
     * A screenshot counts once, by its bytes. Sending it again after a new pairing, or bringing it
     * in again after the source is turned back on, keeps a new segment but is not a new screenshot.
     * One kept before this record existed is known by another segment holding the same bytes.
     */
    private fun screenshotsNotYetCounted(segmentId: String, files: List<SegmentFileRow>): List<SegmentFileRow> {
        val shots = files.filter { it.sourceId == INTAKE_SCREENSHOTS && it.byteSize > 0L }
        if (shots.isEmpty()) return files
        val keys = shots.map { it.sha256 }.distinct()
        val seen = intakeSeenKeys(INTAKE_SCREENSHOTS, keys).toMutableSet()
        for (key in keys) {
            if (key in seen) continue
            val keptElsewhere = duplicateBySha256(key).any {
                it.sourceId == INTAKE_SCREENSHOTS && it.segmentId != segmentId
            }
            if (keptElsewhere) seen += key
        }
        insertIntakeSeen(keys.map { SourceIntakeSeenRow(INTAKE_SCREENSHOTS, it) })
        val fresh = HashSet<String>()
        return files.filter { row ->
            row.sourceId != INTAKE_SCREENSHOTS || (row.sha256 !in seen && fresh.add(row.sha256))
        }
    }

    @Query("SELECT * FROM segment WHERE state = :state ORDER BY sealed_at ASC, id ASC")
    abstract override fun segmentsByState(state: QueueState): List<SegmentRow>

    @Query("SELECT * FROM segment WHERE state = 'EVICTED' AND local_copy_absent = 0 ORDER BY sealed_at ASC, id ASC")
    abstract override fun evictedWithLocalCopy(): List<SegmentRow>

    @Query("UPDATE segment SET local_copy_absent = 1 WHERE id = :id AND state = 'EVICTED'")
    abstract override fun markLocalCopyAbsent(id: String): Int

    @Query("SELECT * FROM segment WHERE stream = :stream AND state IN ('SEALED','UPLOADING','FAILED') ORDER BY sealed_at ASC, id ASC")
    abstract fun segmentsForDrain(stream: String): List<SegmentRow>

    /** The newest segment in [stream], by recording time, that the journal [homeInstanceId] already has. */
    @Query(
        "SELECT * FROM segment WHERE stream = :stream AND home_instance_id IS :homeInstanceId AND (" +
            "state = 'UPLOADED' " +
            "OR (state = 'EVICTED' AND (last_error IS NULL OR last_error != '$SEGMENT_DISCARDED_LOCALLY')) " +
            "OR (state = 'FAILED' AND last_error LIKE 'local copy unproven:%')) " +
            "ORDER BY day DESC, segment DESC, sealed_at DESC, id DESC LIMIT 1",
    )
    abstract fun latestDelivered(stream: String, homeInstanceId: String?): SegmentRow?

    @Query("SELECT * FROM segment WHERE day = :day ORDER BY sealed_at ASC, id ASC")
    abstract fun segmentsByDay(day: String): List<SegmentRow>

    @Query("SELECT * FROM segment WHERE id = :id")
    abstract override fun segmentById(id: String): SegmentRow?

    @Query("SELECT * FROM segment_file WHERE sha256 = :sha256 ORDER BY segment_id ASC, rowId ASC")
    abstract fun duplicateBySha256(sha256: String): List<SegmentFileRow>

    @Query("SELECT * FROM segment_file WHERE segment_id = :segmentId ORDER BY rowId ASC")
    abstract fun filesBySegmentId(segmentId: String): List<SegmentFileRow>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract fun insertReceipt(receipt: WatchBundleReceiptRow)

    @Query("SELECT * FROM watch_bundle_receipt WHERE bundle_id = :bundleId")
    abstract fun receiptByBundleId(bundleId: String): WatchBundleReceiptRow?

    @Query("SELECT * FROM watch_bundle_receipt WHERE segment_id = :segmentId LIMIT 1")
    abstract fun receiptBySegmentId(segmentId: String): WatchBundleReceiptRow?

    enum class WatchBundleCustodyResult {
        INSERTED,
        DUPLICATE_SAME_SHA,
        CONFLICT_DIFFERENT_SHA,
    }

    @Transaction
    open fun insertWatchBundleReceiptTransaction(
        receipt: WatchBundleReceiptRow,
        segment: SegmentRow,
        files: List<SegmentFileRow>,
    ): WatchBundleCustodyResult {
        val existing = receiptByBundleId(receipt.bundleId)
        if (existing != null) {
            return if (existing.sha256.equals(receipt.sha256, ignoreCase = true)) {
                WatchBundleCustodyResult.DUPLICATE_SAME_SHA
            } else {
                WatchBundleCustodyResult.CONFLICT_DIFFERENT_SHA
            }
        }
        insertReceipt(receipt)
        if (segmentById(segment.id) == null) {
            insertSegment(segment)
        }
        deleteFilesBySegmentId(segment.id)
        if (files.isNotEmpty()) {
            insertFiles(files)
        }
        return WatchBundleCustodyResult.INSERTED
    }

    // `home_instance_id` names the journal this attempt went to, so a later drain can tell a
    // back-off earned at a journal the device has since left from one earned at its journal now.
    @Query("UPDATE segment SET attempt_count = :attempts, last_attempt_at = :at, home_instance_id = :homeInstanceId WHERE id = :id")
    abstract fun recordAttempt(id: String, attempts: Int, at: Long, homeInstanceId: String?): Int

    @Query("UPDATE segment SET last_error = NULL WHERE id = :id")
    abstract fun recordUploaded(id: String): Int

    @Query("UPDATE segment SET last_status_code = :code, last_error = :error WHERE id = :id")
    abstract fun recordFailure(id: String, code: Int?, error: String?): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract fun upsertSyncState(row: SyncStateRow)

    @Query("SELECT * FROM sync_state WHERE id = 0")
    abstract fun syncState(): SyncStateRow?

    @Query(
        "SELECT COUNT(*) FROM segment s " +
            "WHERE s.stream = :stream AND $SQL_IS_WAITING_SEGMENT",
    )
    abstract fun pendingCount(stream: String, homeInstanceId: String? = null): Int

    @Query(
        "SELECT f.segment_id, f.source_id FROM segment_file f " +
            "JOIN segment s ON s.id = f.segment_id " +
            "WHERE s.stream = :stream AND $SQL_IS_WAITING_SEGMENT " +
            "ORDER BY s.sealed_at ASC, s.id ASC, f.rowId ASC",
    )
    abstract fun pendingSegmentSourcePairs(stream: String, homeInstanceId: String? = null): List<PendingSegmentSourcePair>

    open fun pendingSourceIds(stream: String, homeInstanceId: String? = null): List<String> =
        pendingSegmentSourcePairs(stream, homeInstanceId)
            .groupBy { it.segmentId }
            .values
            .mapNotNull { rows -> PrimarySegmentSource.resolve(rows.map { it.sourceId }) }
            .distinct()

    @Query(
        "SELECT s.id, s.day, s.stream, s.segment, s.dir_segment, s.sealed_at, " +
            "(SELECT MIN(f.capture_start_epoch_ms) FROM segment_file f WHERE f.segment_id = s.id) AS capture_start_epoch_ms, " +
            "s.last_status_code, s.last_error, s.attempt_count " +
            "FROM segment s " +
            "WHERE s.state = 'FAILED' " +
            "AND EXISTS (SELECT 1 FROM segment_file wf WHERE wf.segment_id = s.id) " +
            "AND (s.last_error IS NULL OR s.last_error != 'removed_in_journal') " +
            "AND $SQL_IS_UNFIXABLE_FAILED " +
            "ORDER BY s.sealed_at DESC, s.id DESC",
    )
    abstract fun unfixableFailedSegments(homeInstanceId: String? = null): List<UnfixableFailedSegmentRow>

    @Query(
        "SELECT EXISTS(" +
            "SELECT 1 FROM segment s " +
            "WHERE :homeInstanceId IS NOT NULL " +
            "AND s.state = 'FAILED' " +
            "AND EXISTS (SELECT 1 FROM segment_file wf WHERE wf.segment_id = s.id) " +
            "AND (s.last_error IS NULL OR (s.last_error != 'removed_in_journal' AND s.last_error NOT LIKE 'local copy unproven:%')) " +
            "AND $SQL_IS_UNFIXABLE_FAILED" +
            ")",
    )
    abstract fun hasRefusedSegment(homeInstanceId: String? = null): Boolean

    @Query(
        "UPDATE segment SET state = 'EVICTED', last_error = :discardedReason, local_copy_absent = 1 " +
            "WHERE id = :id AND state = 'FAILED'",
    )
    abstract fun retireFailedSegmentAsEvicted(
        id: String,
        discardedReason: String = SEGMENT_DISCARDED_LOCALLY,
    ): Int

    @Query(
        "UPDATE segment SET state = 'EVICTED', last_error = :discardedReason, local_copy_absent = 0 " +
            "WHERE id = :id AND state = 'FAILED'",
    )
    abstract fun claimFailedSegmentForRetirement(
        id: String,
        discardedReason: String = SEGMENT_DISCARDED_LOCALLY,
    ): Int

    @Query(
        "UPDATE segment SET state = 'FAILED', last_error = :priorError, local_copy_absent = 0 " +
            "WHERE id = :id AND state = 'EVICTED' AND last_error = :discardedReason",
    )
    abstract fun restoreFailedSegmentAfterRetirementIoError(
        id: String,
        priorError: String?,
        discardedReason: String = SEGMENT_DISCARDED_LOCALLY,
    ): Int

    @Transaction
    override fun advanceState(id: String, event: QueueEvent): QueueState {
        val current = segmentState(id) ?: throw NoSuchElementException("segment not found: $id")
        val next = transition(current, event)
        updateState(id, next)
        return next
    }

    @Transaction
    override fun finishLegacyRemovedInJournal(id: String): Boolean {
        val row = segmentById(id) ?: return false
        if (row.state != QueueState.FAILED || row.lastError != "removed_in_journal") return false
        updateState(id, QueueState.EVICTED)
        return true
    }

    @Query("SELECT state FROM segment WHERE id = :id")
    abstract fun segmentState(id: String): QueueState?

    @Query("UPDATE segment SET state = :state WHERE id = :id")
    abstract fun updateState(id: String, state: QueueState): Int

    @Query("DELETE FROM segment_file WHERE segment_id = :segmentId")
    protected abstract fun deleteFilesBySegmentId(segmentId: String): Int
}
