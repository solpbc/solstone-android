// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.i18n.phoneText

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.Posture
import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.layout.AnimatedPane
import androidx.compose.material3.adaptive.layout.ListDetailPaneScaffold
import androidx.compose.material3.adaptive.layout.PaneAdaptedValue
import androidx.compose.material3.adaptive.layout.ThreePaneScaffoldValue
import androidx.compose.material3.adaptive.layout.calculatePaneScaffoldDirectiveWithTwoPanesOnMediumWidth
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.window.core.layout.WindowSizeClass
import app.solstone.core.identity.JournalMarkPresentation
import app.solstone.observer.harness.LoadState
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesReadModel
import java.time.LocalTime
import android.view.HapticFeedbackConstants
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

// INTERIM: owner-facing accessible name for the up control; pending copy ruling.
private val UP_CONTENT_DESCRIPTION get() = phoneText("android.phone.up")
private val SHELF_CONTENT_DESCRIPTION get() = phoneText("android.shelf.settings")

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
private val permanentDeckValue = ThreePaneScaffoldValue(
    PaneAdaptedValue.Expanded,
    PaneAdaptedValue.Expanded,
    PaneAdaptedValue.Hidden,
)

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
fun PhoneObserverScreen(
    loadState: LoadState<SourcesReadModel>,
    status: PhoneStatusModel?,
    waiting: List<app.solstone.observer.harness.SourceStatus> = emptyList(),
    defaultDetailStatus: PhoneDefaultDetailStatus = PhoneDefaultDetailStatus.Loading,
    onRefreshStatus: (() -> Unit)? = null,
    onToggle: (String, SourceWish) -> Unit,
    onStartObserving: () -> Unit,
    onGrantPermissions: (String) -> Unit = {},
    onConnectJournal: () -> Unit = {},
    onOpenJournal: () -> Unit = onConnectJournal,
    onSetOneUp: () -> Unit = {},
    onSendLink: () -> Unit = {},
    onAlreadyHaveOne: () -> Unit = onConnectJournal,
    journalPaired: Boolean = false,
    journalMarkPresentation: JournalMarkPresentation = JournalMarkPresentation.Generic,
    journalSheetOpen: Boolean = false,
    pairingOpen: Boolean = false,
    onDismissPairing: () -> Unit = {},
    journalFacts: PhoneJournalFacts = PhoneJournalFacts(),
    hapticsEnabled: Boolean = true,
    notificationsEnabled: Boolean = false,
    journalNotificationRow: PhoneJournalNotificationRow? = null,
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
    technicalDetailsRequest: Long = 0,
    extraSourceIds: List<String> = emptyList(),
    modifier: Modifier = Modifier,
    initial: PhoneRouteStack = PhoneRouteStack.Empty,
    incomingDetail: Pair<Long, PhoneRoute>? = null,
    initialShelfOpen: Boolean = false,
    initialStatusOpen: Boolean = false,
    version: String = "",
    captureWidthDp: Int? = null,
    onConfirmMark: () -> Unit,
    paneStatus: PhoneStatusModel? = status,
    onStatusContentVisible: (Boolean) -> Unit = {},
    onDashboardLock: (() -> Unit)? = null,
) {
    val windowAdaptiveInfo = currentWindowAdaptiveInfo(
        supportLargeAndXLargeWidth = true,
    )
    PhoneObserverScreen(
        loadState = loadState,
        status = status,
        waiting = waiting,
        defaultDetailStatus = defaultDetailStatus,
        onRefreshStatus = onRefreshStatus,
        onToggle = onToggle,
        onStartObserving = onStartObserving,
        onGrantPermissions = onGrantPermissions,
        onConnectJournal = onConnectJournal,
        onOpenJournal = onOpenJournal,
        onSetOneUp = onSetOneUp,
        onSendLink = onSendLink,
        onAlreadyHaveOne = onAlreadyHaveOne,
        journalPaired = journalPaired,
        journalMarkPresentation = journalMarkPresentation,
        journalSheetOpen = journalSheetOpen,
        pairingOpen = pairingOpen,
        onDismissPairing = onDismissPairing,
        journalFacts = journalFacts,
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
        showWelcome = showWelcome,
        onStartLocal = onStartLocal,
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
        aboutBlock = aboutBlock,
        onAboutOpened = onAboutOpened,
        onManageLocalStorage = onManageLocalStorage,
        onOpenLocationSettings = onOpenLocationSettings,
        onRetryAudioOff = onRetryAudioOff,
        onDismissScreenFailure = onDismissScreenFailure,
        technicalDetailsRequest = technicalDetailsRequest,
        extraSourceIds = extraSourceIds,
        modifier = modifier,
        initial = initial,
        incomingDetail = incomingDetail,
        initialShelfOpen = initialShelfOpen,
        initialStatusOpen = initialStatusOpen,
        version = version,
        windowAdaptiveInfo = captureWidthDp?.let { widthDp ->
            WindowAdaptiveInfo(
                windowSizeClass = WindowSizeClass(widthDp, CAPTURE_HEIGHT_DP),
                windowPosture = Posture(),
            )
        } ?: windowAdaptiveInfo,
        onConfirmMark = onConfirmMark,
        paneStatus = paneStatus,
        onStatusContentVisible = onStatusContentVisible,
    )
}

