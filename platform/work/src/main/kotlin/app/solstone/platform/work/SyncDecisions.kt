// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.model.BundleFile
import app.solstone.core.model.BundleManifest
import app.solstone.core.model.PrimarySegmentSource
import app.solstone.core.model.QueueState
import app.solstone.core.model.SegmentKey
import app.solstone.core.observer.IngestDescriptors
import app.solstone.core.observer.IngestFileDescriptor
import app.solstone.core.observer.IngestOutcome
import app.solstone.core.observer.ReconcileVerdict
import app.solstone.core.pl.parseJson
import app.solstone.core.queue.RetryDecision
import app.solstone.core.queue.classify
import app.solstone.core.sources.CALENDAR_STREAM
import app.solstone.core.sources.OBSIDIAN_STREAM
import app.solstone.core.sources.SCREENSHOTS_STREAM
import app.solstone.core.sources.DELIVERY_STREAMS
import app.solstone.core.sources.MAIN_STREAM
import app.solstone.core.sources.WATCH_STREAM
import app.solstone.platform.persistence.room.SegmentFileRow
import app.solstone.platform.persistence.room.SegmentRow
import app.solstone.platform.persistence.room.SyncStateRow
import app.solstone.platform.persistence.room.isSealedQueuedWaitingSegment
import app.solstone.platform.persistence.room.isUnfixableFailedSegment

fun isRetryDue(
    state: QueueState,
    attemptCount: Int,
    lastAttemptAt: Long?,
    lastStatusCode: Int?,
    lastError: String? = null,
    now: Long,
): Boolean {
    if (lastError in FINISHED_ERRORS) return false
    return when (state) {
        QueueState.SEALED,
        QueueState.UPLOADING -> true
        QueueState.FAILED -> {
            // A day the journal has not reached yet is a hold, not a refusal of the bytes.
            val decision = if (lastError == "screenshot_ahead" || lastError == "obsidian_note_ahead") {
                RetryDecision.RETRY
            } else {
                classify(lastStatusCode, ioError = lastStatusCode == null)
            }
            now - (lastAttemptAt ?: 0L) >= retryBackoffMs(attemptCount, decision)
        }
        else -> false
    }
}

/**
 * How long a FAILED row waits before it is due again.
 *
 * An auth refusal (401/403) waits for nothing. It is the journal refusing this device's pairing,
 * not this segment, so it must never stick to the row: the segment stays due, and it goes to
 * whichever journal the device is paired with next. Asking the refusing journal again costs no
 * more than any waiting segment does, because a run stops at its first auth refusal (the day's
 * listing check meets it before any payload is sent).
 */
fun retryBackoffMs(attemptCount: Int, decision: RetryDecision): Long =
    app.solstone.core.queue.retryBackoffMs(attemptCount, decision)


/**
 * The rows a drain takes, while paired with the journal [homeInstanceId].
 *
 * A row's back-off belongs to the journal that earned it. Each attempt records the journal it
 * went to, so a FAILED row whose last attempt went to any other journal (or to none this version
 * recorded) is due at once: the journal the device is paired with now gets its own first try,
 * and no journal the owner has left decides when it comes.
 *
 * [latestObsidian] is the newest Obsidian window that journal already has.
 */
fun selectDrainSegments(
    segments: List<SegmentRow>,
    now: Long,
    homeInstanceId: String? = null,
    latestObsidian: SegmentRow? = null,
): List<SegmentRow> {
    // Only the oldest undelivered Obsidian window can run. Backoff on that window
    // holds later changes; otherwise a later edit can make an earlier rename stale.
    // A window the journal refused holds nothing while it waits, and once the journal
    // has a later one it stays put: sending it then would undo the later change.
    val obsidianHead = segments.filter { it.stream == OBSIDIAN_STREAM &&
        it.state in setOf(QueueState.SEALED, QueueState.UPLOADING, QueueState.FAILED) &&
        it.lastError !in FINISHED_ERRORS }
        .sortedWith(OBSIDIAN_ORDER)
        .firstOrNull {
            !isUnfixableFailedSegment(it, homeInstanceId) ||
                isDue(it, now, homeInstanceId) && (latestObsidian == null || OBSIDIAN_ORDER.compare(it, latestObsidian) > 0)
        }?.id
    return segments.filter {
        it.stream in DELIVERY_STREAMS && it.stream != WATCH_STREAM && (it.stream != OBSIDIAN_STREAM || it.id == obsidianHead) &&
            isDue(it, now, homeInstanceId)
    }
}

