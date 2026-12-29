// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.observer.MobileImportClient
import app.solstone.core.observer.MobileImportFile
import app.solstone.core.observer.MobileImportInspectOutcome
import app.solstone.core.observer.MobileImportItem
import app.solstone.core.observer.MobileImportOutcome
import app.solstone.core.observer.MobileImportRecentOutcome
import app.solstone.core.observer.MobileImportSource
import app.solstone.core.observer.MobileImportText
import app.solstone.core.observer.RESUMABLE_UPLOAD_PHASE_CHECKING
import app.solstone.core.observer.RESUMABLE_UPLOAD_PHASE_PAUSED
import app.solstone.core.observer.RESUMABLE_UPLOAD_PHASE_SENDING
import app.solstone.core.observer.ResumableChunkOutcome
import app.solstone.core.observer.ResumableCommitOutcome
import app.solstone.core.observer.ResumableConfigOutcome
import app.solstone.core.observer.ResumableCreateOutcome
import app.solstone.core.observer.ResumableStatusOutcome
import app.solstone.core.observer.ResumableUploadConfig
import app.solstone.core.observer.ResumableUploadCreateRequest
import app.solstone.core.observer.abortUpload
import app.solstone.core.observer.commitUpload
import app.solstone.core.observer.createUpload
import app.solstone.core.observer.resumableConfig
import app.solstone.core.observer.uploadChunk
import app.solstone.core.observer.uploadStatus
import app.solstone.core.pl.PlHttpClient
import app.solstone.platform.persistence.room.ImportCandidate
import app.solstone.platform.persistence.room.ImportChange
import app.solstone.platform.persistence.room.ImportCustodyStore
import app.solstone.platform.persistence.room.ImportItemDescriptor
import app.solstone.platform.persistence.room.ImportRecentReceiptOutcome
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import app.solstone.core.rust.ImportRules

/** How many distinct imports one sync run takes on, across all its transport attempts. */
internal const val IMPORTS_PER_RUN = 16

/**
 * WorkManager execution window budget for chunked resumable continuation (7 minutes, safely inside
 * WorkManager's 10-minute window on API 26–33 and fallback paths).
 */
internal const val WORKMANAGER_IMPORT_BUDGET_MS = 7L * 60L * 1000L

private const val MAX_CHUNK_CHECKSUM_RETRIES = 3
private const val MAX_OFFSET_RESYNC_ATTEMPTS = 5
private const val MAX_COMMIT_INCOMPLETE_RESYNCS = 2

/**
 * What one sync run has done with imports so far, carried across its transport attempts (direct,
 * then relay), so an item retried on direct is tried again on relay without counting twice, and
 * the cap holds for the whole run.
 */
internal class ImportRun(
    private val cap: Int = IMPORTS_PER_RUN,
    val retried: MutableSet<String> = linkedSetOf(),
) {
    val selected = linkedSetOf<String>()

    /** The last import stage finished without a retry or a refusal and took every item it could. */
    var stageClean = false

    /** The last stage stopped at the cap with more eligible items waiting. */
    var stoppedByCap = false

    /** The last stage yielded cleanly between chunks at the worker time budget to continue in a follow-up run. */
    var yieldedByBudget = false

    fun mayTake(id: String): Boolean = id in selected || selected.size < cap
}

internal enum class ImportStageResult {
    /** Every item it took was delivered, refused, saved, or yielded cleanly at the time budget. */
    CLEAN,

    /** At least one item should be tried again (on fallback, or by a later run). */
    RETRY,

    /** The journal refused this pairing; the run stops. */
    AUTH_STOP,

    /** The pairing changed during the stage; the run stops sending. */
    PAIRING_LEFT,

    /** The journal's version doesn't take imports yet, or isn't known; nothing was sent. */
    HELD,
}

enum class ImportReconcileOutcome {
    /** Reconciled every ready-to-review candidate cleanly (or none were waiting). */
    CLEAN,

    /** At least one candidate hit a transient/transport failure; fallback transport may retry. */
    TRANSIENT,

    /** The journal refused this pairing (401/403); batch halted without deleting bytes. */
    AUTH_STOP,

    /** The pairing changed during reconciliation. */
    PAIRING_LEFT,
}

data class ImportRecentReconcileResult(
    val outcome: ImportReconcileOutcome,
    val changed: Boolean,
)

/**
 * Reconcile up to 5 visible recent receipts for [instanceId] via `GET /app/import/api/<id>`.
 *
 * Only transport/connection failures report [ImportReconcileOutcome.TRANSIENT] (for direct/relay
 * failover); per-item HTTP 5xx or malformed answers leave that receipt untouched without failing
 * over a healthy link.
 */
