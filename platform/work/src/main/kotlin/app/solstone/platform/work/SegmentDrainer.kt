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
import app.solstone.platform.persistence.room.calendarDeliveryLock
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
    fun calendarHeld(): Boolean = false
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
    override fun calendarHeld() = dao.calendarHeld()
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
    onTakenIn: () -> Unit = {},
): DrainReport {
    val syncState = store.syncState()
    val priorLastSuccessAt = syncState?.lastSuccessAt
    val state = DrainRunState(lastFailureAt = syncState?.lastFailureAt)
    // A segment sealed while this run drains goes out in the same run: each pass re-reads what is
    // due, skipping what this run already took, until nothing new is due, a pass fails, or the cap
    // is spent. Sealing also asks for a sync, but that request is dropped while this one runs.
    val taken = mutableSetOf<String>()
    val held = mutableSetOf<String>()
    var failedThisRun = false
    var dueRemaining = false
    while (!state.halted && !failedThisRun && !state.pairingLeft) {
        val calendarAllowed = postCalendar && !store.calendarHeld()
        val due = dueSegments(store, now(), homeInstanceId)
            .filter { it.id !in taken && it.id !in held }
            .filter { calendarAllowed || it.stream != CALENDAR_STREAM }
            .filter { it.stream != OBSIDIAN_STREAM || (postObsidian && obsidianCurrent()) }
            .filter { it.stream != SCREENSHOTS_STREAM || (postScreenshots && screenshotsCurrent(null)) }
        if (due.isEmpty()) break
        val selected = due.take(DRAIN_SEGMENT_CAP - taken.size)
        dueRemaining = due.size > selected.size
        if (selected.isEmpty()) break
        taken += selected.map { it.id }

        val batches = selected.groupBy { it.day }.entries.map { it.key to it.value }
        if (drainBatches(
                batches = batches,
                isWatch = false,
                state = state,
                taken = taken,
                held = held,
                store = store,
                reconcile = reconcile,
                ingest = ingest,
                openPayload = openPayload,
                now = now,
                log = log,
                finisher = finisher,
                readStoredZone = readStoredZone,
                pairingCurrent = pairingCurrent,
                homeInstanceId = homeInstanceId,
                receiptCurrent = receiptCurrent,
                obsidianCurrent = obsidianCurrent,
                screenshotsCurrent = screenshotsCurrent,
                onTakenIn = onTakenIn,
            )
        ) {
            failedThisRun = true
        }

        if (dueRemaining && taken.size == DRAIN_SEGMENT_CAP) break
    }

    var watchFailed = false
    var watchDueRemaining = false
    if (!state.halted && !state.pairingLeft) {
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
        watchFailed = drainBatches(
            batches = watchBatches.map { it.first().day to it },
            isWatch = true,
            state = state,
            taken = taken,
            held = held,
            store = store,
            reconcile = reconcile,
            ingest = ingest,
            openPayload = openPayload,
            now = now,
            log = log,
            finisher = finisher,
            readStoredZone = readStoredZone,
            pairingCurrent = pairingCurrent,
            homeInstanceId = homeInstanceId,
            receiptCurrent = receiptCurrent,
            obsidianCurrent = obsidianCurrent,
            screenshotsCurrent = screenshotsCurrent,
            onTakenIn = onTakenIn,
        )
    }

    val anyFailed = failedThisRun || watchFailed
    val pendingAfter = DELIVERY_STREAMS.sumOf { store.pendingCount(it, homeInstanceId) }
    val cleanDrain = !state.halted && !anyFailed && !state.pairingLeft && pendingAfter == 0
    val workOutcome = when {
        state.halted -> SyncOutcome.FAILURE
        anyFailed -> SyncOutcome.RETRY
        state.pairingLeft -> SyncOutcome.RETRY
        dueRemaining || watchDueRemaining -> SyncOutcome.RETRY
        else -> SyncOutcome.SUCCESS
    }
    val lastSuccessAt = advanceLastSuccess(priorLastSuccessAt, cleanDrain, now())
    store.upsertSyncState(nextSyncState(pendingAfter, lastSuccessAt, state.lastFailureAt))
    return DrainReport(workOutcome, cleanDrain, anyFailed, state.lastErrorReason, halted = state.halted)
}