/** What a drain can take from [store] now. */
internal fun dueSegments(store: DrainStore, now: Long, homeInstanceId: String?): List<SegmentRow> =
    selectDrainSegments(store.segmentsForDrain(), now, homeInstanceId, store.latestDelivered(OBSIDIAN_STREAM, homeInstanceId))

fun selectWatchDrainSegments(segments: List<SegmentRow>, now: Long, homeInstanceId: String? = null): List<SegmentRow> {
    val (refused, waiting) = segments.filter { it.stream == WATCH_STREAM && it.lastError !in FINISHED_ERRORS }
        .sortedWith(compareBy({ it.sealedAt }, { it.id }))
        .partition { isUnfixableFailedSegment(it, homeInstanceId) }
    // A retrying head holds back every younger segment from this source. One that can't be fixed
    // holds nothing back, and takes its own slow retry after the rest.
    return waiting.takeWhile { isDue(it, now, homeInstanceId) } + refused.filter { isDue(it, now, homeInstanceId) }
}

private val OBSIDIAN_ORDER = compareBy<SegmentRow>({ it.day }, { it.segment }, { it.sealedAt }, { it.id })

/** The attempt count a new attempt at [homeInstanceId] records: back-off starts over at a new journal. */
fun nextAttemptCount(segment: SegmentRow, homeInstanceId: String?): Int =
    if (segment.homeInstanceId == homeInstanceId) segment.attemptCount + 1 else 1

private fun isDue(segment: SegmentRow, now: Long, homeInstanceId: String?): Boolean =
    if (segment.state == QueueState.FAILED && segment.homeInstanceId != homeInstanceId) {
        segment.lastError !in FINISHED_ERRORS && !failedOnThisPhone(segment.lastError)
    } else {
        isRetryDue(segment.state, segment.attemptCount, segment.lastAttemptAt, segment.lastStatusCode, segment.lastError, now)
    }

/** What went wrong with the phone's own copy goes wrong at every journal. */
private fun failedOnThisPhone(error: String?): Boolean =
    error == "payload missing" || error == "payload unreadable" || error?.startsWith("local copy unproven:") == true

fun reconstructManifest(
    segment: SegmentRow,
    files: List<SegmentFileRow>,
): BundleManifest =
    BundleManifest(
        key = SegmentKey(day = segment.day, segment = segment.segment),
        files = files.map { file ->
            BundleFile(
                sourceId = file.sourceId,
                name = file.name,
                sha256 = file.sha256,
                byteSize = file.byteSize,
                mediaType = file.mediaType,
                captureStartEpochMs = file.captureStartEpochMs,
                captureEndEpochMs = file.captureEndEpochMs,
            )
        },
        gaps = emptyList(),
    )

enum class ReachabilityVerdict { DRAIN, RESCHEDULE, SKIP }

fun decideReachability(
    paired: Boolean,
    reachable: Boolean,
): ReachabilityVerdict =
    when {
        !paired -> ReachabilityVerdict.SKIP
        !reachable -> ReachabilityVerdict.RESCHEDULE
        else -> ReachabilityVerdict.DRAIN
    }

sealed interface SegmentSyncResult {
    data object Uploaded : SegmentSyncResult
    data class Retry(val status: Int?, val error: String = "retry") : SegmentSyncResult
    data class HardFail(val status: Int, val error: String = "hard failure") : SegmentSyncResult
    data class AuthHalt(val status: Int) : SegmentSyncResult
    data class JournalRemoved(val status: Int) : SegmentSyncResult
    data class NeedsAttention(val error: String) : SegmentSyncResult
}

fun receiptError(files: List<BundleFile>, descriptors: IngestDescriptors): String? =
    when (descriptors) {
        is IngestDescriptors.Absent -> "custody_missing"
        is IngestDescriptors.NotAList -> "custody_mismatch"
        is IngestDescriptors.Listed -> {
            if (descriptors.items.any { it.disposition == "received_not_written" }) {
                "custody_not_written"
            } else if (
                descriptors.items.isEmpty() ||
                descriptors.items.any { it.submitted == null } ||
                descriptors.items.any { it.written == null } ||
                descriptors.items.map { it.submitted }.distinct().size != descriptors.items.size ||
                files.map { it.name }.distinct().size != files.size ||
                descriptors.items.map { it.submitted }.toSet() != files.map { it.name }.toSet()
            ) {
                "custody_mismatch"
            } else {
                val fileByName = files.associateBy { it.name }
                val hasMismatch = descriptors.items.any { descriptor ->
                    val file = fileByName.getValue(descriptor.submitted!!)
                    descriptor.size != file.byteSize ||
                        descriptor.sha256 != file.sha256 ||
                        (descriptor.disposition != "written" && descriptor.disposition != "already_held")
                }
                if (hasMismatch) "custody_mismatch" else null
            }
        }
    }