fun reconcileRecentReceipts(
    http: PlHttpClient,
    store: ImportCustodyStore,
    instanceId: String,
    pairingCurrent: () -> Boolean,
    log: (String, Throwable?) -> Unit = { _, _ -> },
    client: (PlHttpClient) -> MobileImportClient = ::MobileImportClient,
): ImportRecentReconcileResult {
    if (!pairingCurrent()) return ImportRecentReconcileResult(ImportReconcileOutcome.PAIRING_LEFT, changed = false)
    val candidates = store.recentReceiptCandidates(instanceId)
    if (candidates.isEmpty()) return ImportRecentReconcileResult(ImportReconcileOutcome.CLEAN, changed = false)
    val wire = client(http)
    var anyTransportFailure = false
    var changed = false
    for (candidate in candidates) {
        if (!pairingCurrent()) return ImportRecentReconcileResult(ImportReconcileOutcome.PAIRING_LEFT, changed = changed)
        val outcome = try {
            wire.inspectRecentOutcome(candidate.importId)
        } catch (e: Exception) {
            log("recent import ${candidate.id} reconcile threw", e)
            MobileImportRecentOutcome.TransportFailed("threw-${e.javaClass.simpleName}")
        }
        if (!pairingCurrent()) return ImportRecentReconcileResult(ImportReconcileOutcome.PAIRING_LEFT, changed = changed)
        when (outcome) {
            MobileImportRecentOutcome.Completed -> {
                if (store.updateRecentReceiptOutcome(candidate.id, candidate.importId, candidate.instanceId, ImportRecentReceiptOutcome.COMPLETED)) {
                    changed = true
                }
            }
            MobileImportRecentOutcome.Failed -> {
                if (store.updateRecentReceiptOutcome(candidate.id, candidate.importId, candidate.instanceId, ImportRecentReceiptOutcome.FAILED)) {
                    changed = true
                }
            }
            MobileImportRecentOutcome.Arrived,
            MobileImportRecentOutcome.Cleared,
            -> {
                if (store.updateRecentReceiptOutcome(candidate.id, candidate.importId, candidate.instanceId, ImportRecentReceiptOutcome.ARRIVED)) {
                    changed = true
                }
            }
            MobileImportRecentOutcome.AuthStop -> {
                return ImportRecentReconcileResult(ImportReconcileOutcome.AUTH_STOP, changed = changed)
            }
            is MobileImportRecentOutcome.TransportFailed -> {
                anyTransportFailure = true
            }
            is MobileImportRecentOutcome.ItemTransient -> Unit
        }
    }
    val finalOutcome = if (anyTransportFailure) ImportReconcileOutcome.TRANSIENT else ImportReconcileOutcome.CLEAN
    return ImportRecentReconcileResult(finalOutcome, changed = changed)
}

/**
 * Safely reconcile `ready_to_review` items for [instanceId] via `GET /app/import/api/<id>`.
 *
 * Preconditions (paired, mark-confirmed, not pairing-refused) are enforced by the caller.
 * First resets any `ready_to_review` / `review_expired` items belonging to a different journal
 * instance back to `pending` so Journal B is never queried with Journal A's `import_id`.
 * Never logs raw filenames or file paths.
 */
fun reconcileReadyToReviewImports(
    http: PlHttpClient,
    store: ImportCustodyStore,
    instanceId: String,
    pairingCurrent: () -> Boolean,
    log: (String, Throwable?) -> Unit = { _, _ -> },
    client: (PlHttpClient) -> MobileImportClient = ::MobileImportClient,
): ImportReconcileOutcome {
    if (!pairingCurrent()) return ImportReconcileOutcome.PAIRING_LEFT
    store.resetReviewItemsForInstanceChange(instanceId)
    store.resetUploadSessionsForInstanceChange(instanceId)
    val candidates = store.reviewCandidates(instanceId)
    if (candidates.isEmpty()) return ImportReconcileOutcome.CLEAN
    val wire = client(http)
    var anyTransient = false
    try {
        for (candidate in candidates) {
            if (!pairingCurrent()) return ImportReconcileOutcome.PAIRING_LEFT
            val outcome = try {
                wire.inspect(candidate.importId)
            } catch (e: Exception) {
                log("import ${candidate.id} reconcile threw", e)
                MobileImportInspectOutcome.Transient("threw-${e.javaClass.simpleName}")
            }
            if (!pairingCurrent()) return ImportReconcileOutcome.PAIRING_LEFT
            when (outcome) {
                MobileImportInspectOutcome.Confirmed -> {
                    store.reconcileConfirmed(candidate.id, candidate.importId, candidate.instanceId)
                }
                MobileImportInspectOutcome.StillWaiting -> Unit
                MobileImportInspectOutcome.Expired -> {
                    store.reconcileExpired(candidate.id, candidate.importId, candidate.instanceId)
                }
                MobileImportInspectOutcome.AuthStop -> return ImportReconcileOutcome.AUTH_STOP
                is MobileImportInspectOutcome.Transient -> {
                    anyTransient = true
                }
            }
        }
    } finally {
        runCatching { store.finish() }.onFailure { log("finishing reconciled imports failed", it) }
    }
    return if (anyTransient) ImportReconcileOutcome.TRANSIENT else ImportReconcileOutcome.CLEAN
}

/**
 * Whether [candidate] can be sent to a journal at [journalVersion] without losing its caption.
 * An item already saved at this journal (`progress != null`) finishes its `start` regardless so
 * a half-finished exchange never wedges.
 */
internal fun isImportDeliverable(candidate: ImportCandidate, journalVersion: String): Boolean =
    candidate.progress != null || !candidate.hasCaption || journalSupportsImportCaptions(journalVersion)

/** Whether any currently eligible item matching [candidateFilter] can be delivered to [journalVersion] right now. */
internal fun hasDeliverableImports(
    store: ImportCustodyStore,
    instanceId: String,
    journalVersion: String,
    now: Long,
    candidateFilter: (ImportCandidate) -> Boolean = { true },
): Boolean = store.eligible(instanceId, journalVersion, now, Int.MAX_VALUE)
    .any { candidateFilter(it) && isImportDeliverable(it, journalVersion) }

/**
 * Delay (in ms, >= 1) until the earliest deliverable import waiting in retry backoff at
 * [instanceId] matching [candidateFilter] becomes due for [journalVersion], or null when none is
 * waiting in backoff or [gate] does not allow imports.
 */
internal fun nextImportRetryDelayMs(
    store: ImportCustodyStore,
    instanceId: String,
    journalVersion: String,
    gate: ImportVersionGate,
    now: Long,
    candidateFilter: (hasSavedProgress: Boolean, byteSize: Long, resumableForInstance: Boolean) -> Boolean = { _, _, _ -> true },
): Long? {
    if (gate != ImportVersionGate.SUPPORTED) return null
    val earliest = store.earliestBackoffAtMatching(instanceId, now) { hasCaption, hasSavedProgress, byteSize, resumableForInstance ->
        candidateFilter(hasSavedProgress, byteSize, resumableForInstance) &&
            (hasSavedProgress || !hasCaption || journalSupportsImportCaptions(journalVersion))
    } ?: return null
    return (earliest - now).coerceAtLeast(1L)
}

