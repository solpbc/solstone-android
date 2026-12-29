// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.push.JournalNotificationRow
import androidx.compose.runtime.Immutable
import app.solstone.core.identity.JournalMarkPresentation
import app.solstone.core.watch.courier.WatchCourierStrings
import app.solstone.observer.harness.LoadState
import app.solstone.observer.harness.SourceStatus
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesReadModel

/** Read-only source deck and status values rendered by [PhoneObserverScreen]. */
@Immutable
data class PhoneObserverDeckState(
    val loadState: LoadState<SourcesReadModel>,
    val status: PhoneStatusModel?,
    val waiting: List<SourceStatus> = emptyList(),
    val defaultDetailStatus: PhoneDefaultDetailStatus = PhoneDefaultDetailStatus.Loading,
    val extraSourceIds: List<String> = emptyList(),
    val showWelcome: Boolean = false,
    val version: String = "",
    val aboutBlock: String? = null,
)

/** Callbacks for source capture controls, status refresh, and shell lifecycle actions. */
@Immutable
data class PhoneObserverSourceActions(
    val onToggle: (String, SourceWish) -> Unit = { _, _ -> },
    val onStartObserving: () -> Unit = {},
    val onGrantPermissions: (String) -> Unit = {},
    val onRefreshStatus: (() -> Unit)? = null,
    val onManageLocalStorage: () -> Unit = {},
    val onOpenLocationSettings: () -> Unit = {},
    val onRetryAudioOff: () -> Unit = {},
    val onDismissScreenFailure: () -> Unit = {},
    val onStartLocal: () -> Unit = {},
    val onExitApp: () -> Unit = {},
)

/** Read-only journal pairing, sheet, and fact values rendered by [PhoneObserverScreen]. */
@Immutable
data class PhoneJournalShellState(
    val paired: Boolean = false,
    val markPresentation: JournalMarkPresentation = JournalMarkPresentation.Generic,
    val sheetOpen: Boolean = false,
    val rests: Boolean = false,
    val asked: Long = 0L,
    val canSwipeUp: Boolean = true,
    val pairingOpen: Boolean = false,
    val facts: PhoneJournalFacts = PhoneJournalFacts(),
    val mutationFailed: Boolean = false,
    val mutationFromThisDevice: Boolean = false,
    val deviceChoicePending: Boolean = false,
)

/** Shell-level callbacks for pairing, opening/closing the journal, and connection actions. */
@Immutable
data class PhoneJournalShellActions(
    val onConnectJournal: () -> Unit = {},
    val onOpenJournal: () -> Unit = onConnectJournal,
    val onSetOneUp: () -> Unit = {},
    val onAlreadyHaveOne: () -> Unit = onConnectJournal,
    val onConfirmMark: () -> Unit = {},
    val onDismissPairing: () -> Unit = {},
    val onCheckConnection: () -> Unit = {},
    val onForgetJournal: () -> Unit = {},
    val onUnpairThisDevice: () -> Unit = onForgetJournal,
    val onDeviceChoice: () -> Unit = {},
    val onDashboardLock: (() -> Unit)? = null,
    val onJournalRest: () -> Unit = {},
    val onJournalLeave: () -> Unit = {},
    val onBackAtHome: () -> Unit = {},
    val onCloseJournal: () -> Unit = {},
)

/** Read-only settings, notification posture, and support report values for [PhoneObserverScreen]. */
@Immutable
data class PhoneSettingsShellState(
    val hapticsEnabled: Boolean = true,
    val journalNotificationRow: JournalNotificationRow? = null,
    val journalPushOn: Boolean = false,
    val journalDeliveredBy: String? = null,
    val notificationTestFailed: Boolean = false,
    val notificationTestSent: Boolean = false,
    val appNotificationsAllowed: Boolean = false,
    val journalChannelBlocked: Boolean = false,
    val noticeTablet: Boolean = false,
    val problemReports: List<String> = emptyList(),
)

/** Callbacks for settings, notifications, diagnostics, and support report panes. */
@Immutable
data class PhoneSettingsShellActions(
    val onHapticsChanged: (Boolean) -> Unit = {},
    val onChooseJournalDeliveryApp: () -> Unit = {},
    val onJournalPushChange: (Boolean) -> Unit = {},
    val onOpenNotificationSettings: () -> Unit = {},
    val onSendTestNotification: () -> Unit = {},
    val onReportProblem: () -> Unit = {},
    val onSaveProblemReport: () -> Unit = {},
    val onCopyAbout: (String) -> Boolean = { false },
    val onAboutOpened: () -> Unit = {},
    val loadEventLog: suspend () -> String = { "" },
)

