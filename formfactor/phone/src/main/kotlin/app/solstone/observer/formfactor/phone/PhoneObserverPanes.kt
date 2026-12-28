// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.i18n.phoneText

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.observer.harness.LoadState
import app.solstone.observer.harness.SourcesReadModel
import app.solstone.core.identity.JournalMarkPresentation
import app.solstone.core.pl.JournalVersionReading

@Composable
internal fun PhoneDetailPane(
    top: PhoneRoute?,
    loadState: LoadState<SourcesReadModel>,
    onStartObserving: () -> Unit,
    onGrantPermissions: (String) -> Unit,
    onConnectJournal: () -> Unit,
    onManageLocalStorage: () -> Unit,
    onOpenLocationSettings: () -> Unit = {},
    onRetryAudioOff: () -> Unit = {},
    onDismissScreenFailure: () -> Unit = {},
    journalPaired: Boolean,
    journalFacts: PhoneJournalFacts,
    journalMarkPresentation: JournalMarkPresentation,
    hapticsEnabled: Boolean,
    notificationsEnabled: Boolean,
    journalNotificationRow: PhoneJournalNotificationRow? = null,
    onChooseJournalDeliveryApp: () -> Unit = {},
    journalPushOn: Boolean = false,
    onJournalPushChange: (Boolean) -> Unit = {},
    journalDeliveredBy: String? = null,
    loadEventLog: suspend () -> String = { "" },
    problemReports: List<String>,
    journalMutationFailed: Boolean,
    journalMutationFromThisDevice: Boolean = false,
    notificationTestFailed: Boolean,
    notificationTestSent: Boolean = false,
    appNotificationsAllowed: Boolean = false,
    journalChannelBlocked: Boolean = false,
    noticeTablet: Boolean = false,
    onHapticsChanged: (Boolean) -> Unit,
    onCheckConnection: () -> Unit,
    onForgetJournal: () -> Unit,
    onUnpairThisDevice: () -> Unit = onForgetJournal,
    deviceChoicePending: Boolean = false,
    onDeviceChoice: () -> Unit = {},
    onOpenNotificationSettings: () -> Unit,
    onSendTestNotification: () -> Unit,
    onReportProblem: () -> Unit,
    onSaveProblemReport: () -> Unit,
    onCopyAbout: (String) -> Boolean,
    extraSourceIds: List<String> = emptyList(),
    aboutBlock: String? = null,
    onOpenTechnicalDetails: () -> Unit,
    onOpenEventLog: () -> Unit,
    onOpenProblemReports: () -> Unit,
    onOpenLicences: () -> Unit,
    onOpenSource: (String) -> Unit,
    onOpenFolder: (String) -> Unit = {},
    onPopDetail: () -> Unit = {},
    onConfirmMark: () -> Unit,
    onOpenImport: () -> Unit = {},
    defaultDetailStatus: PhoneDefaultDetailStatus,
    onRefreshStatus: (() -> Unit)?,
    modifier: Modifier = Modifier,
    version: String = "",
    journalVersion: JournalVersionReading? = null,
    onToggle: (String, app.solstone.observer.harness.SourceWish) -> Unit = { _, _ -> },
    onSetOneUp: () -> Unit = {},
    onAlreadyHaveOne: () -> Unit = onConnectJournal,
    unknownJournals: UnknownJournalsBinding = UnknownJournalsBinding(),
    onDashboardLock: (() -> Unit)? = null,
) {
    Column(modifier.fillMaxSize()) {
        PhoneDetailContent(
            top = top,
            loadState = loadState,
            onStartObserving = onStartObserving,
            onGrantPermissions = onGrantPermissions,
            onConnectJournal = onConnectJournal,
            onManageLocalStorage = onManageLocalStorage,
            onOpenLocationSettings = onOpenLocationSettings,
            onRetryAudioOff = onRetryAudioOff,
            onDismissScreenFailure = onDismissScreenFailure,
            journalPaired = journalPaired,
            journalFacts = journalFacts,
            journalMarkPresentation = journalMarkPresentation,
            hapticsEnabled = hapticsEnabled,
            notificationsEnabled = notificationsEnabled,
            journalNotificationRow = journalNotificationRow,
            onChooseJournalDeliveryApp = onChooseJournalDeliveryApp,
            journalPushOn = journalPushOn,
            onJournalPushChange = onJournalPushChange,
            journalDeliveredBy = journalDeliveredBy,
            loadEventLog = loadEventLog,
            problemReports = problemReports,
            journalMutationFailed = journalMutationFailed,
            journalMutationFromThisDevice = journalMutationFromThisDevice,
            notificationTestFailed = notificationTestFailed,
            notificationTestSent = notificationTestSent,
            appNotificationsAllowed = appNotificationsAllowed,
            journalChannelBlocked = journalChannelBlocked,
            noticeTablet = noticeTablet,
            onHapticsChanged = onHapticsChanged,
            onCheckConnection = onCheckConnection,
            onForgetJournal = onForgetJournal,
            onDashboardLock = onDashboardLock,
            onUnpairThisDevice = onUnpairThisDevice,
            deviceChoicePending = deviceChoicePending,
            onDeviceChoice = onDeviceChoice,
            onOpenNotificationSettings = onOpenNotificationSettings,
            onSendTestNotification = onSendTestNotification,
            onReportProblem = onReportProblem,
            onSaveProblemReport = onSaveProblemReport,
            onCopyAbout = onCopyAbout,
            extraSourceIds = extraSourceIds,
            aboutBlock = aboutBlock,
            onOpenTechnicalDetails = onOpenTechnicalDetails,
            onOpenEventLog = onOpenEventLog,
            onOpenProblemReports = onOpenProblemReports,
            onOpenLicences = onOpenLicences,
            onOpenSource = onOpenSource,
            onOpenFolder = onOpenFolder,
            onPopDetail = onPopDetail,
            onConfirmMark = onConfirmMark,
            onOpenImport = onOpenImport,
            defaultDetailStatus = defaultDetailStatus,
            onRefreshStatus = onRefreshStatus,
            version = version,
            journalVersion = journalVersion,
            onToggle = onToggle,
            onSetOneUp = onSetOneUp,
            onAlreadyHaveOne = onAlreadyHaveOne,
            unknownJournals = unknownJournals,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = PHONE_CONTENT_MARGIN_DP.dp),
        )
    }
}

