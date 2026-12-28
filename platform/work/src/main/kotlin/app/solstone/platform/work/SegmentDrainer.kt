// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.model.BundleFile
import app.solstone.core.model.BundleManifest
import app.solstone.core.model.QueueState
import app.solstone.core.observer.IngestOutcome
import app.solstone.core.observer.ReconcileAuthException
import app.solstone.core.observer.ReconcileUnavailableException
import app.solstone.core.observer.ReconcileVerdict
import app.solstone.core.queue.QueueEvent
import app.solstone.core.sources.CALENDAR_STREAM
import app.solstone.core.sources.OBSIDIAN_STREAM
import app.solstone.core.sources.SCREENSHOTS_STREAM
import app.solstone.core.sources.DELIVERY_STREAMS
import app.solstone.core.sources.MAIN_STREAM
import app.solstone.core.sources.WATCH_STREAM
import app.solstone.platform.persistence.room.ConfirmedCopyFinisher
import app.solstone.platform.persistence.room.JournalCachePathRefusal
import app.solstone.platform.persistence.room.SegmentDao
import app.solstone.platform.persistence.room.SegmentFileRow
import app.solstone.platform.persistence.room.SegmentRow
import app.solstone.platform.persistence.room.SyncStateRow
import app.solstone.platform.pl.transport.conscrypt.RelayWebSocketClosedException
import java.io.IOException
import java.io.InputStream
import java.io.FileNotFoundException

const val DRAIN_SEGMENT_CAP = 50

data class DrainReport(
    val workOutcome: SyncOutcome,
    val cleanDrain: Boolean,
    val failedThisRun: Boolean,
    val lastErrorReason: String?,
    /** The drain stopped because the journal refused this pairing (401/403). */
    val halted: Boolean = false,
)

fun advanceLastSuccess(prior: Long?, cleanDrain: Boolean, now: Long): Long? =
    if (cleanDrain) now else prior

interface DrainStore {
    fun syncState(): SyncStateRow?
    fun segmentsForDrain(): List<SegmentRow>
    fun filesBySegmentId(id: String): List<SegmentFileRow>
    fun advanceState(id: String, event: QueueEvent): QueueState
    fun recordAttempt(id: String, attempts: Int, at: Long, homeInstanceId: String?): Int
    fun recordUploaded(id: String): Int
    fun recordFailure(id: String, code: Int?, error: String?): Int
    fun pendingCount(stream: String, homeInstanceId: String? = null): Int
    fun upsertSyncState(row: SyncStateRow)
    fun segmentRow(id: String): SegmentRow? = null

    /** The newest [stream] segment the journal [homeInstanceId] already has, by recording time. */
    fun latestDelivered(stream: String, homeInstanceId: String?): SegmentRow?
}

class RoomDrainStore(private val dao: SegmentDao) : DrainStore {
    override fun syncState(): SyncStateRow? = dao.syncState()
    override fun segmentsForDrain(): List<SegmentRow> =
        DELIVERY_STREAMS.flatMap(dao::segmentsForDrain)
            .sortedWith(compareBy({ it.sealedAt }, { it.id }))
    override fun filesBySegmentId(id: String): List<SegmentFileRow> = dao.filesBySegmentId(id)
    override fun advanceState(id: String, event: QueueEvent): QueueState = dao.advanceState(id, event)
    override fun recordAttempt(id: String, attempts: Int, at: Long, homeInstanceId: String?): Int =
        dao.recordAttempt(id, attempts, at, homeInstanceId)
    override fun recordUploaded(id: String): Int = dao.recordUploaded(id)
    override fun recordFailure(id: String, code: Int?, error: String?): Int = dao.recordFailure(id, code, error)
    override fun pendingCount(stream: String, homeInstanceId: String?): Int = dao.pendingCount(stream, homeInstanceId)
    override fun upsertSyncState(row: SyncStateRow) = dao.upsertSyncState(row)
    override fun segmentRow(id: String): SegmentRow? = dao.segmentById(id)
    override fun latestDelivered(stream: String, homeInstanceId: String?): SegmentRow? =
        dao.latestDelivered(stream, homeInstanceId)
}