/** Initial route, external route triggers, capture override, and visibility reporting for [PhoneObserverScreen]. */
@Immutable
data class PhoneNavigationInputs(
    val initial: PhoneRouteStack = PhoneRouteStack.Empty,
    val incomingDetail: Pair<Long, PhoneRoute>? = null,
    val incomingClosesJournal: Boolean = false,
    val incomingStatusOpen: Long = 0L,
    val initialShelfOpen: Boolean = false,
    val initialStatusOpen: Boolean = false,
    val technicalDetailsRequest: Long = 0L,
    val captureWidthDp: Int? = null,
    val onVisibilityChanged: (PhoneScreenVisibility) -> Unit = {},
)

/**
 * Narrow journal actions needed inside [PhoneDetailPane]. Omits raw unwrapped connect/setup
 * shell callbacks so detail panes can only invoke the navigation- and haptic-wrapped variants on
 * [PhoneDetailNavigation].
 */
@Immutable
internal data class PhoneDetailJournalActions(
    val onConfirmMark: () -> Unit,
    val onCheckConnection: () -> Unit,
    val onForgetJournal: () -> Unit,
    val onUnpairThisDevice: () -> Unit,
    val onDeviceChoice: () -> Unit,
    val onDashboardLock: (() -> Unit)?,
)

/** Navigation and haptic-wrapped setup callbacks scoped to [PhoneDetailPane]. */
@Immutable
internal data class PhoneDetailNavigation(
    val onNavigateToJournalSetup: () -> Unit,
    val onStartSetOneUp: () -> Unit,
    val onStartAlreadyHaveOne: () -> Unit,
    val onOpenTechnicalDetails: () -> Unit,
    val onOpenEventLog: () -> Unit,
    val onOpenProblemReports: () -> Unit,
    val onOpenLicences: () -> Unit,
    val onOpenSource: (String) -> Unit,
    val onOpenFolder: (String) -> Unit,
    val onPopDetail: () -> Unit,
    val onOpenImport: () -> Unit,
)

/**
 * Which consumer surfaces are currently rendered by [PhoneObserverScreen], used by the shell
 * activity to scope foreground polling loops to screens that display their data.
 */
@Immutable
data class PhoneScreenVisibility(
    val homeVisible: Boolean = false,
    val statusVisible: Boolean = false,
    val defaultDetailRestingVisible: Boolean = false,
    val activeDetailRoute: PhoneRoute? = null,
) {
    companion object {
        val Hidden = PhoneScreenVisibility()
    }
}

internal fun computePhoneScreenVisibility(
    two: Boolean,
    showWelcomeScreen: Boolean,
    pairingOpen: Boolean,
    journalOverHome: Boolean,
    homeHidden: Boolean,
    journalRests: Boolean,
    onTop: Boolean,
    webTileOpen: Boolean,
    statusOpen: Boolean,
    shelfOpen: Boolean,
    top: PhoneRoute?,
): PhoneScreenVisibility {
    if (showWelcomeScreen || pairingOpen) return PhoneScreenVisibility.Hidden
    if (!two) {
        if (journalOverHome) return PhoneScreenVisibility.Hidden
        return PhoneScreenVisibility(
            homeVisible = top == null && !shelfOpen,
            statusVisible = statusOpen,
            defaultDetailRestingVisible = false,
            activeDetailRoute = top.takeIf { !shelfOpen },
        )
    }
    val homeVisible = !homeHidden
    return when {
        webTileOpen -> PhoneScreenVisibility(homeVisible = homeVisible)
        onTop && top != null -> PhoneScreenVisibility(
            homeVisible = homeVisible,
            activeDetailRoute = top,
        )
        onTop && shelfOpen -> PhoneScreenVisibility(homeVisible = homeVisible)
        onTop -> PhoneScreenVisibility(
            homeVisible = homeVisible,
            statusVisible = statusOpen,
        )
        else -> PhoneScreenVisibility(
            homeVisible = homeVisible,
            defaultDetailRestingVisible = !journalRests,
        )
    }
}

fun PhoneScreenVisibility.shouldPollImports(): Boolean =
    homeVisible ||
        statusVisible ||
        defaultDetailRestingVisible ||
        activeDetailRoute == PhoneRoute.Import

fun PhoneScreenVisibility.shouldPollIntake(): Boolean =
    homeVisible ||
        statusVisible ||
        defaultDetailRestingVisible ||
        activeDetailRoute == PhoneRoute.Import ||
        activeDetailRoute == PhoneRoute.CalendarSetup ||
        activeDetailRoute is PhoneRoute.SourceDetail

fun PhoneScreenVisibility.shouldPollWatch(): Boolean =
    homeVisible ||
        activeDetailRoute == PhoneRoute.AddMore ||
        activeDetailRoute == PhoneRoute.SourceDetail(WatchCourierStrings.WATCH)