/**
 * Deliver held imports to the paired journal, oldest first, within [run]'s cap. Each item's
 * exchange is marked in the store so the owner can't remove it mid-flight, and each answer is
 * recorded and the exchange ended under the store lock.
 *
 * Files at or above the journal-advertised `threshold_bytes` use resumable chunked uploads
 * (`/app/import/api/uploads*`) with whole-file and per-chunk SHA-256 verification and confirmed
 * `next_offset` resumption. Smaller files and older journals keep `/app/import/api/save`.
 */
internal fun deliverImports(
    http: PlHttpClient,
    store: ImportCustodyStore,
    run: ImportRun,
    instanceId: String,
    journalVersion: String,
    gate: ImportVersionGate,
    pairingCurrent: () -> Boolean,
    now: () -> Long,
    log: (String, Throwable?) -> Unit,
    diag: (String) -> Unit = {},
    client: (PlHttpClient) -> MobileImportClient = ::MobileImportClient,
    clientCertFingerprint: String = "",
    resumableConfigProvider: ((MobileImportClient) -> ResumableConfigOutcome)? = null,
    onObservedThreshold: ((Long) -> Unit)? = null,
    shouldYield: () -> Boolean = { false },
    candidateFilter: (ImportCandidate) -> Boolean = { true },
    monotonicNanos: () -> Long = System::nanoTime,
): ImportStageResult {
    if (gate != ImportVersionGate.SUPPORTED) return ImportStageResult.HELD
    if (pairingCurrent()) {
        store.resetReviewItemsForInstanceChange(instanceId)
        store.resetUploadSessionsForInstanceChange(instanceId)
    }
    val wire = client(http)
    val candidates = store.eligible(instanceId, journalVersion, now(), Int.MAX_VALUE)
    var anyRetry = false
    var anyHeldForVersion = false
    var attempted = 0
    var result = ImportStageResult.CLEAN
    run.stoppedByCap = false
    run.yieldedByBudget = false

    var attachedNoteSupport: Boolean? = null
    var cachedConfigOutcome: ResumableConfigOutcome? = null
    val probeResumableConfig: () -> ResumableConfigOutcome = {
        cachedConfigOutcome ?: run {
            val probed = if (resumableConfigProvider != null) {
                resumableConfigProvider(wire)
            } else {
                wire.resumableConfig(clientCertFingerprint)
            }
            if (probed is ResumableConfigOutcome.Supported) {
                runCatching { onObservedThreshold?.invoke(probed.config.thresholdBytes) }
            }
            if (probed !is ResumableConfigOutcome.Retry) {
                cachedConfigOutcome = probed
            }
            probed
        }
    }

    try {
        for (candidate in candidates) {
            if (!candidateFilter(candidate)) continue
            if (!isImportDeliverable(candidate, journalVersion)) {
                anyHeldForVersion = true
                continue
            }
            if (shouldYield()) {
                run.yieldedByBudget = true
                break
            }
            if (candidate.attachedNote && candidate.progress == null) {
                if (!pairingCurrent()) return ImportStageResult.PAIRING_LEFT
                if (attachedNoteSupport == null) {
                    val status = try {
                        app.solstone.core.pl.readSystemStatus(http, clientCertFingerprint)
                    } catch (_: java.io.IOException) { null }
                    if (status?.status == 401 || status?.status == 403) return ImportStageResult.AUTH_STOP
                    attachedNoteSupport = status?.let {
                        app.solstone.core.pl.parseJournalCapability(it.status, it.bodyText(), "attached_note_import")
                    }
                }
                if (!pairingCurrent()) return ImportStageResult.PAIRING_LEFT
                if (attachedNoteSupport == null) {
                    anyRetry = true
                    continue
                }
                if (attachedNoteSupport == false) {
                    if (store.beginExchange(candidate.id, instanceId, journalVersion) == ImportChange.DONE) {
                        if (store.recordAttention(candidate.id, "", "attached_note_update", null, instanceId, journalVersion) != ImportChange.DONE) anyRetry = true
                    }
                    anyHeldForVersion = true
                    continue
                }
            }
            if (!run.mayTake(candidate.id)) {
                run.stoppedByCap = true
                break
            }
            if (!pairingCurrent()) {
                result = ImportStageResult.PAIRING_LEFT
                break
            }
            if (store.beginExchange(candidate.id, instanceId, journalVersion) != ImportChange.DONE) continue
            attempted++
            run.selected.add(candidate.id)
            val retrying = run.retried.remove(candidate.id)
            val retried = { stage: String, cause: String ->
                runCatching { diag(importRetryLine(candidate.id, stage, cause)) }
                Unit
            }
            val step = try {
                deliverOne(
                    wire = wire,
                    store = store,
                    id = candidate.id,
                    retrying = retrying,
                    monotonicNanos = monotonicNanos,
                    saved = candidate.progress?.let { it.path to it.timestamp },
                    instanceId = instanceId,
                    journalVersion = journalVersion,
                    pairingCurrent = pairingCurrent,
                    probeResumableConfig = probeResumableConfig,
                    shouldYield = shouldYield,
                    retried = retried,
                )
            } catch (t: Throwable) {
                log("import ${candidate.id} failed; retry", t)
                retried("exchange", "threw-" + t.javaClass.simpleName.ifEmpty { "Throwable" })
                ItemStep.RETRY
            } finally {
                store.endExchange(candidate.id)
            }
            when (step) {
                ItemStep.DONE -> Unit
                ItemStep.YIELDED -> {
                    run.yieldedByBudget = true
                    break
                }
                ItemStep.RETRY -> {
                    run.retried.add(candidate.id)
                    anyRetry = true
                }
                ItemStep.AUTH_STOP -> {
                    result = ImportStageResult.AUTH_STOP
                    break
                }
                ItemStep.PAIRING_LEFT -> {
                    result = ImportStageResult.PAIRING_LEFT
                    break
                }
            }
        }
    } finally {
        runCatching { store.finish() }.onFailure { log("finishing delivered imports failed", it) }
    }
    if (result == ImportStageResult.CLEAN && anyHeldForVersion && attempted == 0) {
        run.stageClean = false
        return ImportStageResult.HELD
    }
    if (result == ImportStageResult.CLEAN && anyRetry) result = ImportStageResult.RETRY
    run.stageClean = result == ImportStageResult.CLEAN
    return result
}