private class DrainRunState(
    var halted: Boolean = false,
    // The owner can unpair while this run drains. The pairing is checked again before every
    // journal request that carries segment material, so a run stops at the journal the owner
    // left instead of finishing its batch there. Nothing is marked: the rows wait, unbound, for
    // the next journal the owner pairs and confirms.
    var pairingLeft: Boolean = false,
    var lastFailureAt: Long? = null,
    var lastErrorReason: String? = null,
)

private fun drainBatches(
    batches: List<Pair<String, List<SegmentRow>>>,
    isWatch: Boolean,
    state: DrainRunState,
    taken: MutableSet<String>,
    held: MutableSet<String>,
    store: DrainStore,
    reconcile: (List<BundleManifest>, String) -> List<ReconcileVerdict>,
    ingest: (BundleManifest, (BundleFile) -> InputStream) -> List<IngestOutcome>,
    openPayload: (SegmentRow, BundleFile) -> InputStream,
    now: () -> Long,
    log: (String, Throwable?) -> Unit,
    finisher: ConfirmedCopyFinisher,
    readStoredZone: (SegmentRow) -> StoredSegmentZone?,
    pairingCurrent: () -> Boolean,
    homeInstanceId: String?,
    receiptCurrent: () -> Boolean,
    obsidianCurrent: () -> Boolean,
    screenshotsCurrent: (String?) -> Boolean,
    onTakenIn: () -> Unit,
): Boolean {
    var failed = false
    val logPrefix = if (isWatch) "watch " else ""
    for ((day, daySegments) in batches) {
        if (!pairingCurrent()) {
            state.pairingLeft = true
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
            log("reconcile ${logPrefix}auth halt day=$day", e)
            failed = true
            state.halted = true
            break
        } catch (e: ReconcileUnavailableException) {
            log("reconcile ${logPrefix}unavailable day=$day", e)
            failed = true
            if (isWatch) break else continue
        } catch (e: IOException) {
            log("reconcile ${logPrefix}io day=$day", e)
            failed = true
            if (isWatch) break else continue
        }
        val actions = planDayDrain(verdicts, daySegments).associateBy(::drainActionId)

        for (segment in daySegments) {
            if (!pairingCurrent()) {
                state.pairingLeft = true
                break
            }
            val manifest = manifests.getValue(segment)
            if (!isWatch) {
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
                        state.pairingLeft = true
                        break
                    }
                }
            }
            val calendar = segment.stream == CALENDAR_STREAM
            if (calendar) calendarDeliveryLock.lock()
            try {
                if (calendar && (store.calendarHeld() || store.segmentRow(segment.id)?.state == QueueState.EVICTED)) {
                    taken.remove(segment.id)
                    held.add(segment.id)
                    continue
                }
                // The owner may have left this journal while we waited for cleanup.
                if (calendar && !pairingCurrent()) {
                    state.pairingLeft = true
                    break
                }
                if (!claimForUpload(store, segment, log)) {
                    failed = true
                    if (isWatch) break else continue
                }
                store.recordAttempt(segment.id, nextAttemptCount(segment, homeInstanceId), now(), homeInstanceId)

                when (actions.getValue(segment.id)) {
                    is DrainAction.Skip -> {
                        val reason = confirmThenRemove(store, finisher, segment, log, receiptCurrent)
                        if (reason == null) {
                            onTakenIn()
                        } else {
                            failed = true
                            state.lastFailureAt = now()
                            state.lastErrorReason = reason
                        }
                    }
                    is DrainAction.Upload -> {
                        val stored = readStoredZone(segment)
                        val uploading = stored?.let {
                            if (isWatch) {
                                manifest.copy(zoneId = it.zoneId, utcOffsetSeconds = it.utcOffsetSeconds)
                            } else {
                                manifest.copy(
                                    zoneId = it.zoneId,
                                    utcOffsetSeconds = it.utcOffsetSeconds,
                                    screenshotCapturedAt = it.screenshotCapturedAt,
                                    screenshotTakenFrom = it.screenshotTakenFrom,
                                )
                            }
                        } ?: manifest
                        // The switch can be saved while we claim a row or read its manifest.
                        if (calendar && store.calendarHeld()) {
                            store.advanceState(segment.id, QueueEvent.MARK_FAILED)
                            continue
                        }
                        if (calendar && !pairingCurrent()) {
                            store.advanceState(segment.id, QueueEvent.MARK_FAILED)
                            state.pairingLeft = true
                            break
                        }
                        var tookIn = false
                        val result = try {
                            val outcomes = ingest(uploading) { file -> openPayload(segment, file) }
                            tookIn = outcomes.any(::journalTookIn)
                            resolveIngestOutcomes(uploading, outcomes)
                        } catch (e: RelayWebSocketClosedException) {
                            throw e
                        } catch (e: FileNotFoundException) {
                            val reason = "payload missing"
                            log("${logPrefix}payload missing ${segment.id}", e)
                            markPayloadFailed(store, segment, reason)
                            failed = true
                            state.lastFailureAt = now()
                            state.lastErrorReason = reason
                            if (isWatch) break else continue
                        } catch (e: IllegalArgumentException) {
                            val reason = "payload unreadable"
                            log("${logPrefix}payload unreadable ${segment.id}", e)
                            markPayloadFailed(store, segment, reason)
                            failed = true
                            state.lastFailureAt = now()
                            state.lastErrorReason = reason
                            if (isWatch) break else continue
                        } catch (e: IOException) {
                            log("${logPrefix}ingest io ${segment.id}", e)
                            resolveIoError()
                        }

                        when (result) {
                            is SegmentSyncResult.Uploaded,
                            is SegmentSyncResult.JournalRemoved -> {
                                val reason = confirmThenRemove(store, finisher, segment, log, receiptCurrent)
                                if (reason != null) {
                                    failed = true
                                    state.lastFailureAt = now()
                                    state.lastErrorReason = reason
                                } else if (tookIn) {
                                    onTakenIn()
                                }
                            }
                            is SegmentSyncResult.Retry -> {
                                store.advanceState(segment.id, QueueEvent.MARK_FAILED)
                                store.recordFailure(segment.id, result.status, result.error)
                                failed = true
                                state.lastFailureAt = now()
                                state.lastErrorReason = result.error + (result.status?.let { " ($it)" } ?: "")
                            }
                            is SegmentSyncResult.HardFail -> {
                                store.advanceState(segment.id, QueueEvent.MARK_FAILED)
                                store.recordFailure(segment.id, result.status, result.error)
                                failed = true
                                state.lastFailureAt = now()
                                state.lastErrorReason = "${result.error} (${result.status})"
                            }
                            is SegmentSyncResult.AuthHalt -> {
                                store.advanceState(segment.id, QueueEvent.MARK_FAILED)
                                store.recordFailure(segment.id, result.status, "auth halted")
                                failed = true
                                state.halted = haltsDrain(result)
                                state.lastFailureAt = now()
                                state.lastErrorReason = "auth halted (${result.status})"
                            }
                            is SegmentSyncResult.NeedsAttention -> {
                                store.advanceState(segment.id, QueueEvent.MARK_FAILED)
                                store.recordFailure(segment.id, null, result.error)
                                if (isWatch) failed = true
                            }
                        }
                    }
                }

                if (state.halted || (isWatch && failed)) break
            } finally {
                if (calendar) calendarDeliveryLock.unlock()
            }
        }

        if (state.halted || state.pairingLeft || (isWatch && failed)) break
    }
    return failed
}

/**
 * A segment can also finish when the journal took none of it: it is being removed there, or there
 * was nothing to send. Neither put anything in the journal.
 */
private fun journalTookIn(outcome: IngestOutcome): Boolean = when (outcome) {
    is IngestOutcome.Accepted, is IngestOutcome.Duplicate, is IngestOutcome.Collision -> true
    else -> false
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
