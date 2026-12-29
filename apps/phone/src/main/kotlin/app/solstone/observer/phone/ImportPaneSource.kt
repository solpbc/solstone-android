// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.i18n.phoneText

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import app.solstone.core.diagnostics.PairingFact
import app.solstone.observer.formfactor.phone.ImportRecentOutcome
import app.solstone.observer.formfactor.phone.ImportRowKind
import app.solstone.observer.formfactor.phone.ImportWaiting
import app.solstone.observer.formfactor.phone.IntakeRefusalLine
import app.solstone.observer.formfactor.phone.PhoneImportPaneState
import app.solstone.observer.formfactor.phone.PhoneImportRecentReceipt
import app.solstone.observer.formfactor.phone.PhoneImportRow
import app.solstone.observer.formfactor.phone.PhoneIntakeLine
import app.solstone.observer.formfactor.phone.importRecentState
import app.solstone.platform.persistence.room.IMPORT_STATE_READY_TO_REVIEW
import app.solstone.platform.persistence.room.IMPORT_STATE_REVIEW_EXPIRED
import app.solstone.platform.persistence.room.ImportAttentionScope
import app.solstone.platform.persistence.room.ImportChange
import app.solstone.platform.persistence.room.ImportRecentReceiptOutcome
import app.solstone.platform.persistence.room.isImportRefusalRetryable
import app.solstone.platform.work.ActivePairing
import app.solstone.platform.work.ImportWaitingReason
import app.solstone.platform.work.SyncStores
import app.solstone.platform.work.classifyImportBacklog
import app.solstone.platform.work.displayPairing

/** Reads the import pane's state from the import store and the pairing. Call off the main thread. */
internal fun readImportPane(
    intake: ImportIntake,
    stores: SyncStores,
    pairingFact: PairingFact,
    awaitingConfirmation: Boolean,
    online: Boolean = true,
    activePairing: ActivePairing? = stores.displayPairing(includeOfflineKeyed = true),
): PhoneImportPaneState {
    val active = activePairing
    val record = stores.journalVersionStore.load()
    val items = intake.store.items(active?.pairing?.instanceId, record?.version)
    val breakdown = classifyImportBacklog(
        active = active,
        versionRecord = record,
        items = items,
        paired = active != null || pairingFact != PairingFact.UNPAIRED,
        pairingIncomplete = pairingFact == PairingFact.INCOMPLETE,
        pairingRevoked = pairingFact == PairingFact.REVOKED,
        awaitingConfirmation = awaitingConfirmation,
        refusedInStore = active != null && (stores.pairingRefusalStore?.refusedFor(active.pairing) ?: false),
    )
    val rows = items.map { item ->
        val kind = when {
            item.inFlight -> ImportRowKind.SENDING
            item.state == IMPORT_STATE_READY_TO_REVIEW -> ImportRowKind.READY_TO_REVIEW
            item.state == IMPORT_STATE_REVIEW_EXPIRED -> ImportRowKind.REVIEW_EXPIRED
            item.scope == ImportAttentionScope.HERE -> ImportRowKind.REFUSED
            item.scope == ImportAttentionScope.ELSEWHERE -> ImportRowKind.GOING_AGAIN
            item.scope == ImportAttentionScope.LOCAL -> ImportRowKind.MISSING_COPY
            else -> ImportRowKind.WAITING
        }
        PhoneImportRow(
            id = item.id,
            name = item.displayName,
            kind = kind,
            error = item.error,
            retryable = kind == ImportRowKind.REFUSED && isImportRefusalRetryable(item.reasonCode, item.kind),
            savedAtJournal = item.hasSavedProgress || kind == ImportRowKind.READY_TO_REVIEW,
            importId = item.reviewImportId,
            reviewKind = item.reviewKind,
            reasonCode = item.reasonCode,
            bytesSent = item.uploadOffset,
            bytesTotal = item.byteSize,
            savedAtMs = item.savedAtMs,
            resumable = item.uploadResumable,
            uploadPhase = item.uploadPhase,
            resuming = item.resuming,
        )
    }
    val delivered = intake.store.lastDelivery()?.instanceId?.let { it == active?.pairing?.instanceId } ?: false
    val line = when (val state = intake.state.value) {
        is IntakeState.Copying -> PhoneIntakeLine.Copying(state.done, state.total)
        is IntakeState.Finished -> PhoneIntakeLine.Finished(state.outcome.accepted, state.outcome.refused.map { IntakeRefusalLine(it.label, it.reason.toLine()) }, state.submission)
        IntakeState.Idle -> null
    }
    val journalOpenable = active?.keyed == true ||
        (pairingFact == PairingFact.PAIRED && !breakdown.awaitingConfirmation && !breakdown.refused)
    val recentReceipts = if (journalOpenable && active != null) {
        intake.store.recentReceipts(active.pairing.instanceId).map { receipt ->
            PhoneImportRecentReceipt(
                id = receipt.id,
                filename = receipt.filename,
                importId = receipt.importId,
                deliveredAtEpochMs = receipt.deliveredAt,
                outcome = receipt.outcome.toPane(),
            )
        }
    } else {
        emptyList()
    }
    return PhoneImportPaneState(
        // An item another journal refused is going again here, so it counts as waiting.
        recent = importRecentState(
            breakdown.waitingReason.toPane(),
            breakdown.totalWaitingCount,
            breakdown.attentionCount,
            delivered,
        ),
        rows = rows,
        intake = line,
        interrupted = intake.interrupted,
        journalOpenable = journalOpenable,
        recentReceipts = recentReceipts,
        offline = journalOpenable && !online,
    )
}