/**
 * Record backoff for every item this run tried and could not deliver, once the whole run (all its
 * transports) is over, so a retry on direct doesn't keep the same item from relay.
 */
internal fun recordImportRetries(store: ImportCustodyStore, run: ImportRun, instanceId: String, now: Long) {
    for (id in run.retried) {
        store.markRetry(id, instanceId, now)
    }
}

/** One owner event-log line for an import left to retry. The id is the device's own random one. */
internal fun importRetryLine(id: String, stage: String, cause: String): String =
    "kind=import id=$id step=$stage outcome=retry cause=$cause"

private enum class ItemStep { DONE, RETRY, AUTH_STOP, PAIRING_LEFT, YIELDED }

private fun deliverOne(
    wire: MobileImportClient,
    store: ImportCustodyStore,
    id: String,
    retrying: Boolean,
    monotonicNanos: () -> Long,
    saved: Pair<String, String>?,
    instanceId: String,
    journalVersion: String,
    pairingCurrent: () -> Boolean,
    probeResumableConfig: () -> ResumableConfigOutcome,
    shouldYield: () -> Boolean,
    retried: (stage: String, cause: String) -> Unit,
): ItemStep {
    if (saved == null) {
        val descriptor = store.item(id) ?: return ItemStep.RETRY
        if (descriptor.captionUnreadable) {
            return if (store.markLocalUnreadable(id) == ImportChange.DONE) ItemStep.DONE else ItemStep.RETRY
        }
        if (descriptor.payloadKind == "file") {
            when (val configOutcome = probeResumableConfig()) {
                ResumableConfigOutcome.AuthStop -> return ItemStep.AUTH_STOP
                is ResumableConfigOutcome.Retry -> {
                    retried("resumable-config", configOutcome.cause)
                    return ItemStep.RETRY
                }
                ResumableConfigOutcome.Unsupported -> {
                    // Older journal without resumable uploads: keep /save path unchanged.
                }
                is ResumableConfigOutcome.Supported -> {
                    val hasExistingSession = descriptor.uploadId != null && descriptor.uploadInstanceId == instanceId
                    if (descriptor.size >= configOutcome.config.thresholdBytes || hasExistingSession) {
                        return deliverResumable(
                            wire = wire,
                            store = store,
                            descriptor = descriptor,
                            retrying = retrying || descriptor.retryingUpload,
                            monotonicNanos = monotonicNanos,
                            config = configOutcome.config,
                            instanceId = instanceId,
                            journalVersion = journalVersion,
                            pairingCurrent = pairingCurrent,
                            shouldYield = shouldYield,
                            retried = retried,
                        )
                    }
                }
            }
        }
        return saveAndStart(wire, store, descriptor, instanceId, journalVersion, pairingCurrent, retried)
    }
    return startSaved(wire, store, id, saved.first, saved.second, instanceId, journalVersion, pairingCurrent, retried, persist = false)
}

private fun stopped(store: ImportCustodyStore, id: String, pairingCurrent: () -> Boolean): ItemStep? {
    if (store.isCancelRequested(id)) {
        store.completeCancelled(id)
        return ItemStep.DONE
    }
    return if (pairingCurrent()) null else ItemStep.PAIRING_LEFT
}

private fun saveAndStart(
    wire: MobileImportClient, store: ImportCustodyStore, descriptor: ImportItemDescriptor,
    instanceId: String, journalVersion: String, pairingCurrent: () -> Boolean, retried: (String, String) -> Unit,
): ItemStep {
    val id = descriptor.id
    stopped(store, id, pairingCurrent)?.let { return it }
    val outcome = save(wire, descriptor)
    // A proved delivery belongs to the journal that accepted this item, even after re-pairing.
    if (outcome !is MobileImportOutcome.Delivered || store.isCancelRequested(id)) {
        stopped(store, id, pairingCurrent)?.let { return it }
    }
    return when (outcome) {
        is MobileImportOutcome.Saved ->
            startSaved(wire, store, id, outcome.path, outcome.timestamp, instanceId, journalVersion, pairingCurrent, retried)
        else -> settle(store, id, outcome, instanceId, journalVersion) { retried("save", it) }
    }
}

private fun startSaved(
    wire: MobileImportClient, store: ImportCustodyStore, id: String, path: String, timestamp: String,
    instanceId: String, journalVersion: String, pairingCurrent: () -> Boolean, retried: (String, String) -> Unit,
    persist: Boolean = true,
): ItemStep {
    stopped(store, id, pairingCurrent)?.let { return it }
    if (persist) {
        when (store.recordSaved(id, path, timestamp, instanceId)) {
            ImportChange.DONE -> Unit
            ImportChange.GONE -> return ItemStep.DONE
            else -> {
                retried("save", "receipt_write_failed")
                return ItemStep.RETRY
            }
        }
    }
    stopped(store, id, pairingCurrent)?.let { return it }
    val outcome = wire.start(path, timestamp, id)
    // A proved delivery belongs to the journal that accepted this item, even after re-pairing.
    if (outcome !is MobileImportOutcome.Delivered || store.isCancelRequested(id)) {
        stopped(store, id, pairingCurrent)?.let { return it }
    }
    return settle(store, id, outcome, instanceId, journalVersion) { retried("start", it) }
}

