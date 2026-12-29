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

@Composable
internal fun PhoneDetailPane(
    top: PhoneRoute?,
    deck: PhoneObserverDeckState,
    sourceActions: PhoneObserverSourceActions,
    journalState: PhoneJournalShellState,
    detailJournalActions: PhoneDetailJournalActions,
    settingsState: PhoneSettingsShellState,
    settingsActions: PhoneSettingsShellActions,
    unknownJournals: UnknownJournalsBinding,
    detailNav: PhoneDetailNavigation,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize()) {
        PhoneDetailContent(
            top = top,
            deck = deck,
            sourceActions = sourceActions,
            journalState = journalState,
            detailJournalActions = detailJournalActions,
            settingsState = settingsState,
            settingsActions = settingsActions,
            unknownJournals = unknownJournals,
            detailNav = detailNav,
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
    deck: PhoneObserverDeckState,
    sourceActions: PhoneObserverSourceActions,
    journalState: PhoneJournalShellState,
    detailJournalActions: PhoneDetailJournalActions,
    settingsState: PhoneSettingsShellState,
    settingsActions: PhoneSettingsShellActions,
    unknownJournals: UnknownJournalsBinding,
    detailNav: PhoneDetailNavigation,
    modifier: Modifier,
) {
    val loadState = deck.loadState
    val journalVersion = deck.status?.journalVersion
    when (top) {
        null -> PhoneDefaultDetailPane(
            status = deck.defaultDetailStatus,
            onConnectJournal = detailNav.onNavigateToJournalSetup,
            onOpenSource = detailNav.onOpenSource,
            onConfirmMark = detailJournalActions.onConfirmMark,
            onRefreshStatus = sourceActions.onRefreshStatus,
            journalFacts = journalState.facts,
            onOpenTechnicalDetails = detailNav.onOpenTechnicalDetails,
            onOpenImport = detailNav.onOpenImport,
            onOpenUnknownJournal = unknownJournals.onOpen,
            onPairAgain = detailNav.onStartAlreadyHaveOne,
            modifier = modifier,
            onSetOneUp = detailNav.onStartSetOneUp,
            onAlreadyHaveOne = detailNav.onStartAlreadyHaveOne,
        )
        is PhoneRoute.UnknownJournal -> PhoneUnknownJournalRoute(
            route = top,
            binding = unknownJournals,
            yourJournal = journalState.markPresentation,
            onPairAgain = detailNav.onStartAlreadyHaveOne,
            modifier = modifier,
        )
        PhoneRoute.AboutSolstone -> PhoneAboutPane(
            onOpenLicences = detailNav.onOpenLicences,
            reading = journalVersion,
            copy = settingsActions.onCopyAbout,
            aboutBlock = deck.aboutBlock,
            modifier = modifier,
        )
        PhoneRoute.Licences -> PhoneLicencesPane(modifier = modifier)
        PhoneRoute.Import -> LocalPhoneImport.current.let {
            PhoneImportPane(
                modifier = modifier,
                state = it.state,
                actions = it.actions.copy(onConnectJournal = detailNav.onNavigateToJournalSetup),
            )
        }
        PhoneRoute.AddMore -> PhoneAddMorePane(
            onOpenSource = detailNav.onOpenSource,
            extraSourceIds = deck.extraSourceIds,
            sources = (loadState as? LoadState.Loaded)?.value?.sources.orEmpty(),
            onOpenImport = detailNav.onOpenImport,
            onConnectJournal = detailNav.onNavigateToJournalSetup,
            modifier = modifier,
        )
        PhoneRoute.YourJournal -> PhoneYourJournalPane(
            paired = journalState.paired,
            presentation = journalState.markPresentation,
            onConnectJournal = detailNav.onNavigateToJournalSetup,
            onForgetJournal = detailJournalActions.onForgetJournal,
            mutationFailed = journalState.mutationFailed && !journalState.mutationFromThisDevice,
            onSetOneUp = detailNav.onStartSetOneUp,
            onAlreadyHaveOne = detailNav.onStartAlreadyHaveOne,
            modifier = modifier,
        )
        // Reached from `pair a new journal`. With no journal, every door leads to `your journal`.
        PhoneRoute.JournalSetup -> PhonePaneScaffold(
            modifier.semantics { paneTitle = spokenPaneTitle(PhoneRoute.JournalSetup) },
        ) {
            Spacer(Modifier.height(ShellMetrics.sectionGap))
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                PhoneJournalSetup(
                    onSetOneUp = detailNav.onStartSetOneUp,
                    onAlreadyHaveOne = detailNav.onStartAlreadyHaveOne,
                    showsDataLine = !journalState.paired,
                )
            }
        }
        PhoneRoute.ThisDevice -> PhoneThisDevicePane(
            version = deck.version,
            hapticsEnabled = settingsState.hapticsEnabled,
            onHapticsChanged = settingsActions.onHapticsChanged,
            onOpenTechnicalDetails = detailNav.onOpenTechnicalDetails,
            onOpenEventLog = detailNav.onOpenEventLog,
            onOpenProblemReports = detailNav.onOpenProblemReports,
            paired = journalState.paired,
            onDashboardLock = detailJournalActions.onDashboardLock,
            onUnpair = detailJournalActions.onUnpairThisDevice,
            deviceChoicePending = journalState.deviceChoicePending,
            onDeviceChoice = detailJournalActions.onDeviceChoice,
            mutationFailed = journalState.mutationFailed && journalState.mutationFromThisDevice,
            modifier = modifier,
        )
        PhoneRoute.TechnicalDetails -> PhoneTechnicalDetailsPane(
            facts = journalState.facts,
            onCheckConnection = detailJournalActions.onCheckConnection,
            onOpenEventLog = detailNav.onOpenEventLog,
            modifier = modifier,
            gapDetails = (deck.defaultDetailStatus as? PhoneDefaultDetailStatus.Paired)
                ?.snapshot
                ?.status
                ?.gapTechnicalDetails
                ?: phoneText("android.gap.not.run"),
            unreadableSwitches = unreadableSwitchesIn(loadState),
        )
        PhoneRoute.EventLog -> PhoneEventLogPane(loadEventLog = settingsActions.loadEventLog, modifier = modifier)
        PhoneRoute.ProblemReports -> PhoneProblemReportsPane(
            reports = settingsState.problemReports,
            onSaveReport = settingsActions.onSaveProblemReport,
            onReportProblem = settingsActions.onReportProblem,
            modifier = modifier,
        )
        PhoneRoute.Notifications -> PhoneNotificationsPane(
            appNotificationsAllowed = settingsState.appNotificationsAllowed,
            journalChannelBlocked = settingsState.journalChannelBlocked,
            paired = journalState.paired,
            tablet = settingsState.noticeTablet,
            testSent = settingsState.notificationTestSent,
            testFailed = settingsState.notificationTestFailed,
            onOpenSettings = settingsActions.onOpenNotificationSettings,
            onSendTest = settingsActions.onSendTestNotification,
            onPair = detailNav.onNavigateToJournalSetup,
            onConnectionDetails = detailNav.onOpenTechnicalDetails,
            journalNotificationRow = settingsState.journalNotificationRow,
            onChooseJournalDeliveryApp = settingsActions.onChooseJournalDeliveryApp,
            journalPushOn = settingsState.journalPushOn,
            onJournalPushChange = settingsActions.onJournalPushChange,
            journalDeliveredBy = settingsState.journalDeliveredBy,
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
                    onCreateJournal = detailNav.onStartSetOneUp,
                    onConnectJournal = detailNav.onStartAlreadyHaveOne,
                )
            }
        }
        PhoneRoute.Help -> PhoneHelpPane(
            reading = journalVersion,
            status = deck.defaultDetailStatus,
            aboutBlock = deck.aboutBlock,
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
            onBack = detailNav.onPopDetail,
            modifier = modifier,
            onCreateJournal = detailNav.onStartSetOneUp,
            onConnectJournal = detailNav.onStartAlreadyHaveOne,
        )
        is PhoneRoute.SourceDetail -> if (top.sourceId == "glow") {
            PhonePaneScaffold(modifier.semantics { paneTitle = spokenPaneTitle(top) }) {
                val glow = LocalPhoneGlow.current
                when {
                    !LocalJournalConfirmed.current -> {
                        PhoneJournalPrerequisite()
                        PhoneJournalSetup(detailNav.onStartSetOneUp, detailNav.onStartAlreadyHaveOne)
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
            onCreateJournal = detailNav.onStartSetOneUp,
            onConnectJournal = detailNav.onStartAlreadyHaveOne,
        ) else if (top.sourceId == "obsidian") PhoneObsidianPane(
            modifier,
            sourceStateIn(loadState, "obsidian"),
        ) else if (top.sourceId == "screenshots") PhoneScreenshotsPane(
            modifier = modifier,
            verdict = sourceStateIn(loadState, "screenshots"),
            onCreateJournal = detailNav.onStartSetOneUp,
            onConnectJournal = detailNav.onStartAlreadyHaveOne,
        ) else if (top.sourceId == "folders") PhoneFoldersListPane(
            onOpenFolder = detailNav.onOpenFolder,
            modifier = modifier,
            storageFull = sourceReasonIn(loadState, "folders") == ReasonCode.STORAGE_FULL,
            onManageLocalStorage = sourceActions.onManageLocalStorage,
            onCreateJournal = detailNav.onStartSetOneUp,
            onConnectJournal = detailNav.onStartAlreadyHaveOne,
        ) else Box(
            modifier
                .fillMaxSize()
                .semantics { paneTitle = spokenPaneTitle(top) },
        ) {
            PhoneSourceDetail(
                loadState = loadState,
                sourceId = top.sourceId,
                onStartObserving = sourceActions.onStartObserving,
                onGrantPermissions = sourceActions.onGrantPermissions,
                onConnectJournal = detailNav.onNavigateToJournalSetup,
                onManageLocalStorage = sourceActions.onManageLocalStorage,
                onToggle = { wish -> sourceActions.onToggle(top.sourceId, wish) },
                onOpenLocationSettings = sourceActions.onOpenLocationSettings,
                onRetryAudioOff = sourceActions.onRetryAudioOff,
                onDismissScreenFailure = sourceActions.onDismissScreenFailure,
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