@Composable
private fun PhoneDetailContent(
    top: PhoneRoute?,
    loadState: LoadState<SourcesReadModel>,
    onStartObserving: () -> Unit,
    onGrantPermissions: (String) -> Unit,
    onConnectJournal: () -> Unit,
    onManageLocalStorage: () -> Unit,
    onOpenLocationSettings: () -> Unit = {},
    onRetryAudioOff: () -> Unit = {},
    onDismissScreenFailure: () -> Unit = {},
    journalPaired: Boolean,
    journalFacts: PhoneJournalFacts,
    journalMarkPresentation: JournalMarkPresentation,
    hapticsEnabled: Boolean,
    notificationsEnabled: Boolean,
    journalNotificationRow: PhoneJournalNotificationRow? = null,
    onChooseJournalDeliveryApp: () -> Unit = {},
    journalPushOn: Boolean = false,
    onJournalPushChange: (Boolean) -> Unit = {},
    journalDeliveredBy: String? = null,
    loadEventLog: suspend () -> String = { "" },
    problemReports: List<String>,
    journalMutationFailed: Boolean,
    journalMutationFromThisDevice: Boolean = false,
    notificationTestFailed: Boolean,
    notificationTestSent: Boolean = false,
    appNotificationsAllowed: Boolean = false,
    journalChannelBlocked: Boolean = false,
    noticeTablet: Boolean = false,
    onHapticsChanged: (Boolean) -> Unit,
    onCheckConnection: () -> Unit,
    onForgetJournal: () -> Unit,
    onUnpairThisDevice: () -> Unit = onForgetJournal,
    deviceChoicePending: Boolean,
    onDeviceChoice: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onSendTestNotification: () -> Unit,
    onReportProblem: () -> Unit,
    onSaveProblemReport: () -> Unit,
    onCopyAbout: (String) -> Boolean,
    extraSourceIds: List<String> = emptyList(),
    aboutBlock: String? = null,
    onOpenTechnicalDetails: () -> Unit,
    onOpenEventLog: () -> Unit,
    onOpenProblemReports: () -> Unit,
    onOpenLicences: () -> Unit,
    onOpenSource: (String) -> Unit,
    onOpenFolder: (String) -> Unit = {},
    onPopDetail: () -> Unit = {},
    onConfirmMark: () -> Unit,
    onOpenImport: () -> Unit = {},
    defaultDetailStatus: PhoneDefaultDetailStatus,
    onRefreshStatus: (() -> Unit)?,
    modifier: Modifier,
    version: String = "",
    journalVersion: JournalVersionReading? = null,
    onToggle: (String, app.solstone.observer.harness.SourceWish) -> Unit = { _, _ -> },
    onSetOneUp: () -> Unit = {},
    onAlreadyHaveOne: () -> Unit = onConnectJournal,
    unknownJournals: UnknownJournalsBinding = UnknownJournalsBinding(),
    onDashboardLock: (() -> Unit)? = null,
) {
    when (top) {
        null -> PhoneDefaultDetailPane(
            status = defaultDetailStatus,
            onConnectJournal = onConnectJournal,
            onOpenSource = onOpenSource,
            onConfirmMark = onConfirmMark,
            onRefreshStatus = onRefreshStatus,
            journalFacts = journalFacts,
            onOpenTechnicalDetails = onOpenTechnicalDetails,
            onOpenImport = onOpenImport,
            onOpenUnknownJournal = unknownJournals.onOpen,
            onPairAgain = onAlreadyHaveOne,
            modifier = modifier,
            onSetOneUp = onSetOneUp,
            onAlreadyHaveOne = onAlreadyHaveOne,
        )
        is PhoneRoute.UnknownJournal -> PhoneUnknownJournalRoute(
            route = top,
            binding = unknownJournals,
            yourJournal = journalMarkPresentation,
            onPairAgain = onAlreadyHaveOne,
            modifier = modifier,
        )
        PhoneRoute.AboutSolstone -> PhoneAboutPane(
            onOpenLicences = onOpenLicences,
            reading = journalVersion,
            copy = onCopyAbout,
            aboutBlock = aboutBlock,
            modifier = modifier,
        )
        PhoneRoute.Licences -> PhoneLicencesPane(modifier = modifier)
        PhoneRoute.Import -> LocalPhoneImport.current.let {
            PhoneImportPane(
                modifier = modifier,
                state = it.state,
                actions = it.actions.copy(onConnectJournal = onConnectJournal),
            )
        }
        PhoneRoute.AddMore -> PhoneAddMorePane(
            onOpenSource = onOpenSource,
            extraSourceIds = extraSourceIds,
            sources = (loadState as? LoadState.Loaded)?.value?.sources.orEmpty(),
            onOpenImport = onOpenImport,
            onConnectJournal = onConnectJournal,
            modifier = modifier,
        )
        PhoneRoute.YourJournal -> PhoneYourJournalPane(
            paired = journalPaired,
            presentation = journalMarkPresentation,
            onConnectJournal = onConnectJournal,
            onForgetJournal = onForgetJournal,
            mutationFailed = journalMutationFailed && !journalMutationFromThisDevice,
            onSetOneUp = onSetOneUp,
            onAlreadyHaveOne = onAlreadyHaveOne,
            modifier = modifier,
        )
        // Reached from `pair a new journal`. With no journal, every door leads to `your journal`.
        PhoneRoute.JournalSetup -> PhonePaneScaffold(
            modifier.semantics { paneTitle = spokenPaneTitle(PhoneRoute.JournalSetup) },
        ) {
            Spacer(Modifier.height(ShellMetrics.sectionGap))
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                PhoneJournalSetup(
                    onSetOneUp = onSetOneUp,
                    onAlreadyHaveOne = onAlreadyHaveOne,
                    showsDataLine = !journalPaired,
                )
            }
        }
        PhoneRoute.ThisDevice -> PhoneThisDevicePane(
            version = version,
            hapticsEnabled = hapticsEnabled,
            onHapticsChanged = onHapticsChanged,
            onOpenTechnicalDetails = onOpenTechnicalDetails,
            onOpenEventLog = onOpenEventLog,
            onOpenProblemReports = onOpenProblemReports,
            paired = journalPaired,
            onDashboardLock = onDashboardLock,
            onUnpair = onUnpairThisDevice,
            deviceChoicePending = deviceChoicePending,
            onDeviceChoice = onDeviceChoice,
            mutationFailed = journalMutationFailed && journalMutationFromThisDevice,
            modifier = modifier,
        )
        PhoneRoute.TechnicalDetails -> PhoneTechnicalDetailsPane(
            facts = journalFacts,
            onCheckConnection = onCheckConnection,
            onOpenEventLog = onOpenEventLog,
            modifier = modifier,
            gapDetails = (defaultDetailStatus as? PhoneDefaultDetailStatus.Paired)
                ?.snapshot
                ?.status
                ?.gapTechnicalDetails
                ?: phoneText("android.gap.not.run"),
            unreadableSwitches = unreadableSwitchesIn(loadState),
        )
        PhoneRoute.EventLog -> PhoneEventLogPane(loadEventLog = loadEventLog, modifier = modifier)
        PhoneRoute.ProblemReports -> PhoneProblemReportsPane(
            reports = problemReports,
            onSaveReport = onSaveProblemReport,
            onReportProblem = onReportProblem,
            modifier = modifier,
        )
        PhoneRoute.Notifications -> PhoneNotificationsPane(
            appNotificationsAllowed = appNotificationsAllowed,
            journalChannelBlocked = journalChannelBlocked,
            paired = journalPaired,
            tablet = noticeTablet,
            testSent = notificationTestSent,
            testFailed = notificationTestFailed,
            onOpenSettings = onOpenNotificationSettings,
            onSendTest = onSendTestNotification,
            onPair = onConnectJournal,
            onConnectionDetails = onOpenTechnicalDetails,
            journalNotificationRow = journalNotificationRow,
            onChooseJournalDeliveryApp = onChooseJournalDeliveryApp,
            journalPushOn = journalPushOn,
            onJournalPushChange = onJournalPushChange,
            journalDeliveredBy = journalDeliveredBy,
            modifier = modifier,
        )
        PhoneRoute.CalendarSetup -> {
            val unreadable = unreadableSwitchesIn(loadState)
            if (unreadable != null) {
                PassiveSourceSwitchesUnreadablePane(
                    route = PhoneRoute.CalendarSetup,
                    failure = unreadable,
                    modifier = modifier,
                )
            } else {
                PhoneCalendarPane(
                    modifier = modifier,
                    verdict = sourceStateIn(loadState, "calendar"),
                    onCreateJournal = onSetOneUp,
                    onConnectJournal = onAlreadyHaveOne,
                )
            }
        }
        PhoneRoute.Help -> PhoneHelpPane(
            reading = journalVersion,
            status = defaultDetailStatus,
            aboutBlock = aboutBlock,
            modifier = modifier,
        )
        // Deliberately unimplemented placeholder routes, kept for the navigation
        // tests. They are the only surfaces allowed to expose an identifier.
        PhoneRoute.RouteA,
        PhoneRoute.RouteB,
        PhoneRoute.RouteC,
        PhoneRoute.RouteCChild -> {
            Box(
                modifier
                    .fillMaxSize()
                    .semantics { paneTitle = spokenPaneTitle(top) },
            )
        }
        is PhoneRoute.FolderDetail -> PhoneFolderDetailPane(
            folderId = top.folderId,
            onBack = onPopDetail,
            modifier = modifier,
            onCreateJournal = onSetOneUp,
            onConnectJournal = onAlreadyHaveOne,
        )
        is PhoneRoute.SourceDetail -> if (top.sourceId == "glow") {
            PhonePaneScaffold(modifier.semantics { paneTitle = spokenPaneTitle(top) }) {
                val glow = LocalPhoneGlow.current
                when {
                    !LocalJournalConfirmed.current -> {
                        PhoneJournalPrerequisite()
                        PhoneJournalSetup(onSetOneUp, onAlreadyHaveOne)
                    }
                    glow == null -> PaneNote(
                        phoneText("android.shortcut.glow.unavailable"),
                        Modifier.testTag("glowUnavailable"),
                    )
                    else -> PaneNavRow(
                        label = phoneText("android.glow.settings.title"),
                        onClick = glow.settings,
                        subLine = glow.notice,
                        modifier = Modifier.testTag("glowSettings"),
                    )
                }
            }
        } else if (top.sourceId in setOf("calendar", "obsidian", "screenshots", "folders") &&
            unreadableSwitchesIn(loadState) != null
        ) {
            PassiveSourceSwitchesUnreadablePane(
                route = top,
                failure = requireNotNull(unreadableSwitchesIn(loadState)),
                modifier = modifier,
            )
        } else if (top.sourceId == "calendar") PhoneCalendarPane(
            modifier = modifier,
            verdict = sourceStateIn(loadState, "calendar"),
            onCreateJournal = onSetOneUp,
            onConnectJournal = onAlreadyHaveOne,
        ) else if (top.sourceId == "obsidian") PhoneObsidianPane(
            modifier,
            sourceStateIn(loadState, "obsidian"),
        ) else if (top.sourceId == "screenshots") PhoneScreenshotsPane(
            modifier = modifier,
            verdict = sourceStateIn(loadState, "screenshots"),
            onCreateJournal = onSetOneUp,
            onConnectJournal = onAlreadyHaveOne,
        ) else if (top.sourceId == "folders") PhoneFoldersListPane(
            onOpenFolder = onOpenFolder,
            modifier = modifier,
            storageFull = sourceReasonIn(loadState, "folders") == ReasonCode.STORAGE_FULL,
            onManageLocalStorage = onManageLocalStorage,
            onCreateJournal = onSetOneUp,
            onConnectJournal = onAlreadyHaveOne,
        ) else Box(
            modifier
                .fillMaxSize()
                .semantics { paneTitle = spokenPaneTitle(top) },
        ) {
            PhoneSourceDetail(
                loadState = loadState,
                sourceId = top.sourceId,
                onStartObserving = onStartObserving,
                onGrantPermissions = onGrantPermissions,
                onConnectJournal = onConnectJournal,
                onManageLocalStorage = onManageLocalStorage,
                onToggle = { wish -> onToggle(top.sourceId, wish) },
                onOpenLocationSettings = onOpenLocationSettings,
                onRetryAudioOff = onRetryAudioOff,
                onDismissScreenFailure = onDismissScreenFailure,
            )
        }
    }
}