private fun ImportWaitingReason.toPane(): ImportWaiting = ImportWaiting.valueOf(name)

private fun ImportRecentReceiptOutcome.toPane(): ImportRecentOutcome = when (this) {
    ImportRecentReceiptOutcome.ARRIVED -> ImportRecentOutcome.ARRIVED
    ImportRecentReceiptOutcome.COMPLETED -> ImportRecentOutcome.COMPLETED
    ImportRecentReceiptOutcome.FAILED -> ImportRecentOutcome.FAILED
}

/**
 * What the owner is told when a remove or a retry didn't go as asked; null when it did. The
 * store's answer is said as it is, since the item may have moved on since the pane was read.
 */
internal fun importChangeText(change: ImportChange): String? =
    when (change) {
        ImportChange.DONE -> null
        ImportChange.DELIVERED -> phoneText("android.import.s.already.journal")
        ImportChange.GONE -> phoneText("android.import.s.already.gone.from.device")
        ImportChange.IN_FLIGHT -> phoneText("android.import.s.sending.now.so.nothing")
        ImportChange.REFUSED -> phoneText("android.import.nothing.changed.may.have.moved")
    }

/** Describe one granted item. Content bytes are opened later by the intake worker. */
internal fun ContentResolver.intakeItemFor(uri: Uri, hint: String? = null): IntakeItem.Stream {
    return try {
        providerMetadata { signal -> describeImport(uri, hint, signal) }
    } catch (_: java.io.IOException) {
        IntakeItem.Stream(null, hint, uri.scheme, null, refusal = app.solstone.core.observer.IntakeRefusal.UNREADABLE)
    }
}

private fun ContentResolver.describeImport(uri: Uri, hint: String?, signal: android.os.CancellationSignal): IntakeItem.Stream {
    val baseType = runCatching { getType(uri) }.getOrNull()
    val projection = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE, android.provider.DocumentsContract.Document.COLUMN_FLAGS)
    var name: String? = null
    var size: Long? = null
    var virtual = false
    fun describe(columns: Array<String>) {
        query(uri, columns, null, null, null, signal)?.use { cursor ->
            if (cursor.moveToFirst()) {
                name = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let(cursor::getString)
                size = cursor.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !cursor.isNull(it) }?.let(cursor::getLong)?.takeIf { it >= 0 }
                val index = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_FLAGS)
                virtual = index >= 0 && cursor.getLong(index) and android.provider.DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT.toLong() != 0L
            }
        }
    }
    runCatching { describe(projection) }.onFailure {
        runCatching { describe(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)) }
    }
    val rendition = if (virtual) runCatching { getStreamTypes(uri, "*/*") }.getOrNull()?.let { app.solstone.core.observer.importRendition(it) } else null
    val capturedAt = if (uri.authority?.substringAfterLast('@') == "media" && baseType?.startsWith("image/") == true) runCatching {
        query(uri, arrayOf(android.provider.MediaStore.Images.Media.DATE_TAKEN), null, null, null, signal)?.use {
            if (it.moveToFirst()) it.getLong(0).takeIf { value -> value > 0 }?.let(java.time.Instant::ofEpochMilli)?.toString() else null
        }
    }.getOrNull() else null
    val mime = app.solstone.core.observer.intakeMime(rendition ?: baseType, hint, name)
    return IntakeItem.Stream(
        displayName = if (rendition == null) name else name?.substringBeforeLast('.', name.orEmpty()),
        mime = mime,
        scheme = uri.scheme,
        reportedSize = if (virtual) null else size,
        capturedAt = capturedAt,
        refusal = if (virtual && rendition == null) app.solstone.core.observer.IntakeRefusal.UNAVAILABLE_RENDITION else null,
        folder = if (baseType == android.provider.DocumentsContract.Document.MIME_TYPE_DIR ||
            (android.provider.DocumentsContract.isTreeUri(uri) && uri.pathSegments.size == 2)) {
            { scratch, reserve -> prepareExport(uri, scratch, reserve) }
        } else null,
        open = {
            when {
                !virtual -> openProviderImport(uri)
                rendition != null -> openProviderImport(uri, rendition)
                else -> null
            }
        },
    )
}