fun resolveIngestOutcomes(manifest: BundleManifest, outcomes: List<IngestOutcome>): SegmentSyncResult {
    val batches = manifest.files.groupBy(BundleFile::sourceId).flatMap { (sourceId, files) ->
        if (sourceId == CALENDAR_STREAM || sourceId == OBSIDIAN_STREAM || sourceId == SCREENSHOTS_STREAM) files.map { listOf(it) } else listOf(files)
    }
    val results = mutableListOf<SegmentSyncResult>()
    for (i in batches.indices) {
        if (i < outcomes.size) {
            val single = resolveSingleOutcome(batches[i], outcomes[i])
            results += single
            if (single is SegmentSyncResult.AuthHalt) {
                break
            }
        } else {
            results += SegmentSyncResult.Retry(null, "retry")
        }
    }
    if (results.all { it is SegmentSyncResult.Uploaded || it is SegmentSyncResult.JournalRemoved }) {
        return SegmentSyncResult.Uploaded
    }
    val failures = results.filter { it !is SegmentSyncResult.Uploaded }
    return failures.minBy { it.severityRank() }
}

private fun resolveSingleOutcome(files: List<BundleFile>, outcome: IngestOutcome): SegmentSyncResult {
    // Obsidian's contract acknowledges interpreted note changes. The journal deliberately
    // retains only its derived transcript, so its descriptors cannot match the input JSONL.
    if (files.singleOrNull()?.sourceId == OBSIDIAN_STREAM &&
        (outcome is IngestOutcome.Accepted || outcome is IngestOutcome.Duplicate || outcome is IngestOutcome.Collision)) {
        return SegmentSyncResult.Uploaded
    }
    return when (outcome) {
        is IngestOutcome.Accepted -> receiptError(files, outcome.descriptors)?.toCustodyResult() ?: SegmentSyncResult.Uploaded
        is IngestOutcome.Collision -> receiptError(files, outcome.descriptors)?.toCustodyResult() ?: SegmentSyncResult.Uploaded
        is IngestOutcome.Duplicate -> receiptError(files, outcome.descriptors)?.toCustodyResult() ?: SegmentSyncResult.Uploaded
        is IngestOutcome.Failed ->
            if (outcome.detail in setOf("calendar_note_invalid", "obsidian_note_invalid") || outcome.detail in SCREENSHOT_TERMINAL) {
                SegmentSyncResult.NeedsAttention(requireNotNull(outcome.detail))
            } else {
                SegmentSyncResult.HardFail(200, "hard failure")
            }
        is IngestOutcome.UnknownStatus,
        is IngestOutcome.MalformedResponse -> SegmentSyncResult.Retry(null, "retry")
        is IngestOutcome.Rejected -> resolveRejected(outcome.status, outcome.body)
    }
}

private fun String.toCustodyResult(): SegmentSyncResult =
    when (this) {
        "custody_mismatch" -> SegmentSyncResult.Retry(429, "custody_mismatch")
        "custody_missing" -> SegmentSyncResult.Retry(408, "custody_missing")
        "custody_not_written" -> SegmentSyncResult.HardFail(422, "custody_not_written")
        else -> SegmentSyncResult.Retry(null, this)
    }

