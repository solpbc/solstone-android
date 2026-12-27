// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.i18n.phoneText

import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.Surface
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.Posture
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.solstone.core.identity.JournalMarkPresentation
import app.solstone.observer.harness.LoadState
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesReadModel
import java.time.LocalTime
import android.view.HapticFeedbackConstants
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

// INTERIM: owner-facing accessible name for the up control; pending copy ruling.
private val UP_CONTENT_DESCRIPTION get() = phoneText("android.phone.up")
private val SHELF_CONTENT_DESCRIPTION get() = phoneText("android.shelf.settings")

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
    incomingClosesJournal: Boolean = false,
    initialShelfOpen: Boolean = false,
    initialStatusOpen: Boolean = false,
    version: String = "",
    captureWidthDp: Int? = null,
    onConfirmMark: () -> Unit,
    paneStatus: PhoneStatusModel? = status,
    onStatusContentVisible: (Boolean) -> Unit = {},
    onDashboardLock: (() -> Unit)? = null,
    journalRests: Boolean = false,
    journalAsked: Long = 0,
    onJournalRest: () -> Unit = {},
    onJournalLeave: () -> Unit = {},
    onBackAtHome: () -> Unit = {},
    onCloseJournal: () -> Unit = {},
    onExitApp: () -> Unit = {},
    canSwipeUpToJournal: Boolean = true,
    journal: @Composable (PhoneJournalPlace) -> Unit = {},
) {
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
        incomingClosesJournal = incomingClosesJournal,
        initialShelfOpen = initialShelfOpen,
        initialStatusOpen = initialStatusOpen,
        version = version,
        captureWidthDp = captureWidthDp,
        posture = if (captureWidthDp != null) {
            Posture()
        } else {
            currentWindowAdaptiveInfo(supportLargeAndXLargeWidth = true).windowPosture
        },
        onConfirmMark = onConfirmMark,
        paneStatus = paneStatus,
        onStatusContentVisible = onStatusContentVisible,
        journalRests = journalRests,
        journalAsked = journalAsked,
        onJournalRest = onJournalRest,
        onJournalLeave = onJournalLeave,
        onBackAtHome = onBackAtHome,
        onCloseJournal = onCloseJournal,
        onExitApp = onExitApp,
        canSwipeUpToJournal = canSwipeUpToJournal,
        journal = journal,
    )
}

private const val CAPTURE_HEIGHT_DP = 800f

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
    incomingClosesJournal: Boolean = false,
    initialShelfOpen: Boolean = false,
    initialStatusOpen: Boolean = false,
    version: String = "",
    posture: Posture,
    captureWidthDp: Int? = null,
    onConfirmMark: () -> Unit,
    paneStatus: PhoneStatusModel? = status,
    onStatusContentVisible: (Boolean) -> Unit = {},
    onDashboardLock: (() -> Unit)? = null,
    journalRests: Boolean = false,
    journalAsked: Long = 0,
    onJournalRest: () -> Unit = {},
    onJournalLeave: () -> Unit = {},
    onBackAtHome: () -> Unit = {},
    onCloseJournal: () -> Unit = {},
    onExitApp: () -> Unit = {},
    canSwipeUpToJournal: Boolean = true,
    journal: @Composable (PhoneJournalPlace) -> Unit = {},
) {
    val density = LocalDensity.current
    PhoneTheme {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            // The window's real size, from the layout. A keyboard doesn't change it.
            val widthDp = captureWidthDp?.toFloat() ?: maxWidth.value
            val sides = planPhoneSides(
                widthDp = widthDp,
                heightDp = if (captureWidthDp != null) CAPTURE_HEIGHT_DP else maxHeight.value,
                fontScale = density.fontScale,
                leftInsetDp = with(density) { WindowInsets.safeDrawing.getLeft(density, LayoutDirection.Ltr).toDp().value },
                crease = posture.crease(density),
            ).let { plan ->
                // A capture can ask for a wider window than the one it's in. Both sides still show then.
                val fits = maxWidth.value / widthDp
                if (plan !is PhoneSides.Two || captureWidthDp == null || fits >= 1f) return@let plan
                PhoneSides.Two(plan.home * fits, plan.gap * fits, plan.right * fits)
            }
            PhoneObserverSides(
                sides = sides,
                widthClass = classifyWindowWidth(widthDp.toInt()),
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
                incomingClosesJournal = incomingClosesJournal,
                initialShelfOpen = initialShelfOpen,
                initialStatusOpen = initialStatusOpen,
                version = version,
                onConfirmMark = onConfirmMark,
                paneStatus = paneStatus,
                onStatusContentVisible = onStatusContentVisible,
                onDashboardLock = onDashboardLock,
                journalRests = journalRests,
                journalAsked = journalAsked,
                onJournalRest = onJournalRest,
                onJournalLeave = onJournalLeave,
                onBackAtHome = onBackAtHome,
                onCloseJournal = onCloseJournal,
                onExitApp = onExitApp,
                canSwipeUpToJournal = canSwipeUpToJournal,
                journal = journal,
            )
        }
    }
}