private const val CAPTURE_HEIGHT_DP = 800

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
internal fun PhoneObserverScreen(
    loadState: LoadState<SourcesReadModel>,
    status: PhoneStatusModel?,
    waiting: List<app.solstone.observer.harness.SourceStatus> = emptyList(),
    defaultDetailStatus: PhoneDefaultDetailStatus = PhoneDefaultDetailStatus.Loading,
    onRefreshStatus: (() -> Unit)? = null,
    onToggle: (String, SourceWish) -> Unit,
    onStartObserving: () -> Unit,
    onGrantPermissions: (String) -> Unit = {},
    onConnectJournal: () -> Unit = {},
    onOpenJournal: () -> Unit = onConnectJournal,
    onSetOneUp: () -> Unit = {},
    onSendLink: () -> Unit = {},
    onAlreadyHaveOne: () -> Unit = onConnectJournal,
    journalPaired: Boolean = false,
    journalMarkPresentation: JournalMarkPresentation = JournalMarkPresentation.Generic,
    journalSheetOpen: Boolean = false,
    pairingOpen: Boolean = false,
    onDismissPairing: () -> Unit = {},
    journalFacts: PhoneJournalFacts = PhoneJournalFacts(),
    hapticsEnabled: Boolean = true,
    notificationsEnabled: Boolean = false,
    journalNotificationRow: PhoneJournalNotificationRow? = null,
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
    onCopyAbout: (String) -> Boolean,
    aboutBlock: String? = null,
    onAboutOpened: () -> Unit = {},
    onManageLocalStorage: () -> Unit = {},
    onOpenLocationSettings: () -> Unit = {},
    onRetryAudioOff: () -> Unit = {},
    onDismissScreenFailure: () -> Unit = {},
    technicalDetailsRequest: Long = 0,
    extraSourceIds: List<String> = emptyList(),
    modifier: Modifier = Modifier,
    initial: PhoneRouteStack = PhoneRouteStack.Empty,
    incomingDetail: Pair<Long, PhoneRoute>? = null,
    initialShelfOpen: Boolean = false,
    initialStatusOpen: Boolean = false,
    version: String = "",
    windowAdaptiveInfo: WindowAdaptiveInfo,
    onConfirmMark: () -> Unit,
    paneStatus: PhoneStatusModel? = status,
    onStatusContentVisible: (Boolean) -> Unit = {},
    onDashboardLock: (() -> Unit)? = null,
) {
    var paneStates by rememberPaneStates(
        initial = PaneStates.Empty
            .let { if (initialShelfOpen) it.open(PhonePane.SHELF) else it }
            .let { if (initialStatusOpen) it.open(PhonePane.STATUS) else it },
    )
    var detailStack by rememberPhoneRouteStack(initial)
    LaunchedEffect(technicalDetailsRequest) {
        if (technicalDetailsRequest > 0) {
            detailStack = detailStack.pushInDetail(PhoneRoute.TechnicalDetails)
        }
    }
    val drawerState = rememberDrawerState(
        if (initialShelfOpen) DrawerValue.Open else DrawerValue.Closed,
    )
    LaunchedEffect(incomingDetail) {
        incomingDetail?.let { (_, route) ->
            paneStates = PaneStates.Empty
            drawerState.close()
            detailStack = detailStack.showInDetail(route)
        }
    }
    val latestPaneStates by rememberUpdatedState(paneStates)
    val scope = rememberCoroutineScope()
    val applicationContext = LocalContext.current.applicationContext
    val view = LocalView.current
    val importState = LocalPhoneImport.current.state
    val catalogBinding = LocalPhoneSourcesCatalog.current
    fun withHaptic(action: () -> Unit): () -> Unit = {
        if (hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        action()
    }
    val openerFocusRequester = remember { FocusRequester() }
    val journalFocusRequester = remember { FocusRequester() }
    val firstShelfRowFocusRequester = remember { FocusRequester() }
    val hour = remember { LocalTime.now().hour }
    val minWidthDp = windowAdaptiveInfo
        .windowSizeClass
        .minWidthDp
    val widthClass = classifyWindowWidth(minWidthDp)
    val directive = calculatePaneScaffoldDirectiveWithTwoPanesOnMediumWidth(windowAdaptiveInfo)
    val deckWidth = deckPaneWidth(widthClass)
    val deckGridState = rememberLazyGridState()
    // 🔴 The deck opens at its top, or where the owner left it after a restore, never wherever
    // the load happened to leave it. `import` and `add more` render while the sources load, and a
    // lazy grid holds its place by the key of the first item it shows: when the sources then
    // arrived above `import`, the grid kept `import` in view and the deck opened scrolled to its
    // end, past the owner's own sources. Whether a launch opened at the top or at the end turned
    // on whether the load beat the first frame. So on the sources' first arrival the grid is sent
    // back to the place it held before the load began.
    val deckOpening = remember {
        Snapshot.withoutReadObservation {
            DeckOpening(
                index = deckGridState.firstVisibleItemIndex,
                offset = deckGridState.firstVisibleItemScrollOffset,
                awaitingSources = loadState !is LoadState.Loaded,
            )
        }
    }
    if (deckOpening.awaitingSources && loadState is LoadState.Loaded) {
        deckOpening.awaitingSources = false
        deckGridState.requestScrollToItem(deckOpening.index, deckOpening.offset)
    }
    val renderSplit = widthClass != WidthClass.COMPACT && shouldRenderSplit(
        maxHorizontalPartitions = directive.maxHorizontalPartitions,
        deckPaneWidthDp = deckWidth.value.toInt(),
    )
    val statusOpen = paneStates.isOpen(PhonePane.STATUS)
    val shelfOpen = paneStates.isOpen(PhonePane.SHELF)
    val paneModel = paneStatus ?: status
    val top = detailStack.toList().lastOrNull()
    val statusContentVisible = phoneStatusContentVisible(
        sheetOpen = statusOpen,
        pairingOpen = pairingOpen,
        splitDrawn = renderSplit,
        statusDetailForeground = top == null && (
            defaultDetailStatus is PhoneDefaultDetailStatus.Paired ||
                (defaultDetailStatus is PhoneDefaultDetailStatus.Unpaired && defaultDetailStatus.hasWaiting)
            ),
    )
    LaunchedEffect(statusContentVisible) {
        onStatusContentVisible(statusContentVisible)
    }
    val deckPaneOpen = statusOpen || shelfOpen
    var previousJournalSheetOpen by remember { mutableStateOf(journalSheetOpen) }
    LaunchedEffect(journalSheetOpen) {
        if (previousJournalSheetOpen && !journalSheetOpen && top != PhoneRoute.Import) {
            runCatching { journalFocusRequester.requestFocus() }
        }
        previousJournalSheetOpen = journalSheetOpen
    }
    val popDetail = {
        val remaining = detailStack.toList().dropLast(1)
        detailStack = remaining.fold(PhoneRouteStack.Empty) { stack, route ->
            if (stack.depth == 0) stack.showInDetail(route) else stack.pushInDetail(route)
        }
    }
    val popsDetail = resolveBack(paneStates, detailStack, widthClass).popsDetail
    val navigateToJournalSetup = withHaptic {
        detailStack = detailStack.showInDetail(
            if (journalPaired) PhoneRoute.JournalSetup else PhoneRoute.YourJournal,
        )
        onConnectJournal()
    }
    val unknownJournalsBinding = UnknownJournalsBinding(
        sightings = status?.unknownJournals,
        onOpen = { address -> detailStack = detailStack.pushInDetail(PhoneRoute.UnknownJournal(address)) },
        onGone = { popDetail() },
    )
    LaunchedEffect(drawerState) {
        var previousTarget: DrawerValue? = null
        snapshotFlow { drawerState.targetValue }.collectLatest { target ->
            val previous = previousTarget
            previousTarget = target
            if (previous == null || previous == target) return@collectLatest
            // targetValue changes when drawer intent changes; currentValue waits
            // for animation completion and would leave back handling behind.
            val updatedPaneStates = if (target == DrawerValue.Open) {
                latestPaneStates.open(PhonePane.SHELF)
            } else {
                latestPaneStates.close(PhonePane.SHELF)
            }
            paneStates = updatedPaneStates
        }
    }
    if (showWelcome && !pairingOpen && !journalPaired && !journalSheetOpen &&
        !deckPaneOpen && top == null && incomingDetail == null
    ) {
        PhoneLocalStart(withHaptic(onStartLocal), withHaptic(onSetOneUp), withHaptic(onAlreadyHaveOne))
        return
    }
    val marksOwnPane = top == PhoneRoute.YourJournal
    val showsDeck = top == null || renderSplit
    val showJournalPill = journalPaired && showsDeck && !marksOwnPane
    CompositionLocalProvider(LocalPhoneJournalSheetOpen provides journalSheetOpen) {
        PhoneShell(
        showJournalPill = showJournalPill,
        title = {
            val text = when (val current = top) {
                is PhoneRoute.FolderDetail -> LocalPhoneFolders.current.state.folders
                    .firstOrNull { it.id == current.folderId }?.name ?: headingText(current)
                null -> null
                else -> headingText(current)
            }
            if (text != null) {
                // A page title never breaks inside a word (`scre/ens/hots` at the largest sizes).
                WholeWordText(
                    text = text,
                    modifier = Modifier.semantics { heading() },
                )
            }
        },
        statusAction = {
            status?.let { model ->
                Box {
                    PhoneStatusPill(
                        model = model,
                        onClick = {
                            if (hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                            paneStates = if (statusOpen) {
                                paneStates.close(PhonePane.STATUS)
                            } else {
                                paneStates.open(PhonePane.STATUS)
                            }
                        },
                    )
                    if (statusOpen && !pairingOpen) {
                        PhoneStatusPane(
                            model = paneModel ?: model,
                            onCreateJournal = {
                                paneStates = paneStates.close(PhonePane.STATUS)
                                onSetOneUp()
                            },
                            waiting = waiting,
                            onDismiss = { paneStates = paneStates.close(PhonePane.STATUS) },
                            onOpenSource = { id ->
                                paneStates = paneStates.close(PhonePane.STATUS)
                                detailStack = detailStack.showInDetail(PhoneRoute.SourceDetail(id))
                            },
                            onConfirmMark = {
                                paneStates = paneStates.close(PhonePane.STATUS)
                                onConfirmMark()
                            },
                            onConnectJournal = {
                                paneStates = paneStates.close(PhonePane.STATUS)
                                onAlreadyHaveOne()
                            },
                            journalFacts = journalFacts,
                            onOpenTechnicalDetails = {
                                paneStates = paneStates.close(PhonePane.STATUS)
                                detailStack = detailStack.showInDetail(PhoneRoute.TechnicalDetails)
                            },
                            onOpenImport = {
                                paneStates = paneStates.close(PhonePane.STATUS)
                                detailStack = detailStack.showInDetail(PhoneRoute.Import)
                            },
                            onOpenUnknownJournal = { address ->
                                paneStates = paneStates.close(PhonePane.STATUS)
                                detailStack = detailStack.showInDetail(PhoneRoute.UnknownJournal(address))
                            },
                            onPairAgain = {
                                paneStates = paneStates.close(PhonePane.STATUS)
                                onAlreadyHaveOne()
                            },
                        )
                    }
                }
            }
        },
        // § 2.5: the mark appears on the home pill and inside the journal pane, and
        // NOWHERE else in the shell — "one screen never shows the mark twice". The
        // shell draws the pill over whatever the content slot holds, so without this
        // the pill floated over every source detail and every shelf pane, and on
        // `your journal` it sat under the pane's own mark card.
        journalMark = {
            if (showJournalPill) {
                PhoneJournalMarkPill(
                    onClick = onOpenJournal,
                    paired = true,
                    presentation = journalMarkPresentation,
                    modifier = Modifier.focusRequester(journalFocusRequester),
                )
            }
        },
        navigationIcon = {
            if (!renderSplit && popsDetail) {
                IconButton(
                    onClick = popDetail,
                    modifier = Modifier.testTag("phoneUp"),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.phone_navigation_up),
                        contentDescription = UP_CONTENT_DESCRIPTION,
                    )
                }
            } else {
                var previousShelfOpen by remember { mutableStateOf<Boolean?>(null) }
                // This implements the requirement that input focus return to the opener after close.
                // ModalNavigationDrawer currently resets this request on both Back and dismiss, so the
                // committed test verifies closure, opener visibility, and reopening instead.
                LaunchedEffect(shelfOpen) {
                    val previous = previousShelfOpen
                    previousShelfOpen = shelfOpen
                    if (previous == true && !shelfOpen) {
                        openerFocusRequester.requestFocus()
                    }
                }
                // This branch is only composed while the opener is attached,
                // so a detail depth never requests focus on an absent opener.
                IconButton(
                    onClick = { scope.launch { drawerState.open() } },
                    modifier = Modifier
                        .focusRequester(openerFocusRequester)
                        .testTag("phoneShelfOpener"),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.phone_settings),
                        contentDescription = SHELF_CONTENT_DESCRIPTION,
                    )
                }
            }
        },
        drawerState = drawerState,
        shelfOpen = shelfOpen,
        drawerContent = {
                PhoneShelfContent(
                shelfOpen = shelfOpen,
                    onNavigate = { route ->
                    if (hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    scope.launch {
                        drawerState.close()
                        if (route == PhoneRoute.AboutSolstone) onAboutOpened()
                        detailStack = detailStack.showInDetail(route)
                    }
                },
                version = version,
                firstRowFocusRequester = firstShelfRowFocusRequester,
                onOpenPrivacy = { openPrivacyPolicy(applicationContext) },
            )
        },
        content = { paddingValues ->
            val deckContent: @Composable (WidthClass, Modifier) -> Unit = { deckWidthClass, deckModifier ->
                PhoneDeck(
                    loadState = loadState,
                    contentPadding = paddingValues,
                    gridState = deckGridState,
                    widthClass = deckWidthClass,
                    paneOpen = deckPaneOpen,
                    onOpenSource = { id ->
                        if (hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        detailStack = detailStack.showInDetail(PhoneRoute.SourceDetail(id))
                    },
                    onToggle = { id, wish ->
                        if (hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        when (screenToggleRoute(id, wish, fromDetail = false)) {
                            ScreenToggleAction.OpenDetail -> {
                                detailStack = detailStack.showInDetail(PhoneRoute.SourceDetail(id))
                            }
                            ScreenToggleAction.OpenCalendarSetup -> {
                                detailStack = detailStack.showInDetail(PhoneRoute.CalendarSetup)
                            }
                            ScreenToggleAction.OpenScreenshotsSetup -> {
                                detailStack = detailStack.showInDetail(PhoneRoute.SourceDetail("screenshots"))
                            }
                            else -> onToggle(id, wish)
                        }
                    },
                    onOpenImport = withHaptic {
                        when (val action = importTileTapAction(importState, catalogBinding.state.stagedReviews)) {
                            is ImportTileTapAction.OpenStagedReview -> catalogBinding.onOpenJournalPath(action.path)
                            ImportTileTapAction.OpenImportPane -> detailStack = detailStack.showInDetail(PhoneRoute.Import)
                        }
                    },
                    onOpenAddMore = withHaptic {
                        detailStack = detailStack.showInDetail(PhoneRoute.AddMore)
                    },
                    localStart = !journalPaired,
                    onCreate = if (renderSplit) null else withHaptic(onSetOneUp),
                    onAlreadyHaveOne = if (renderSplit) null else withHaptic(onAlreadyHaveOne),
                    onWaiting = { paneStates = paneStates.open(PhonePane.STATUS) },
                    waitingCount = status?.waitingCount,
                    hour = hour,
                    extraSourceIds = extraSourceIds,
                    modifier = deckModifier,
                )
            }
            if (renderSplit) {
                ListDetailPaneScaffold(
                    directive = directive,
                    value = permanentDeckValue,
                    listPane = {
                        AnimatedPane(
                            modifier = Modifier
                                .preferredWidth(deckWidth)
                                .fillMaxSize(),
                        ) {
                            BoxWithConstraints {
                                deckContent(
                                    classifyWindowWidth(maxWidth.value.toInt()),
                                    Modifier,
                                )
                            }
                        }
                    },
                    detailPane = {
                        AnimatedPane(modifier = Modifier.fillMaxSize()) {
                            PhoneDetailPane(
                                top = top,
                                loadState = loadState,
                                extraSourceIds = extraSourceIds,
                                onStartObserving = onStartObserving,
                                onGrantPermissions = onGrantPermissions,
                                onConnectJournal = navigateToJournalSetup,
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
                                aboutBlock = aboutBlock,
                                onOpenTechnicalDetails = {
                                    detailStack = detailStack.pushInDetail(PhoneRoute.TechnicalDetails)
                                },
                                onOpenEventLog = {
                                    detailStack = detailStack.pushInDetail(PhoneRoute.EventLog)
                                },
                                onOpenProblemReports = {
                                    detailStack = detailStack.pushInDetail(PhoneRoute.ProblemReports)
                                },
                                onOpenLicences = {
                                    detailStack = detailStack.pushInDetail(PhoneRoute.Licences)
                                },
                                onOpenSource = { id ->
                                    detailStack = detailStack.showInDetail(PhoneRoute.SourceDetail(id))
                                },
                                onOpenFolder = { id ->
                                    detailStack = detailStack.pushInDetail(PhoneRoute.FolderDetail(id))
                                },
                                onPopDetail = popDetail,
                                onConfirmMark = onConfirmMark,
                                onOpenImport = {
                                    detailStack = if (top == PhoneRoute.AddMore) {
                                        detailStack.pushInDetail(PhoneRoute.Import)
                                    } else {
                                        detailStack.showInDetail(PhoneRoute.Import)
                                    }
                                },
                                defaultDetailStatus = defaultDetailStatus,
                                onRefreshStatus = onRefreshStatus,
                                version = version,
                                journalVersion = status?.journalVersion,
                                onToggle = onToggle,
                                onSetOneUp = withHaptic(onSetOneUp),
                                onSendLink = withHaptic(onSendLink),
                                onAlreadyHaveOne = withHaptic(onAlreadyHaveOne),
                                unknownJournals = unknownJournalsBinding,
                                modifier = Modifier.padding(paddingValues),
                                leadingSlot = if (top != null) {
                                    {
                                        IconButton(
                                            onClick = popDetail,
                                            modifier = Modifier.testTag("phoneUp"),
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.phone_navigation_up),
                                                contentDescription = UP_CONTENT_DESCRIPTION,
                                            )
                                        }
                                    }
                                } else {
                                    null
                                },
                            )
                        }
                    },
                    modifier = modifier.testTag("phoneSplit"),
                )
            } else if (top == null) {
                deckContent(widthClass, modifier)
            } else {
                PhoneDetailPane(
                    top = top,
                    loadState = loadState,
                    extraSourceIds = extraSourceIds,
                    onStartObserving = onStartObserving,
                    onGrantPermissions = onGrantPermissions,
                    onConnectJournal = navigateToJournalSetup,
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
                    aboutBlock = aboutBlock,
                    onOpenTechnicalDetails = {
                        detailStack = detailStack.pushInDetail(PhoneRoute.TechnicalDetails)
                    },
                    onOpenEventLog = {
                        detailStack = detailStack.pushInDetail(PhoneRoute.EventLog)
                    },
                    onOpenProblemReports = {
                        detailStack = detailStack.pushInDetail(PhoneRoute.ProblemReports)
                    },
                    onOpenLicences = {
                        detailStack = detailStack.pushInDetail(PhoneRoute.Licences)
                    },
                    onOpenSource = { id ->
                        detailStack = detailStack.showInDetail(PhoneRoute.SourceDetail(id))
                    },
                    onOpenFolder = { id ->
                        detailStack = detailStack.pushInDetail(PhoneRoute.FolderDetail(id))
                    },
                    onPopDetail = popDetail,
                    onConfirmMark = onConfirmMark,
                    defaultDetailStatus = defaultDetailStatus,
                    onOpenImport = {
                        detailStack = if (top == PhoneRoute.AddMore) {
                            detailStack.pushInDetail(PhoneRoute.Import)
                        } else {
                            detailStack.showInDetail(PhoneRoute.Import)
                        }
                    },
                    onRefreshStatus = onRefreshStatus,
                    version = version,
                    journalVersion = status?.journalVersion,
                    onToggle = onToggle,
                    onSetOneUp = withHaptic(onSetOneUp),
                    onSendLink = withHaptic(onSendLink),
                    onAlreadyHaveOne = withHaptic(onAlreadyHaveOne),
                    unknownJournals = unknownJournalsBinding,
                    modifier = modifier.padding(paddingValues),
                )
            }
        },
    )
    }
    PhoneBackLadder(
        paneStates = paneStates,
        detailStack = detailStack,
        widthClass = widthClass,
        onClosePane = { pane -> paneStates = paneStates.close(pane) },
        onPopDetail = popDetail,
        pairingOpen = pairingOpen,
        onDismissPairing = onDismissPairing,
    )
}

/** Where the deck stood before its sources first arrived, and whether they have yet. */
private class DeckOpening(val index: Int, val offset: Int, var awaitingSources: Boolean)