private fun resolveRejected(status: Int, body: String): SegmentSyncResult {
    val root = try {
        parseJson(body) as? Map<*, *>
    } catch (_: Exception) {
        null
    }
    if (status == 500 && root?.get("reason_code") == "segment_removed") {
        return SegmentSyncResult.JournalRemoved(500)
    }
    if (root?.get("reason_code") == "obsidian_note_ahead") return SegmentSyncResult.Retry(status, "obsidian_note_ahead")
    if (root?.get("reason_code") == "screenshot_ahead") return SegmentSyncResult.Retry(status, "screenshot_ahead")
    val screenshotTerminal = listOf("detail", "reason_code").mapNotNull { key ->
        if (root?.containsKey(key) != true) null else root[key]
    }.filterIsInstance<String>().firstOrNull { it in SCREENSHOT_TERMINAL }
    if (screenshotTerminal != null) return SegmentSyncResult.NeedsAttention(screenshotTerminal)
    if (root?.get("reason_code") == "obsidian_note_invalid" || root?.get("detail") == "obsidian_note_invalid") {
        return SegmentSyncResult.NeedsAttention("obsidian_note_invalid")
    }
    if (root != null && calendarNoteInvalid(root)) {
        return SegmentSyncResult.NeedsAttention("calendar_note_invalid")
    }
    return when (classify(status, ioError = false)) {
        RetryDecision.STOP_AUTH -> SegmentSyncResult.AuthHalt(status)
        RetryDecision.RETRY -> SegmentSyncResult.Retry(status, "retry")
        RetryDecision.HARD_FAIL -> SegmentSyncResult.HardFail(status, "hard failure")
    }
}

private fun SegmentSyncResult.severityRank(): Int =
    when (this) {
        is SegmentSyncResult.AuthHalt -> 0
        is SegmentSyncResult.HardFail -> 1
        is SegmentSyncResult.Retry -> 2
        is SegmentSyncResult.JournalRemoved -> 3
        is SegmentSyncResult.NeedsAttention -> 4
        SegmentSyncResult.Uploaded -> 5
    }

private val SCREENSHOT_TERMINAL = setOf("screenshot_invalid", "multipart_part_too_large")

/** Never sent again, and never in the way of anything else. */
private val FINISHED_ERRORS = SCREENSHOT_TERMINAL + setOf("removed_in_journal", "calendar_note_invalid", "obsidian_note_invalid")

private fun calendarNoteInvalid(root: Map<*, *>): Boolean {
    val fields = listOf("detail", "reason_code").mapNotNull { key ->
        if (!root.containsKey(key)) null else root[key]
    }
    return fields.isNotEmpty() && fields.all { it == "calendar_note_invalid" }
}

fun resolveIoError(): SegmentSyncResult = SegmentSyncResult.Retry(null, "retry")

fun haltsDrain(result: SegmentSyncResult): Boolean = result is SegmentSyncResult.AuthHalt

/** A calendar stream argument keeps calendar rows. Other streams do not see them. */
fun segmentsForStream(rows: List<SegmentRow>, stream: String): List<SegmentRow> =
    rows.filter { it.stream == stream }

/** Primary waiting source ids for one stream, matching [SegmentDao.pendingSourceIds]. */
fun drainablePendingSourceIds(
    rows: List<SegmentRow>,
    stream: String,
    homeInstanceId: String? = null,
    files: (String) -> List<SegmentFileRow>,
): List<String> =
    rows.filter { row ->
        row.stream == stream && isSealedQueuedWaitingSegment(row, hasFiles = files(row.id).isNotEmpty(), homeInstanceId = homeInstanceId)
    }.mapNotNull { row ->
        PrimarySegmentSource.resolve(files(row.id).map { it.sourceId })
    }.distinct()

fun nextSyncState(
    pendingCount: Int,
    lastSuccessAt: Long?,
    lastFailureAt: Long?,
): SyncStateRow =
    SyncStateRow(id = 0, pendingCount = pendingCount, lastSuccessAt = lastSuccessAt, lastFailureAt = lastFailureAt)

sealed interface DrainAction {
    data class Skip(val id: String) : DrainAction
    data class Upload(val id: String) : DrainAction
}

fun planDayDrain(
    verdicts: List<ReconcileVerdict>,
    segments: List<SegmentRow>,
): List<DrainAction> {
    require(verdicts.size == segments.size) { "reconcile verdict count must match segment count" }
    val segmentKeys = segments.map { SegmentKey(day = it.day, segment = it.segment) }
    if (segmentKeys.distinct().size == segmentKeys.size) {
        val verdictByKey = verdicts.associateBy { it.key }
        return segments.map { segment ->
            val verdict = verdictByKey.getValue(SegmentKey(day = segment.day, segment = segment.segment))
            segment.drainAction(verdict)
        }
    }
    return segments.zip(verdicts).map { (segment, verdict) ->
        segment.drainAction(verdict)
    }
}

private fun SegmentRow.drainAction(verdict: ReconcileVerdict): DrainAction =
    if (verdict.needsUpload == false) {
        DrainAction.Skip(id)
    } else {
        DrainAction.Upload(id)
    }
