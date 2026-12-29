// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.push.JournalNotificationRow
import androidx.compose.material3.adaptive.Posture
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.solstone.core.identity.JournalMarkPresentation
import app.solstone.observer.harness.LoadState
import app.solstone.observer.harness.SourceStatus
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesReadModel

/**
 * Test-only fixture adapter keeping existing `:formfactor:phone` Compose tests concise while
 * production code exclusively uses the grouped [PhoneObserverScreen] signature.
 */
@Composable
internal fun PhoneObserverScreen(
    loadState: LoadState<SourcesReadModel>,
    status: PhoneStatusModel?,
    waiting: List<SourceStatus> = emptyList(),
    defaultDetailStatus: PhoneDefaultDetailStatus = PhoneDefaultDetailStatus.Loading,
    onRefreshStatus: (() -> Unit)? = null,
    onToggle: (String, SourceWish) -> Unit,
    onStartObserving: () -> Unit,
    onGrantPermissions: (String) -> Unit = {},
    onConnectJournal: () -> Unit = {},
    onOpenJournal: () -> Unit = onConnectJournal,
    onSetOneUp: () -> Unit = {},
    onAlreadyHaveOne: () -> Unit = onConnectJournal,
    journalPaired: Boolean = false,
    journalMarkPresentation: JournalMarkPresentation = JournalMarkPresentation.Generic,
    journalSheetOpen: Boolean = false,
    pairingOpen: Boolean = false,
    onDismissPairing: () -> Unit = {},
    journalFacts: PhoneJournalFacts = PhoneJournalFacts(),
    hapticsEnabled: Boolean = true,
    journalNotificationRow: JournalNotificationRow? = null,
    onChooseJournalDeliveryApp: () -> Unit = {},
    journalPushOn: Boolean = false,
    onJournalPushChange: (Boolean) -> Unit = {},
    journalDeliveredBy: String? = null,
    loadEventLog: suspend () -> String = { "" },
    problemReports: List<String> = emptyList(),
    journalMutationFailed: Boolean = false,
    journalMutationFromThisDevice: Boolean = false,
    notificationTestFailed: Boolean = false,
    notificationTestSent: Boolean = false,
    appNotificationsAllowed: Boolean = false,
    journalChannelBlocked: Boolean = false,
    noticeTablet: Boolean = false,
    showWelcome: Boolean = false,
    onStartLocal: () -> Unit = {},
    onHapticsChanged: (Boolean) -> Unit = {},
    onCheckConnection: () -> Unit = {},
    onForgetJournal: () -> Unit = {},
    onUnpairThisDevice: () -> Unit = onForgetJournal,
    deviceChoicePending: Boolean = false,
    onDeviceChoice: () -> Unit = {},
    onOpenNotificationSettings: () -> Unit = {},
    onSendTestNotification: () -> Unit = {},
    onReportProblem: () -> Unit = {},
    onSaveProblemReport: () -> Unit = {},
    onCopyAbout: (String) -> Boolean = { false },
    aboutBlock: String? = null,
    onAboutOpened: () -> Unit = {},
    onManageLocalStorage: () -> Unit = {},
    onOpenLocationSettings: () -> Unit = {},
    onRetryAudioOff: () -> Unit = {},
    onDismissScreenFailure: () -> Unit = {},
    technicalDetailsRequest: Long = 0L,
    extraSourceIds: List<String> = emptyList(),
    modifier: Modifier = Modifier,
    initial: PhoneRouteStack = PhoneRouteStack.Empty,
    incomingDetail: Pair<Long, PhoneRoute>? = null,
    incomingClosesJournal: Boolean = false,
    incomingStatusOpen: Long = 0L,
    initialShelfOpen: Boolean = false,
    initialStatusOpen: Boolean = false,
    version: String = "",
    posture: Posture? = null,
    captureWidthDp: Int? = null,
    onConfirmMark: () -> Unit = {},
    onDashboardLock: (() -> Unit)? = null,
    journalRests: Boolean = false,
    journalAsked: Long = 0L,
    onJournalRest: () -> Unit = {},
    onJournalLeave: () -> Unit = {},
    onBackAtHome: () -> Unit = {},
    onCloseJournal: () -> Unit = {},
    onExitApp: () -> Unit = {},
    canSwipeUpToJournal: Boolean = true,
    onVisibilityChanged: (PhoneScreenVisibility) -> Unit = {},
    journal: @Composable (PhoneJournalPlace) -> Unit = {},
) {
    val deck = PhoneObserverDeckState(
        loadState = loadState,
        status = status,
        waiting = waiting,
        defaultDetailStatus = defaultDetailStatus,
        extraSourceIds = extraSourceIds,
        showWelcome = showWelcome,
        version = version,
        aboutBlock = aboutBlock,
    )
    val sourceActions = PhoneObserverSourceActions(
        onToggle = onToggle,
        onStartObserving = onStartObserving,
        onGrantPermissions = onGrantPermissions,
        onRefreshStatus = onRefreshStatus,
        onManageLocalStorage = onManageLocalStorage,
        onOpenLocationSettings = onOpenLocationSettings,
        onRetryAudioOff = onRetryAudioOff,
        onDismissScreenFailure = onDismissScreenFailure,
        onStartLocal = onStartLocal,
        onExitApp = onExitApp,
    )
    val journalState = PhoneJournalShellState(
        paired = journalPaired,
        markPresentation = journalMarkPresentation,
        sheetOpen = journalSheetOpen,
        rests = journalRests,
        asked = journalAsked,
        canSwipeUp = canSwipeUpToJournal,
        pairingOpen = pairingOpen,
        facts = journalFacts,
        mutationFailed = journalMutationFailed,
        mutationFromThisDevice = journalMutationFromThisDevice,
        deviceChoicePending = deviceChoicePending,
    )
    val journalActions = PhoneJournalShellActions(
        onConnectJournal = onConnectJournal,
        onOpenJournal = onOpenJournal,
        onSetOneUp = onSetOneUp,
        onAlreadyHaveOne = onAlreadyHaveOne,
        onConfirmMark = onConfirmMark,
        onDismissPairing = onDismissPairing,
        onCheckConnection = onCheckConnection,
        onForgetJournal = onForgetJournal,
        onUnpairThisDevice = onUnpairThisDevice,
        onDeviceChoice = onDeviceChoice,
        onDashboardLock = onDashboardLock,
        onJournalRest = onJournalRest,
        onJournalLeave = onJournalLeave,
        onBackAtHome = onBackAtHome,
        onCloseJournal = onCloseJournal,
    )
    val settingsState = PhoneSettingsShellState(
        hapticsEnabled = hapticsEnabled,
        journalNotificationRow = journalNotificationRow,
        journalPushOn = journalPushOn,
        journalDeliveredBy = journalDeliveredBy,
        notificationTestFailed = notificationTestFailed,
        notificationTestSent = notificationTestSent,
        appNotificationsAllowed = appNotificationsAllowed,
        journalChannelBlocked = journalChannelBlocked,
        noticeTablet = noticeTablet,
        problemReports = problemReports,
    )
    val settingsActions = PhoneSettingsShellActions(
        onHapticsChanged = onHapticsChanged,
        onChooseJournalDeliveryApp = onChooseJournalDeliveryApp,
        onJournalPushChange = onJournalPushChange,
        onOpenNotificationSettings = onOpenNotificationSettings,
        onSendTestNotification = onSendTestNotification,
        onReportProblem = onReportProblem,
        onSaveProblemReport = onSaveProblemReport,
        onCopyAbout = onCopyAbout,
        onAboutOpened = onAboutOpened,
        loadEventLog = loadEventLog,
    )
    val navigation = PhoneNavigationInputs(
        initial = initial,
        incomingDetail = incomingDetail,
        incomingClosesJournal = incomingClosesJournal,
        incomingStatusOpen = incomingStatusOpen,
        initialShelfOpen = initialShelfOpen,
        initialStatusOpen = initialStatusOpen,
        technicalDetailsRequest = technicalDetailsRequest,
        captureWidthDp = captureWidthDp,
        onVisibilityChanged = onVisibilityChanged,
    )
    if (posture != null) {
        PhoneObserverScreen(
            deck = deck,
            sourceActions = sourceActions,
            journalState = journalState,
            journalActions = journalActions,
            settingsState = settingsState,
            settingsActions = settingsActions,
            navigation = navigation,
            posture = posture,
            modifier = modifier,
            journal = journal,
        )
    } else {
        PhoneObserverScreen(
            deck = deck,
            sourceActions = sourceActions,
            journalState = journalState,
            journalActions = journalActions,
            settingsState = settingsState,
            settingsActions = settingsActions,
            navigation = navigation,
            modifier = modifier,
            journal = journal,
        )
    }
}