private fun deliverResumable(
    wire: MobileImportClient,
    store: ImportCustodyStore,
    descriptor: ImportItemDescriptor,
    retrying: Boolean,
    monotonicNanos: () -> Long,
    config: ResumableUploadConfig,
    instanceId: String,
    journalVersion: String,
    pairingCurrent: () -> Boolean,
    shouldYield: () -> Boolean,
    retried: (stage: String, cause: String) -> Unit,
): ItemStep {
    val id = descriptor.id
    val totalBytes = descriptor.size
    if (totalBytes <= 0L || !Files.isRegularFile(descriptor.payloadPath, NOFOLLOW_LINKS)) {
        store.markLocalUnreadable(id, "local copy unreadable")
        return ItemStep.DONE
    }
    val actualSize = try {
        Files.size(descriptor.payloadPath)
    } catch (e: IOException) {
        store.markLocalUnreadable(id, e.message)
        return ItemStep.DONE
    }
    if (actualSize != totalBytes) {
        store.markLocalUnreadable(id, "local copy size changed")
        return ItemStep.DONE
    }

    if (store.isCancelRequested(id)) {
        abortIfKnown(wire, descriptor, instanceId, pairingCurrent)
        store.completeCancelled(id)
        return ItemStep.DONE
    }
    if (!pairingCurrent()) return ItemStep.PAIRING_LEFT
    if (shouldYield()) return ItemStep.YIELDED

    // 1. Compute or reuse whole-file SHA-256 from custody copy before creating the session.
    val sha256 = descriptor.payloadSha256?.takeIf { it.length == 64 } ?: run {
        store.recordUploadPhase(id, RESUMABLE_UPLOAD_PHASE_SENDING)
        val computed = try {
            sha256FileHex(
                path = descriptor.payloadPath,
                shouldStop = { store.isCancelRequested(id) || !pairingCurrent() || shouldYield() },
            )
        } catch (e: IOException) {
            store.markLocalUnreadable(id, e.message)
            return ItemStep.DONE
        }
        if (computed == null) {
            return when {
                store.isCancelRequested(id) -> {
                    abortIfKnown(wire, descriptor, instanceId, pairingCurrent)
                    store.completeCancelled(id)
                    ItemStep.DONE
                }
                !pairingCurrent() -> ItemStep.PAIRING_LEFT
                else -> ItemStep.YIELDED
            }
        }
        store.recordPayloadSha256(id, computed)
        computed
    }

    val createReq = ResumableUploadCreateRequest(
        clientItemId = descriptor.id,
        filename = descriptor.displayName,
        mediaType = descriptor.mime,
        totalBytes = totalBytes,
        sha256 = sha256,
        caption = descriptor.caption,
        area = descriptor.area,
        context = descriptor.context,
        capturedAt = descriptor.capturedAt,
    )

    // 2. Resync an existing session on this journal instance via GET /uploads/{id}, or create one.
    var uploadId: String
    var offset: Long
    var chunkBytes: Long = config.chunkBytes
    var chunkLimit = Long.MAX_VALUE

    val existingUploadId = descriptor.uploadId?.takeIf { descriptor.uploadInstanceId == instanceId }
    if (existingUploadId != null) {
        val status = wire.uploadStatus(existingUploadId, id, totalBytes, descriptor.uploadOffset)
        stopped(store, id, pairingCurrent)?.let { return it }
        when (status) {
            is ResumableStatusOutcome.Open -> {
                uploadId = status.uploadId
                offset = status.nextOffset
                chunkBytes = status.chunkBytes
                chunkLimit = ImportRules.resumed(chunkBytes, descriptor.uploadOffset, offset, totalBytes, retrying)
                if (chunkLimit <= 0) return ItemStep.RETRY
                store.recordUploadProgress(
                    id = id,
                    uploadId = uploadId,
                    instanceId = instanceId,
                    confirmedOffset = offset,
                    phase = RESUMABLE_UPLOAD_PHASE_SENDING,
                    resuming = offset > 0L,
                )
            }
            ResumableStatusOutcome.UploadNotFound -> {
                // If all bytes were already uploaded, check once whether a prior commit already staged/imported it.
                if (descriptor.uploadOffset >= totalBytes) {
                    val dedup = probeAlreadyCompleted(wire, store, id, createReq, instanceId, journalVersion, pairingCurrent, retried)
                    if (dedup != null) return dedup
                }
                return handleExpiredUploadSession(store, id, "upload expired", instanceId, journalVersion, retried)
            }
            ResumableStatusOutcome.AuthStop -> return ItemStep.AUTH_STOP
            is ResumableStatusOutcome.Retry -> {
                store.recordUploadPhase(id, RESUMABLE_UPLOAD_PHASE_PAUSED)
                retried("upload-status", status.cause)
                return ItemStep.RETRY
            }
        }
    } else {
        val created = wire.createUpload(createReq)
        if (!pairingCurrent()) return ItemStep.PAIRING_LEFT
        if (created !is ResumableCreateOutcome.Open) stopped(store, id, pairingCurrent)?.let { return it }
        when (created) {
            is ResumableCreateOutcome.Open -> {
                uploadId = created.uploadId
                offset = created.nextOffset
                chunkBytes = created.chunkBytes
                store.recordUploadProgress(
                    id = id,
                    uploadId = uploadId,
                    instanceId = instanceId,
                    confirmedOffset = offset,
                    phase = RESUMABLE_UPLOAD_PHASE_SENDING,
                    resuming = offset > 0L,
                )
            }
            is ResumableCreateOutcome.AlreadyStaged -> {
                return startSaved(wire, store, id, created.path, created.timestamp, instanceId, journalVersion, pairingCurrent, retried)
            }
            is ResumableCreateOutcome.AlreadyImported -> {
                return acknowledge(store, id, instanceId, created.importId) { retried("receipt", it) }
            }
            ResumableCreateOutcome.RouteUnavailable -> {
                // 404/405 fallback to single-POST /save for older journals.
                return saveAndStart(wire, store, descriptor, instanceId, journalVersion, pairingCurrent, retried)
            }
            is ResumableCreateOutcome.InsufficientSpace -> {
                store.recordAttention(id, created.error, created.reasonCode, null, instanceId, journalVersion)
                return ItemStep.DONE
            }
            ResumableCreateOutcome.AuthStop -> return ItemStep.AUTH_STOP
            is ResumableCreateOutcome.Retry -> {
                retried("upload-create", created.cause)
                return ItemStep.RETRY
            }
            is ResumableCreateOutcome.NeedsAttention -> {
                store.recordAttention(id, created.error, created.reasonCode ?: "", created.kind, instanceId, journalVersion)
                return ItemStep.DONE
            }
        }
    }

    // 3. Stream remaining chunks sequentially and commit once confirmed offset reaches totalBytes.
    var commitIncompleteResyncs = 0
    while (true) {
        var chunkMismatchAttempts = 0
        var offsetMismatchAttempts = 0
        var furthestOffset = offset
        while (offset < totalBytes) {
            if (store.isCancelRequested(id)) {
                if (pairingCurrent()) runCatching { wire.abortUpload(uploadId) }
                store.completeCancelled(id)
                return ItemStep.DONE
            }
            if (!pairingCurrent()) {
                store.recordUploadPhase(id, RESUMABLE_UPLOAD_PHASE_PAUSED)
                return ItemStep.PAIRING_LEFT
            }
            if (shouldYield()) {
                store.recordUploadPhase(id, RESUMABLE_UPLOAD_PHASE_PAUSED)
                return ItemStep.YIELDED
            }

            val chunkLen = ImportRules.length(minOf(chunkBytes, chunkLimit), offset, totalBytes)
            if (chunkLen <= 0) return ItemStep.RETRY
            val chunkSha = try {
                sha256SliceHex(
                    path = descriptor.payloadPath,
                    offset = offset,
                    length = chunkLen,
                    shouldStop = { store.isCancelRequested(id) || !pairingCurrent() || shouldYield() },
                )
            } catch (e: IOException) {
                store.markLocalUnreadable(id, e.message)
                return ItemStep.DONE
            }
            if (chunkSha == null) {
                return when {
                    store.isCancelRequested(id) -> {
                        if (pairingCurrent()) runCatching { wire.abortUpload(uploadId) }
                        store.completeCancelled(id)
                        ItemStep.DONE
                    }
                    !pairingCurrent() -> {
                        store.recordUploadPhase(id, RESUMABLE_UPLOAD_PHASE_PAUSED)
                        ItemStep.PAIRING_LEFT
                    }
                    else -> {
                        store.recordUploadPhase(id, RESUMABLE_UPLOAD_PHASE_PAUSED)
                        ItemStep.YIELDED
                    }
                }
            }

            val source = FileChannelSliceSource(
                path = descriptor.payloadPath,
                offset = offset,
                length = chunkLen,
                shouldStop = { store.isCancelRequested(id) || !pairingCurrent() },
            )
            val putStarted = monotonicNanos()
            val chunkOutcome = wire.uploadChunk(uploadId, offset, chunkLen, chunkSha, source, totalBytes)
            val putElapsed = monotonicNanos() - putStarted

            if (store.isCancelRequested(id)) {
                if (pairingCurrent()) runCatching { wire.abortUpload(uploadId) }
                store.completeCancelled(id)
                return ItemStep.DONE
            }
            if (source.localReadFailure != null) {
                store.markLocalUnreadable(id, source.localReadFailure?.message)
                return ItemStep.DONE
            }
            if (!pairingCurrent()) {
                store.recordUploadPhase(id, RESUMABLE_UPLOAD_PHASE_PAUSED)
                return ItemStep.PAIRING_LEFT
            }

            when (chunkOutcome) {
                is ResumableChunkOutcome.Accepted -> {
                    chunkLimit = ImportRules.growth(chunkBytes, minOf(chunkLimit, chunkBytes), chunkLen, putElapsed)
                    if (chunkLimit <= 0) return ItemStep.RETRY
                    chunkMismatchAttempts = 0
                    offset = chunkOutcome.nextOffset
                    // Replaying a chunk after a rewind need not advance the upload.
                    if (offset > furthestOffset) {
                        furthestOffset = offset
                        offsetMismatchAttempts = 0
                    }
                    store.recordUploadProgress(
                        id = id,
                        uploadId = uploadId,
                        instanceId = instanceId,
                        confirmedOffset = offset,
                        phase = RESUMABLE_UPLOAD_PHASE_SENDING,
                        resuming = false,
                    )
                    if (chunkOutcome.complete && offset >= totalBytes) break
                }
                is ResumableChunkOutcome.OffsetMismatch -> {
                    offsetMismatchAttempts++
                    val resync = wire.uploadStatus(uploadId, id, totalBytes, 0)
                    stopped(store, id, pairingCurrent)?.let { return it }
                    when (resync) {
                        is ResumableStatusOutcome.Open -> {
                            offset = resync.nextOffset
                            chunkBytes = resync.chunkBytes
                            store.recordUploadProgress(
                                id = id,
                                uploadId = uploadId,
                                instanceId = instanceId,
                                confirmedOffset = offset,
                                phase = RESUMABLE_UPLOAD_PHASE_SENDING,
                                resuming = true,
                            )
                            if (offsetMismatchAttempts > MAX_OFFSET_RESYNC_ATTEMPTS) {
                                store.recordUploadPhase(id, RESUMABLE_UPLOAD_PHASE_PAUSED)
                                retried("upload-chunk", "offset-mismatch-loop")
                                return ItemStep.RETRY
                            }
                        }
                        ResumableStatusOutcome.UploadNotFound -> {
                            return handleExpiredUploadSession(store, id, "upload expired", instanceId, journalVersion, retried)
                        }
                        ResumableStatusOutcome.AuthStop -> return ItemStep.AUTH_STOP
                        is ResumableStatusOutcome.Retry -> {
                            store.recordUploadPhase(id, RESUMABLE_UPLOAD_PHASE_PAUSED)
                            retried("upload-resync", resync.cause)
                            return ItemStep.RETRY
                        }
                    }
                }
                is ResumableChunkOutcome.ChunkChecksumMismatch -> {
                    chunkMismatchAttempts++
                    if (chunkMismatchAttempts > MAX_CHUNK_CHECKSUM_RETRIES) {
                        store.recordAttention(
                            id = id,
                            error = "chunk checksum mismatch",
                            reasonCode = "chunk_checksum_mismatch",
                            kind = null,
                            instance = instanceId,
                            journalVersion = journalVersion,
                        )
                        return ItemStep.DONE
                    }
                }
                is ResumableChunkOutcome.UploadNotFound -> {
                    return handleExpiredUploadSession(store, id, chunkOutcome.error, instanceId, journalVersion, retried)
                }
                is ResumableChunkOutcome.InsufficientSpace -> {
                    store.recordAttention(id, chunkOutcome.error, chunkOutcome.reasonCode, null, instanceId, journalVersion)
                    return ItemStep.DONE
                }
                ResumableChunkOutcome.AuthStop -> return ItemStep.AUTH_STOP
                is ResumableChunkOutcome.Retry -> {
                    store.recordUploadPhase(id, RESUMABLE_UPLOAD_PHASE_PAUSED)
                    retried("upload-chunk", chunkOutcome.cause)
                    return ItemStep.RETRY
                }
                is ResumableChunkOutcome.NeedsAttention -> {
                    store.recordAttention(id, chunkOutcome.error, chunkOutcome.reasonCode ?: "", chunkOutcome.kind, instanceId, journalVersion)
                    return ItemStep.DONE
                }
            }
        }

        if (store.isCancelRequested(id)) {
            if (pairingCurrent()) runCatching { wire.abortUpload(uploadId) }
            store.completeCancelled(id)
            return ItemStep.DONE
        }
        if (!pairingCurrent()) {
            store.recordUploadPhase(id, RESUMABLE_UPLOAD_PHASE_PAUSED)
            return ItemStep.PAIRING_LEFT
        }

        store.recordUploadPhase(id, RESUMABLE_UPLOAD_PHASE_CHECKING)
        val commitOutcome = wire.commitUpload(uploadId, id, sha256)
        stopped(store, id, pairingCurrent)?.let { return it }
        when (commitOutcome) {
            is ResumableCommitOutcome.AlreadyImported ->
                return acknowledge(store, id, instanceId, commitOutcome.importId) { retried("receipt", it) }
            is ResumableCommitOutcome.Saved -> {
                return startSaved(wire, store, id, commitOutcome.path, commitOutcome.timestamp, instanceId, journalVersion, pairingCurrent, retried)
            }
            is ResumableCommitOutcome.Incomplete -> {
                commitIncompleteResyncs++
                val resync = wire.uploadStatus(uploadId, id, totalBytes, 0)
                stopped(store, id, pairingCurrent)?.let { return it }
                when (resync) {
                    is ResumableStatusOutcome.Open -> {
                        offset = resync.nextOffset
                        chunkBytes = resync.chunkBytes
                        store.recordUploadProgress(id, uploadId, instanceId, offset, RESUMABLE_UPLOAD_PHASE_SENDING, resuming = true)
                        if (commitIncompleteResyncs > MAX_COMMIT_INCOMPLETE_RESYNCS) {
                            store.recordUploadPhase(id, RESUMABLE_UPLOAD_PHASE_PAUSED)
                            retried("upload-commit", "incomplete-loop")
                            return ItemStep.RETRY
                        }
                    }
                    ResumableStatusOutcome.UploadNotFound -> {
                        return handleExpiredUploadSession(store, id, "upload expired", instanceId, journalVersion, retried)
                    }
                    ResumableStatusOutcome.AuthStop -> return ItemStep.AUTH_STOP
                    is ResumableStatusOutcome.Retry -> {
                        store.recordUploadPhase(id, RESUMABLE_UPLOAD_PHASE_PAUSED)
                        retried("upload-resync", resync.cause)
                        return ItemStep.RETRY
                    }
                }
            }
            is ResumableCommitOutcome.WholeFileChecksumMismatch -> {
                store.recordAttention(
                    id = id,
                    error = commitOutcome.error,
                    reasonCode = "whole_file_checksum_mismatch",
                    kind = null,
                    instance = instanceId,
                    journalVersion = journalVersion,
                )
                return ItemStep.DONE
            }
            is ResumableCommitOutcome.UploadNotFound -> {
                val dedup = probeAlreadyCompleted(wire, store, id, createReq, instanceId, journalVersion, pairingCurrent, retried)
                if (dedup != null) return dedup
                return handleExpiredUploadSession(store, id, commitOutcome.error, instanceId, journalVersion, retried)
            }
            is ResumableCommitOutcome.InsufficientSpace -> {
                store.recordAttention(id, commitOutcome.error, commitOutcome.reasonCode, null, instanceId, journalVersion)
                return ItemStep.DONE
            }
            ResumableCommitOutcome.AuthStop -> return ItemStep.AUTH_STOP
            is ResumableCommitOutcome.Retry -> {
                store.recordUploadPhase(id, RESUMABLE_UPLOAD_PHASE_PAUSED)
                retried("upload-commit", commitOutcome.cause)
                return ItemStep.RETRY
            }
            is ResumableCommitOutcome.NeedsAttention -> {
                store.recordAttention(id, commitOutcome.error, commitOutcome.reasonCode ?: "", commitOutcome.kind, instanceId, journalVersion)
                return ItemStep.DONE
            }
        }
    }
}

