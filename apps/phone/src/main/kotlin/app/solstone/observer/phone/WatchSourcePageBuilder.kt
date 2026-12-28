// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.i18n.phoneText
import app.solstone.core.watch.courier.WatchCourierProtocol
import app.solstone.observer.formfactor.phone.WatchSourcePageModel
import app.solstone.observer.phone.wear.PhoneWatchContactStore

internal fun pollWatchSourcePage(
    contact: PhoneWatchContactStore.Contact?,
    firstReceiptEpochMs: Long?,
    storageLow: () -> Boolean,
    heldOnPhone: () -> Int?,
    playServicesAvailable: () -> Boolean,
    nowMs: Long,
    buildGarmin: (PhoneWatchContactStore.Contact, Long?, Int?, Boolean, Long) -> WatchSourcePageModel,
    onUpdateSolstoneApp: () -> Unit,
    onUpdatePlayServices: () -> Unit,
): WatchSourcePageModel? {
    if (contact == null && firstReceiptEpochMs == null) return null
    val low = storageLow()
    val held = heldOnPhone()
    return if (contact?.isGarmin == true) {
        buildGarmin(contact, firstReceiptEpochMs, held, low, nowMs)
    } else {
        buildWearWatchSourcePageModel(
            contact = contact,
            firstReceiptEpochMs = firstReceiptEpochMs,
            heldOnPhone = held,
            storageLow = low,
            playServicesAvailable = playServicesAvailable(),
            nowMs = nowMs,
            onUpdateSolstoneApp = onUpdateSolstoneApp,
            onUpdatePlayServices = onUpdatePlayServices,
        )
    }
}

internal fun buildWearWatchSourcePageModel(
    contact: PhoneWatchContactStore.Contact?,
    firstReceiptEpochMs: Long?,
    heldOnPhone: Int?,
    storageLow: Boolean,
    playServicesAvailable: Boolean,
    nowMs: Long,
    onUpdateSolstoneApp: () -> Unit,
    onUpdatePlayServices: () -> Unit,
): WatchSourcePageModel? {
    if (contact == null && firstReceiptEpochMs == null) return null
    val stale = contact == null || nowMs - contact.at !in 0L..WatchSourcePageModel.STALE_CONTACT_THRESHOLD_MS
    val watchWaiting = contact?.sealedWaiting ?: 0
    val versionTooOld = contact?.version != null && contact.version < WatchCourierProtocol.PROTOCOL_VERSION
    val versionTooNew = contact?.version != null && contact.version > WatchCourierProtocol.PROTOCOL_VERSION
    val playServicesNotice = if (playServicesAvailable) {
        null
    } else {
        phoneText("android.shellactivity.googleplayservicesneeds")
    }
    val notice = when {
        versionTooOld -> phoneText("android.shellactivity.updatesolstonewatchcontinue")
        versionTooNew -> phoneText("android.shellactivity.updatesolstonephonecontinue")
        stale && watchWaiting > 0 -> phoneText("android.shellactivity.norecentcontactkeep")
        else -> null
    }
    val needsAttention = storageLow || playServicesNotice != null || versionTooOld || versionTooNew
    val tileAttentionSummary = when {
        versionTooOld -> phoneText("android.shellactivity.updatesolstonewatchcontinue")
        versionTooNew -> phoneText("android.shellactivity.updatesolstonephonecontinue")
        playServicesNotice != null -> playServicesNotice
        storageLow -> phoneText("android.source.phonestoragealmostfull")
        else -> null
    }
    return WatchSourcePageModel(
        firstReceiptEpochMs = firstReceiptEpochMs,
        lastContactDisplayText = WatchSourcePageModel.formatLastContact(contact?.at, nowMs),
        lastContactShortText = contact?.at?.let { WatchSourcePageModel.formatLastContactShort(it, nowMs) },
        waitingCount = heldOnPhone,
        watchWaitingCount = contact?.sealedWaiting,
        isSilenceStale = stale,
        storageLow = storageLow,
        oldPlayServicesNotice = playServicesNotice,
        notice = notice,
        actionLabel = if (versionTooOld || versionTooNew) phoneText("android.source.watch.updatesolstone") else null,
        onAction = if (versionTooOld || versionTooNew) onUpdateSolstoneApp else null,
        secondaryActionLabel = if (playServicesNotice != null) phoneText("android.source.watch.updateplayservices") else null,
        onSecondaryAction = if (playServicesNotice != null) onUpdatePlayServices else null,
        needsAttention = needsAttention,
        tileAttentionSummary = tileAttentionSummary,
    )
}

internal fun buildWatchReadErrorFallback(
    contact: PhoneWatchContactStore.Contact?,
    priorPage: WatchSourcePageModel?,
    onRetry: () -> Unit,
): WatchSourcePageModel? {
    if (contact == null && priorPage == null) return null
    val errorLine = phoneText("android.shellactivity.heldmaterialcouldnot")
    val base = priorPage ?: if (contact?.isGarmin == true) {
        WatchSourcePageModel(
            relayNoticeShort = phoneText("android.source.garmin.hop"),
            relayNoticeFull = null,
        )
    } else {
        WatchSourcePageModel()
    }
    return base.copy(
        waitingCount = null,
        needsAttention = true,
        tileAttentionSummary = errorLine,
        notice = errorLine,
        actionLabel = phoneText("android.migration.try.again"),
        onAction = onRetry,
    )
}