@Composable
private fun PhoneObserverSides(
    sides: PhoneSides,
    widthClass: WidthClass,
    loadState: LoadState<SourcesReadModel>,
    status: PhoneStatusModel?,
    waiting: List<app.solstone.observer.harness.SourceStatus>,
    defaultDetailStatus: PhoneDefaultDetailStatus,
    onRefreshStatus: (() -> Unit)?,
    onToggle: (String, SourceWish) -> Unit,
    onStartObserving: () -> Unit,
    onGrantPermissions: (String) -> Unit,
    onConnectJournal: () -> Unit,
    onOpenJournal: () -> Unit,
    onSetOneUp: () -> Unit,
    onAlreadyHaveOne: () -> Unit,
    journalPaired: Boolean,
    journalMarkPresentation: JournalMarkPresentation,
    journalSheetOpen: Boolean,
    pairingOpen: Boolean,
    onDismissPairing: () -> Unit,
    journalFacts: PhoneJournalFacts,
    hapticsEnabled: Boolean,
    notificationsEnabled: Boolean,
    journalNotificationRow: PhoneJournalNotificationRow?,
    onChooseJournalDeliveryApp: () -> Unit,
    journalPushOn: Boolean,
    onJournalPushChange: (Boolean) -> Unit,
    journalDeliveredBy: String?,
    loadEventLog: suspend () -> String,
    problemReports: List<String>,
    journalMutationFailed: Boolean,
    journalMutationFromThisDevice: Boolean,
    notificationTestFailed: Boolean,
    notificationTestSent: Boolean,
    appNotificationsAllowed: Boolean,
    journalChannelBlocked: Boolean,
    noticeTablet: Boolean,
    showWelcome: Boolean,
    onStartLocal: () -> Unit,
    onHapticsChanged: (Boolean) -> Unit,
    onCheckConnection: () -> Unit,
    onForgetJournal: () -> Unit,
    onUnpairThisDevice: () -> Unit,
    deviceChoicePending: Boolean,
    onDeviceChoice: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onSendTestNotification: () -> Unit,
    onReportProblem: () -> Unit,
    onSaveProblemReport: () -> Unit,
    onCopyAbout: (String) -> Boolean,
    aboutBlock: String?,
    onAboutOpened: () -> Unit,
    onManageLocalStorage: () -> Unit,
    onOpenLocationSettings: () -> Unit,
    onRetryAudioOff: () -> Unit,
    onDismissScreenFailure: () -> Unit,
    technicalDetailsRequest: Long,
    extraSourceIds: List<String>,
    modifier: Modifier,
    initial: PhoneRouteStack,
    incomingDetail: Pair<Long, PhoneRoute>?,
    incomingClosesJournal: Boolean,
    initialShelfOpen: Boolean,
    initialStatusOpen: Boolean,
    version: String,
    onConfirmMark: () -> Unit,
    paneStatus: PhoneStatusModel?,
    onStatusContentVisible: (Boolean) -> Unit,
    onDashboardLock: (() -> Unit)?,
    journalRests: Boolean,
    journalAsked: Long,
    onJournalRest: () -> Unit,
    onJournalLeave: () -> Unit,
    onBackAtHome: () -> Unit,
    onCloseJournal: () -> Unit,
    onExitApp: () -> Unit,
    canSwipeUpToJournal: Boolean,
    journal: @Composable (PhoneJournalPlace) -> Unit,
) {
    val two = sides is PhoneSides.Two
    val journalOverlay = rememberPhoneJournalOverlayController()
    val reducedMotion = rememberReducedMotion()
    androidx.compose.runtime.SideEffect {
        journalOverlay.reducedMotion = reducedMotion
    }
    var paneStates by rememberPaneStates(
        initial = PaneStates.Empty
            .let { if (initialShelfOpen) it.open(PhonePane.SHELF) else it }
            .let { if (initialStatusOpen) it.open(PhonePane.STATUS) else it },
    )
    var detailStack by rememberPhoneRouteStack(initial)
    var memory by rememberSaveable(stateSaver = PhoneSidesMemorySaver) { mutableStateOf(PhoneSidesMemory()) }
    var leavingJournal by remember { mutableStateOf(false) }
    var pendingFoldClose by remember { mutableStateOf<(() -> Unit)?>(null) }
    val tiles = LocalPhoneTiles.current
    // Settled before anything below reads it, so a fold never draws one frame of the wrong side.
    if (memory.two != two) {
        // Extract any committed close before crossing sides so an unfold mid-close immediately
        // treats the journal as closed (no unlocked 1-frame RestingJournal beside Home).
        val foldClose = if (two) journalOverlay.takePendingCloseOnFoldToTwoSides() else null
        if (foldClose != null) pendingFoldClose = foldClose
        // A tile was on top of the journal, so on one side Home is what stands behind it.
        val crossing = if (tiles.open != null && !two) memory.copy(touchedRight = false) else memory
        val effectiveJournalOpen = journalSheetOpen && foldClose == null
        val crossed = crossPhoneSides(crossing, PhoneOpenPages(paneStates, detailStack), two, effectiveJournalOpen, journalRests)
        memory = crossed.memory
        paneStates = crossed.pages.panes
        detailStack = crossed.pages.stack
        leavingJournal = !crossed.journalStays && effectiveJournalOpen
        if (!two && crossed.journalStays && effectiveJournalOpen) {
            journalOverlay.snapOpen()
        }
    }
    val pages = PhoneOpenPages(paneStates, detailStack)
    memory.forgetParkedUnless(pages).let { if (it != memory) memory = it }
    LaunchedEffect(leavingJournal) {
        if (leavingJournal) {
            onJournalLeave()
            leavingJournal = false
        }
    }
    LaunchedEffect(pendingFoldClose) {
        val close = pendingFoldClose ?: return@LaunchedEffect
        pendingFoldClose = null
        close()
    }
    val rest by rememberUpdatedState(onJournalRest)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(two, journalRests, journalSheetOpen, pairingOpen, lifecycle) {
        if (two && journalRests && !journalSheetOpen && !pairingOpen) {
            // Nothing recomposes with the screen off, but a wait goes on.
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Home draws first: making the web view holds up the main thread.
                repeat(2) { withFrameNanos { } }
                // One that was just opened can still go without having shown, so it's asked until one does.
                while (true) {
                    rest()
                    delay(1_000)
                }
            }
        }
    }
    LaunchedEffect(technicalDetailsRequest) {
        if (technicalDetailsRequest > 0) {
            detailStack = detailStack.pushInDetail(PhoneRoute.TechnicalDetails)
        }
    }
    val drawerState = rememberDrawerState(
        if (initialShelfOpen && !two) DrawerValue.Open else DrawerValue.Closed,
    )
    val sheetOpenNow by rememberUpdatedState(journalSheetOpen)
    LaunchedEffect(incomingDetail) {
        incomingDetail?.let { (_, route) ->
            // Sent while the journal still rested beside Home, it can arrive after a fold has put
            // the journal over Home, where the page would open behind it.
            // The shape last drawn, not the one this effect started under.
            if (incomingClosesJournal && memory.two == false && sheetOpenNow) leavingJournal = true
            paneStates = PaneStates.Empty
            memory = memory.copy(touchedRight = true)
            // Closing takes a frame even when it is closed, and a fold can land in that frame.
            if (drawerState.targetValue == DrawerValue.Open) drawerState.close()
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
    val homeFocus = remember { PhoneHomeFocus() }
    val hideHomeFocusRequester = remember { FocusRequester() }
    val showHomeFocusRequester = remember { FocusRequester() }
    val closeTopFocusRequester = remember { FocusRequester() }
    val rightFocusRequester = remember { FocusRequester() }
    val hour = remember { LocalTime.now().hour }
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
    val homeHidden = two && memory.homeHidden
    val statusOpen = paneStates.isOpen(PhonePane.STATUS)
    val shelfOpen = paneStates.isOpen(PhonePane.SHELF)
    val paneModel = paneStatus ?: status
    val top = detailStack.toList().lastOrNull()
    val webTile = tiles.open?.takeIf { two }
    val onTop = two && (!pages.isEmpty || webTile != null)
    val rightCovered = webTile?.drawn == true
    // Something picked on Home replaces what is on top of the journal. Focus goes back to what
    // opened it once it closes.
    fun openFromHome(next: PhoneOpenPages) {
        if (two) {
            homeFocus.opening()
            memory = memory.copy(touchedRight = true)
            paneStates = next.panes
        }
        detailStack = next.stack
    }
    fun openFromHome(route: PhoneRoute) = openFromHome(PhoneOpenPages(stack = PhoneRouteStack.Empty.showInDetail(route)))
    // A page opened from inside another keeps its way back there when it has the side to itself.
    fun openFromPage(route: PhoneRoute) {
        detailStack = if (two && top != null) detailStack.pushInDetail(route) else detailStack.showInDetail(route)
    }
    fun closeTop() {
        if (webTile != null) tiles.onLeave()
        paneStates = PaneStates.Empty
        detailStack = PhoneRouteStack.Empty
    }
    var askedBefore by remember { mutableStateOf(journalAsked) }
    var onTopBefore by remember { mutableStateOf(onTop) }
    // From asking for the journal until it has focus.
    var goingToJournal by remember { mutableStateOf(false) }
    // One thing on top: a tile closes the pages that were open, and a page opened after it closes the tile.
    var tileShown by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(webTile?.number, pages) {
        if (webTile != null && !pages.isEmpty) {
            if (tileShown == webTile.number) {
                tiles.onLeave()
            } else {
                paneStates = PaneStates.Empty
                detailStack = PhoneRouteStack.Empty
            }
        }
        if (webTile != null) memory = memory.copy(touchedRight = true)
        tileShown = webTile?.number
    }
    LaunchedEffect(onTop, webTile?.number) {
        if (onTop) {
            goingToJournal = false
            runCatching { closeTopFocusRequester.requestFocus() }
        } else if (onTopBefore && two && !goingToJournal && askedBefore == journalAsked) {
            // However else it closed, focus goes back to what opened it.
            runCatching { homeFocus.giveBack() }
        }
        onTopBefore = onTop
    }
    LaunchedEffect(journalAsked) {
        val asked = askedBefore != journalAsked
        askedBefore = journalAsked
        if (asked && two) {
            goingToJournal = true
            closeTop()
            memory = memory.copy(touchedRight = true)
        }
    }
    LaunchedEffect(goingToJournal, onTop) {
        // The journal takes no focus while something is on top of it.
        if (!goingToJournal || onTop) return@LaunchedEffect
        withFrameNanos { }
        if (two) runCatching { rightFocusRequester.requestFocus() }
        goingToJournal = false
    }
    var hiddenBefore by remember { mutableStateOf(homeHidden) }
    LaunchedEffect(homeHidden) {
        if (hiddenBefore != homeHidden && two) {
            runCatching { (if (homeHidden) showHomeFocusRequester else hideHomeFocusRequester).requestFocus() }
        }
        hiddenBefore = homeHidden
    }
    val hasImportWaiting = importState.rows.isNotEmpty() || importState.interrupted
    val statusAtRest = !(defaultDetailStatus is PhoneDefaultDetailStatus.Unpaired &&
        !defaultDetailStatus.hasWaiting && !hasImportWaiting)
    val statusContentVisible = phoneStatusContentVisible(
        sheetOpen = statusOpen && (!two || top == null),
        pairingOpen = pairingOpen,
        splitDrawn = two && !journalRests && webTile == null,
        statusDetailForeground = pages.isEmpty && (
            defaultDetailStatus is PhoneDefaultDetailStatus.Paired ||
                (defaultDetailStatus is PhoneDefaultDetailStatus.Unpaired && (defaultDetailStatus.hasWaiting || hasImportWaiting))
            ),
    )
    LaunchedEffect(statusContentVisible) {
        onStatusContentVisible(statusContentVisible)
    }
    val deckPaneOpen = !two && (statusOpen || shelfOpen)
    // Over Home the journal gives focus back to its pill as it closes. At rest it never closes.
    val journalOverHome = journalSheetOpen && !two && !leavingJournal
    androidx.compose.runtime.SideEffect {
        journalOverlay.returnsToHome = top == null
    }
    LaunchedEffect(journalOverHome, two, journalOverlay.commitAwaitingOpen) {
        if (!two) {
            if (journalOverHome) {
                journalOverlay.confirmExternalOpen()
                journalOverlay.syncExternalOpen(true)
                if (paneStates.isOpen(PhonePane.STATUS)) paneStates = paneStates.close(PhonePane.STATUS)
                if (drawerState.isOpen) drawerState.close()
            } else if (journalOverlay.commitAwaitingOpen) {
                // Allow the host one composition/frame to act on onOpenJournal(); if nothing opens
                // (e.g. pending approval handoff or a closed gate), drop the sheet back down.
                repeat(2) { withFrameNanos { } }
                journalOverlay.abortUnopenedCommit()
            } else {
                journalOverlay.syncExternalOpen(false)
            }
        }
    }
    val orientation = LocalConfiguration.current.orientation
    var lastOrientation by remember { mutableStateOf(orientation) }
    LaunchedEffect(orientation) {
        if (lastOrientation != orientation) {
            lastOrientation = orientation
            if (!two) journalOverlay.onLifecyclePauseOrStop()
        }
    }
    LaunchedEffect(journalAsked) {
        if (!two && journalAsked > 0L) journalOverlay.onJournalAsked()
    }
    LaunchedEffect(pairingOpen) {
        if (pairingOpen) journalOverlay.onLifecyclePauseOrStop()
    }
    LaunchedEffect(journalOverlay.closeCommitEpoch) {
        if (journalOverlay.closeCommitEpoch > 0) {
            journalOverlay.glowQuiet = true
            delay(PhoneJournalGestureMath.GLOW_QUIET_MS)
            journalOverlay.glowQuiet = false
        }
    }
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE ||
                event == androidx.lifecycle.Lifecycle.Event.ON_STOP
            ) {
                journalOverlay.onLifecyclePauseOrStop()
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            journalOverlay.onFoldToTwoSidesOrDispose()
        }
    }
    var previousJournalOverHome by remember { mutableStateOf(journalOverHome) }
    LaunchedEffect(journalOverHome) {
        if (previousJournalOverHome && !journalOverHome && !two && top != PhoneRoute.Import) {
            runCatching { journalFocusRequester.requestFocus() }
        }
        previousJournalOverHome = journalOverHome
    }
    val popDetail = {
        val remaining = detailStack.toList().dropLast(1)
        detailStack = remaining.fold(PhoneRouteStack.Empty) { stack, route ->
            if (stack.depth == 0) stack.showInDetail(route) else stack.pushInDetail(route)
        }
    }
    val popsDetail = resolveBack(paneStates, detailStack, widthClass).popsDetail
    val navigateToJournalSetup = withHaptic {
        openFromPage(if (journalPaired) PhoneRoute.JournalSetup else PhoneRoute.YourJournal)
        onConnectJournal()
    }
    val unknownJournalsBinding = UnknownJournalsBinding(
        sightings = status?.unknownJournals,
        onOpen = { address -> detailStack = detailStack.pushInDetail(PhoneRoute.UnknownJournal(address)) },
        onGone = { popDetail() },
    )
    LaunchedEffect(drawerState, two) {
        // Settings is a page on the right beside the journal, and the drawer on one side.
        if (two) {
            drawerState.snapTo(DrawerValue.Closed)
            return@LaunchedEffect
        }
        if (latestPaneStates.isOpen(PhonePane.SHELF)) drawerState.snapTo(DrawerValue.Open)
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
        pages.isEmpty && incomingDetail == null
    ) {
        PhoneLocalStart(withHaptic(onStartLocal), withHaptic(onSetOneUp), withHaptic(onAlreadyHaveOne))
        return
    }
    val detailPane: @Composable (PhoneRoute?, Modifier) -> Unit = { route, paneModifier ->
        PhoneDetailPane(
            top = route,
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
            onOpenSource = { id -> openFromPage(PhoneRoute.SourceDetail(id)) },
            onOpenFolder = { id ->
                detailStack = detailStack.pushInDetail(PhoneRoute.FolderDetail(id))
            },
            onPopDetail = popDetail,
            onConfirmMark = onConfirmMark,
            onOpenImport = {
                if (top == PhoneRoute.AddMore) {
                    detailStack = detailStack.pushInDetail(PhoneRoute.Import)
                } else {
                    openFromPage(PhoneRoute.Import)
                }
            },
            defaultDetailStatus = defaultDetailStatus,
            onRefreshStatus = onRefreshStatus,
            version = version,
            journalVersion = status?.journalVersion,
            onToggle = onToggle,
            onSetOneUp = withHaptic(onSetOneUp),
            onAlreadyHaveOne = withHaptic(onAlreadyHaveOne),
            unknownJournals = unknownJournalsBinding,
            modifier = paneModifier,
        )
    }
    DisposableEffect(two, journalOverHome, journalOverlay.isOverlayVisible) {
        if (two || journalOverHome || journalOverlay.isOverlayVisible) view.reachWindowEdges()
        onDispose { }
    }
    val marksOwnPane = top == PhoneRoute.YourJournal
    val showsDeck = top == null || two
    val showJournalPill = journalPaired && showsDeck && !marksOwnPane
    var journalGoesBack by remember { mutableStateOf(false) }
    val onExitAppNow = rememberUpdatedState(onExitApp)
    val journalPlace = when {
        pendingFoldClose != null -> PhoneJournalPlace.Away
        two -> remember(onTop, rightCovered) {
            PhoneJournalPlace.Resting(
                behind = onTop || rightCovered,
                onCanGoBack = { journalGoesBack = it },
                onTouched = { memory = memory.copy(touchedRight = true) },
                onBackFallback = {
                    if (memory.homeHidden) {
                        memory = memory.copy(homeHidden = false)
                    } else {
                        onExitAppNow.value()
                    }
                },
            )
        }
        leavingJournal -> PhoneJournalPlace.Away
        else -> PhoneJournalPlace.OverHome
    }
    val upButton: @Composable () -> Unit = {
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
    val shelfContent: @Composable (Boolean, (PhoneRoute) -> Unit) -> Unit = { open, onNavigate ->
        PhoneShelfContent(
            shelfOpen = open,
            onNavigate = { route ->
                if (hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                onNavigate(route)
            },
            version = version,
            firstRowFocusRequester = firstShelfRowFocusRequester,
            onOpenPrivacy = { openPrivacyPolicy(applicationContext) },
        )
    }
    val home: @Composable () -> Unit = {
        val placed = rememberStatusPlacement(status, LocalHomeBesideJournal.current)
        val detailPillMaxWidth = if (!two && top != null) {
            (LocalConfiguration.current.screenWidthDp.dp * 0.54f).coerceAtLeast(160.dp)
        } else {
            androidx.compose.ui.unit.Dp.Unspecified
        }
        val statusPill: @Composable (PhoneStatusModel) -> Unit = { model ->
            PhoneStatusPill(
                model = model,
                modifier = Modifier
                    .opensOnTheRight("status")
                    .then(
                        if (detailPillMaxWidth != androidx.compose.ui.unit.Dp.Unspecified) {
                            Modifier.widthIn(max = detailPillMaxWidth)
                        } else {
                            Modifier
                        },
                    ),
                onClick = {
                    if (hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    if (two) {
                        // Without a journal at rest the right side is status already.
                        if (journalRests) {
                            openFromHome(PhoneOpenPages(panes = PaneStates.Empty.open(PhonePane.STATUS)))
                        } else {
                            closeTop()
                        }
                    } else {
                        paneStates = if (statusOpen) {
                            paneStates.close(PhonePane.STATUS)
                        } else {
                            paneStates.open(PhonePane.STATUS)
                        }
                    }
                },
                set = placed?.set,
            )
        }
        PhoneShell(
            showJournalPill = showJournalPill,
            besideJournal = two,
            swipeUpEnabled = !two && showJournalPill && canSwipeUpToJournal &&
                !shelfOpen && !statusOpen && !pairingOpen && !journalOverHome,
            onSwipeUpOpenJournal = onOpenJournal,
            title = {
                val text = if (two) null else pageTitle(top)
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
                    // The button after it takes its room first.
                    if (placed?.underGreeting != true) Box(if (two) Modifier.weight(1f, fill = false) else Modifier) {
                        statusPill(model)
                        if (statusOpen && !two && !pairingOpen) {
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
                if (two) {
                    IconButton(
                        onClick = withHaptic {
                            closeTop()
                            memory = memory.copy(homeHidden = true, touchedRight = true)
                        },
                        modifier = Modifier
                            .focusRequester(hideHomeFocusRequester)
                            .testTag("phoneHideHome"),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.phone_side_panel),
                            contentDescription = phoneText("android.home.hide"),
                            tint = MaterialTheme.colorScheme.onBackground,
                        )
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
                        onClick = {
                            if (two) {
                                closeTop()
                                memory = memory.copy(touchedRight = true)
                            }
                            onOpenJournal()
                        },
                        paired = true,
                        presentation = journalMarkPresentation,
                        modifier = Modifier.focusRequester(journalFocusRequester),
                    )
                }
            },
            navigationIcon = {
                if (!two && popsDetail) {
                    upButton()
                } else {
                    var previousShelfOpen by remember { mutableStateOf<Boolean?>(null) }
                    // This implements the requirement that input focus return to the opener after close.
                    // ModalNavigationDrawer currently resets this request on both Back and dismiss, so the
                    // committed test verifies closure, opener visibility, and reopening instead.
                    LaunchedEffect(shelfOpen) {
                        val previous = previousShelfOpen
                        previousShelfOpen = shelfOpen
                        if (previous == true && !shelfOpen && !two) {
                            openerFocusRequester.requestFocus()
                        }
                    }
                    // This branch is only composed while the opener is attached,
                    // so a detail depth never requests focus on an absent opener.
                    IconButton(
                        onClick = {
                            if (two) {
                                openFromHome(PhoneOpenPages(panes = PaneStates.Empty.open(PhonePane.SHELF)))
                            } else {
                                scope.launch { drawerState.open() }
                            }
                        },
                        modifier = Modifier
                            .opensOnTheRight("settings")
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
            shelfOpen = shelfOpen && !two,
            drawerContent = {
                if (!two) {
                    shelfContent(shelfOpen) { route ->
                        scope.launch {
                            drawerState.close()
                            if (route == PhoneRoute.AboutSolstone) onAboutOpened()
                            detailStack = detailStack.showInDetail(route)
                        }
                    }
                }
            },
            content = { paddingValues ->
                if (showsDeck) {
                    PhoneDeck(
                        loadState = loadState,
                        underGreeting = if (status != null && placed?.underGreeting == true) {
                            { StatusUnderGreeting(placed.keeps) { statusPill(status) } }
                        } else {
                            null
                        },
                        contentPadding = paddingValues,
                        gridState = deckGridState,
                        widthClass = if (two) WidthClass.COMPACT else widthClass,
                        paneOpen = deckPaneOpen,
                        onOpenSource = { id ->
                            if (hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                            openFromHome(PhoneRoute.SourceDetail(id))
                        },
                        onToggle = { id, wish ->
                            if (hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                            when (screenToggleRoute(id, wish, fromDetail = false)) {
                                ScreenToggleAction.OpenDetail -> {
                                    openFromHome(PhoneRoute.SourceDetail(id))
                                }
                                ScreenToggleAction.OpenCalendarSetup -> {
                                    openFromHome(PhoneRoute.CalendarSetup)
                                }
                                ScreenToggleAction.OpenScreenshotsSetup -> {
                                    openFromHome(PhoneRoute.SourceDetail("screenshots"))
                                }
                                else -> onToggle(id, wish)
                            }
                        },
                        onOpenImport = withHaptic {
                            when (val action = importTileTapAction(importState, catalogBinding.state.stagedReviews)) {
                                is ImportTileTapAction.OpenStagedReview -> catalogBinding.onOpenJournalPath(action.path)
                                ImportTileTapAction.OpenImportPane -> openFromHome(PhoneRoute.Import)
                            }
                        },
                        onOpenAddMore = withHaptic {
                            openFromHome(PhoneRoute.AddMore)
                        },
                        localStart = !journalPaired,
                        onCreate = if (two) null else withHaptic(onSetOneUp),
                        onAlreadyHaveOne = if (two) null else withHaptic(onAlreadyHaveOne),
                        onWaiting = { if (two) closeTop() else paneStates = paneStates.open(PhonePane.STATUS) },
                        waitingCount = status?.waitingCount,
                        hour = hour,
                        extraSourceIds = extraSourceIds,
                        modifier = modifier,
                    )
                } else {
                    detailPane(top, modifier.padding(paddingValues))
                }
            },
        )
    }
    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalPhoneJournalOverlay provides journalOverlay) {
            PhoneSidesLayout(
                sides = sides,
                homeHidden = homeHidden,
                behind = onTop,
                covered = rightCovered,
                onRightPlaced = tiles.onRightSide,
                rightFocus = rightFocusRequester,
                journalOverlay = journalOverlay,
                journalOverHome = journalOverHome,
                onTouched = { right ->
                    if (memory.touchedRight != right) {
                        memory = memory.copy(touchedRight = right)
                        // Leaving the journal for Home is what closing it is on one side.
                        if (!right && journalRests && pages.isEmpty) onBackAtHome()
                    }
                },
                home = {
                    CompositionLocalProvider(
                        LocalPhoneJournalSheetOpen provides journalOverHome,
                        LocalHomeBesideJournal provides (sides as? PhoneSides.Two)?.home?.dp,
                        LocalPhoneHomeFocus provides homeFocus.takeIf { two },
                        content = home,
                    )
                },
                right = {
                    PhoneRightSide(
                        homeHidden = homeHidden,
                        journalMark = journalMarkPresentation.takeIf { journalRests },
                        showHomeFocus = showHomeFocusRequester,
                        onShowHome = withHaptic { memory = memory.copy(homeHidden = false) },
                        oneSide = !two,
                    ) {
                        if (two && !journalRests) {
                            // Status stands where every page on top does. The page about having no journal centers itself.
                            if (statusAtRest) PhonePageColumn { detailPane(null, modifier) } else detailPane(null, modifier)
                        }
                        journal(journalPlace)
                    }
                },
                onTop = {
                    if (webTile != null) {
                        PhoneWebTileOnTop(webTile, closeTopFocusRequester, withHaptic(::closeTop))
                    } else if (onTop) {
                        PhonePageOnTop(
                            title = when {
                                top != null -> pageTitle(top)
                                shelfOpen -> headingText(PhonePane.SHELF)
                                else -> headingText(PhonePane.STATUS)
                            },
                            closeFocus = closeTopFocusRequester,
                            onClose = withHaptic(::closeTop),
                            upButton = upButton.takeIf {
                                top != null && (detailStack.depth > 1 || paneStates != PaneStates.Empty)
                            },
                        ) {
                            if (top == null && shelfOpen) {
                                Column(modifier.weight(1f).verticalScroll(rememberScrollState()).navigationBarsPadding()) {
                                    shelfContent(true) { route ->
                                        if (route == PhoneRoute.AboutSolstone) onAboutOpened()
                                        detailStack = detailStack.showInDetail(route)
                                    }
                                }
                            } else {
                                detailPane(top, modifier.weight(1f))
                            }
                        }
                    }
                },
            )
        }
    }
    val backPaneStates = if (journalOverHome) {
        paneStates.close(PhonePane.SHELF).open(PhonePane.JOURNAL)
    } else {
        paneStates
    }
    PhoneBackLadder(
        paneStates = backPaneStates,
        detailStack = detailStack,
        widthClass = widthClass,
        twoSides = two,
        // The journal's own page goes back before Home comes back.
        homeHidden = homeHidden && !journalGoesBack,
        onClosePane = { pane ->
            if (pane == PhonePane.JOURNAL && journalOverHome) {
                onCloseJournal()
            } else {
                paneStates = paneStates.close(pane)
            }
        },
        onPopDetail = popDetail,
        onShowHome = { memory = memory.copy(homeHidden = false) },
        tileOpen = webTile != null,
        onCloseTile = ::closeTop,
        pairingOpen = pairingOpen,
        onDismissPairing = onDismissPairing,
        journalCanGoBack = if (two) false else journalOverlay.canGoBack,
        journalOverlay = journalOverlay.takeIf { !two },
    )
}

/** The open page's name for the bar, or null where the page carries its own. */
@Composable
private fun pageTitle(top: PhoneRoute?): String? = when (top) {
    is PhoneRoute.FolderDetail -> LocalPhoneFolders.current.state.folders
        .firstOrNull { it.id == top.folderId }?.name ?: headingText(top)
    null -> null
    else -> headingText(top)
}

/** Where the deck stood before its sources first arrived, and whether they have yet. */
private class DeckOpening(val index: Int, val offset: Int, var awaitingSources: Boolean)