/**
 * When a `404` arrives after all bytes were already sent, check once via `POST /uploads` whether
 * a prior commit already staged or imported this `client_item_id`/`sha256` before reporting expiry.
 * If `POST /uploads` opens a brand-new session instead, abort it immediately so we don't leak a
 * zero-byte partial upload while reporting expiry to the owner.
 */
private fun probeAlreadyCompleted(
    wire: MobileImportClient,
    store: ImportCustodyStore,
    id: String,
    request: ResumableUploadCreateRequest,
    instanceId: String,
    journalVersion: String,
    pairingCurrent: () -> Boolean,
    retried: (stage: String, cause: String) -> Unit,
): ItemStep? {
    val probed = wire.createUpload(request)
    stopped(store, id, pairingCurrent)?.let { return it }
    return when (probed) {
        is ResumableCreateOutcome.AlreadyStaged ->
            startSaved(wire, store, id, probed.path, probed.timestamp, instanceId, journalVersion, pairingCurrent, retried)
        is ResumableCreateOutcome.AlreadyImported ->
            acknowledge(store, id, instanceId, probed.importId) { retried("receipt", it) }
        is ResumableCreateOutcome.Open -> {
            if (probed.fresh && probed.uploadId != store.item(id)?.uploadId) {
                runCatching { wire.abortUpload(probed.uploadId) }
            }
            null
        }
        ResumableCreateOutcome.AuthStop -> ItemStep.AUTH_STOP
        else -> null
    }
}

