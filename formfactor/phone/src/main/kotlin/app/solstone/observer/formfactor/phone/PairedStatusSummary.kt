// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

enum class PairedStatusLead {
    CAUGHT_UP,
    COUNT,
    MARK_LINE,
    PAIRING_UNFINISHED,
    REFUSED,
    OFFLINE_UNREACHABLE,
    SYNCING_LINGER,
    WAITING_UNCOUNTED,
    CONNECTING,
    UNAVAILABLE,
}

data class PairedStatusSummary(
    val lead: PairedStatusLead,
    val markLineFollowsCount: Boolean,
    val subLine: Boolean,
    val action: Boolean,
)

fun pairedStatusSummary(
    model: PhoneStatusModel,
    nowEpochMs: Long = statusWallNow(),
    zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
): PairedStatusSummary? {
    val showCount = model.connectivityKnown && model.pendingCountKnown && model.pendingCount > 0
    return when (statusPillKind(model, nowEpochMs, zone)) {
    StatusPillKind.NOT_PAIRED -> null
    StatusPillKind.REFUSED -> PairedStatusSummary(
        lead = PairedStatusLead.REFUSED,
        markLineFollowsCount = false,
        subLine = true,
        action = false,
    )
    StatusPillKind.NOTICE -> PairedStatusSummary(
        lead = PairedStatusLead.CAUGHT_UP,
        markLineFollowsCount = false,
        subLine = true,
        action = false,
    )
    StatusPillKind.AWAITING_MARK_CONFIRMATION -> if (!showCount) {
        PairedStatusSummary(
            lead = PairedStatusLead.MARK_LINE,
            markLineFollowsCount = false,
            subLine = true,
            action = true,
        )
    } else {
        PairedStatusSummary(
            lead = PairedStatusLead.COUNT,
            markLineFollowsCount = true,
            subLine = true,
            action = true,
        )
    }
    StatusPillKind.PAIRING_UNFINISHED -> PairedStatusSummary(
        lead = PairedStatusLead.PAIRING_UNFINISHED,
        markLineFollowsCount = false,
        subLine = true,
        action = false,
    )
    StatusPillKind.CONNECTED,
    StatusPillKind.IMPORT_REVIEW,
    StatusPillKind.IMPORT_ATTENTION,
    -> PairedStatusSummary(
        lead = PairedStatusLead.CAUGHT_UP,
        markLineFollowsCount = false,
        subLine = true,
        action = false,
    )
    StatusPillKind.SYNCING -> if (showCount) {
        PairedStatusSummary(
            lead = PairedStatusLead.COUNT,
            markLineFollowsCount = false,
            subLine = true,
            action = false,
        )
    } else {
        PairedStatusSummary(
            lead = PairedStatusLead.SYNCING_LINGER,
            markLineFollowsCount = false,
            subLine = false,
            action = false,
        )
    }
    StatusPillKind.WAITING -> if (showCount) {
        PairedStatusSummary(
            lead = PairedStatusLead.COUNT,
            markLineFollowsCount = false,
            subLine = true,
            action = false,
        )
    } else {
        PairedStatusSummary(
            lead = PairedStatusLead.WAITING_UNCOUNTED,
            markLineFollowsCount = false,
            subLine = true,
            action = false,
        )
    }
    StatusPillKind.CONNECTING -> if (showCount) {
        PairedStatusSummary(
            lead = PairedStatusLead.COUNT,
            markLineFollowsCount = false,
            subLine = true,
            action = false,
        )
    } else {
        PairedStatusSummary(
            lead = PairedStatusLead.CONNECTING,
            markLineFollowsCount = false,
            subLine = false,
            action = false,
        )
    }
    StatusPillKind.OFFLINE -> if (showCount) {
        PairedStatusSummary(
            lead = PairedStatusLead.COUNT,
            markLineFollowsCount = false,
            subLine = true,
            action = false,
        )
    } else {
        PairedStatusSummary(
            lead = PairedStatusLead.OFFLINE_UNREACHABLE,
            markLineFollowsCount = false,
            subLine = true,
            action = false,
        )
    }
    StatusPillKind.UNAVAILABLE -> PairedStatusSummary(
        lead = PairedStatusLead.UNAVAILABLE,
        markLineFollowsCount = false,
        subLine = false,
        action = false,
    )
    }
}