internal fun drainSegments(
    store: DrainStore,
    reconcile: (List<BundleManifest>, String) -> List<ReconcileVerdict>,
    ingest: (BundleManifest, (BundleFile) -> InputStream) -> List<IngestOutcome>,
    openPayload: (SegmentRow, BundleFile) -> InputStream,
    now: () -> Long,
    log: (String, Throwable?) -> Unit,
    finisher: ConfirmedCopyFinisher,
    readStoredZone: (SegmentRow) -> StoredSegmentZone? = { null },
    pairingCurrent: () -> Boolean = { true },
    homeInstanceId: String? = null,
    postCalendar: Boolean = true,
    postObsidian: Boolean = true,
    postScreenshots: Boolean = true,
    receiptCurrent: () -> Boolean = { true },
    obsidianCurrent: () -> Boolean = { true },
    screenshotsCurrent: (String?) -> Boolean = { true },
): DrainReport {
    val syncState = store.syncState()
    val priorLastSuccessAt = syncState?.lastSuccessAt
    var lastFailureAt = syncState?.lastFailureAt
    var halted = false
    var failedThisRun = false
    var lastErrorReason: String? = null
    // The owner can unpair while this run drains. The pairing is checked again before every
    // journal request that carries segment material, so a run stops at the journal the owner
    // left instead of finishing its batch there. Nothing is marked: the rows wait, unbound, for
    // the next journal the owner pairs and confirms.
    var pairingLeft = false
    // A segment sealed while this run drains goes out in the same run: each pass re-reads what is
    // due, skipping what this run already took, until nothing new is due, a pass fails, or the cap
    // is spent. Sealing also asks for a sync, but that request is dropped while this one runs.
    val taken = mutableSetOf<String>()
    val held = mutableSetOf<String>()
    var dueRemaining = false
    while (!halted && !failedThisRun && !pairingLeft) {
        val due = dueSegments(store, now(), homeInstanceId)
            .filter { it.id !in taken && it.id !in held }
            .filter { postCalendar || it.stream != CALENDAR_STREAM }
            .filter { it.stream != OBSIDIAN_STREAM || (postObsidian && obsidianCurrent()) }
            .filter { it.stream != SCREENSHOTS_STREAM || (postScreenshots && screenshotsCurrent(null)) }
        if (due.isEmpty()) break
        val selected = due.take(DRAIN_SEGMENT_CAP - taken.size)
        dueRemaining = due.size > selected.size
        if (selected.isEmpty()) break
        taken += selected.map { it.id }

        for ((day, daySegments) in selected.groupBy { it.day }) {
            if (!pairingCurrent()) {
                pairingLeft = true
                break
            }
            val manifests = daySegments.associateWith { segment ->
                reconstructManifest(segment, store.filesBySegmentId(segment.id))
            }
            val verdicts = try {
                reconcile(manifests.values.toList(), day)
            } catch (e: RelayWebSocketClosedException) {
                throw e
            } catch (e: ReconcileAuthException) {
                log("reconcile auth halt day=$day", e)
                failedThisRun = true
                halted = true
                break
            } catch (e: ReconcileUnavailableException) {
                log("reconcile unavailable day=$day", e)
                failedThisRun = true
                continue
            } catch (e: IOException) {
                log("reconcile io day=$day", e)
                failedThisRun = true
                continue
            }
            val actions = planDayDrain(verdicts, daySegments).associateBy(::drainActionId)

            for (segment in daySegments) {
                if (!pairingCurrent()) {
                    pairingLeft = true
                    break
                }
                val manifest = manifests.getValue(segment)
                if (segment.stream == OBSIDIAN_STREAM && !obsidianCurrent()) continue
                if (segment.stream == SCREENSHOTS_STREAM) {
                    // Reconciliation can take long enough for the owner to edit the file.
                    val upload = actions.getValue(segment.id) is DrainAction.Upload
                    if (!screenshotsCurrent(if (upload) segment.id else null)) {
                        // A full batch of held copies must leave room for other sources.
                        taken.remove(segment.id)
                        held.add(segment.id)
                        // The interrupted attempt isn't live. Let the next scan discard it
                        // if superseded, while keeping transient read failures retryable.
                        if (segment.state == QueueState.UPLOADING) {
                            store.advanceState(segment.id, QueueEvent.MARK_FAILED)
                        }
                        continue
                    }
                    if (!pairingCurrent()) {
                        pairingLeft = true
                        break
                    }
                }
                if (!claimForUpload(store, segment, log)) {
                    failedThisRun = true
                    continue
                }
                store.recordAttempt(segment.id, nextAttemptCount(segment, homeInstanceId), now(), homeInstanceId)

                when (actions.getValue(segment.id)) {
                    is DrainAction.Skip -> {
                        confirmThenRemove(store, finisher, segment, log, receiptCurrent)?.let { reason ->
                            failedThisRun = true
                            lastFailureAt = now()
                            lastErrorReason = reason
                        }
                    }
                    is DrainAction.Upload -> {
                        val stored = readStoredZone(segment)
                        val uploading = stored?.let {
                            manifest.copy(
                                zoneId = it.zoneId,
                                utcOffsetSeconds = it.utcOffsetSeconds,
                                screenshotCapturedAt = it.screenshotCapturedAt,
                                screenshotTakenFrom = it.screenshotTakenFrom,
                            )
                        } ?: manifest
                        val result = try {
                            resolveIngestOutcomes(
                                uploading,
                                ingest(uploading) { file -> openPayload(segment, file) },
                            )
                        } catch (e: RelayWebSocketClosedException) {
                            throw e
                        } catch (e: FileNotFoundException) {
                            val reason = "payload missing"
                            log("payload missing ${segment.id}", e)
                            markPayloadFailed(store, segment, reason)
                            failedThisRun = true
                            lastFailureAt = now()
                            lastErrorReason = reason
                            continue
                        } catch (e: IllegalArgumentException) {
                            val reason = "payload unreadable"
                            log("payload unreadable ${segment.id}", e)
                            markPayloadFailed(store, segment, reason)
                            failedThisRun = true
                            lastFailureAt = now()
                            lastErrorReason = reason
                            continue
                        } catch (e: IOException) {
                            log("ingest io ${segment.id}", e)
                            resolveIoError()
                        }

                        when (result) {
                            is SegmentSyncResult.Uploaded,
                            is SegmentSyncResult.JournalRemoved -> {
                                confirmThenRemove(store, finisher, segment, log, receiptCurrent)?.let { reason ->
                                    failedThisRun = true
                                    lastFailureAt = now()
                                    lastErrorReason = reason
                                }
                            }
                            is SegmentSyncResult.Retry -> {
                                store.advanceState(segment.id, QueueEvent.MARK_FAILED)
                                store.recordFailure(segment.id, result.status, result.error)
                                failedThisRun = true
                                lastFailureAt = now()
                                lastErrorReason = result.error + (result.status?.let { " ($it)" } ?: "")
                            }
                            is SegmentSyncResult.HardFail -> {
                                store.advanceState(segment.id, QueueEvent.MARK_FAILED)
                                store.recordFailure(segment.id, result.status, result.error)
                                failedThisRun = true
                                lastFailureAt = now()
                                lastErrorReason = "${result.error} (${result.status})"
                            }
                            is SegmentSyncResult.AuthHalt -> {
                                store.advanceState(segment.id, QueueEvent.MARK_FAILED)
                                store.recordFailure(segment.id, result.status, "auth halted")
                                failedThisRun = true
                                halted = haltsDrain(result)
                                lastFailureAt = now()
                                lastErrorReason = "auth halted (${result.status})"
                            }
                            is SegmentSyncResult.NeedsAttention -> {
                                store.advanceState(segment.id, QueueEvent.MARK_FAILED)
                                store.recordFailure(segment.id, null, result.error)
                            }
                        }
                    }
                }

                if (halted) break
            }

            if (halted || pairingLeft) break
        }

        if (dueRemaining && taken.size == DRAIN_SEGMENT_CAP) break
    }

    var watchFailed = false
    var watchDueRemaining = false
    if (!halted && !pairingLeft) {
        val watchDue = selectWatchDrainSegments(store.segmentsForDrain(), now(), homeInstanceId)
            .filter { it.id !in taken }

        val watchSelected = watchDue.take(DRAIN_SEGMENT_CAP)
        if (watchDue.size > watchSelected.size) watchDueRemaining = true
        taken += watchSelected.map { it.id }

        val watchBatches = mutableListOf<MutableList<SegmentRow>>()
        for (segment in watchSelected) {
            if (watchBatches.lastOrNull()?.lastOrNull()?.day == segment.day) watchBatches.last().add(segment)
            else watchBatches.add(mutableListOf(segment))
        }
        for (daySegments in watchBatches) {
            val day = daySegments.first().day
            if (!pairingCurrent()) {
                pairingLeft = true
                break
            }
            val manifests = daySegments.associateWith { segment ->
                reconstructManifest(segment, store.filesBySegmentId(segment.id))
            }
            val verdicts = try {
                reconcile(manifests.values.toList(), day)
            } catch (e: RelayWebSocketClosedException) {
                throw e
            } catch (e: ReconcileAuthException) {
                log("reconcile watch auth halt day=$day", e)
                halted = true
                watchFailed = true
                break
            } catch (e: ReconcileUnavailableException) {
                log("reconcile watch unavailable day=$day", e)
                watchFailed = true
                break
            } catch (e: IOException) {
                log("reconcile watch io day=$day", e)
                watchFailed = true
                break
            }
            val actions = planDayDrain(verdicts, daySegments).associateBy(::drainActionId)

            for (segment in daySegments) {
                if (!pairingCurrent()) {
                    pairingLeft = true
                    break
                }
                val manifest = manifests.getValue(segment)
                if (!claimForUpload(store, segment, log)) {
                    watchFailed = true
                    break
                }
                store.recordAttempt(segment.id, nextAttemptCount(segment, homeInstanceId), now(), homeInstanceId)

                when (actions.getValue(segment.id)) {
                    is DrainAction.Skip -> {
                        confirmThenRemove(store, finisher, segment, log, receiptCurrent)?.let { reason ->
                            watchFailed = true
                            lastFailureAt = now()
                            lastErrorReason = reason
                        }
                        if (watchFailed) break
                    }
                    is DrainAction.Upload -> {
                        val stored = readStoredZone(segment)
                        val uploading = stored?.let {
                            manifest.copy(zoneId = it.zoneId, utcOffsetSeconds = it.utcOffsetSeconds)
                        } ?: manifest
                        val result = try {
                            resolveIngestOutcomes(
                                uploading,
                                ingest(uploading) { file -> openPayload(segment, file) },
                            )
                        } catch (e: RelayWebSocketClosedException) {
                            throw e
                        } catch (e: FileNotFoundException) {
                            val reason = "payload missing"
                            log("watch payload missing ${segment.id}", e)
                            markPayloadFailed(store, segment, reason)
                            watchFailed = true
                            lastFailureAt = now()
                            lastErrorReason = reason
                            break
                        } catch (e: IllegalArgumentException) {
                            val reason = "payload unreadable"
                            log("watch payload unreadable ${segment.id}", e)
                            markPayloadFailed(store, segment, reason)
                            watchFailed = true
                            lastFailureAt = now()
                            lastErrorReason = reason
                            break
                        } catch (e: IOException) {
                            log("watch ingest io ${segment.id}", e)
                            resolveIoError()
                        }

                        when (result) {
                            is SegmentSyncResult.Uploaded,
                            is SegmentSyncResult.JournalRemoved -> {
                                confirmThenRemove(store, finisher, segment, log, receiptCurrent)?.let { reason ->
                                    watchFailed = true
                                    lastFailureAt = now()
                                    lastErrorReason = reason
                                }
                            }
                            is SegmentSyncResult.Retry -> {
                                store.advanceState(segment.id, QueueEvent.MARK_FAILED)
                                store.recordFailure(segment.id, result.status, result.error)
                                watchFailed = true
                                lastFailureAt = now()
                                lastErrorReason = result.error + (result.status?.let { " ($it)" } ?: "")
                            }
                            is SegmentSyncResult.HardFail -> {
                                store.advanceState(segment.id, QueueEvent.MARK_FAILED)
                                store.recordFailure(segment.id, result.status, result.error)
                                watchFailed = true
                                lastFailureAt = now()
                                lastErrorReason = "${result.error} (${result.status})"
                            }
                            is SegmentSyncResult.AuthHalt -> {
                                store.advanceState(segment.id, QueueEvent.MARK_FAILED)
                                store.recordFailure(segment.id, result.status, "auth halted")
                                watchFailed = true
                                halted = haltsDrain(result)
                                lastFailureAt = now()
                                lastErrorReason = "auth halted (${result.status})"
                            }
                            is SegmentSyncResult.NeedsAttention -> {
                                store.advanceState(segment.id, QueueEvent.MARK_FAILED)
                                store.recordFailure(segment.id, null, result.error)
                                watchFailed = true
                            }
                        }
                        if (watchFailed) break
                    }
                }
                if (halted || watchFailed) break
            }
            if (halted || pairingLeft || watchFailed) break
        }
    }

    val pendingAfter = DELIVERY_STREAMS.sumOf { store.pendingCount(it, homeInstanceId) }
    val cleanDrain = !halted && !failedThisRun && !watchFailed && !pairingLeft && pendingAfter == 0
    val workOutcome = when {
        halted -> SyncOutcome.FAILURE
        failedThisRun || watchFailed -> SyncOutcome.RETRY
        pairingLeft -> SyncOutcome.RETRY
        dueRemaining || watchDueRemaining -> SyncOutcome.RETRY
        else -> SyncOutcome.SUCCESS
    }
    val lastSuccessAt = advanceLastSuccess(priorLastSuccessAt, cleanDrain, now())
    store.upsertSyncState(nextSyncState(pendingAfter, lastSuccessAt, lastFailureAt))
    return DrainReport(workOutcome, cleanDrain, failedThisRun, lastErrorReason, halted = halted)
}