private fun abortIfKnown(
    wire: MobileImportClient, descriptor: ImportItemDescriptor, currentInstanceId: String, pairingCurrent: () -> Boolean,
) {
    val uploadId = descriptor.uploadId ?: return
    if (descriptor.uploadInstanceId != currentInstanceId || !pairingCurrent()) return
    if (wire.uploadStatus(uploadId, descriptor.id, descriptor.size, 0) is ResumableStatusOutcome.Open && pairingCurrent()) {
        runCatching { wire.abortUpload(uploadId) }
    }
}

private fun acknowledge(
    store: ImportCustodyStore, id: String, instance: String, importId: String?, retried: (String) -> Unit,
): ItemStep {
    return when (store.recordDelivered(id, instance, importId)) {
        ImportChange.DONE, ImportChange.GONE -> ItemStep.DONE
        else -> {
            retried("receipt_write_failed")
            ItemStep.RETRY
        }
    }
}

private fun settle(
    store: ImportCustodyStore,
    id: String,
    outcome: MobileImportOutcome,
    instanceId: String,
    journalVersion: String,
    retried: (cause: String) -> Unit,
): ItemStep =
    when (outcome) {
        is MobileImportOutcome.Delivered -> {
            acknowledge(store, id, instanceId, outcome.importId, retried)
        }
        is MobileImportOutcome.ReviewRequired -> {
            store.recordReviewRequired(
                id = id,
                importId = outcome.importId,
                reasonCode = outcome.reasonCode,
                kind = outcome.kind,
                error = outcome.error,
                instance = instanceId,
            )
            ItemStep.DONE
        }
        is MobileImportOutcome.NeedsAttention -> {
            store.recordAttention(id, outcome.error, outcome.reasonCode ?: "", outcome.kind, instanceId, journalVersion)
            ItemStep.DONE
        }
        MobileImportOutcome.AuthStop -> ItemStep.AUTH_STOP
        is MobileImportOutcome.Retry -> {
            retried(outcome.cause)
            ItemStep.RETRY
        }
        // A save answer is handled by the caller; at start it means the journal answered
        // something else, so try again later rather than guess.
        is MobileImportOutcome.Saved -> {
            retried("answer-saved")
            ItemStep.RETRY
        }
    }