/** The state word a source page leads with, from the same read model the deck tile draws from. */
internal fun sourceStateIn(loadState: LoadState<SourcesReadModel>, sourceId: String): SourceState? =
    (loadState as? LoadState.Loaded)?.value?.sources?.firstOrNull { it.sourceId == sourceId }?.state

internal fun unreadableSwitchesIn(loadState: LoadState<SourcesReadModel>): app.solstone.observer.harness.WishStoreState.Unreadable? =
    (loadState as? LoadState.Loaded)?.value?.unreadableSwitches

@Composable
private fun PassiveSourceSwitchesUnreadablePane(
    route: PhoneRoute,
    failure: app.solstone.observer.harness.WishStoreState.Unreadable,
    modifier: Modifier = Modifier,
) {
    PhonePaneScaffold(modifier.semantics { paneTitle = spokenPaneTitle(route) }) {
        Spacer(Modifier.height(ShellMetrics.sectionGap))
        SourceVerdict(SourceState.NEEDS_ATTENTION)
        Spacer(Modifier.height(ShellMetrics.sectionGap))
        SwitchesUnreadableBlock(
            failure = failure,
            showLeadHeading = false,
        )
    }
}

internal fun sourceReasonIn(loadState: LoadState<SourcesReadModel>, sourceId: String): ReasonCode? =
    (loadState as? LoadState.Loaded)?.value?.sources?.firstOrNull { it.sourceId == sourceId }?.reason