private fun drainActionId(action: DrainAction): String =
    when (action) {
        is DrainAction.Skip -> action.id
        is DrainAction.Upload -> action.id
    }

private fun claimForUpload(
    store: DrainStore,
    segment: SegmentRow,
    log: (String, Throwable?) -> Unit,
): Boolean =
    try {
        when (segment.state) {
            QueueState.SEALED -> store.advanceState(segment.id, QueueEvent.START_UPLOAD)
            QueueState.FAILED -> store.advanceState(segment.id, QueueEvent.RETRY)
            QueueState.UPLOADING -> {
                store.advanceState(segment.id, QueueEvent.MARK_FAILED)
                store.advanceState(segment.id, QueueEvent.RETRY)
            }
            else -> error("segment is not drainable: ${segment.id} ${segment.state}")
        }
        true
    } catch (e: Exception) {
        log("claim failed ${segment.id}", e)
        false
    }

private fun markPayloadFailed(store: DrainStore, segment: SegmentRow, reason: String) {
    store.advanceState(segment.id, QueueEvent.MARK_FAILED)
    store.recordFailure(segment.id, null, reason)
}

/**
 * Called once the journal is known to hold [segment]. Returns null when the segment is done, or
 * the failure reason when its local directory cannot be proven to be its own copy: the segment is
 * then FAILED so the normal backoff paces the next attempt instead of every drain re-sending it.
 * A directory that is already gone leaves nothing to prove, so the segment finishes.
 */
private fun confirmThenRemove(
    store: DrainStore,
    finisher: ConfirmedCopyFinisher,
    segment: SegmentRow,
    log: (String, Throwable?) -> Unit,
    receiptCurrent: () -> Boolean,
): String? {
    val refusal = finisher.confirmationRefusal(segment)
    if (refusal != null && refusal != JournalCachePathRefusal.MISSING_DIRECTORY) {
        val reason = "local copy unproven: ${refusal.name.lowercase()}"
        log("confirmed copy refused ${segment.id} $refusal", null)
        store.advanceState(segment.id, QueueEvent.MARK_FAILED)
        store.recordFailure(segment.id, null, reason)
        return reason
    }
    // A keyed admission may have retired while the upload or local check ran.
    // Leave the row recoverable by the next drain, including a watch upload.
    if (!receiptCurrent()) return "admission changed"
    store.advanceState(segment.id, QueueEvent.MARK_UPLOADED)
    store.recordUploaded(segment.id)
    finisher.finishUploaded(segment.id)
    return null
}