private fun save(wire: MobileImportClient, descriptor: ImportItemDescriptor): MobileImportOutcome {
    val item: MobileImportItem = if (descriptor.payloadKind == "text") {
        MobileImportText(descriptor.id, String(Files.readAllBytes(descriptor.payloadPath), Charsets.UTF_8))
    } else {
        MobileImportFile(
            clientItemId = descriptor.id,
            filename = descriptor.displayName,
            mediaType = descriptor.mime,
            length = descriptor.size,
            source = FileImportSource(Files.newInputStream(descriptor.payloadPath)),
            caption = descriptor.caption,
            area = descriptor.area,
            context = descriptor.context,
            capturedAt = descriptor.capturedAt,
        )
    }
    return wire.save(item)
}

private const val MAX_EXPIRED_SESSION_RESETS = 2

private fun handleExpiredUploadSession(
    store: ImportCustodyStore,
    id: String,
    error: String,
    instanceId: String,
    journalVersion: String,
    retried: (stage: String, cause: String) -> Unit,
): ItemStep {
    val resets = store.incrementExpiredUploadReset(id)
    if (resets <= MAX_EXPIRED_SESSION_RESETS && store.clearUploadSession(id)) {
        retried("upload-expired", "upload_not_found")
        return ItemStep.RETRY
    }
    store.recordAttention(id, error, "upload_not_found", null, instanceId, journalVersion)
    return ItemStep.DONE
}

private class FileImportSource(private val input: InputStream) : MobileImportSource {
    override fun read(target: ByteArray, offset: Int, length: Int): Int = input.read(target, offset, length)
    override fun close() = input.close()
}
